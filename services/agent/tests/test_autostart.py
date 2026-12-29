import json
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path

import pytest

from campuslife_hub import autostart, host
from campuslife_hub.autostart import LogonTask, store_python, task_xml
from campuslife_hub.cli import main

TASK = "{http://schemas.microsoft.com/windows/2004/02/mit/task}"
STORE = r"C:\Program Files\WindowsApps\PythonSoftwareFoundation.Python.3.12_3.12.2800.0_x64__qbz5n2kfra8p0"
windows_only = pytest.mark.skipif(sys.platform != "win32", reason="Task Scheduler and the gui-script launcher are Windows'")


def hub(root, *args):
    return main(["--root", str(root), *args])


def value(task, path):
    return task.findtext("/".join(f"{TASK}{step}" for step in path.split("/")))


def read_task(xml):
    return ET.fromstring(xml)


def test_the_task_starts_the_launcher_at_this_users_logon_and_never_stops_it():
    task = read_task(task_xml(LogonTask(
        launcher=r"C:\src\CampusLife\services\agent\.venv\Scripts\campuslife-hubw.exe",
        arguments=("--root", r"C:\Users\Kim Student\R&D\CampusLife", "serve", "--admin-port", "8800"),
        working_directory=r"C:\Users\Kim Student\R&D\CampusLife",
        user=r"LAPTOP\kim",
    )))

    assert task.tag == f"{TASK}Task"
    [trigger] = task.find(f"{TASK}Triggers")
    assert trigger.tag == f"{TASK}LogonTrigger"
    assert value(task, "Triggers/LogonTrigger/UserId") == r"LAPTOP\kim"
    assert value(task, "Triggers/LogonTrigger/Enabled") == "true"
    assert value(task, "Settings/Enabled") == "true"
    assert value(task, "Settings/AllowStartOnDemand") == "true"
    assert value(task, "Principals/Principal/UserId") == r"LAPTOP\kim"
    assert value(task, "Principals/Principal/LogonType") == "InteractiveToken"
    assert value(task, "Principals/Principal/RunLevel") == "LeastPrivilege"
    assert value(task, "Settings/ExecutionTimeLimit") == "PT0S"
    assert value(task, "Settings/DisallowStartIfOnBatteries") == "false"
    assert value(task, "Settings/StopIfGoingOnBatteries") == "false"
    assert value(task, "Settings/MultipleInstancesPolicy") == "IgnoreNew"
    [action] = task.find(f"{TASK}Actions")
    assert action.tag == f"{TASK}Exec"
    assert value(task, "Actions/Exec/Command") == r"C:\src\CampusLife\services\agent\.venv\Scripts\campuslife-hubw.exe"
    assert value(task, "Actions/Exec/Arguments") == r'--root "C:\Users\Kim Student\R&D\CampusLife" serve --admin-port 8800'
    assert value(task, "Actions/Exec/WorkingDirectory") == r"C:\Users\Kim Student\R&D\CampusLife"


def test_the_task_declares_the_utf_16_it_is_registered_in():
    xml = task_xml(LogonTask(launcher="hubw.exe", arguments=("serve",), working_directory=r"C:\x", user="kim"))

    assert xml.startswith('<?xml version="1.0" encoding="UTF-16"?>\n')


@pytest.mark.parametrize(
    ("env", "user"), [({"USERDOMAIN": "LAPTOP", "USERNAME": "kim"}, r"LAPTOP\kim"), ({"USERNAME": "kim"}, "kim")], ids=["domain", "no domain"]
)
def test_the_task_runs_as_the_user_windows_names_in_the_environment(env, user):
    assert autostart.this_user(env) == user


SERVING = "-I -m campuslife_hub.cli --root"
"""What the task gives python before the data root (#286 decision 3)."""
PYTHON = str(Path(sys.executable).with_name("pythonw.exe")) if sys.platform == "win32" else sys.executable


