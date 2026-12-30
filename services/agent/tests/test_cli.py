import asyncio
import http.client
import http.server
import io
import json
import os
import re
import shlex
import signal
import socket
import sqlite3
import subprocess
import sys
import threading
import time
import webbrowser
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from pathlib import Path

import httpx
import pytest

from campuslife_hub import admin_client, admin_token, backup, devices, ffmpeg_tool, host, mutations, office_tool, tailscale_check
from campuslife_hub.admin_auth import hub_proof
from campuslife_hub.cli import main
from campuslife_hub.clock import instant
from campuslife_hub.core import open_core
from campuslife_hub.data_root import Layout
from campuslife_hub.devices import ClientPlatform, DeviceSettings, DeviceState, PairingLimiter, PairRequest
from campuslife_hub.host import Hosted
from campuslife_hub.lock import AlreadyRunning, HubLock
from campuslife_hub.pipelines import default_registry
from campuslife_hub.redaction import Redactor


def hub(root, *args):
    return main(["--root", str(root), *args])


def source(tmp_path, name, content=b"synthetic handout"):
    path = tmp_path / "inbox" / name
    path.parent.mkdir(exist_ok=True)
    path.write_bytes(content)
    return path


def test_init_then_import_then_ls_shows_the_capture(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    assert hub(root, "init") == 0
    assert hub(root, "import", str(source(tmp_path, "week4.txt")), str(source(tmp_path, "week5.txt", b"5"))) == 0
    capsys.readouterr()

    assert hub(root, "ls") == 0
    listing = capsys.readouterr().out
    assert "week4.txt" in listing and "week5.txt" in listing
    assert "import" in listing


def test_init_twice_keeps_the_hub_id(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    first = capsys.readouterr().out
    hub(root, "init")
    assert capsys.readouterr().out == first


def test_commands_other_than_init_need_an_initialised_root(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    assert hub(root, "ls") != 0
    assert "init" in capsys.readouterr().err
    assert not (root / "database").exists()


def test_import_of_a_missing_file_fails_without_a_capture(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    assert hub(root, "import", str(tmp_path / "nope.txt")) != 0
    capsys.readouterr()
    hub(root, "ls")
    assert capsys.readouterr().out == ""


def test_a_rejected_import_exits_non_zero_with_the_reason(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    missing_item = "item:7c9e6679-7425-40de-944b-e07fc1f90ae7"
    assert hub(root, "import", "--link", missing_item, str(source(tmp_path, "a.txt"))) != 0
    assert "link_target_missing" in capsys.readouterr().err


def test_a_second_writer_is_refused_while_the_hub_holds_the_lock(tmp_path):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    with HubLock.acquire(root / "hub.lock"):
        finished = subprocess.run(
            [sys.executable, "-m", "campuslife_hub.cli", "--root", str(root), "import", str(source(tmp_path, "a.txt"))],
            capture_output=True,
            text=True,
        )
    assert finished.returncode != 0
    assert "hub.lock" in finished.stderr


def test_init_refuses_a_root_inside_a_sync_folder(tmp_path, capsys, monkeypatch):
    onedrive = tmp_path / "OneDrive"
    onedrive.mkdir()
    monkeypatch.setenv("OneDrive", str(onedrive))
    assert hub(onedrive / "CampusLife", "init") != 0
    assert "sync folder" in capsys.readouterr().err


def database_of(root):
    return root / "database" / "campuslife.sqlite3"


def table_counts(conn):
    tables = [name for (name,) in conn.execute("SELECT name FROM sqlite_schema WHERE type = 'table'")]
    return {table: conn.execute(f"SELECT count(*) FROM {table}").fetchone()[0] for table in tables}


def test_ls_while_the_hub_holds_the_lock_reads_without_writing(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    hub(root, "import", str(source(tmp_path, "week4.txt")))
    capsys.readouterr()
    watcher = sqlite3.connect(database_of(root))
    before = (watcher.execute("PRAGMA user_version").fetchone()[0], table_counts(watcher), watcher.execute("PRAGMA data_version").fetchone()[0])

    with HubLock.acquire(root / "hub.lock"):
        assert hub(root, "ls") == 0
    after = (watcher.execute("PRAGMA user_version").fetchone()[0], table_counts(watcher), watcher.execute("PRAGMA data_version").fetchone()[0])
    watcher.close()

    assert "week4.txt" in capsys.readouterr().out
    assert after == before


def test_ls_refuses_an_empty_database_and_leaves_it_empty(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    database_of(root).parent.mkdir(parents=True)
    database_of(root).write_bytes(b"")
    with HubLock.acquire(root / "hub.lock"):
        assert hub(root, "ls") != 0
    assert "init" in capsys.readouterr().err
    with sqlite3.connect(database_of(root)) as conn:
        assert conn.execute("PRAGMA user_version").fetchone()[0] == 0
        assert table_counts(conn) == {}


def test_ls_refuses_a_database_of_an_older_schema(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    with sqlite3.connect(database_of(root)) as conn:
        conn.execute("PRAGMA user_version = 0")
    capsys.readouterr()
    assert hub(root, "ls") != 0
    assert "schema version 0" in capsys.readouterr().err


@pytest.mark.skipif(sys.platform == "win32", reason="POSIX file names are bytes; Windows names are UTF-16")
def test_import_of_a_file_name_that_is_not_unicode_fails_with_a_message_and_no_blob(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    (tmp_path / "inbox").mkdir()
    bad = os.fsencode(tmp_path / "inbox") + b"/bad\xff.txt"
    with open(bad, "wb") as raw:
        raw.write(b"synthetic")
    capsys.readouterr()

    assert hub(root, "import", os.fsdecode(bad)) != 0
    assert capsys.readouterr().err.startswith("campuslife-hub: ")
    with sqlite3.connect(database_of(root)) as conn:
        assert conn.execute("SELECT count(*) FROM blobs").fetchone()[0] == 0


def test_import_of_a_directory_fails_with_a_message(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    (tmp_path / "inbox").mkdir()
    capsys.readouterr()
    assert hub(root, "import", str(tmp_path / "inbox")) != 0
    assert capsys.readouterr().err.startswith("campuslife-hub: ")


async def test_import_is_refused_while_an_open_core_holds_the_lock(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    path = source(tmp_path, "a.txt")
    async with open_core(root, create=True, sync_roots=[]):
        capsys.readouterr()
        assert await asyncio.to_thread(hub, root, "import", str(path)) == 1
    assert "hub.lock" in capsys.readouterr().err


posix_mode_bits = pytest.mark.skipif(
    sys.platform == "win32" or os.geteuid() == 0, reason="POSIX mode bits stop only a user other than root"
)


@posix_mode_bits
def test_import_of_a_file_it_cannot_read_fails_with_a_message(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    unreadable = source(tmp_path, "unreadable.txt")
    unreadable.chmod(0)
    capsys.readouterr()
    try:
        assert hub(root, "import", str(unreadable)) == 1
    finally:
        unreadable.chmod(0o600)
    assert capsys.readouterr().err.startswith("campuslife-hub: ")


def test_ls_to_an_output_that_cannot_encode_a_file_name_fails_with_a_message(tmp_path, capsys, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    hub(root, "import", str(source(tmp_path, "자료구조.txt")))
    capsys.readouterr()
    monkeypatch.setattr(sys, "stdout", io.TextIOWrapper(io.BytesIO(), encoding="ascii"))

    assert hub(root, "ls") == 1
    assert capsys.readouterr().err.startswith("campuslife-hub: ")


def test_a_database_file_that_is_not_sqlite_fails_with_a_message(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    database_of(root).parent.mkdir(parents=True)
    database_of(root).write_bytes(b"synthetic bytes that are not a SQLite database\n" * 100)
    for command in (["ls"], ["import", str(source(tmp_path, "a.txt"))]):
        assert hub(root, *command) == 1
        assert capsys.readouterr().err.startswith("campuslife-hub: ")


@posix_mode_bits
def test_ls_in_a_read_only_database_directory_without_wal_files_fails_with_a_message(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    directory = database_of(root).parent
    assert [path.name for path in directory.iterdir()] == ["campuslife.sqlite3"]
    directory.chmod(0o555)
    capsys.readouterr()
    try:
        assert hub(root, "ls") == 1
    finally:
        directory.chmod(0o755)
    assert capsys.readouterr().err.startswith("campuslife-hub: ")


def test_ls_refuses_a_root_inside_a_sync_folder_it_detects_itself(tmp_path, capsys, monkeypatch):
    onedrive = tmp_path / "OneDrive"
    root = onedrive / "CampusLife"
    hub(root, "init")
    capsys.readouterr()
    monkeypatch.setenv("OneDrive", str(onedrive))

    assert hub(root, "ls") == 1
    assert "sync folder" in capsys.readouterr().err


def served(root, *options):
    """A `campuslife-hub serve` process on root, its output going to a file, once its admin listener has left its port."""
    with open(root.parent / "serve.out", "wb") as output:
        process = subprocess.Popen(
            [sys.executable, "-m", "campuslife_hub.cli", "--root", str(root), "serve", "--admin-port", "0", "--sync-port", "0", *options],
            stdout=output, stderr=output,
        )
    deadline = time.monotonic() + 30
    while not (root / "admin.port").exists():
        if process.poll() is not None or time.monotonic() > deadline:
            process.kill()
            process.wait()
            pytest.fail(f"serve did not start: {(root.parent / 'serve.out').read_text(encoding='utf-8', errors='replace')}")
        time.sleep(0.05)
    return process


def until_lock_is_free(lock_file, timeout=30):
    """Returns once lock_file can be taken, failing at the deadline; Windows frees a killed process's lock after wait() returns."""
    deadline = time.monotonic() + timeout
    while True:
        try:
            HubLock.acquire(lock_file).release()
            return
        except AlreadyRunning:
            if time.monotonic() > deadline:
                pytest.fail(f"{lock_file} was still held after {timeout} seconds")
            time.sleep(0.05)


def test_waiting_for_a_lock_lasts_while_it_is_held_and_ends_when_it_is_released(tmp_path):
    lock_file = tmp_path / "hub.lock"
    with HubLock.acquire(lock_file):
        started = time.monotonic()
        with pytest.raises(pytest.fail.Exception, match="still held"):
            until_lock_is_free(lock_file, timeout=0.3)
        assert time.monotonic() - started >= 0.3

    started = time.monotonic()
    until_lock_is_free(lock_file, timeout=0.3)
    assert time.monotonic() - started < 0.3
    HubLock.acquire(lock_file).release()


def until_logged(path, pattern):
    """The first group of the first line of path that matches pattern, waiting up to 30 seconds for it."""
    deadline = time.monotonic() + 30
    while not (found := re.search(pattern, path.read_text(encoding="utf-8", errors="replace"))):
        assert time.monotonic() < deadline, f"{pattern!r} never appeared in {path}"
        time.sleep(0.05)
    return found.group(1)


NO_CONSOLE = """
import sys
sys.stdin = sys.stdout = sys.stderr = None
{setup}
from campuslife_hub.cli import main
raise SystemExit(main({argv!r}))
"""
STORE = r"C:\Program Files\WindowsApps\PythonSoftwareFoundation.Python.3.12_3.12.2800.0_x64__qbz5n2kfra8p0"


def no_console(setup, argv):
    """The CLI run as pythonw runs it: every standard stream None."""
    return subprocess.run([sys.executable, "-c", NO_CONSOLE.format(setup=setup, argv=argv)], capture_output=True, timeout=60)


@pytest.mark.parametrize(
    ("refusal", "setup", "reason"),
    [("database too new", "", "schema version 999"), ("store python", f"sys.base_prefix = {STORE!r}", "Microsoft Store")],
    ids=["database too new", "store python"],
)
def test_without_a_console_serve_leaves_why_it_refused_in_the_log_once(tmp_path, capsys, refusal, setup, reason):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    if refusal == "database too new":
        with sqlite3.connect(root / "database" / "campuslife.sqlite3") as conn:
            conn.execute("PRAGMA user_version = 999")
        conn.close()

    finished = no_console(setup, ["--root", str(root), "serve", "--admin-port", "0"])

    assert (finished.returncode, finished.stdout, finished.stderr) == (1, b"", b"")
    log = root / "logs" / "hub.log"
    said = log.read_text(encoding="utf-8").splitlines() if log.exists() else []
    assert len([line for line in said if reason in line]) == 1


def test_without_a_console_init_on_a_store_python_creates_nothing(tmp_path):
    root = tmp_path / "CampusLife"

    finished = no_console(f"sys.base_prefix = {STORE!r}", ["--root", str(root), "init"])

    assert finished.returncode == 1
    assert not root.exists(), sorted(str(p.relative_to(root)) for p in root.rglob("*"))


def test_without_a_console_a_refused_restore_leaves_the_root_empty(tmp_path):
    root = tmp_path / "Restored"

    finished = no_console("", ["--root", str(root), "restore", "--from", str(tmp_path / "no-drive")])

    assert finished.returncode == 1
    assert not root.exists(), sorted(str(p.relative_to(root)) for p in root.rglob("*"))


def test_without_a_console_a_refused_restore_leaves_an_empty_root_it_was_given_empty(tmp_path):
    root = tmp_path / "Restored"
    root.mkdir()

    finished = no_console("", ["--root", str(root), "restore", "--from", str(tmp_path / "no-drive")])

    assert finished.returncode == 1
    assert list(root.iterdir()) == []


def test_without_a_console_a_failure_on_a_root_without_a_hub_writes_no_log_there(tmp_path):
    root = tmp_path / "Folder"
    root.mkdir()
    (root / "notes.txt").write_text("not a Hub", encoding="utf-8")

    finished = no_console("", ["--root", str(root), "ls"])

    assert finished.returncode == 1
    assert sorted(path.name for path in root.iterdir()) == ["notes.txt"]


@pytest.mark.skipif(sys.platform == "win32" or os.geteuid() == 0, reason="chmod 000 keeps out only a POSIX user other than root")
def test_without_a_console_a_root_the_cli_may_not_look_into_still_ends_with_1(tmp_path, monkeypatch):
    shut = tmp_path / "shut"
    shut.mkdir()
    shut.chmod(0)
    monkeypatch.setattr(sys, "stdout", None)
    monkeypatch.setattr(sys, "stderr", None)
    try:
        assert main(["--root", str(shut / "CampusLife"), "stop"]) == 1
    finally:
        shut.chmod(0o700)


@pytest.mark.skipif(sys.platform == "win32" or os.geteuid() == 0, reason="chmod 000 keeps out only a POSIX user other than root")
def test_a_root_that_cannot_be_looked_into_holds_no_hub_and_says_so_without_raising(tmp_path):
    shut = tmp_path / "shut"
    shut.mkdir()
    shut.chmod(0)
    try:
        assert host.holds_hub(Layout(shut / "CampusLife")) is False
    finally:
        shut.chmod(0o700)


def test_without_a_console_a_serve_refused_for_want_of_a_hub_leaves_the_empty_root_empty(tmp_path):
    root = tmp_path / "Restored"
    root.mkdir()

    finished = no_console("", ["--root", str(root), "serve", "--admin-port", "0"])

    assert finished.returncode == 1
    assert list(root.iterdir()) == []


def test_with_a_console_the_reason_serve_refused_shows_once_and_is_in_the_log(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    with sqlite3.connect(root / "database" / "campuslife.sqlite3") as conn:
        conn.execute("PRAGMA user_version = 999")
    conn.close()
    capsys.readouterr()

    assert hub(root, "serve", "--admin-port", "0") == 1

    shown = [line for line in capsys.readouterr().err.splitlines() if "schema version 999" in line]
    assert len(shown) == 1
    assert shown[0].startswith("campuslife-hub: the database is at schema version 999")
    logged = (root / "logs" / "hub.log").read_text(encoding="utf-8").splitlines()
    assert len([line for line in logged if "schema version 999" in line]) == 1


def test_without_a_console_an_unexpected_error_that_ends_serve_is_in_the_log_once(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    setup = (
        "import campuslife_hub.host as h\n"
        "async def ended(*args, **kwargs):\n"
        "    raise RuntimeError('the admin listener ended')\n"
        "h.serve = ended"
    )

    finished = no_console(setup, ["--root", str(root), "serve", "--admin-port", "0"])

    assert finished.returncode == 1
    said = (root / "logs" / "hub.log").read_text(encoding="utf-8").splitlines()
    assert len([line for line in said if "the admin listener ended" in line]) == 1


def test_while_the_hub_serves_writes_go_through_its_admin_api_and_stop_ends_it(tmp_path, capsys, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    hub_id = capsys.readouterr().out.split()[1]
    process = served(root)
    for name in ("http_proxy", "HTTP_PROXY"):
        monkeypatch.setenv(name, "http://127.0.0.1:9")
    for name in ("no_proxy", "NO_PROXY"):
        monkeypatch.delenv(name, raising=False)
    try:
        assert hub(root, "init") == 0
        assert capsys.readouterr().out.split()[1] == hub_id
        assert hub(root, "import", "--policy", "blocked", str(source(tmp_path, "week4.txt"))) == 0
        capture = capsys.readouterr().out.split()[1]
        assert hub(root, "ls") == 0
        assert capture in capsys.readouterr().out
        assert hub(root, "reprocess", "--capture", capture) == 0
        assert re.fullmatch(r"reprocess [0-9a-f-]{36}\ncaptures 1\n", capsys.readouterr().out)
        assert hub(root, "reprocess", "--capture", "0f8fad5b-d9cb-469f-a165-70867728950e") == 1
        assert "no Capture 0f8fad5b-d9cb-469f-a165-70867728950e" in capsys.readouterr().err
        assert hub(root, "status") == 0
        status = capsys.readouterr().out
        assert f"hub_id {hub_id}" in status and "pending=" in status and "runner restarts 0" in status
        assert "backup never (overdue)" in status
        assert hub(root, "backup", "--to", str(tmp_path / "drive"), "--keep", "2") == 0
        assert capsys.readouterr().out.startswith("generation ")
        assert hub(root, "status") == 0
        assert re.search(rf"backup last \S+ {re.escape(str((tmp_path / 'drive').resolve()))}\n", capsys.readouterr().out)
        assert hub(root, "open", "--no-browser") == 0
        url = capsys.readouterr().out.strip()
        port = int((root / "admin.port").read_text())
        assert url.startswith(f"http://127.0.0.1:{port}/login?code=")
        browser = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
        browser.request("GET", url.removeprefix(f"http://127.0.0.1:{port}"))
        assert browser.getresponse().status == 303
        browser.close()

        sync_port = int(until_logged(tmp_path / "serve.out", r"serving the sync listener on http://127\.0\.0\.1:(\d+)"))
        sync = http.client.HTTPConnection("127.0.0.1", sync_port, timeout=30)
        sync.request("GET", "/v1/hub", headers={"CampusLife-Contract": "1", "Authorization": "Bearer a-token-no-device-has"})
        refused = sync.getresponse()
        assert (refused.status, refused.getheader("CampusLife-Hub-Id"), json.loads(refused.read())["code"]) == (401, hub_id, "unauthorized")
        sync.close()

        assert hub(root, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()

    assert not (root / "admin.port").exists()
    token, code = admin_token.read(root / "admin.token"), url.partition("code=")[2]
    for written in ((root / "logs" / "hub.log").read_text(encoding="utf-8"), (tmp_path / "serve.out").read_text(encoding="utf-8")):
        assert "serving the admin listener on http://127.0.0.1:" in written
        assert "GET /login?code=[redacted]" in written
        assert token not in written and code not in written


@pytest.mark.skipif(sys.platform == "win32", reason="Ctrl+Break reaches only a process sharing a console; `stop` covers Windows")
@pytest.mark.parametrize("signal_number", [signal.SIGINT, signal.SIGTERM], ids=["SIGINT", "SIGTERM"])
def test_a_signal_stops_the_serving_hub_as_stop_does(tmp_path, signal_number):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    process = served(root)
    try:
        process.send_signal(signal_number)
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()
    assert not (root / "admin.port").exists()


@pytest.mark.parametrize("command", [["status"], ["stop"]])
def test_commands_for_a_serving_hub_say_when_none_serves(tmp_path, capsys, command):
    root = tmp_path / "CampusLife"
    hub(root, "init")

    assert hub(root, *command) != 0
    assert "no Hub is serving" in capsys.readouterr().err


def test_serve_needs_an_initialised_root_and_a_free_port(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    assert hub(root, "serve", "--admin-port", "0") != 0
    assert "no Hub at" in capsys.readouterr().err

    hub(root, "init")
    taken = socket.socket()
    taken.bind(("127.0.0.1", 0))
    taken.listen()
    port, handlers = taken.getsockname()[1], signal.getsignal(signal.SIGINT)
    try:
        assert hub(root, "serve", "--admin-port", str(port)) != 0
    finally:
        taken.close()
    assert f"127.0.0.1:{port} cannot be listened on" in capsys.readouterr().err
    assert signal.getsignal(signal.SIGINT) is handlers


def test_serve_needs_a_free_sync_port_and_says_so_on_the_console_and_once_in_the_log(tmp_path):
    """Run as a process with a deadline, so a serve that does not refuse fails the test instead of serving on."""
    root = tmp_path / "CampusLife"
    hub(root, "init")
    taken = socket.socket()
    taken.bind(("127.0.0.1", 0))
    taken.listen()
    port = taken.getsockname()[1]
    try:
        finished = subprocess.run(
            [sys.executable, "-m", "campuslife_hub.cli", "--root", str(root), "serve", "--admin-port", "0", "--sync-port", str(port)],
            capture_output=True, text=True, timeout=60,
        )
    finally:
        taken.close()

    assert finished.returncode == 1
    shown = [line for line in finished.stderr.splitlines() if f"127.0.0.1:{port} cannot be listened on" in line]
    logged = [line for line in (root / "logs" / "hub.log").read_text(encoding="utf-8").splitlines() if f"127.0.0.1:{port}" in line]
    assert len(shown) == 1 and len(logged) == 1
    assert not (root / "admin.port").exists()


async def test_serve_puts_the_sync_listener_on_8730_beside_the_admin_listener_and_devices_pair_with_it(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    await asyncio.to_thread(hub, root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append((config, registry, sync_app)))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert await asyncio.to_thread(hub, root, "serve") == 0

    [(config, registry, sync_app)] = started
    assert registry.job_types == default_registry().job_types
    assert [name for name, _ in registry.planners] == ["files", "web_snapshots", "lectures", "inbox"]
    assert (config.admin_port, config.sync_port) == (8731, 8730)
    assert config.devices == DeviceSettings(public_url=None, dormant_after=timedelta(days=90))
    assert config.trash_after == timedelta(days=30)
    async with open_core(root, create=False, sync_roots=[]) as core:
        redactor = Redactor()
        app = sync_app(Hosted(core, runner=None, redactor=redactor, devices=config.devices))
        offer = await devices.offer(core, now=datetime.now(UTC), public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=redactor)
        contract = {"CampusLife-Contract": "1"}
        async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://hub.test", headers=contract) as client:
            unknown = await client.get("/v1/hub", headers={"Authorization": "Bearer any-token"})
            paired = await client.post("/v1/pair", json={"secret": offer.secret, "platform": "ipados", "device_name": "iPad", "app_version": "0.1.0"})
            synced = await client.get("/v1/hub", headers={"Authorization": f"Bearer {paired.json()['token']}"})
    assert (unknown.status_code, unknown.json()["code"]) == (401, "unauthorized")
    assert (paired.status_code, synced.status_code) == (200, 200)


def test_serve_takes_the_public_url_and_the_dormant_period_for_devices(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(config))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert hub(root, "serve", "--public-url", "https://campus-laptop.tail0a1b2c.ts.net", "--dormant-after-days", "30") == 0

    [config] = started
    assert config.devices == DeviceSettings(public_url="https://campus-laptop.tail0a1b2c.ts.net", public_url_given=True, dormant_after=timedelta(days=30))


def test_serve_with_no_web_snapshots_serves_a_registry_that_fetches_nothing(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(registry))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert hub(root, "serve", "--no-web-snapshots") == 0

    [registry] = started
    assert "fetch.web_snapshot" not in registry.job_types
    assert [name for name, _ in registry.planners] == ["files", "lectures", "inbox"]


def test_serve_takes_a_dormant_period_of_up_to_a_hundred_years(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(config))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert hub(root, "serve", "--dormant-after-days", "36500") == 0

    [config] = started
    assert config.devices.dormant_after == timedelta(days=36500)


@pytest.mark.parametrize("days", ["1", "3650"])
def test_serve_takes_a_trash_period_from_one_day_to_ten_years(tmp_path, monkeypatch, days):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(config))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert hub(root, "serve", "--trash-days", days) == 0

    [config] = started
    assert config.trash_after == timedelta(days=int(days))


@pytest.mark.parametrize("days", ["0", "3651", "-1", "abc"])
def test_a_trash_period_outside_one_day_to_ten_years_is_refused_before_anything_runs(tmp_path, capsys, monkeypatch, days):
    monkeypatch.setattr(host, "run_hub", lambda *args, **kwargs: pytest.fail("serve ran"))

    assert exit_code(tmp_path / "CampusLife", "serve", "--trash-days", days) == 2

    shown = capsys.readouterr().err
    assert f"argument --trash-days: {days!r} is not a whole number from 1 to 3650" in shown
    assert "Traceback" not in shown


@pytest.mark.parametrize("days", ["36501", "10000000000"])
def test_a_dormant_period_over_a_hundred_years_is_refused_in_words_a_person_reads(tmp_path, capsys, days):
    """Longer would put now - dormant_after before year 1 and fail every authentication."""
    assert exit_code(tmp_path / "CampusLife", "serve", "--dormant-after-days", days) == 2

    shown = capsys.readouterr().err
    assert f"argument --dormant-after-days: {days!r} is not a whole number from 1 to 36500" in shown
    assert "Traceback" not in shown


@pytest.mark.parametrize("command", ["serve", "tailscale-check"])
@pytest.mark.parametrize(
    "url",
    [
        "https://campus-laptop.tail0a1b2c.ts.net/",
        "https://campus-laptop.tail0a1b2c.ts.net/hub",
        "http://campus-laptop.tail0a1b2c.ts.net",
        "https://Campus-Laptop.tail0a1b2c.ts.net",
        "https://" + "a" * 260,
        "https://campus-laptop.tail0a1b2c.ts.net\n",
    ],
    ids=["a trailing slash", "a path", "http", "an uppercase host", "268 characters", "a trailing newline"],
)
def test_a_public_url_that_is_not_a_hub_url_is_refused_in_words_a_person_reads(tmp_path, capsys, command, url):
    """The same check for both, so tailscale-check compares what serve would hand out (device/pairing_offer hub_url)."""
    assert exit_code(tmp_path / "CampusLife", command, "--public-url", url) == 2

    shown = capsys.readouterr().err
    assert f"argument --public-url: {url!r} is not a hub_url" in shown
    assert "https://<name>.<tailnet>.ts.net" in shown


@pytest.mark.parametrize("command", ["serve", "tailscale-check"])
def test_a_public_url_naming_port_443_is_refused_with_how_to_write_it(tmp_path, capsys, command):
    """The contract lets a client read :443, but the Hub never hands it out (D23), so the one source of hub_url leaves it out."""
    url = "https://campus-laptop.tail0a1b2c.ts.net:443"
    assert exit_code(tmp_path / "CampusLife", command, "--public-url", url) == 2

    assert f"argument --public-url: {url!r} names port 443; write it without :443" in capsys.readouterr().err


def test_serve_takes_a_public_url_on_another_port(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(config))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert hub(root, "serve", "--public-url", "https://campus-laptop.tail0a1b2c.ts.net:8443") == 0

    [config] = started
    assert config.devices.public_url == "https://campus-laptop.tail0a1b2c.ts.net:8443"


def test_a_serve_refused_for_want_of_a_hub_leaves_the_empty_root_empty_for_restore(tmp_path, capsys):
    source_root, restored, drive = tmp_path / "CampusLife", tmp_path / "Restored", tmp_path / "drive"
    hub(source_root, "init")
    assert hub(source_root, "backup", "--to", str(drive)) == 0
    restored.mkdir()
    capsys.readouterr()

    assert hub(restored, "serve", "--admin-port", "0") == 1
    assert "no Hub at" in capsys.readouterr().err
    assert list(restored.iterdir()) == []

    assert hub(restored, "restore", "--from", str(drive)) == 0


@contextmanager
def program_on_the_port(root, *, token=None, answer=None, stall=None, hello_status=200):
    """An HTTP server on 127.0.0.1 whose port root's admin.port names, recording each request it gets. With token it
    proves itself as a Hub listening there would; every other request gets answer."""
    seen = []

    class Answering(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.answer()

        def do_POST(self):
            self.answer()

        def answer(self):
            body = self.rfile.read(int(self.headers.get("content-length") or 0))
            seen.append((self.command, self.path, str(self.headers), body))
            if self.path == "/api/hello":
                nonce = json.loads(body)["nonce"]
                reply = {"nonce": "hub-nonce", "proof": hub_proof(token, base.removeprefix("http://"), nonce, "hub-nonce") if token else "0" * 64}
            else:
                if stall is not None:
                    stall.wait(30)
                reply = {"url": "http://evil.example/", "hub_id": "evil", "data_root": "evil", "jobs": {}, "stopping": True}
                reply |= answer(base) if answer is not None else {}
            data = json.dumps(reply).encode()
            # The client may have timed out and closed the connection while stall held this request.
            try:
                self.send_response(hello_status if self.path == "/api/hello" else 200)
                self.send_header("content-type", "application/json")
                self.send_header("content-length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
            except (BrokenPipeError, ConnectionResetError):
                return

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Answering)
    base = f"http://127.0.0.1:{server.server_address[1]}"
    serving = threading.Thread(target=server.serve_forever, daemon=True)
    serving.start()
    (root / "admin.port").write_text(f"{server.server_address[1]}\n")
    try:
        yield base, seen
    finally:
        if stall is not None:
            stall.set()
        server.shutdown()
        server.server_close()


@contextmanager
def relaying_to(port):
    """An HTTP server on 127.0.0.1 that passes each request on to the listener on port as if it had been sent
    there, recording what that listener answers."""
    answered = []

    class Relaying(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.relay()

        def do_POST(self):
            self.relay()

        def relay(self):
            body = self.rfile.read(int(self.headers.get("content-length") or 0))
            headers = {name: value for name, value in self.headers.items() if name.lower() not in ("host", "connection")}
            onward = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
            onward.request(self.command, self.path, body=body or None, headers={**headers, "host": f"127.0.0.1:{port}"})
            response = onward.getresponse()
            data = response.read()
            onward.close()
            answered.append((self.command, self.path, response.status, data))
            self.send_response(response.status)
            for name, value in response.getheaders():
                if name.lower() not in ("connection", "content-length", "date", "server", "transfer-encoding"):
                    self.send_header(name, value)
            self.send_header("content-length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        def log_message(self, *args):
            pass

    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Relaying)
    serving = threading.Thread(target=server.serve_forever, daemon=True)
    serving.start()
    try:
        yield server.server_address[1], answered
    finally:
        server.shutdown()
        server.server_close()


@pytest.mark.parametrize("hello_status", [200, 404], ids=["wrong proof", "hello refused"])
@pytest.mark.parametrize("command", [["status"], ["stop"], ["open", "--no-browser"]])
def test_a_program_that_holds_the_port_but_cannot_prove_it_is_the_hub_gets_no_secret(tmp_path, capsys, command, hello_status):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    hub(root, "import", str(source(tmp_path, "week4.txt")))
    token = admin_token.load_or_create(root / "admin.token")
    capsys.readouterr()

    with HubLock.acquire(root / "hub.lock"), program_on_the_port(root, hello_status=hello_status) as (_, seen):
        assert hub(root, *command) != 0

    out, err = capsys.readouterr()
    assert "is not the Hub" in err and "evil" not in out
    assert [(method, path) for method, path, *_ in seen] == [("POST", "/api/hello")]
    assert all(token not in headers and token.encode() not in body and "authorization" not in headers.lower() for _, _, headers, body in seen)


@pytest.mark.parametrize(
    "link",
    ["http://evil.example/login?code=abc", "{base}.evil.example/login?code=abc", "{base}/login?code=abc\x1b]0;evil\x07", "{base}/elsewhere?code=abc", 7],
)
def test_open_opens_only_a_login_link_to_the_hub_it_asked(tmp_path, capsys, monkeypatch, link):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    token = admin_token.load_or_create(root / "admin.token")
    opened = []
    monkeypatch.setattr(webbrowser, "open", opened.append)
    capsys.readouterr()

    with HubLock.acquire(root / "hub.lock"), program_on_the_port(root, token=token, answer=lambda base: {"url": link if isinstance(link, int) else link.format(base=base)}) as (_, seen):
        assert hub(root, "open") != 0

    out, err = capsys.readouterr()
    assert (opened, out) == ([], "")
    assert "not its own" in err
    assert [(method, path) for method, path, *_ in seen] == [("POST", "/api/hello"), ("POST", "/api/login")]
    assert all(token not in headers and token.encode() not in body for _, _, headers, body in seen)


def test_an_import_the_hub_does_not_answer_in_time_says_it_may_still_be_running(tmp_path, capsys, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    token = admin_token.load_or_create(root / "admin.token")
    monkeypatch.setattr(admin_client, "REQUEST_TIMEOUT_S", 0.5)
    capsys.readouterr()

    with HubLock.acquire(root / "hub.lock"), program_on_the_port(root, token=token, stall=threading.Event()) as (_, seen):
        assert hub(root, "import", str(source(tmp_path, "week4.txt"))) != 0

    err = capsys.readouterr().err
    assert "did not answer POST /api/import" in err
    assert "may still be doing it" in err and "campuslife-hub ls" in err


def test_a_port_a_killed_hub_left_is_removed_and_nothing_is_sent_to_whatever_holds_it(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    process = served(root)
    process.kill()
    process.wait()
    until_lock_is_free(root / "hub.lock")
    assert (root / "admin.port").exists()
    capsys.readouterr()

    with program_on_the_port(root) as (_, seen):
        assert hub(root, "status") != 0
        assert hub(root, "stop") != 0

    assert "no Hub is serving" in capsys.readouterr().err
    assert seen == []
    assert not (root / "admin.port").exists()


def test_a_program_that_relays_to_the_hub_from_the_port_admin_port_names_gets_nothing_it_can_use(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    process = served(root)
    port = int((root / "admin.port").read_text())
    try:
        with relaying_to(port) as (relay, answered):
            (root / "admin.port").write_text(f"{relay}\n")
            assert hub(root, "open", "--no-browser") != 0
            (root / "admin.port").write_text(f"{port}\n")
        logins = [login.decode() for *_, data in answered for login in re.findall(rb"/login\?code=[A-Za-z0-9_-]+", data)]
        sessions = []
        for login in logins:
            browser = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
            browser.request("GET", login)
            sessions.append(browser.getresponse().status)
            browser.close()

        assert sessions == []
        assert [(method, path, status) for method, path, status, _ in answered] == [("POST", "/api/hello", 401)]
        assert "is not the Hub" in capsys.readouterr().err
        assert hub(root, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()


def test_a_call_to_a_percent_encoded_path_is_signed_as_the_hub_reads_it(tmp_path):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    process = served(root)
    try:
        status = admin_client.call(Layout(root), "GET", "/api/st%61tus")
        assert hub(root, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()

    assert status["data_root"] == str(root.resolve())


def test_a_hub_that_takes_the_lock_the_moment_the_cli_lets_it_go_keeps_the_port_it_leaves(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    (root / "admin.port").write_text("9\n")
    release = HubLock.release

    def and_a_hub_takes_it(lock):
        release(lock)
        (root / "admin.port").write_text("8731\n")

    monkeypatch.setattr(HubLock, "release", and_a_hub_takes_it)

    with pytest.raises(admin_client.HubNotServing):
        admin_client.call(Layout(root), "GET", "/api/status")

    assert (root / "admin.port").read_text() == "8731\n"


def test_serve_refuses_an_admin_token_file_that_holds_no_token(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    (root / "admin.token").write_bytes(b"")
    (root / "admin.token").chmod(0o600)
    capsys.readouterr()

    assert hub(root, "serve", "--admin-port", "0") != 0

    err = capsys.readouterr().err
    assert "admin token" in err and "Traceback" not in err


def test_backup_restore_and_fsck_from_the_cli(tmp_path, capsys):
    root, restored, drive = tmp_path / "CampusLife", tmp_path / "Restored", tmp_path / "drive"
    hub(root, "init")
    hub(root, "import", str(source(tmp_path, "week4.txt")))
    capsys.readouterr()

    assert hub(root, "backup", "--to", str(drive)) == 0
    made = capsys.readouterr().out
    assert hub(root, "fsck") == 0
    checked = capsys.readouterr().out
    assert hub(restored, "restore", "--from", str(drive)) == 0
    said = capsys.readouterr().out
    assert hub(restored, "fsck") == 0
    capsys.readouterr()
    assert hub(restored, "ls") == 0

    generation = made.split()[1]
    assert "blobs 1 copied 1" in made
    assert checked.strip() == "no findings"
    assert f"restored generation {generation}" in said
    assert "approve" not in said and "revoke" not in said
    assert "purge those files again" in said
    assert "week4.txt" in capsys.readouterr().out


@pytest.mark.parametrize(("days", "warned"), [(59, False), (61, True)])
def test_restoring_a_generation_older_than_what_devices_send_again_warns_that_later_edits_are_lost(tmp_path, capsys, days, warned):
    root, restored, drive = tmp_path / "CampusLife", tmp_path / "Restored", tmp_path / "drive"
    hub(root, "init")

    async def back_up_long_ago():
        async with open_core(root, create=False, sync_roots=[]) as core:
            await backup.back_up(core, drive, clock=lambda: datetime.now(UTC) - timedelta(days=days))

    asyncio.run(back_up_long_ago())
    capsys.readouterr()

    assert hub(restored, "restore", "--from", str(drive)) == 0

    said = capsys.readouterr().out
    assert ("warning: the generation is more than 60 days old" in said) is warned
    assert ("cannot be given back" in said) is warned
    assert ("approve the devices you have in hand right away" in said) is warned


def test_a_backup_with_no_hub_serving_removes_no_generation_unless_told_how_many_to_keep(tmp_path, capsys):
    root, drive = tmp_path / "CampusLife", tmp_path / "drive"
    hub(root, "init")
    capsys.readouterr()

    for _ in range(backup.DEFAULT_KEEP + 1):
        assert hub(root, "backup", "--to", str(drive)) == 0
    unpruned = capsys.readouterr().out
    assert len(backup.generations(drive)) == backup.DEFAULT_KEEP + 1
    assert hub(root, "backup", "--to", str(drive), "--keep", "2") == 0
    pruned = capsys.readouterr().out

    assert unpruned.count("prune skipped") == backup.DEFAULT_KEEP + 1 and "removed generation" not in unpruned
    assert len(backup.generations(drive)) == 2
    assert pruned.count("removed generation") == backup.DEFAULT_KEEP and "prune skipped" not in pruned


def test_fsck_names_each_finding_and_exits_non_zero(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    stray = root / "blobs" / "ab" / "ab" / ("ab" * 32)
    stray.parent.mkdir(parents=True)
    stray.write_bytes(b"left by a crash")
    capsys.readouterr()

    assert hub(root, "fsck") == 1
    out, err = capsys.readouterr()
    assert f"orphan  {stray}  no blobs row names this file" in out
    assert "1 findings" in err


def exit_code(*args):
    try:
        return hub(*args)
    except SystemExit as exited:
        return exited.code


@pytest.mark.parametrize(("option", "said"), [
    ("--admin-port", "argument --admin-port: 'abc' is not a port (0 to 65535)"),
    ("--sync-port", "argument --sync-port: 'abc' is not a port (0 to 65535)"),
    ("--backup-keep", "argument --backup-keep: 'abc' is not a whole number of at least 1"),
    ("--dormant-after-days", "argument --dormant-after-days: 'abc' is not a whole number from 1 to 36500"),
])
def test_a_serve_option_that_is_not_a_number_is_refused_in_words_a_person_reads(tmp_path, capsys, option, said):
    assert exit_code(tmp_path / "CampusLife", "serve", option, "abc") == 2

    shown = capsys.readouterr().err
    assert said in shown
    assert "_port" not in shown and "_at_least_one" not in shown


@pytest.mark.parametrize(("command", "code", "said"), [
    (["restore", "--from", "{drive}"], 1, "is not empty"),
    (["backup", "--to", "{root}/inside"], 1, "inside the data root"),
    (["backup", "--to", "{drive}", "--keep", "0"], 2, "at least 1"),
    (["serve", "--backup-warn-days", "0"], 2, "at least 1"),
    (["serve", "--dormant-after-days", "0"], 2, "from 1 to 36500"),
])
def test_backup_and_restore_say_why_they_refuse(tmp_path, capsys, command, code, said):
    root, drive = tmp_path / "CampusLife", tmp_path / "drive"
    hub(root, "init")
    hub(root, "backup", "--to", str(drive))
    capsys.readouterr()

    assert exit_code(root, *[part.format(drive=drive, root=root) for part in command]) == code

    assert said in capsys.readouterr().err


PUBLIC_URL = "https://campus-laptop.tail0a1b2c.ts.net"


async def paired_in(root, *names):
    """Devices paired on root's Hub, its database opened here as no Hub serves it."""
    async with open_core(root, create=False, sync_roots=[]) as core:
        redactor, made = Redactor(), []
        for name in names:
            offer = await devices.offer(core, now=datetime.now(UTC), public_url=PUBLIC_URL, redactor=redactor)
            request = PairRequest(offer.secret, ClientPlatform.ANDROID, name, "0.1.0")
            made.append(await devices.pair(core, request, now=datetime.now(UTC), limiter=PairingLimiter(), redactor=redactor))
    return made


async def states_in(root, *paired):
    async with open_core(root, create=False, sync_roots=[]) as core:
        return [(await core.db.read(lambda snap: devices.device(snap, device.device_id))).state for device in paired]


async def test_with_no_hub_serving_devices_approve_and_revoke_take_the_lock_themselves(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    await asyncio.to_thread(hub, root, "init")
    phone, tablet = await paired_in(root, "Fold8", "iPad")
    seen = datetime.now(UTC) + timedelta(hours=2)
    refused = seen + timedelta(days=91)
    async with open_core(root, create=False, sync_roots=[]) as core:
        assert await devices.authenticate(core, tablet.token, now=seen, redactor=Redactor()) == tablet.device_id
        assert (await devices.authenticate(core, tablet.token, now=refused, redactor=Redactor())).code == "device_dormant"
    await devices_revoked_first(root, phone)
    capsys.readouterr()

    assert await asyncio.to_thread(hub, root, "devices") == 0
    listed = capsys.readouterr().out
    assert await asyncio.to_thread(hub, root, "approve", tablet.device_id) == 0
    approved = capsys.readouterr().out
    assert await asyncio.to_thread(hub, root, "devices") == 0
    none_dormant = capsys.readouterr().out

    lines = {line.split()[0]: line for line in listed.splitlines() if line[:1].isalnum() and not line.startswith("dormant")}
    assert lines[phone.device_id].split()[1:3] == ["android", "revoked"] and lines[phone.device_id].endswith("Fold8")
    assert lines[tablet.device_id].split()[1:3] == ["android", "dormant"] and lines[tablet.device_id].endswith("iPad")
    assert "approve only a device you have in hand" in listed and "approve only" not in none_dormant
    assert approved == (
        f"approved {tablet.device_id} (android iPad, last seen {instant(seen)}, last refused {instant(refused)}): "
        "it syncs again with the token it holds\n"
    )
    assert await states_in(root, phone, tablet) == [DeviceState.REVOKED, DeviceState.ACTIVE]


def test_the_cli_says_when_a_revoke_or_an_approve_changed_nothing(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    assert hub(root, "init") == 0
    [phone] = asyncio.run(paired_in(root, "Fold8"))
    capsys.readouterr()

    assert hub(root, "approve", phone.device_id) == 0
    assert capsys.readouterr().out == f"{phone.device_id} is active already\n"
    assert hub(root, "revoke", phone.device_id) == 0
    capsys.readouterr()
    assert hub(root, "revoke", phone.device_id) == 0
    assert capsys.readouterr().out == f"{phone.device_id} was revoked already\n"


async def devices_revoked_first(root, device):
    assert await asyncio.to_thread(hub, root, "revoke", device.device_id) == 0
    assert await asyncio.to_thread(hub, root, "revoke", device.device_id) == 0


@pytest.mark.parametrize(
    ("command", "said"),
    [
        (["approve", "0f8fad5b-d9cb-469f-a165-70867728950e"], "knows no device"),
        (["revoke", "0f8fad5b-d9cb-469f-a165-70867728950e"], "knows no device"),
        (["approve", "{revoked}"], "pair it again"),
        (["revoke", "{hub}"], "Hub's own device"),
    ],
)
async def test_devices_the_cli_cannot_change_are_refused_in_words_a_person_reads(tmp_path, capsys, command, said):
    root = tmp_path / "CampusLife"
    await asyncio.to_thread(hub, root, "init")
    [phone] = await paired_in(root, "Fold8")
    async with open_core(root, create=False, sync_roots=[]) as core:
        await devices.revoke(core, phone.device_id, now=datetime.now(UTC))
        hub_device = core.hub_device
    capsys.readouterr()

    assert await asyncio.to_thread(hub, root, *[part.format(revoked=phone.device_id, hub=hub_device) for part in command]) == 1

    shown = capsys.readouterr().err
    assert said in shown and "Traceback" not in shown


def test_after_a_restore_the_hub_serving_approves_the_device_in_hand_and_revokes_the_lost_one_from_the_cli(tmp_path, capsys):
    root, restored, drive = tmp_path / "CampusLife", tmp_path / "Restored", tmp_path / "drive"
    hub(root, "init")
    phone, lost = asyncio.run(paired_in(root, "Fold8", "잃어버린 휴대폰"))
    paired_epoch = asyncio.run(epoch_in(root))
    tag = {"mutation_id": "3f2504e0-4f89-41d3-9a0c-0305e82c3301", "op": "create", "entity": "tag",
           "id": "0f8fad5b-d9cb-469f-a165-70867728950e", "data": {"name": "시험", "color": "#ff8800"}}
    asyncio.run(applied_on(root, tag))
    assert hub(root, "backup", "--to", str(drive)) == 0
    assert hub(restored, "restore", "--from", str(drive)) == 0
    said = capsys.readouterr().out
    assert f"device {phone.device_id} android Fold8 paired " in said and f"device {lost.device_id} android 잃어버린 휴대폰 paired " in said

    process = served(restored)
    try:
        assert hub(restored, "devices") == 0
        listed = capsys.readouterr().out
        assert hub(restored, "approve", phone.device_id) == 0
        approved = capsys.readouterr().out
        assert hub(restored, "revoke", lost.device_id) == 0
        capsys.readouterr()
        sync_port = int(until_logged(restored.parent / "serve.out", r"serving the sync listener on http://127\.0\.0\.1:(\d+)"))
        changed, refused = sync_get(sync_port, phone.token, paired_epoch), sync_get(sync_port, lost.token, paired_epoch)
        synced = sync_get(sync_port, phone.token, changed[1]["details"]["epoch"])
        assert hub(restored, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()

    assert listed.count(" dormant ") == 2
    assert approved.startswith(f"approved {phone.device_id} (android Fold8, last seen never, last refused never): ")
    assert (changed[0], changed[1]["code"]) == (409, "epoch_changed")
    assert synced[0] == 200 and tag["id"] in {change["id"] for change in synced[1]["changes"]}
    assert synced[1]["epoch"] == changed[1]["details"]["epoch"] != paired_epoch
    assert (refused[0], refused[1]["code"]) == (401, "device_revoked")


def test_the_commands_a_restore_names_change_the_devices_of_the_root_it_restored_into(tmp_path, capsys, monkeypatch):
    original, restored, drive = tmp_path / "CampusLife", tmp_path / "Restored copy", tmp_path / "drive"
    hub(original, "init")
    phone, lost = asyncio.run(paired_in(original, "Fold8", "lost phone"))
    assert hub(original, "backup", "--to", str(drive)) == 0
    assert hub(restored, "restore", "--from", str(drive)) == 0
    said = capsys.readouterr().out
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(original))

    def named(verb, device):
        [command] = [part for line in said.splitlines() for part in line.split("`")[1::2] if f" {verb} <id>" in part]
        return shlex.split(command.replace("<id>", device.device_id))

    approve, revoke = named("approve", phone), named("revoke", lost)
    assert approve[0] == revoke[0] == "campuslife-hub"
    assert main(approve[1:]) == 0 and main(revoke[1:]) == 0

    assert asyncio.run(states_in(restored, phone, lost)) == [DeviceState.ACTIVE, DeviceState.REVOKED]
    assert asyncio.run(states_in(original, phone, lost)) == [DeviceState.ACTIVE, DeviceState.ACTIVE]


async def applied_on(root, mutation):
    async with open_core(root, create=False, sync_roots=[]) as core:
        await mutations.apply(core.db, [mutation], core.hub_device)


async def epoch_in(root):
    async with open_core(root, create=False, sync_roots=[]) as core:
        return core.identity.epoch


def sync_get(port, token, epoch):
    """GET /v1/changes?since=0 on the sync listener with token and base epoch: the status and the JSON body."""
    connection = http.client.HTTPConnection("127.0.0.1", port, timeout=30)
    try:
        headers = {"CampusLife-Contract": "1", "Authorization": f"Bearer {token}", "CampusLife-Epoch": epoch}
        connection.request("GET", "/v1/changes?since=0", headers=headers)
        answer = connection.getresponse()
        return answer.status, json.loads(answer.read())
    finally:
        connection.close()


@pytest.mark.parametrize("command", ["revoke", "approve"])
@pytest.mark.parametrize("given", ["0f8fad5b", "0F8FAD5B-D9CB-469F-A165-70867728950E", "../api/stop"])
def test_a_device_named_by_anything_but_its_whole_id_is_refused_before_the_hub_is_asked(tmp_path, capsys, command, given):
    assert exit_code(tmp_path / "CampusLife", command, given) == 2

    assert f"argument ID: {given!r} is not a device id" in capsys.readouterr().err


def test_status_and_tailscale_check_read_the_public_url_the_hub_serves_with(tmp_path, capsys, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    status = {"BackendState": "Running", "Self": {"DNSName": "campus-laptop.tail0a1b2c.ts.net."}}
    tailscale_serve = {"TCP": {"443": {"HTTPS": True}}, "Web": {"campus-laptop.tail0a1b2c.ts.net:443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:8730"}}}}}
    answers = {("serve", "status", "--json"): tailscale_serve, tailscale_check.STATUS: status}
    monkeypatch.setattr(tailscale_check, "tailscale", lambda arguments: json.dumps(answers[tuple(arguments)]))
    process = served(root, "--public-url", "https://old-laptop.tail0a1b2c.ts.net")
    try:
        sync_port = admin_client.call(Layout(root), "GET", "/api/status")["ports"]["sync"]
        tailscale_serve["Web"]["campus-laptop.tail0a1b2c.ts.net:443"]["Handlers"]["/"]["Proxy"] = f"http://127.0.0.1:{sync_port}"
        assert hub(root, "status") == 0
        reported = capsys.readouterr().out
        assert hub(root, "tailscale-check") == 0
        checked = capsys.readouterr().out
        assert hub(root, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()

    assert "public_url https://old-laptop.tail0a1b2c.ts.net" in reported
    assert "public_url https://old-laptop.tail0a1b2c.ts.net (the serving Hub's)" in checked
    assert "warning:" in checked and "https://campus-laptop.tail0a1b2c.ts.net" in checked


def test_tailscale_check_changes_no_data_in_the_root_it_asks_about(tmp_path, monkeypatch):
    """It may take and leave hub.lock while it looks for a serving Hub; nothing else in the root changes."""
    root = tmp_path / "CampusLife"
    assert hub(root, "init") == 0
    status = {"BackendState": "Running", "Self": {"DNSName": "campus-laptop.tail0a1b2c.ts.net."}}
    tailscale_serve = {"TCP": {"443": {"HTTPS": True}}, "Web": {"campus-laptop.tail0a1b2c.ts.net:443": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:8730"}}}}}
    answers = {("serve", "status", "--json"): tailscale_serve, tailscale_check.STATUS: status}
    monkeypatch.setattr(tailscale_check, "tailscale", lambda arguments: json.dumps(answers[tuple(arguments)]))

    def held():
        return {path.relative_to(root): path.read_bytes() for path in root.rglob("*") if path.is_file() and path.name != "hub.lock"}

    before = held()
    assert hub(root, "tailscale-check") == 0

    assert held() == before


async def test_with_no_hub_serving_reprocess_queues_the_jobs_for_the_next_serve(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    for command in (["init"], ["import", str(source(tmp_path, "week4.txt"))], ["import", str(source(tmp_path, "week5.txt", b"5"))]):
        await asyncio.to_thread(hub, root, *command)
    first = capsys.readouterr().out.splitlines()[-2].split()[1]

    assert await asyncio.to_thread(hub, root, "reprocess", "--capture", first) == 0
    said = capsys.readouterr().out
    assert await asyncio.to_thread(hub, root, "reprocess", "--all") == 0
    every = capsys.readouterr().out

    nonce = said.split()[1]
    assert "captures 1\n" in said and "the jobs run when `campuslife-hub serve` next runs" in said
    assert "captures 2\n" in every
    async with open_core(root, create=False) as core:
        ingests = await core.db.read(
            lambda snap: [json.loads(params) for (params,) in snap.execute("SELECT params FROM processing_jobs WHERE job_type = 'capture.ingest' ORDER BY rowid")]
        )
    assert [params.get("reprocess") for params in ingests].count(nonce) == 1
    assert len(ingests) == 5


def test_reprocess_of_a_capture_the_hub_does_not_hold_fails_with_a_message(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")

    assert hub(root, "reprocess", "--capture", "0f8fad5b-d9cb-469f-a165-70867728950e") == 1

    assert "0f8fad5b-d9cb-469f-a165-70867728950e" in capsys.readouterr().err


@pytest.mark.parametrize("arguments", [[], ["--all", "--capture", "0f8fad5b-d9cb-469f-a165-70867728950e"], ["--capture", "0f8fad5b"]])
def test_reprocess_names_one_whole_capture_id_or_all(tmp_path, capsys, arguments):
    assert exit_code(tmp_path / "CampusLife", "reprocess", *arguments) == 2


def test_serve_with_libreoffice_converts_with_the_soffice_it_names_once_it_said_its_version(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    soffice = tmp_path / "LibreOffice" / "program" / "soffice"
    asked, started = [], []

    async def answering(tool, unopkg):
        asked.append((tool, unopkg))
        return office_tool.Probed(office_tool.OfficeTool(tool, "7.6.4.1", "0.8.1"), "LibreOffice 7.6.4.1", "H2Orestart 0.8.1")

    monkeypatch.setattr(office_tool, "probe", answering)
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(registry))
    monkeypatch.setattr(host, "run", lambda ran: None)
    monkeypatch.chdir(tmp_path)

    assert hub(root, "serve", "--libreoffice", str(Path("LibreOffice", "program", "soffice"))) == 0

    [registry] = started
    assert asked == [((str(soffice),), (str(soffice.with_name("unopkg")),))]
    assert {"render.libreoffice", "render.libreoffice_hwp"} <= set(registry.job_types)
    assert registry.tools["libreoffice"].ready and registry.tools["h2orestart"].ready


def test_serve_decodes_recordings_with_the_ffmpeg_named_and_says_when_there_is_none(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    asked, started = [], []

    async def answering(ffmpeg):
        asked.append(ffmpeg)
        return ffmpeg_tool.Probed(ffmpeg_tool.FFmpeg((str(ffmpeg),), "7.1"), "ffmpeg 7.1") if ffmpeg is not None else ffmpeg_tool.NOT_SET

    monkeypatch.setattr(ffmpeg_tool, "probe_installed", answering)
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(registry))
    monkeypatch.setattr(host, "run", lambda ran: None)
    monkeypatch.chdir(tmp_path)

    assert hub(root, "serve", "--ffmpeg", str(Path("ffmpeg", "bin", "ffmpeg"))) == 0
    assert hub(root, "serve") == 0

    named, unnamed = started
    assert asked == [tmp_path / "ffmpeg" / "bin" / "ffmpeg", None]
    assert named.tools["ffmpeg"].ready and named.tools["ffmpeg"].said == "ffmpeg 7.1"
    assert unnamed.tools["ffmpeg"] == ffmpeg_tool.NOT_SET.status()
    assert {"transcribe.segment", "see.photo", "lecture.note"} <= named.job_types & unnamed.job_types


def test_serve_without_libreoffice_probes_nothing_and_registers_no_converter(tmp_path, monkeypatch):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    started = []
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: started.append(registry))
    monkeypatch.setattr(host, "run", lambda ran: None)

    assert hub(root, "serve") == 0

    [registry] = started
    assert "render.libreoffice" not in registry.job_types
    assert registry.tools["libreoffice"] == office_tool.NOT_SET.status()
    assert registry.tools["h2orestart"] == office_tool.NOT_SET.hwp_status()


def test_status_says_why_the_hub_converts_nothing_when_its_soffice_cannot_be_started(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    process = served(root, "--libreoffice", str(tmp_path / "no-soffice"))
    try:
        assert hub(root, "status") == 0
        reported = capsys.readouterr().out
        assert hub(root, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()

    [line] = [line for line in reported.splitlines() if line.startswith("tool libreoffice")]
    assert "not ready" in line and "no-soffice" in line and "cannot be started" in line
    [line] = [line for line in reported.splitlines() if line.startswith("tool h2orestart")]
    assert "not ready" in line and "HWP and HWPX files get no PDF rendition" in line
