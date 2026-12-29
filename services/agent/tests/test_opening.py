"""`campuslife-hub open` starts the Hub when none serves (#286 decision 9)."""

import json
import os
import re
import shlex
import socket
import sqlite3
import subprocess
import sys
import threading
import time
from contextlib import closing

import httpx
import pytest

from campuslife_hub import admin_client, autostart, cli, opening
from campuslife_hub.cli import main
from campuslife_hub.lock import HubLock
from campuslife_hub.migrations import MIGRATIONS

LINK = re.compile(r"http://127\.0\.0\.1:\d+/login\?code=[A-Za-z0-9_-]+")
windows_only = pytest.mark.skipif(sys.platform != "win32", reason="the window and the console are Windows'")


def hub(root, *args):
    return main(["--root", str(root), *args])


def keep(root, **settings):
    held = {"admin-port": 0, "sync-port": 0, **{name.replace("_", "-"): value for name, value in settings.items()}}
    (root / "serve.json").write_text(json.dumps(held), encoding="utf-8")


@pytest.fixture
def root(tmp_path):
    root = (tmp_path / "캠퍼스 라이프").resolve()
    assert hub(root, "init") == 0
    keep(root)
    yield root
    assert hub(root, "stop", "--wait") == 0


def open_command(root, *options):
    """In UTF-8, so that a console's code page does not change the letters of the paths it says."""
    return [sys.executable, "-X", "utf8", "-I", "-m", "campuslife_hub.cli", "--root", str(root), "open", *options]


def opened(root, *options, **kwargs):
    return subprocess.run(open_command(root, *options), capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=120, **kwargs)


def hubs_started(root):
    return (root / "logs" / "hub.log").read_text(encoding="utf-8").count("serving the admin listener")


def test_open_starts_the_hub_and_the_hub_outlives_it(root, capsys):
    finished = opened(root, "--no-browser")

    assert finished.returncode == 0, finished.stderr
    link = finished.stdout.strip()
    assert LINK.fullmatch(link)
    assert hub(root, "status") == 0
    with httpx.Client(follow_redirects=True, trust_env=False) as browser:
        page = browser.get(link)
    assert page.status_code == 200 and "Captures" in page.text

    again = opened(root, "--no-browser")
    assert again.returncode == 0 and LINK.fullmatch(again.stdout.strip())
    assert hubs_started(root) == 1


def test_open_opens_the_link_in_the_browser(root, tmp_path):
    browser, seen = tmp_path / "browser.py", tmp_path / "seen"
    browser.write_text("import pathlib, sys\npathlib.Path(sys.argv[1]).write_text(sys.argv[2])\n", encoding="utf-8")
    command = " ".join(shlex.quote(part.replace("\\", "/")) for part in (sys.executable, str(browser), str(seen))) + " %s"

    finished = opened(root, env={**os.environ, "BROWSER": command})

    assert finished.returncode == 0, finished.stderr
    deadline = time.monotonic() + 30
    while not (seen.exists() and seen.read_text()):
        assert time.monotonic() < deadline
        time.sleep(0.05)
    assert seen.read_text() == finished.stdout.strip()


def test_opens_at_once_and_the_logon_task_end_with_one_hub_and_every_link(root):
    task = subprocess.Popen(
        [str(autostart.launcher()), *autostart.serving(root)], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL
    )
    opens = [subprocess.Popen(open_command(root, "--no-browser"), stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True) for _ in range(3)]
    try:
        for each in opens:
            out, err = each.communicate(timeout=120)
            assert each.returncode == 0, err
            assert LINK.fullmatch(out.strip())
        assert hubs_started(root) == 1
    finally:
        for each in opens:
            each.kill()
            each.wait()
        assert hub(root, "stop", "--wait") == 0
        task.wait(timeout=60)