def test_autostart_xml_prints_the_task_that_serves_the_initialised_root_and_holds_no_option(tmp_path, capsys, monkeypatch):
    """#286 decision 4: serve.json owns the options, so registering again loses none."""
    root = tmp_path / "Campus Life"
    hub(root, "init")
    hub(root, "settings", "set", "--admin-port", "8800")
    capsys.readouterr()
    monkeypatch.setenv("USERDOMAIN", "LAPTOP")
    monkeypatch.setenv("USERNAME", "kim")

    assert hub(root, "autostart", "xml") == 0

    printed = capsys.readouterr().out
    assert not printed.startswith("<?xml")
    task = read_task(printed)
    assert value(task, "Actions/Exec/Command") == PYTHON
    assert value(task, "Actions/Exec/Arguments") == f'{SERVING} "{root.resolve()}" serve'
    assert value(task, "Actions/Exec/WorkingDirectory") == str(root.resolve())
    assert value(task, "Triggers/LogonTrigger/UserId") == r"LAPTOP\kim"


def test_autostart_xml_out_writes_the_utf_16_file_register_hands_task_scheduler(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    capsys.readouterr()
    out = tmp_path / "task.xml"

    assert hub(root, "autostart", "xml", "--out", str(out)) == 0

    written = out.read_bytes()
    text = written[2:].decode("utf-16-le")
    assert written == b"\xff\xfe" + text.encode("utf-16-le")
    assert text.startswith('<?xml version="1.0" encoding="UTF-16"?>\n')
    assert "\r" not in text
    assert value(read_task(text), "Actions/Exec/Arguments") == f"{SERVING} {root.resolve()} serve"
    assert capsys.readouterr().out == f"wrote {out}\n"


def test_register_hands_task_scheduler_the_same_bytes_as_the_out_file_on_every_platform(tmp_path, monkeypatch):
    launcher = tmp_path / "campuslife-hubw.exe"
    launcher.write_bytes(b"")
    task = LogonTask(str(launcher), ("--root", r"D:\Campus Life", "serve"), r"D:\Campus Life", r"LAPTOP\kim")
    handed = []
    monkeypatch.setattr(autostart, "require_windows", lambda: None)
    monkeypatch.setattr(autostart, "_schtasks", lambda *args: handed.append((args, Path(args[args.index("/XML") + 1]).read_bytes())))

    autostart.register(task, "CampusLife Hub test")

    out = tmp_path / "task.xml"
    autostart.write_task(out, task)
    [(args, sent)] = handed
    assert args[:3] == ("/Create", "/TN", "CampusLife Hub test") and args[-1] == "/F"
    assert sent == out.read_bytes() == b"\xff\xfe" + task_xml(task).encode("utf-16-le")


@pytest.mark.parametrize(
    "command",
    [["serve", "--admin-port", "65536"], ["settings", "set", "--admin-port", "70000"], ["autostart", "register", "--admin-port", "-1"],
     ["serve", "--sync-port", "65536"], ["settings", "set", "--sync-port", "-1"]],
    ids=["serve", "settings", "register", "serve sync", "settings sync"],
)
def test_a_port_outside_0_to_65535_is_refused_before_anything_runs(tmp_path, capsys, monkeypatch, command):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    capsys.readouterr()
    monkeypatch.setattr(host, "run", lambda coroutine: coroutine.close() or pytest.fail("serve started"))

    with pytest.raises(SystemExit) as exited:
        hub(root, *command)

    assert exited.value.code == 2
    assert "0 to 65535" in capsys.readouterr().err


class Scheduler:
    """Task Scheduler as the CLI meets it, off Windows: the arguments of the tasks registered, by name."""

    def __init__(self, monkeypatch):
        self.tasks, self.reads = {}, 0
        monkeypatch.setattr(autostart, "require_windows", lambda: None)
        monkeypatch.setattr(autostart, "require_launcher", lambda task: None)
        monkeypatch.setattr(autostart, "registered_arguments", self._read)
        monkeypatch.setattr(autostart, "register", lambda task, name: self.tasks.__setitem__(name, list(task.arguments)))

    def _read(self, name):
        self.reads += 1
        found = self.tasks.get(name)
        if isinstance(found, Exception):
            raise found
        return found


OLD = ["--admin-port", "8800", "--public-url", "https://campus-laptop.tail0a1b2c.ts.net", "--no-web-snapshots"]
KEPT = {"admin-port": 8800, "public-url": "https://campus-laptop.tail0a1b2c.ts.net", "web-snapshots": False}


def settings_in(root):
    return json.loads((root / "serve.json").read_text(encoding="utf-8"))


@pytest.fixture
def registered(tmp_path, monkeypatch):
    """An initialised root and a Task Scheduler that holds the task an older version registered for it."""
    root = (tmp_path / "Campus Life").resolve()
    hub(root, "init")
    scheduler = Scheduler(monkeypatch)
    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", *OLD, "--ffmpeg", str(tmp_path / "한글 폴더" / "ffmpeg.exe")]
    return root, scheduler


def test_register_keeps_the_options_given_and_leaves_those_not_given(tmp_path, monkeypatch):
    root = (tmp_path / "CampusLife").resolve()
    hub(root, "init")
    scheduler = Scheduler(monkeypatch)

    assert hub(root, "autostart", "register", "--admin-port", "8800", "--no-web-snapshots") == 0
    assert hub(root, "autostart", "register", "--sync-port", "8830") == 0

    assert settings_in(root) == {"admin-port": 8800, "web-snapshots": False, "sync-port": 8830}
    assert scheduler.tasks == {autostart.TASK_NAME: ["-I", "-m", "campuslife_hub.cli", "--root", str(root), "serve"]}


def test_register_keeps_what_the_task_an_older_version_registered_gave_serve_and_reads_it_once(registered, tmp_path):
    root, scheduler = registered

    assert hub(root, "autostart", "register", "--admin-port", "8900") == 0

    assert settings_in(root) == {**KEPT, "admin-port": 8900, "ffmpeg": str(tmp_path / "한글 폴더" / "ffmpeg.exe")}
    assert scheduler.tasks[autostart.TASK_NAME][-1] == "serve"

    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", "--trash-days", "3"]
    assert hub(root, "autostart", "register") == 0
    assert "trash-days" not in settings_in(root)
    assert scheduler.reads == 1


def test_a_first_setting_keeps_what_the_task_an_older_version_registered_gives_serve(registered, capsys):
    """The file is there after it, so register reads no task any more: without this the options would be lost there."""
    root, scheduler = registered
    capsys.readouterr()

    assert hub(root, "settings", "set", "--trash-days", "14") == 0
    assert "autostart register" in capsys.readouterr().out
    assert hub(root, "autostart", "register") == 0

    assert {name: settings_in(root)[name] for name in KEPT} == KEPT
    assert settings_in(root)["trash-days"] == 14


def test_a_first_setting_takes_nothing_from_a_task_that_serves_another_root(registered, tmp_path):
    _, scheduler = registered
    other = tmp_path / "Other"
    hub(other, "init")

    assert hub(other, "settings", "set", "--trash-days", "14") == 0

    assert settings_in(other) == {"trash-days": 14}


@pytest.mark.parametrize(
    "task", [autostart.AutostartFailed("access is denied"), ["--root", "R", "serve", "--no-such-option"], ["--root", "R", "status"], ["--root", "R", "serve", "--trash-days", "0"]],
    ids=["not given", "an option serve does not have", "another command", "a value the flag refuses"],
)
@pytest.mark.parametrize("command", [["autostart", "register"], ["settings", "set", "--trash-days", "14"]], ids=["register", "settings"])
def test_a_task_that_cannot_be_read_stops_the_command_and_says_which_options_to_give(registered, capsys, task, command):
    root, scheduler = registered
    scheduler.tasks[autostart.TASK_NAME] = task
    capsys.readouterr()

    assert hub(root, *command) == 1

    said = capsys.readouterr().err
    assert "'CampusLife Hub'" in said and "autostart register" in said and "--public-url" in said and "--no-web-snapshots" in said
    assert scheduler.tasks[autostart.TASK_NAME] is task
    assert not (root / "serve.json").exists()


def test_the_options_given_stand_for_those_of_a_task_that_cannot_be_read(registered):
    root, scheduler = registered
    scheduler.tasks[autostart.TASK_NAME] = autostart.AutostartFailed("access is denied")

    assert hub(root, "autostart", "register", *OLD) == 0

    assert settings_in(root) == KEPT
    assert scheduler.tasks[autostart.TASK_NAME][-1] == "serve"


def test_a_task_task_scheduler_refuses_leaves_the_old_task_and_its_options_kept(registered, monkeypatch):
    root, scheduler = registered

    def refused(task, name):
        raise autostart.AutostartFailed("schtasks /Create failed: access is denied")

    monkeypatch.setattr(autostart, "register", refused)

    assert hub(root, "autostart", "register") == 1

    assert {name: settings_in(root)[name] for name in KEPT} == KEPT


def test_autostart_refuses_a_root_without_a_hub(tmp_path, capsys):
    assert hub(tmp_path / "CampusLife", "autostart", "xml") == 1
    assert "campuslife-hub init" in capsys.readouterr().err


def test_autostart_refuses_a_root_inside_a_sync_folder(tmp_path, capsys, monkeypatch):
    onedrive = tmp_path / "OneDrive"
    root = onedrive / "CampusLife"
    hub(root, "init")
    capsys.readouterr()
    monkeypatch.setenv("OneDrive", str(onedrive))

    assert hub(root, "autostart", "xml") == 1
    assert "sync folder" in capsys.readouterr().err


@pytest.mark.skipif(sys.platform == "win32", reason="registers for real on Windows")
@pytest.mark.parametrize("command", ["register", "unregister"])
def test_autostart_registers_only_on_windows(tmp_path, capsys, command):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    capsys.readouterr()

    assert hub(root, "autostart", command) == 1
    assert "Windows" in capsys.readouterr().err


@pytest.mark.parametrize(
    "paths",
    [
        [r"C:\Program Files\WindowsApps\PythonSoftwareFoundation.Python.3.12_3.12.2800.0_x64__qbz5n2kfra8p0"],
        [r"C:\Users\kim\src\.venv\Scripts\python.exe",
         r"C:\Users\kim\AppData\Local\Microsoft\windowsapps\PythonSoftwareFoundation.Python.3.12_qbz5n2kfra8p0\python.exe"],
    ],
    ids=["store install", "venv over the store alias"],
)
def test_a_microsoft_store_python_is_found(paths):
    assert store_python(paths) == paths[-1]


@pytest.mark.parametrize(
    "paths",
    [
        [r"C:\Users\kim\AppData\Local\Programs\Python\Python312"],
        [r"C:\Users\kim\AppData\Roaming\uv\python\cpython-3.12.10-windows-x86_64-none\python.exe"],
        ["/usr", "/usr/bin/python3.12"],
        [r"C:\Users\kim\WindowsAppsBackup\python.exe"],
    ],
    ids=["python.org", "uv managed", "posix", "a lookalike folder"],
)
def test_another_python_is_not_the_store_one(paths):
    assert store_python(paths) is None


def test_init_on_a_store_python_creates_nothing(tmp_path, capsys, monkeypatch):
    root = tmp_path / "CampusLife"
    monkeypatch.setattr(sys, "base_prefix", STORE)

    assert hub(root, "init") == 1

    assert "Microsoft Store" in capsys.readouterr().err
    assert not root.exists()


@pytest.mark.parametrize("command", [["serve", "--admin-port", "0"], ["ls"], ["fsck"], ["status"], ["autostart", "xml"]])
def test_every_command_refuses_on_a_store_python(tmp_path, capsys, monkeypatch, command):
    root = tmp_path / "CampusLife"
    hub(root, "init")
    capsys.readouterr()
    monkeypatch.setattr(sys, "base_prefix", STORE)

    def started(coroutine):
        coroutine.close()
        pytest.fail("serve started on a Store Python")

    monkeypatch.setattr(host, "run", started)

    assert hub(root, *command) == 1
    assert "Microsoft Store" in capsys.readouterr().err


def schtasks_query(name):
    finished = subprocess.run(["schtasks", "/Query", "/TN", name, "/XML"], capture_output=True)
    if finished.returncode != 0:
        return None
    out = finished.stdout
    if out[:2] in (b"\xff\xfe", b"\xfe\xff"):
        text = out.decode("utf-16")
    elif b"\x00" in out:
        text = out.decode("utf-16-le")
    else:
        text = out.decode("ascii", errors="replace")
    return ET.fromstring(text.strip())


def scheduled_task_state(name):
    """The task's state, then whether its logon trigger, the task and start on demand are enabled, as Task Scheduler
    reports them: /Query /XML leaves out an element at its default, and these enum and boolean names are not translated
    for the locale, unlike the /FO CSV /V columns."""
    script = (
        f"$task = Get-ScheduledTask -TaskName '{name}'; "
        '"$($task.State) $($task.Triggers[0].Enabled) $($task.Settings.Enabled) $($task.Settings.AllowDemandStart)"'
    )
    finished = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], capture_output=True, text=True, timeout=120)
    assert finished.returncode == 0, finished.stderr
    return finished.stdout.split()


