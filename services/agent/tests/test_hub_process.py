"""`stop --wait` (#286 decision 5): it returns once nothing of the Hub runs any more, so its program's folder can go."""

import json
import os
import shutil
import site
import subprocess
import sys
import threading
import time
from pathlib import Path

import pytest

from campuslife_hub import admin_client, autostart, hub_process
from campuslife_hub.cli import main
from campuslife_hub.data_root import Layout
from campuslife_hub.lock import HubLock

windows_only = pytest.mark.skipif(sys.platform != "win32", reason="only Windows keeps a file a process runs from being deleted")


def hub(root, *args):
    return main(["--root", str(root), *args])


@pytest.fixture
def root(tmp_path):
    root = (tmp_path / "Campus Life").resolve()
    assert hub(root, "init") == 0
    (root / "serve.json").write_text('{"admin-port": 0, "sync-port": 0}', encoding="utf-8")
    return root


def until(condition, what, within_s=60.0):
    deadline = time.monotonic() + within_s
    while not condition():
        assert time.monotonic() < deadline, what
        time.sleep(0.05)


def serve(root, python=sys.executable, serving=True):
    process = subprocess.Popen([str(python), *autostart.serving(root)], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if serving:
        until(lambda: (root / "admin.port").exists() or process.poll() is not None, "serve did not start")
        assert process.poll() is None, (root / "logs" / "hub.log").read_text(encoding="utf-8")
    return process


def test_stop_wait_returns_once_the_hub_has_ended_and_its_lock_is_free(root, capsys):
    process = serve(root)
    try:
        assert hub(root, "stop", "--wait") == 0

        assert process.wait(timeout=2) == 0
        HubLock.acquire(root / "hub.lock").release()
        assert not (root / "admin.port").exists()
    finally:
        process.kill()
        process.wait()


def test_stop_wait_with_no_hub_serving_is_done_already(root, tmp_path, capsys):
    assert hub(root, "stop", "--wait") == 0
    assert hub(tmp_path / "Never made", "stop", "--wait") == 0

    assert "no Hub" in capsys.readouterr().out
    assert not (tmp_path / "Never made").exists()


def test_stop_wait_stops_a_hub_that_is_still_starting(root):
    """It asks its tools their version before it takes the lock: the lock is free then, and the Hub on its way."""
    slow = root.parent / "slow.py"
    slow.write_text(f"#!{sys.executable}\nimport time\ntime.sleep(2)\n", encoding="utf-8")
    slow.chmod(0o755)
    if sys.platform == "win32":
        slow = root.parent / "slow.cmd"
        slow.write_text(f'@"{sys.executable}" -c "import time; time.sleep(2)"\n', encoding="ascii")
    (root / "serve.json").write_text(json.dumps({"admin-port": 0, "sync-port": 0, "ffmpeg": str(slow)}), encoding="utf-8")
    process = serve(root, serving=False)
    watching = hub_process.Watch(root)
    try:
        until(lambda: not watching.ended(), "the Hub did not start")
        assert not (root / "admin.port").exists()

        assert hub(root, "stop", "--wait") == 0

        assert process.wait(timeout=2) == 0
    finally:
        watching.close()
        process.kill()
        process.wait()


def test_stop_wait_waits_for_a_command_that_holds_the_data_root(root):
    held = HubLock.acquire(root / "hub.lock")
    release = threading.Timer(1.0, held.release)
    release.start()
    started = time.monotonic()

    assert hub(root, "stop", "--wait") == 0

    assert time.monotonic() - started >= 0.9
    release.join()


def test_stop_wait_fails_and_says_so_when_the_hub_does_not_end_in_time(root, capsys, monkeypatch):
    monkeypatch.setattr(admin_client, "STOP_WAIT_S", 0.5)

    with HubLock.acquire(root / "hub.lock"):
        assert hub(root, "stop", "--wait") == 1

    said = capsys.readouterr().err
    assert "did not end" in said and str(root) in said


def test_stop_without_wait_returns_before_the_hub_has_ended_as_it_did(root, capsys):
    process = serve(root)
    capsys.readouterr()
    try:
        assert hub(root, "stop") == 0
        assert capsys.readouterr().out == "stopping\n"
        assert process.wait(timeout=30) == 0
    finally:
        process.kill()
        process.wait()
    assert hub(root, "stop") == 1


HANGING_READER = """
import pathlib, sys, time
if "campuslife_hub.extract.child" in sys.orig_argv:
    pathlib.Path({started!r}).write_text("reading")
    time.sleep(600)
"""


def installed_in(folder, *, started):
    """A Python of its own in folder, as the installer lays one out: this one's copied, with what this environment has
    installed on its path. Its readers of files write started and then hang. The python that shows no console."""
    shutil.copytree(sys.base_prefix, folder, symlinks=True)
    packages = Path(next(path for path in site.getsitepackages([str(folder)]) if path.endswith("site-packages")))
    (packages / "hanging_reader.py").write_text(HANGING_READER.format(started=str(started)), encoding="utf-8")
    environment = [path for path in site.getsitepackages() if path.endswith("site-packages")]
    lines = ["import hanging_reader", *(f"import site; site.addsitedir({path!r})" for path in environment)]
    (packages / "installed.pth").write_text("\n".join(lines) + "\n", encoding="utf-8")
    return folder / ("pythonw.exe" if sys.platform == "win32" else "bin/python3")


@windows_only
def test_after_stop_wait_the_folder_the_hub_ran_from_can_be_deleted_though_it_was_reading_a_file(root, tmp_path):
    program, reading = tmp_path / "프로그램 폴더" / "python", tmp_path / "reading"
    handout = tmp_path / "handout.txt"
    handout.write_text("synthetic handout", encoding="utf-8")
    process = serve(root, installed_in(program, started=reading))
    try:
        assert hub(root, "import", str(handout)) == 0
        until(reading.exists, "no reader started")

        assert hub(root, "stop", "--wait") == 0
        shutil.rmtree(program)

        assert process.wait(timeout=0) == 0
        assert not program.exists()
    finally:
        process.kill()
        process.wait()


LEAVES_A_CHILD = """
import pathlib, subprocess, sys, time
from campuslife_hub import hub_process
folder = pathlib.Path(sys.argv[1])
hub_process.join(folder)
until = "import pathlib, sys, time\\nwhile not pathlib.Path(sys.argv[1]).exists(): time.sleep(0.05)\\npathlib.Path(sys.argv[2]).touch()"
subprocess.Popen([sys.executable, "-c", until, str(folder / "child may end"), str(folder / "child went on")])
(folder / "started").touch()
while not (folder / "hub may end").exists(): time.sleep(0.05)
"""


@windows_only
def test_a_program_that_outlives_the_hub_that_started_it_is_waited_for(tmp_path):
    """Started by the python itself: that of a virtual environment ends with it whatever it started."""
    process = subprocess.Popen([sys._base_executable, "-c", LEAVES_A_CHILD, str(tmp_path)], env={**os.environ, "PYTHONPATH": os.pathsep.join(sys.path)})
    try:
        until((tmp_path / "started").exists, "nothing started")
        with hub_process.Watch(tmp_path) as watched:
            assert not watched.ended()

            (tmp_path / "hub may end").touch()
            assert process.wait(timeout=60) == 0
            time.sleep(0.5)
            assert not watched.ended()

            (tmp_path / "child may end").touch()
            until(watched.ended, "the program ended and is still waited for", within_s=30)
            assert (tmp_path / "child went on").exists()
    finally:
        (tmp_path / "hub may end").touch()
        (tmp_path / "child may end").touch()