def test_open_waits_for_a_hub_that_is_stopping_and_starts_another(root):
    """The lock is held and no port is left: the same as a Hub on its way, until the lock is free."""
    held = HubLock.acquire(root / "hub.lock")
    opening_it = subprocess.Popen(open_command(root, "--no-browser"), stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    try:
        time.sleep(1.5)
        assert opening_it.poll() is None
        held.release()

        out, err = opening_it.communicate(timeout=120)

        assert opening_it.returncode == 0, err
        assert LINK.fullmatch(out.strip())
    finally:
        held.release()
        opening_it.kill()
        opening_it.wait()


def test_an_open_whose_hub_lost_the_lock_goes_on_with_the_one_that_won(root, monkeypatch):
    held = HubLock.acquire(root / "hub.lock")
    look, looks = admin_client.no_hub_holds_the_lock, []

    def free_when_first_looked_at(layout):
        looks.append(layout)
        return True if len(looks) <= 2 else look(layout)

    monkeypatch.setattr(admin_client, "no_hub_holds_the_lock", free_when_first_looked_at)
    release = threading.Timer(4.0, held.release)
    release.start()
    try:
        assert hub(root, "open", "--no-browser") == 0
    finally:
        release.join()
        monkeypatch.undo()


def test_the_hub_open_starts_has_the_options_of_the_task_an_older_version_registered(root, capsys, monkeypatch):
    (root / "serve.json").unlink()
    url = "https://campus-laptop.tail0a1b2c.ts.net"
    options = ("--trash-days", "365", "--admin-port", "0", "--sync-port", "0", "--public-url", url, "--no-web-snapshots")
    task = autostart.RegisteredTask("My Hub", "campuslife-hubw.exe", ("--root", str(root), "serve", *options), str(root))
    monkeypatch.setattr(autostart, "registered_tasks", lambda: [task])
    capsys.readouterr()

    assert hub(root, "open", "--no-browser") == 0

    said = capsys.readouterr()
    assert LINK.fullmatch(said.out.strip()) and "--trash-days 365" in said.err and "'My Hub'" in said.err
    assert json.loads((root / "serve.json").read_text(encoding="utf-8")) == {
        "admin-port": 0, "sync-port": 0, "public-url": url, "trash-days": 365, "web-snapshots": False,
    }
    assert hub(root, "status") == 0
    assert f"public_url {url}" in capsys.readouterr().out


def broken_by(root, what):
    """Make serve fail for what; a word of the reason the Hub gives."""
    database = root / "database" / "campuslife.sqlite3"
    match what:
        case "settings":
            (root / "serve.json").write_text('{"admin-port": 70000}', encoding="utf-8")
            return "settings unset admin-port"
        case "newer":
            with closing(sqlite3.connect(database)) as conn:
                conn.execute("PRAGMA user_version = 999")
            return "schema version 999"
        case "migration":
            with closing(sqlite3.connect(database)) as conn:
                conn.execute(f"PRAGMA user_version = {len(MIGRATIONS) - 1}")
            return f"migration {MIGRATIONS[-1].number:04d}_{MIGRATIONS[-1].name} failed"
        case "copy":
            with closing(sqlite3.connect(database)) as conn:
                conn.execute(f"PRAGMA user_version = {len(MIGRATIONS) - 1}")
            (root / "database" / f"campuslife-schema-{len(MIGRATIONS) - 1}.sqlite3.part").mkdir()
            return "was not migrated"
    raise AssertionError(what)


@pytest.mark.parametrize("what", ["settings", "newer", "migration", "copy"])
def test_the_reason_the_hub_gave_is_said_when_it_does_not_start(root, what):
    reason = broken_by(root, what)

    finished = opened(root, "--no-browser")

    assert finished.returncode == 1
    assert reason in finished.stderr and "Traceback" not in finished.stderr
    assert str(root / "logs" / "hub.log") in finished.stderr
    assert (root / "logs" / "hub.log").read_text(encoding="utf-8").count(reason) == 1


@pytest.fixture
def taken():
    """A port another program listens on."""
    with socket.socket() as listening:
        listening.bind(("127.0.0.1", 0))
        listening.listen()
        yield listening.getsockname()[1]


def test_a_port_another_program_holds_is_said(root, taken):
    keep(root, admin_port=taken)

    finished = opened(root, "--no-browser")

    assert finished.returncode == 1
    assert f"127.0.0.1:{taken} cannot be listened on" in finished.stderr


def test_a_data_root_that_is_not_there_is_said_and_not_made(tmp_path):
    finished = opened(tmp_path / "Nowhere", "--no-browser")

    assert finished.returncode == 1
    assert "campuslife-hub init" in finished.stderr
    assert not (tmp_path / "Nowhere").exists()


def test_a_hub_that_takes_too_long_is_said_to_be_starting_and_is_left_to_it(root, capsys, monkeypatch):
    monkeypatch.setattr(opening, "START_WAIT_S", 0.5)

    with HubLock.acquire(root / "hub.lock"):
        assert hub(root, "open", "--no-browser") == 1

    assert "still be starting" in capsys.readouterr().err


def test_the_window_says_in_korean_what_to_do_with_the_reason_and_the_log(root):
    said = opening.window_text(opening.HubDidNotStart("127.0.0.1:8731 cannot be listened on", kind="PortTaken"), root / "logs" / "hub.log")

    assert "CampusLife를 열지 못했습니다" in said and "포트" in said
    assert "127.0.0.1:8731 cannot be listened on" in said and str(root / "logs" / "hub.log") in said


def exceptions_named(name, base=BaseException):
    return [found for below in base.__subclasses__() for found in ([below] if below.__name__ == name else []) + exceptions_named(name, below)]


@pytest.mark.parametrize("ended", [*cli.EXPECTED_FAILURES, MemoryError, PermissionError, TimeoutError], ids=lambda ended: ended.__name__)
def test_whatever_ends_a_start_the_window_says_what_to_do_and_why(ended):
    for error in (ended.__new__(ended), opening.HubDidNotStart("", kind=ended.__name__)):
        _, to_do, why = opening.window_text(error, None).split("\n\n")

        assert re.search("[가-힣]", to_do) and "이유:" not in to_do
        assert why.startswith("이유: ") and why != "이유: "


def test_everything_the_window_has_words_for_is_an_exception_there_is():
    assert [kind for kind in opening.WHAT_TO_DO if not exceptions_named(kind)] == []


@pytest.mark.parametrize(
    ("ended", "room"), [("NoRoomForCopy", True), ("CopyDamaged", False), ("MigrationCopyFailed", False)],
)
def test_the_window_speaks_of_room_only_when_there_was_none(ended, room):
    assert ("디스크 공간" in opening.window_text(opening.HubDidNotStart("reason", kind=ended), None)) is room


def test_a_failure_without_a_word_is_said_by_its_kind_at_the_terminal(root, capsys, monkeypatch):
    def out_of_time(layout, **kwargs):
        raise TimeoutError

    monkeypatch.setattr(opening, "login_url", out_of_time)

    assert hub(root, "open", "--no-browser") == 1

    assert "campuslife-hub: TimeoutError\n" in capsys.readouterr().err


def test_the_window_for_the_tasks_of_an_older_version_sends_no_one_to_a_command():
    """Who reads only the Korean cannot tell whether the command would drop what such a task holds."""
    unasked, unread, differ = (opening.WHAT_TO_DO[kind] for kind in ("TasksUnasked", "TasksUnread", "TasksDiffer"))

    assert "명령" not in unasked + unread + differ
    assert unasked.index("잠시 뒤 다시 열어") < unasked.index("PC를 다시 시작한 뒤 다시 열어")
    assert "고친 뒤 다시 열어" in unread
    assert "설정도 사라" in differ


def test_the_window_for_settings_that_cannot_be_used_says_what_deleting_the_file_loses():
    """Nothing but what stands in a task comes back, and the trash is what a person loses data by."""
    said = opening.WHAT_TO_DO["SettingsUnusable"]

    assert said.index("모두 사라지고") < said.index("30일") < said.index("작업에 적혀 있는 설정만 다시 가져옵니다")
    assert "휴지통에서 완전히 지워집니다" in said


def test_a_hub_that_ended_without_a_word_is_said_by_its_kind(tmp_path):
    opening.leave_why(tmp_path / "why.json", MemoryError())

    assert json.loads((tmp_path / "why.json").read_text(encoding="utf-8")) == {"kind": "MemoryError", "said": "MemoryError"}


HUB_PROCESSES = """
$ErrorActionPreference = 'Stop'
Get-CimInstance Win32_Process | Where-Object { $_.CommandLine -and $_.CommandLine.Contains($env:SOUGHT) -and $_.CommandLine.Contains(' serve') } |
    ForEach-Object { "$($_.ProcessId) $($_.Name)" }
"""
HAS_CONSOLE = """
import ctypes, sys
kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
kernel32.FreeConsole()
sys.exit(0 if kernel32.AttachConsole(int(sys.argv[1])) else ctypes.get_last_error())
"""
ERROR_INVALID_HANDLE = 6
"""AttachConsole: the process named has no console."""


def hub_processes(root):
    """The processes that serve root, by id: the python of a virtual environment starts the one it stands for."""
    found = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", HUB_PROCESSES], capture_output=True, text=True, timeout=120,
        env={**os.environ, "SOUGHT": root.parent.name},
    )
    assert found.returncode == 0, found.stderr
    return {int(pid): name for pid, name in (line.split(" ", 1) for line in found.stdout.splitlines())}