@windows_only
def test_autostart_register_adds_the_task_task_scheduler_reads_back_and_unregister_removes_it(tmp_path, capsys):
    root = tmp_path / "Campus Life"
    name = f"CampusLife Hub test {uuid.uuid4()}"
    hub(root, "init")
    capsys.readouterr()

    assert hub(root, "autostart", "register", "--name", name, "--admin-port", "8800") == 0
    try:
        task = schtasks_query(name)
        assert task is not None
        assert value(task, "Settings/ExecutionTimeLimit") == "PT0S"
        assert value(task, "Settings/DisallowStartIfOnBatteries") == "false"
        assert value(task, "Settings/StopIfGoingOnBatteries") == "false"
        assert value(task, "Settings/MultipleInstancesPolicy") == "IgnoreNew"
        for default_true in ("Triggers/LogonTrigger/Enabled", "Settings/Enabled", "Settings/AllowStartOnDemand"):
            assert value(task, default_true) != "false"
        state, *enabled = scheduled_task_state(name)
        assert state != "Disabled"
        assert enabled == ["True", "True", "True"]
        assert value(task, "Principals/Principal/LogonType") == "InteractiveToken"
        assert value(task, "Actions/Exec/Command") == PYTHON
        assert value(task, "Actions/Exec/Arguments") == f'{SERVING} "{root.resolve()}" serve'
        assert autostart.registered_arguments(name) == ["--root", str(root.resolve()), "serve"]
        assert hub(root, "autostart", "register", "--name", name, "--sync-port", "8830") == 0
        assert value(schtasks_query(name), "Actions/Exec/Arguments") == f'{SERVING} "{root.resolve()}" serve'
        assert settings_in(root) == {"admin-port": 8800, "sync-port": 8830}
    finally:
        assert hub(root, "autostart", "unregister", "--name", name) == 0
    assert schtasks_query(name) is None
    assert autostart.registered_arguments(name) is None


