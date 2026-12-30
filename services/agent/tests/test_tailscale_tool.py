"""Finding and running the tailscale command, against a stand-in that is a real process (fake_tailscale)."""

import asyncio
import contextlib
import json
import os
import subprocess
import sys
import threading
import time
from pathlib import Path

import pytest
from fake_tailscale import PROGRAM, Tailscale

from campuslife_hub import tailscale_tool
from campuslife_hub.tailscale_tool import ANSWER_BYTES, SAID_CHARS, DidNotAnswer, Failed, NotInstalled, OddAnswer, ask, tailscale_link

WINDOWS = sys.platform == "win32"
STATUS = ["status", "--json", "--peers=false"]


def alive(pid):
    """Whether the process still runs; one that ended and was not waited for yet does not."""
    if WINDOWS:
        import ctypes

        synchronize, wait_timeout = 0x00100000, 0x102
        kernel32 = ctypes.WinDLL("kernel32")
        kernel32.OpenProcess.restype = ctypes.c_void_p
        kernel32.WaitForSingleObject.argtypes = (ctypes.c_void_p, ctypes.c_uint32)
        kernel32.CloseHandle.argtypes = (ctypes.c_void_p,)
        handle = kernel32.OpenProcess(synchronize, False, pid)
        if not handle:
            return False
        try:
            return kernel32.WaitForSingleObject(handle, 0) == wait_timeout
        finally:
            kernel32.CloseHandle(handle)
    try:
        with open(f"/proc/{pid}/stat", encoding="ascii", errors="replace") as stat:
            return stat.read().rpartition(")")[2].split()[0] != "Z"
    except FileNotFoundError:
        return False


def outlives(pid, within_s=5):
    """Whether the process still runs after within_s: one that was killed takes a moment to be gone."""
    deadline = time.monotonic() + within_s
    while alive(pid):
        if time.monotonic() > deadline:
            return True
        time.sleep(0.02)
    return False


@pytest.fixture
def on_path(tmp_path, monkeypatch):
    found = Tailscale(tmp_path / "프로그램 폴더")
    monkeypatch.setenv("PATH", os.pathsep.join([str(found.folder), os.environ["PATH"]]))
    return found


@pytest.fixture
def nowhere(tmp_path, monkeypatch):
    """No tailscale on PATH or at the fixed place."""
    monkeypatch.setenv("PATH", str(tmp_path / "nothing"))
    monkeypatch.setenv("ProgramFiles", str(tmp_path / "Program Files"))


async def test_what_the_program_on_path_prints_comes_back(on_path):
    assert json.loads(await ask(STATUS))["BackendState"] == "Running"


async def test_the_program_in_the_working_directory_is_never_run(tmp_path, monkeypatch, nowhere):
    planted = Tailscale(tmp_path / "work")
    monkeypatch.chdir(planted.folder)
    monkeypatch.setenv("PATH", os.pathsep.join(["", ".", os.path.join("..", "work")]))

    with pytest.raises(NotInstalled):
        await ask(STATUS)

    assert planted.calls() == []


async def test_a_relative_folder_on_path_does_not_hide_the_installed_program(tmp_path, monkeypatch, nowhere):
    planted, installed = Tailscale(tmp_path / "work"), Tailscale(tmp_path / "installed")
    monkeypatch.chdir(planted.folder)
    monkeypatch.setenv("PATH", os.pathsep.join([".", str(installed.folder)]))

    await ask(STATUS)

    assert (len(planted.calls()), len(installed.calls())) == (0, 1)
    assert installed.calls()[0]["cwd"] != str(planted.folder)


async def test_a_folder_that_does_not_answer_ends_the_question_at_its_time_limit(tmp_path, nowhere, monkeypatch):
    released = threading.Event()
    monkeypatch.setenv("PATH", str(tmp_path / "gone-share"))
    monkeypatch.setattr(os.path, "isfile", lambda path: released.wait(3))
    started = time.monotonic()
    try:
        with pytest.raises(DidNotAnswer, match="PATH"):
            await ask(STATUS, timeout_s=0.3)
        assert time.monotonic() - started < 2
    finally:
        released.set()


async def test_without_the_program_it_says_so(nowhere):
    with pytest.raises(NotInstalled, match="install Tailscale"):
        await ask(STATUS)


@pytest.mark.skipif(not WINDOWS, reason="the official installer's place on Windows")
async def test_a_tailscale_just_installed_is_found_though_path_does_not_have_it_yet(tmp_path, nowhere):
    installed = Tailscale(tmp_path / "Program Files" / "Tailscale")

    assert json.loads(await ask(STATUS))["BackendState"] == "Running"
    assert tailscale_tool.find() == installed.program


async def test_what_a_failing_program_says_comes_back_in_any_language(on_path):
    on_path.set(behave={"status --json": {"fails": "액세스가 거부되었습니다."}})

    with pytest.raises(Failed) as failed:
        await ask(STATUS)

    assert failed.value.said == "액세스가 거부되었습니다."