@windows_only
@pytest.mark.parametrize("through", ["a job", "uv run"])
def test_the_hub_open_started_has_no_console_and_outlives_what_started_it(root, through):
    """a job: what a terminal or an installer keeps the programs it starts in, and ends with it."""
    if through == "uv run":
        command = ["uv", "run", "--no-sync", "campuslife-hub", "--root", str(root), "open", "--no-browser"]
        assert subprocess.run(command, capture_output=True, timeout=120).returncode == 0
    else:
        import ctypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CreateJobObjectW.restype = ctypes.c_void_p
        job = ctypes.c_void_p(kernel32.CreateJobObjectW(None, None))
        limits = (ctypes.c_uint64 * 18)()
        job_object_limit_breakaway_ok, extended_limit_information = 0x800, 9
        ctypes.cast(ctypes.byref(limits, 16), ctypes.POINTER(ctypes.c_uint32))[0] = job_object_limit_breakaway_ok
        assert kernel32.SetInformationJobObject(job, extended_limit_information, limits, ctypes.sizeof(limits))
        opening_it = subprocess.Popen(open_command(root, "--no-browser"), stdout=subprocess.PIPE, stderr=subprocess.PIPE, creationflags=subprocess.CREATE_NEW_CONSOLE)
        assert kernel32.AssignProcessToJobObject(job, ctypes.c_void_p(int(opening_it._handle)))
        _, err = opening_it.communicate(timeout=120)
        assert opening_it.returncode == 0, err
        assert kernel32.TerminateJobObject(job, 1)
        kernel32.CloseHandle(job)

    serving = hub_processes(root)

    assert hub(root, "status") == 0
    assert serving and set(serving.values()) == {"pythonw.exe"}
    for pid in serving:
        assert subprocess.run([sys.executable, "-c", HAS_CONSOLE, str(pid)], timeout=60).returncode == ERROR_INVALID_HANDLE