@windows_only
def test_register_keeps_the_options_of_the_task_an_older_version_registered_with_a_path_in_korean(tmp_path):
    root = tmp_path / "캠퍼스 라이프"
    soffice = tmp_path / "한글 프로그램" / "LibreOffice 25" / "soffice.exe"
    name = f"CampusLife Hub test {uuid.uuid4()}"
    hub(root, "init")
    old = Path(sys.executable).with_name("campuslife-hubw.exe")
    autostart.register(LogonTask(str(old), ("--root", str(root), "serve", *OLD, "--libreoffice", str(soffice)), str(root), autostart.this_user()), name)
    try:
        assert hub(root, "autostart", "register", "--name", name) == 0

        assert settings_in(root) == {**KEPT, "libreoffice": str(soffice)}
        assert autostart.registered_arguments(name) == ["--root", str(root.resolve()), "serve"]
    finally:
        assert hub(root, "autostart", "unregister", "--name", name) == 0


@windows_only
def test_a_task_that_runs_another_program_is_not_taken_for_one_of_ours(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    name = f"CampusLife Hub test {uuid.uuid4()}"
    hub(root, "init")
    autostart.register(LogonTask(sys.executable, ("-c", "pass"), str(root), autostart.this_user()), name)
    try:
        assert hub(root, "autostart", "register", "--name", name) == 1
        assert "could not be read" in capsys.readouterr().err
        assert autostart.registered_arguments(name) == ["-c", "pass"]
    finally:
        assert hub(root, "autostart", "unregister", "--name", name) == 0


@windows_only
@pytest.mark.parametrize("started", ["task", "gui-script"])
def test_what_a_task_runs_serves_the_hub_without_a_console_until_it_is_stopped(tmp_path, capsys, started):
    """gui-script: what a task an older version registered still names (#286 decision 3)."""
    root = tmp_path / "CampusLife"
    hub(root, "init")
    hub(root, "settings", "set", "--admin-port", "0", "--sync-port", "0")
    old = [str(Path(sys.executable).with_name("campuslife-hubw.exe")), "--root", str(root), "serve"]
    process = subprocess.Popen([str(autostart.launcher()), *autostart.serving(root)] if started == "task" else old)
    try:
        deadline = time.monotonic() + 30
        while not (root / "admin.port").exists():
            assert process.poll() is None and time.monotonic() < deadline, f"serve did not start; see {root / 'logs' / 'hub.log'}"
            time.sleep(0.05)
        capsys.readouterr()

        assert hub(root, "status") == 0
        assert hub(root, "stop") == 0
        assert process.wait(timeout=30) == 0
    finally:
        if process.poll() is None:
            process.kill()
            process.wait()