async def test_a_program_that_says_nothing_when_it_fails_is_named_by_its_exit_status(on_path):
    on_path.set(behave={"status --json": {"fails": "", "code": 3}})

    with pytest.raises(Failed, match="exit status 3"):
        await ask(STATUS)


async def test_a_program_that_does_not_answer_is_given_up_and_leaves_no_process(on_path):
    on_path.set(behave={"status --json": {"never_ends": True}})
    started = time.monotonic()

    with pytest.raises(DidNotAnswer):
        await ask(STATUS, timeout_s=3)

    assert time.monotonic() - started < 10
    [call] = on_path.calls()
    assert not outlives(call["pid"])


async def test_cancelling_a_question_leaves_no_process(on_path):
    on_path.set(behave={"status --json": {"never_ends": True}})
    asking = asyncio.create_task(ask(STATUS, timeout_s=60))
    while not on_path.calls():
        await asyncio.sleep(0.05)
    asking.cancel()

    with pytest.raises(asyncio.CancelledError):
        await asking

    assert not outlives(on_path.calls()[0]["pid"])


@pytest.mark.skipif(not WINDOWS, reason="consoles are Windows'")
def test_the_program_of_a_hub_without_a_console_opens_no_window(on_path):
    """The Hub runs by pythonw, so a console program it starts would get a console of its own; a test's parent has one."""
    asks = "import asyncio; from campuslife_hub import tailscale_tool; asyncio.run(tailscale_tool.ask(['status', '--json']))"
    subprocess.run([Path(sys.executable).with_name("pythonw.exe"), "-c", asks], timeout=60, check=True)

    [call] = on_path.calls()
    assert call["console"] == 0


async def test_a_link_a_waiting_program_prints_comes_back_at_once_and_leaves_no_process(on_path):
    on_path.set(https=False)
    started = time.monotonic()

    printed = await ask(["serve", "--bg", "http://127.0.0.1:8730"], timeout_s=60, enough=lambda said: tailscale_link(said) is not None)

    assert time.monotonic() - started < 20
    assert tailscale_link(printed) == "https://login.tailscale.com/f/serve?node=n0SyNtHeTiC"
    assert not outlives(on_path.calls()[0]["pid"])


@pytest.mark.parametrize(
    ("said", "link"),
    [
        ("To enable, visit:\n\n   https://login.tailscale.com/f/serve?node=n1\n", "https://login.tailscale.com/f/serve?node=n1"),
        ("https://console.tailscale.com/f/serve?node=n1\n", "https://console.tailscale.com/f/serve?node=n1"),
        ("see https://evil.example/ or https://login.tailscale.com/a/1\n", "https://login.tailscale.com/a/1"),
        ("http://login.tailscale.com/f/serve\n", None),
        ("https://login.tailscale.com.evil.example/f\n", None),
        ("https://login.tailscale.com@evil.example/f\n", None),
        ("https://me:secret@login.tailscale.com/f\n", None),
        ("https://login.tailscale.com:8443/f\n", None),
        ("https://hub-laptop.tail1234.ts.net/\n", None),
        ("javascript:alert(1)\n", None),
        ("https://[broken/\n", None),
        ("", None),
    ],
)
def test_only_an_https_link_to_a_tailscale_host_is_a_link(said, link):
    assert tailscale_link(said) == link


def test_half_a_link_is_not_taken_for_one():
    """A pipe may be read in the middle of a line."""
    assert tailscale_link("   https://login.tailscale.com/f/ser") is None


@contextlib.contextmanager
def without_backup_privilege():
    """An elevated process may hold SeBackupPrivilege switched on, as those of GitHub's runners do; it reads past any lock."""
    import ctypes
    from ctypes import wintypes

    class Privileges(ctypes.Structure):
        _fields_ = [("count", wintypes.DWORD), ("low", wintypes.DWORD), ("high", wintypes.LONG), ("attributes", wintypes.DWORD)]

    advapi32, kernel32 = ctypes.WinDLL("advapi32", use_last_error=True), ctypes.WinDLL("kernel32", use_last_error=True)
    kernel32.GetCurrentProcess.restype = wintypes.HANDLE
    kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
    advapi32.OpenProcessToken.argtypes = [wintypes.HANDLE, wintypes.DWORD, ctypes.POINTER(wintypes.HANDLE)]
    advapi32.LookupPrivilegeValueW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR, ctypes.c_void_p]
    advapi32.AdjustTokenPrivileges.argtypes = [
        wintypes.HANDLE, wintypes.BOOL, ctypes.POINTER(Privileges), wintypes.DWORD, ctypes.POINTER(Privileges), ctypes.POINTER(wintypes.DWORD),
    ]
    token, off, before, size = wintypes.HANDLE(), Privileges(count=1), Privileges(), wintypes.DWORD()
    adjust_and_query = 0x20 | 0x8
    assert advapi32.OpenProcessToken(kernel32.GetCurrentProcess(), adjust_and_query, ctypes.byref(token)), ctypes.get_last_error()
    try:
        assert advapi32.LookupPrivilegeValueW(None, "SeBackupPrivilege", ctypes.byref(off, Privileges.low.offset)), ctypes.get_last_error()
        assert advapi32.AdjustTokenPrivileges(token, False, off, ctypes.sizeof(before), before, size), ctypes.get_last_error()
        try:
            yield
        finally:
            if before.count:
                assert advapi32.AdjustTokenPrivileges(token, False, before, 0, None, None), ctypes.get_last_error()
    finally:
        kernel32.CloseHandle(token)