def text_of_the_window(pid, within_s=60.0):
    """The text of the message box process pid shows, which is then closed."""
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.WinDLL("user32", use_last_error=True)
    each = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user32.EnumWindows.argtypes, user32.EnumChildWindows.argtypes = (each, wintypes.LPARAM), (wintypes.HWND, each, wintypes.LPARAM)
    user32.PostMessageW.argtypes = (wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)

    def text(window):
        buffer = ctypes.create_unicode_buffer(4096)
        user32.GetWindowTextW(wintypes.HWND(window), buffer, 4096)
        return buffer.value

    def of_the_process(window):
        owner = wintypes.DWORD()
        user32.GetWindowThreadProcessId(wintypes.HWND(window), ctypes.byref(owner))
        return owner.value in pids

    def found(enumerate_windows, wanted):
        windows = []
        enumerate_windows(each(lambda window, _: windows.append(window) or True), 0)
        return [window for window in windows if wanted(window)]

    deadline = time.monotonic() + within_s
    while True:
        pids = {pid, *children_of(pid)}
        for window in found(user32.EnumWindows, lambda window: of_the_process(window) and text(window) == opening.TITLE):
            said = [text(part) for part in found(lambda fn, arg: user32.EnumChildWindows(window, fn, arg), lambda part: True)]
            user32.PostMessageW(window, 0x0010, 0, 0)
            return "\n".join(said)
        assert time.monotonic() < deadline, "no window"
        time.sleep(0.2)


def children_of(pid):
    script = f"Get-CimInstance Win32_Process -Filter 'ParentProcessId={pid}' | ForEach-Object {{ $_.ProcessId }}"
    listed = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], capture_output=True, text=True, timeout=120)
    return [int(line) for line in listed.stdout.split()]


@windows_only
def test_from_the_start_menu_a_hub_that_does_not_start_says_why_in_a_window(root, taken):
    keep(root, admin_port=taken)
    clicked = subprocess.Popen([str(autostart.launcher()), *autostart.serving(root)[:-1], "open"])
    try:
        said = text_of_the_window(clicked.pid)

        assert clicked.wait(timeout=60) == 1
        assert "CampusLife를 열지 못했습니다" in said and "포트를 다른 프로그램이" in said
        assert f"127.0.0.1:{taken} cannot be listened on" in said and str(root / "logs" / "hub.log") in said
    finally:
        clicked.kill()
        clicked.wait()