@pytest.fixture
def locked(tmp_path):
    """A folder with a program of tailscale's name in it, which this user may not look into."""
    folder = tmp_path / "locked"
    folder.mkdir()
    (folder / PROGRAM).write_bytes(b"")
    if WINDOWS:
        user = os.environ["USERNAME"]
        # Not all rights, as taking the refusal away again needs some.
        subprocess.run(["icacls", folder, "/deny", f"{user}:(OI)(CI)(RD,RA,X)"], check=True, capture_output=True)
    else:
        folder.chmod(0)
    try:
        with without_backup_privilege() if WINDOWS else contextlib.nullcontext():
            with pytest.raises(PermissionError):
                os.stat(folder / PROGRAM)
            yield folder
    finally:
        if WINDOWS:
            subprocess.run(["icacls", folder, "/remove:d", user], check=True, capture_output=True)
        else:
            folder.chmod(0o700)


async def test_a_folder_on_path_that_cannot_be_looked_into_is_passed_over(on_path, locked, monkeypatch):
    monkeypatch.setenv("PATH", os.pathsep.join([str(locked), os.environ["PATH"]]))

    assert json.loads(await ask(STATUS))["BackendState"] == "Running"


async def test_with_only_such_a_folder_there_is_no_tailscale(nowhere, locked, monkeypatch):
    monkeypatch.setenv("PATH", str(locked))

    with pytest.raises(NotInstalled):
        await ask(STATUS)


@pytest.mark.skipif(not WINDOWS, reason="the official installer's place on Windows")
async def test_an_installers_place_that_cannot_be_looked_into_is_no_tailscale(nowhere, locked, monkeypatch, tmp_path):
    (tmp_path / "Program Files").mkdir(exist_ok=True)
    place = tmp_path / "Program Files" / "Tailscale"
    locked.rename(place)
    try:
        with pytest.raises(NotInstalled):
            await ask(STATUS)
    finally:
        place.rename(locked)


async def longest_wait(asked):
    """How long the event loop was held at most while asked ran, and what came of it."""
    asking, longest = asyncio.ensure_future(asked), 0.0
    while not asking.done():
        started = time.monotonic()
        await asyncio.sleep(0.005)
        longest = max(longest, time.monotonic() - started)
    return longest, (await asyncio.gather(asking, return_exceptions=True))[0]


async def test_an_answer_past_the_bound_is_odd_and_does_not_hold_the_loop(on_path):
    on_path.set(behave={"status --json": {"prints": "x" * 1000, "times": 5000}})

    held, came = await longest_wait(ask(STATUS))

    assert isinstance(came, OddAnswer) and len(str(came)) < 500 and held < 1


async def test_an_answer_within_the_bound_comes_back_whole(on_path):
    on_path.set(behave={"status --json": {"prints": "x" * (ANSWER_BYTES // 2)}})

    assert len(await ask(STATUS)) == ANSWER_BYTES // 2


async def test_the_words_of_a_failure_are_short_and_do_not_hold_the_loop(on_path):
    on_path.set(behave={"status --json": {"prints": "x" * 1000, "times": ANSWER_BYTES // 1000, "fails": ""}})

    held, came = await longest_wait(ask(STATUS))

    assert isinstance(came, Failed) and 0 < len(came.said) <= SAID_CHARS and held < 1


async def test_looking_for_a_link_does_not_hold_the_loop(on_path):
    on_path.set(behave={"serve": {"prints": "https://" * 1000, "times": 1000}})

    held, came = await longest_wait(ask(["serve", "--bg", "x"], enough=lambda said: tailscale_link(said) is not None))

    assert isinstance(came, OddAnswer) and held < 1


@pytest.mark.parametrize("said", ["https://" * 32_000, "https://login.tailscale.com/" * 9_000, " https://" * 28_000])
def test_a_link_is_looked_for_in_a_time_that_grows_with_the_words_only(said):
    started = time.monotonic()

    assert tailscale_link(said) is None
    assert time.monotonic() - started < 1


async def test_what_a_program_printed_is_the_reason_when_it_gives_no_other(on_path):
    on_path.set(behave={"status --json": {"prints": "no such thing here", "fails": ""}})

    with pytest.raises(Failed) as failed:
        await ask(STATUS)
    assert failed.value.said == "no such thing here"
