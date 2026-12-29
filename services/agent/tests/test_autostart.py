import base64
import contextlib
import json
import re
import shlex
import subprocess
import sys
import time
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path
from types import SimpleNamespace

import pytest

from campuslife_hub import autostart, host, hub_process, opening, task_settings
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


OLD_LAUNCHER = r"C:\src\CampusLife\services\agent\.venv\Scripts\campuslife-hubw.exe"


class Scheduler:
    """Task Scheduler as the CLI meets it, off Windows: by name, the arguments of each task, and what runs with them when
    it is not the launcher of an older version."""

    def __init__(self, monkeypatch):
        self.tasks, self.commands, self.reads, self.refuses = {}, {}, 0, None
        monkeypatch.setattr(autostart, "require_windows", lambda: None)
        monkeypatch.setattr(autostart, "require_launcher", lambda task: None)
        monkeypatch.setattr(autostart, "registered_tasks", self._read, raising=False)
        monkeypatch.setattr(autostart, "register", self._register)

    def _register(self, task, name):
        self.tasks[name], self.commands[name] = list(task.arguments), r"C:\CampusLife\python\pythonw.exe"

    def _read(self):
        self.reads += 1
        if self.refuses is not None:
            raise self.refuses
        return [
            autostart.RegisteredTask(name, self.commands.get(name, OLD_LAUNCHER), tuple(arguments), r"C:\Windows\System32")
            for name, arguments in self.tasks.items()
        ]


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


def test_register_keeps_what_the_task_an_older_version_registered_gave_serve_and_takes_it_once(registered, tmp_path):
    root, scheduler = registered

    assert hub(root, "autostart", "register", "--admin-port", "8900") == 0

    assert settings_in(root) == {**KEPT, "admin-port": 8900, "ffmpeg": str(tmp_path / "한글 폴더" / "ffmpeg.exe")}
    assert scheduler.tasks[autostart.TASK_NAME][-1] == "serve"


def test_what_a_task_was_edited_to_afterwards_gives_way_to_the_file_and_is_said(registered, capsys):
    root, scheduler = registered
    hub(root, "autostart", "register")
    scheduler.tasks[autostart.TASK_NAME] = ["-I", "-m", "campuslife_hub.cli", "--root", str(root), "serve", "--trash-days", "3"]
    capsys.readouterr()

    assert hub(root, "autostart", "register") == 0

    assert "trash-days" not in settings_in(root)
    assert "--trash-days 3" in capsys.readouterr().out


FIRST_COMMANDS = {
    "register": ["autostart", "register"],
    "register under a name of its own": ["autostart", "register", "--name", "My Hub"],
    "settings set": ["settings", "set", "--backup-keep", "9"],
    "settings unset": ["settings", "unset", "backup-keep"],
    "settings show": ["settings", "show"],
    "open": ["open", "--no-browser"],
}
first_command = pytest.mark.parametrize("command", FIRST_COMMANDS.values(), ids=FIRST_COMMANDS)


@pytest.fixture
def no_hub_starts(monkeypatch):
    """open as far as starting a Hub; the arguments it would start one with."""
    started = []

    class Started:
        def __init__(self, layout, why):
            started.append(layout.root)

        def failed(self):
            return opening.HubDidNotStart("not in this test")

    monkeypatch.setattr(opening, "_Started", Started)
    return started


@first_command
@pytest.mark.parametrize("name", [autostart.TASK_NAME, "My Hub"])
def test_whatever_comes_first_keeps_the_options_of_the_old_task_whatever_its_name(registered, tmp_path, no_hub_starts, name, command):
    root, scheduler = registered
    scheduler.tasks[name] = scheduler.tasks.pop(autostart.TASK_NAME)

    hub(root, *command)
    assert hub(root, "autostart", "register") == 0
    assert hub(root, "autostart", "register", "--name", name) == 0

    held = settings_in(root)
    assert held.pop("backup-keep", None) == (9 if "9" in command else None)
    assert held == {**KEPT, "ffmpeg": str(tmp_path / "한글 폴더" / "ffmpeg.exe")}


@pytest.mark.parametrize(
    ("launched", "arguments"),
    [
        (OLD_LAUNCHER, ["--root", "ROOT", "serve", "--trash-days", "365"]),
        (OLD_LAUNCHER.lower(), ["--root=ROOT", "serve", "--trash-days=365"]),
        (r"C:\CampusLife\python\pythonw.exe", ["-I", "-m", "campuslife_hub.cli", "--root", "ROOT", "serve", "--trash-days", "365"]),
        ("python3.12.exe", ["-X", "utf8", "-m", "campuslife_hub.cli", "--root", "ROOT/database/..", "serve", "--trash-days", "365"]),
        (OLD_LAUNCHER, ["serve", "--trash-days", "365"]),
    ],
    ids=["gui-script", "other letters", "python", "another way to the root", "the default root"],
)
def test_a_task_is_known_by_what_it_runs(registered, monkeypatch, launched, arguments):
    root, scheduler = registered
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(root))
    scheduler.tasks.clear()
    scheduler.tasks["Mine"], scheduler.commands["Mine"] = [part.replace("ROOT", str(root)) for part in arguments], launched

    assert hub(root, "settings", "show") == 0

    assert settings_in(root) == {"trash-days": 365}


@first_command
@pytest.mark.parametrize(
    ("launched", "arguments"),
    [
        (r"C:\Tools\notes.exe", ["--root", "ROOT", "serve", "--trash-days", "0"]),
        (r"C:\Tools\notes.exe", ["-m", "campuslife_hub.cli", "--root", "ROOT", "serve", "--trash-days", "0"]),
        ("cmd.exe", ["/c", "echo", "campuslife-hubw.exe --root ROOT serve --trash-days 0"]),
        ("python.exe", ["-c", "pass", "-m", "campuslife_hub.cli", "--root", "ROOT", "serve", "--trash-days", "0"]),
        (OLD_LAUNCHER, ["--root", "ROOT-other", "serve", "--trash-days", "0"]),
        (OLD_LAUNCHER, ["--root", "ROOT", "backup", "--to", "E:/Backup"]),
    ],
    ids=["another program", "another program given the same", "a shell that names it", "python running something else", "another data root", "a backup of this root"],
)
def test_a_task_that_does_not_serve_this_root_is_left_alone_and_not_spoken_of(registered, capsys, no_hub_starts, launched, arguments, command):
    root, scheduler = registered
    del scheduler.tasks[autostart.TASK_NAME]
    theirs = [part.replace("ROOT", str(root)) for part in arguments]
    scheduler.tasks["Theirs"], scheduler.commands["Theirs"] = theirs, launched
    capsys.readouterr()

    hub(root, *command)

    said = capsys.readouterr()
    assert "Theirs" not in said.out + said.err
    assert scheduler.tasks["Theirs"] is theirs
    assert not (root / "serve.json").exists() or settings_in(root) in ({}, {"backup-keep": 9})
    assert no_hub_starts == ([root] if "open" in command else [])


@pytest.mark.parametrize(
    ("launched", "arguments"), [(r"C:\Tools\notes.exe", ["daily"]), (OLD_LAUNCHER, ["--root", "ROOT", "backup", "--to", "E:/Backup"])],
    ids=["another program", "a backup"],
)
@pytest.mark.parametrize("settled", [False, True], ids=["before serve.json", "after it"])
def test_register_does_not_replace_a_task_that_serves_no_hub(registered, capsys, launched, arguments, settled):
    root, scheduler = registered
    scheduler.tasks["Theirs"], scheduler.commands["Theirs"] = arguments, launched
    if settled:
        hub(root, "settings", "show")
    capsys.readouterr()

    assert hub(root, "autostart", "register", "--name", "theirs") == 1

    assert "'Theirs'" in capsys.readouterr().err
    assert scheduler.tasks["Theirs"] is arguments and "theirs" not in scheduler.tasks


def test_register_says_what_a_task_of_another_root_it_replaces_gave_serve(registered, tmp_path, capsys):
    """As after a restore: the restored root takes the default name over from the root it replaces."""
    root, scheduler = registered
    restored = (tmp_path / "Restored").resolve()
    hub(restored, "init")
    capsys.readouterr()

    assert hub(restored, "autostart", "register") == 0

    said = capsys.readouterr().out
    assert str(root) in said and "--admin-port 8800" in said and "--no-web-snapshots" in said
    assert settings_in(restored) == {}


def test_two_tasks_with_the_same_options_are_one_and_register_says_the_other_runs_too(registered, capsys):
    root, scheduler = registered
    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", *OLD]
    scheduler.tasks["My Hub"] = ["--root", str(root), "serve", "--no-web-snapshots", *OLD[:4], "--trash-days", "30"]
    capsys.readouterr()

    assert hub(root, "autostart", "register") == 0

    assert settings_in(root) == KEPT
    [other] = [line for line in capsys.readouterr().out.splitlines() if 'campuslife-hub autostart unregister --name "My Hub"' in line]
    assert "--no-web-snapshots" in other and "--trash-days 30" in other
    assert scheduler.tasks["My Hub"][-1] == "30"

    assert hub(root, "autostart", "register") == 0
    assert 'campuslife-hub autostart unregister --name "My Hub"' in capsys.readouterr().out


@first_command
def test_two_tasks_that_differ_stop_whatever_comes_first_and_are_named(registered, capsys, no_hub_starts, command):
    root, scheduler = registered
    scheduler.tasks["Second"] = ["--root", str(root), "serve", "--trash-days", "365"]
    before = dict(scheduler.tasks)
    capsys.readouterr()

    assert hub(root, *command) == 1

    said = capsys.readouterr().err
    assert "'CampusLife Hub'" in said and "'Second'" in said and "--trash-days 365" in said and "autostart unregister --name" in said
    assert not (root / "serve.json").exists() and scheduler.tasks == before and no_hub_starts == []


def test_what_is_said_of_deleting_the_file_holds_for_an_old_task_beside_a_new_one_without_options(registered, capsys, no_hub_starts):
    root, scheduler = registered
    scheduler.tasks = {"My Hub": ["--root", str(root), "serve", "--trash-days", "90"]}
    hub(root, "open", "--no-browser")
    hub(root, "autostart", "register")
    (root / "serve.json").write_text("{", encoding="utf-8")
    no_hub_starts.clear()
    capsys.readouterr()

    assert hub(root, "settings", "show") == 1
    said = capsys.readouterr().err
    assert "delete it" in said and "a task without options counts" in said
    assert "설정이 없는 작업도" in opening.WHAT_TO_DO["SettingsUnusable"]

    (root / "serve.json").unlink()
    assert hub(root, "open", "--no-browser") == 1
    assert "'My Hub': --trash-days 90; 'CampusLife Hub': none" in capsys.readouterr().err and no_hub_starts == []


@first_command
@pytest.mark.parametrize("options", [["--no-such-option"], ["--trash-days", "0"]], ids=["an option serve does not have", "a value the flag refuses"])
def test_a_task_that_cannot_be_read_stops_whatever_comes_first_until_its_options_are_mended_in_it(registered, capsys, no_hub_starts, options, command):
    root, scheduler = registered
    scheduler.tasks = {"Edited": ["--root", str(root), "serve", *options, "--admin-port", "8800"]}
    before = dict(scheduler.tasks)
    capsys.readouterr()

    assert hub(root, *command) == 1

    said = capsys.readouterr().err
    assert "'Edited'" in said and "Actions tab" in said and "--public-url" in said and "--no-web-snapshots" in said
    assert "campuslife-hub autostart" not in said
    assert not (root / "serve.json").exists() and scheduler.tasks == before and no_hub_starts == []

    scheduler.tasks["Edited"] = ["--root", str(root), "serve", "--admin-port", "8800"]
    hub(root, *command)
    assert settings_in(root)["admin-port"] == 8800


@first_command
def test_a_task_scheduler_that_does_not_answer_stops_whatever_comes_first(registered, capsys, no_hub_starts, command):
    root, scheduler = registered
    scheduler.refuses = autostart.AutostartFailed("no answer")
    capsys.readouterr()

    assert hub(root, *command) == 1

    said = capsys.readouterr().err
    assert "no answer" in said and "autostart register" in said
    assert not (root / "serve.json").exists() and no_hub_starts == []


@pytest.mark.parametrize("unread", ["task", "scheduler"])
def test_the_options_given_stand_for_those_that_cannot_be_read(registered, capsys, unread):
    root, scheduler = registered
    if unread == "task":
        scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", "--no-such-option"]
    else:
        scheduler.refuses = autostart.AutostartFailed("no answer")
    capsys.readouterr()

    assert hub(root, "autostart", "register", *OLD) == 0

    said = capsys.readouterr().out
    assert ("the options given stand for what could not be read" if unread == "task" else "no answer), so no options were taken from one") in said
    assert settings_in(root) == KEPT
    assert scheduler.tasks[autostart.TASK_NAME][-1] == "serve"


@pytest.mark.parametrize("settled", [False, True], ids=["before serve.json", "after it"])
def test_register_warns_that_options_it_could_not_see_go_with_the_task_it_replaces(registered, capsys, settled):
    root, scheduler = registered
    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", "--trash-days", "365"]
    if settled:
        (root / "serve.json").write_text("{}", encoding="utf-8")
    scheduler.refuses = autostart.AutostartFailed("no answer")
    capsys.readouterr()

    assert hub(root, "autostart", "register", "--admin-port", "8800") == 0

    assert settings_in(root) == {"admin-port": 8800} and scheduler.tasks[autostart.TASK_NAME][-1] == "serve"
    said = capsys.readouterr().out
    assert "if there was a task 'CampusLife Hub', it was replaced" in said
    assert "neither given here nor in the settings" in said and "gone with it" in said


def test_a_task_that_was_not_replaced_after_all_is_not_said_to_have_lost_its_options(registered, capsys, monkeypatch):
    root, scheduler = registered
    scheduler.refuses = autostart.AutostartFailed("no answer")

    def refused(task, name):
        raise autostart.AutostartFailed("schtasks /Create failed: access is denied")

    monkeypatch.setattr(autostart, "register", refused)
    capsys.readouterr()

    assert hub(root, "autostart", "register", "--admin-port", "8800") == 1

    assert "gone with it" not in "".join(capsys.readouterr())


def test_once_the_file_is_there_a_hub_is_started_without_a_look_at_the_tasks(registered, no_hub_starts):
    root, scheduler = registered
    hub(root, "settings", "show")
    reads = scheduler.reads

    hub(root, "open", "--no-browser")

    assert no_hub_starts == [root] and scheduler.reads == reads


@pytest.fixture
def runs_with(monkeypatch):
    """What serve would run with, given the arguments of a command: the days of the trash and whether it fetches web pages."""
    runs = []
    monkeypatch.setattr(hub_process, "join", lambda root: None)
    monkeypatch.setattr(host, "run_hub", lambda root, config, *, registry, sync_app: runs.append((config, registry)))
    monkeypatch.setattr(host, "run", lambda ran: None)

    def of(arguments):
        assert main(list(arguments)) == 0
        config, registry = runs[-1]
        return config.trash_after.days, "fetch.web_snapshot" in registry.job_types

    return of


def as_typed(text):
    """The arguments of the command text gives between backquotes."""
    [command] = re.findall(r"`campuslife-hub (.+?)`", text)
    return autostart._split(command) if sys.platform == "win32" else shlex.split(command)


def test_from_open_to_the_next_logon_every_command_says_whose_options_count(registered, tmp_path, capsys, monkeypatch, no_hub_starts, runs_with):
    root, scheduler = registered
    monkeypatch.setenv("CAMPUSLIFE_ROOT", str(tmp_path / "The root of a command without one"))
    scheduler.tasks = {"My Hub": ["--root", str(root), "serve", "--trash-days", "90", "--no-web-snapshots"]}

    def logon():
        arguments = scheduler.tasks["My Hub"]
        return runs_with(arguments[3:] if arguments[0] == "-I" else arguments)

    def opened():
        return runs_with(autostart.serving(root)[3:])

    def said(*command):
        capsys.readouterr()
        assert hub(root, *command) == 0
        return capsys.readouterr().out

    def warned(text):
        return "'My Hub'" in text and "--trash-days 90 --no-web-snapshots" in text and "when it starts the Hub they come first" in text

    capsys.readouterr()
    hub(root, "open", "--no-browser")
    assert warned(capsys.readouterr().err)
    assert (logon(), opened()) == ((90, False), (90, False))

    assert warned(said("settings", "set", "--trash-days", "365"))
    assert (logon(), opened()) == ((90, False), (365, False))

    shown = said("settings", "show")
    assert "trash-days 365\n" in shown and warned(shown)

    unset = said("settings", "unset", "web-snapshots")
    assert warned(unset)
    assert (logon(), opened()) == ((90, False), (365, True))

    scheduler.refuses = autostart.AutostartFailed("no answer")
    unsure = said("settings", "set", "--trash-days", "400")
    assert "no answer" in unsure and "come first when it starts the Hub" in unsure
    assert "no answer" in said("settings", "show")
    assert opened() == (400, True)
    scheduler.refuses = None

    capsys.readouterr()
    assert main(as_typed(unset)) == 0
    registering = capsys.readouterr().out
    assert "--trash-days 90 --no-web-snapshots" in registering
    assert (logon(), opened()) == ((400, True), (400, True))

    assert said("settings", "set", "--trash-days", "200") == "kept; a running Hub takes it at its next start\n"
    assert "My Hub" not in said("settings", "show")
    assert "--trash-days" not in said("autostart", "register", "--name", "My Hub")
    assert (logon(), opened()) == ((200, True), (200, True))


@pytest.mark.parametrize("command", [["show"], ["set", "--trash-days", "14"], ["unset", "ffmpeg"]], ids=["show", "set", "unset"])
def test_settings_that_come_first_say_too_that_the_task_counts_when_it_starts_the_hub(registered, capsys, command):
    root, _ = registered
    capsys.readouterr()

    assert hub(root, "settings", *command) == 0

    said = capsys.readouterr().out
    assert "'CampusLife Hub'" in said and "when it starts the Hub they come first" in said


@pytest.mark.parametrize("command", [["show"], ["set", "--trash-days", "14"], ["unset", "ffmpeg"]], ids=["show", "set", "unset"])
def test_a_task_whose_options_serve_refuses_is_said_to_start_no_hub_until_register_replaces_it(registered, capsys, command):
    root, scheduler = registered
    hub(root, "settings", "show")
    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", "--backup-keep", "many"]
    capsys.readouterr()

    assert hub(root, "settings", *command) == 0

    said = capsys.readouterr().out
    assert "'CampusLife Hub'" in said and "starts no Hub, as serve does not take its options" in said and "--backup-keep many" in said
    assert "come first" not in said and "leaves them" not in said

    assert main([*as_typed(said), "--backup-keep", "9"]) == 0
    assert settings_in(root)["backup-keep"] == 9
    capsys.readouterr()
    assert hub(root, "settings", "show") == 0
    assert "CampusLife Hub" not in capsys.readouterr().out


def task_scheduler_holds(monkeypatch, name, xml):
    """One task, as PowerShell lists it, which other platforms then read as Windows does."""
    listed = " ".join(base64.b64encode(text.encode("utf-8")).decode("ascii") for text in (name, xml))
    monkeypatch.setattr(autostart.subprocess, "run", lambda *args, **kwargs: subprocess.CompletedProcess(args, 0, f"{listed}\n", ""))
    if sys.platform != "win32":
        monkeypatch.setattr(autostart, "sys", SimpleNamespace(platform="win32", executable=sys.executable, base_prefix=sys.base_prefix))
        monkeypatch.setattr(autostart, "_split", shlex.split)
        monkeypatch.setattr(autostart, "_expanded", lambda text: text)


ON, OFF = "<Enabled>true</Enabled>", "<Enabled>false</Enabled>"


@pytest.mark.parametrize("first", [["open", "--no-browser"], ["settings", "show"], ["settings", "unset", "ffmpeg"]], ids=["open", "show", "unset"])
@pytest.mark.parametrize(
    ("triggers", "settings", "starts"),
    [
        ("<LogonTrigger/>", "", True),
        (f"<LogonTrigger>{ON}</LogonTrigger>", ON, True),
        (f"<LogonTrigger>{OFF}</LogonTrigger><LogonTrigger/>", "", True),
        ("<LogonTrigger/>", OFF, False),
        (f"<LogonTrigger>{OFF}</LogonTrigger><BootTrigger><Enabled>0</Enabled></BootTrigger>", ON, False),
        ("", "", False),
    ],
    ids=["on by default", "on", "one trigger on", "off", "every trigger off", "no trigger"],
)
def test_a_task_that_is_switched_off_gives_its_options_and_is_not_said_to_come_first(
    tmp_path, capsys, monkeypatch, no_hub_starts, triggers, settings, starts, first,
):
    root = tmp_path / "Campus Life"
    hub(root, "init")
    arguments = subprocess.list2cmdline(["--root", str(root), "serve", "--trash-days", "90", "--admin-port", "8800"])
    task_scheduler_holds(monkeypatch, "My Hub", f"""<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <Triggers>{triggers}</Triggers>
  <Settings>{settings}<Hidden>false</Hidden></Settings>
  <Actions Context="Author"><Exec><Command>{OLD_LAUNCHER}</Command><Arguments>{arguments}</Arguments></Exec></Actions>
</Task>""")

    for command in (first, ["settings", "show"], ["settings", "set", "--trash-days", "14"], ["settings", "unset", "ffmpeg"]):
        capsys.readouterr()
        hub(root, *command)
        said = "".join(capsys.readouterr())
        assert ("come first" in said, "autostart register" in said, "'My Hub'" in said) == (starts, starts, starts)
        assert ("kept from the task" in said) is (command is first)

    assert settings_in(root) == {"trash-days": 14, "admin-port": 8800}


def a_task(arguments, *, triggers="<LogonTrigger/>", settings=ON):
    return f"""<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <Triggers>{triggers}</Triggers>
  <Settings>{settings}</Settings>
  <Actions Context="Author"><Exec><Command>{OLD_LAUNCHER}</Command><Arguments>{subprocess.list2cmdline(arguments)}</Arguments></Exec></Actions>
</Task>"""


def test_a_task_that_is_switched_off_and_refused_is_not_spoken_of_once_the_file_is_there(tmp_path, capsys, monkeypatch):
    root = tmp_path / "Campus Life"
    hub(root, "init")
    hub(root, "settings", "set", "--trash-days", "300")
    task_scheduler_holds(monkeypatch, "My Hub", a_task(["--root", str(root), "serve", "--backup-keep", "many"], settings=OFF))
    capsys.readouterr()

    assert hub(root, "settings", "show") == 0

    assert "My Hub" not in capsys.readouterr().out


def test_a_task_that_is_switched_off_and_refused_stops_open_before_there_is_a_file(tmp_path, capsys, monkeypatch, no_hub_starts):
    root = tmp_path / "Campus Life"
    hub(root, "init")
    arguments = ["--root", str(root), "serve", "--trash-days", "365", "--backup-keep", "many"]
    task_scheduler_holds(monkeypatch, "My Hub", a_task(arguments, settings=OFF))
    capsys.readouterr()

    assert hub(root, "open", "--no-browser") == 1

    assert "'My Hub'" in capsys.readouterr().err and no_hub_starts == [] and not (root / "serve.json").exists()


@pytest.mark.parametrize(
    "trigger",
    [
        "<CalendarTrigger><StartBoundary>2026-01-01T09:00:00</StartBoundary><ScheduleByDay><DaysInterval>1</DaysInterval></ScheduleByDay></CalendarTrigger>",
        "<LogonTrigger><EndBoundary>2026-01-01T09:00:00</EndBoundary></LogonTrigger>",
    ],
    ids=["every morning", "at a logon before 2026"],
)
@pytest.mark.parametrize("options", [["--trash-days", "90"], ["--backup-keep", "many"]], ids=["taken", "refused"])
def test_a_task_is_not_said_to_do_something_at_logon_that_it_does_not(tmp_path, capsys, monkeypatch, trigger, options):
    root = tmp_path / "Campus Life"
    hub(root, "init")
    hub(root, "settings", "set", "--trash-days", "300")
    task_scheduler_holds(monkeypatch, "My Hub", a_task(["--root", str(root), "serve", *options], triggers=trigger))

    for command in (["show"], ["set", "--backup-keep", "9"]):
        capsys.readouterr()
        assert hub(root, "settings", *command) == 0
        said = capsys.readouterr().out
        assert "'My Hub'" in said and "logon" not in said.replace("has the task start the Hub at logon", "")


@pytest.mark.parametrize("first", [["open", "--no-browser"], ["settings", "show"], ["settings", "set", "--backup-keep", "9"]], ids=["open", "show", "set"])
def test_register_names_no_option_that_the_settings_hold(registered, capsys, no_hub_starts, first):
    root, _ = registered
    hub(root, *first)
    capsys.readouterr()

    assert hub(root, "autostart", "register") == 0

    said = capsys.readouterr().out
    assert not any(option in said for option in ("--admin-port", "--public-url", "--no-web-snapshots", "--ffmpeg"))


def test_register_names_only_those_the_settings_do_not_hold(registered, capsys):
    """A default the task gives in so many words counts too."""
    root, scheduler = registered
    hub(root, "settings", "set", "--trash-days", "365")
    scheduler.tasks[autostart.TASK_NAME] += ["--trash-days", "30", "--backup-keep", "9"]
    capsys.readouterr()

    assert hub(root, "autostart", "register") == 0

    said = capsys.readouterr().out
    assert "--trash-days 30 --backup-keep 9" in said or "--backup-keep 9 --trash-days 30" in said
    assert "--admin-port" not in said


@pytest.mark.parametrize("settled", [False, True], ids=["before serve.json", "after it"])
def test_register_says_that_it_takes_the_name_from_a_task_of_another_root(registered, tmp_path, capsys, settled):
    one, _ = registered
    other = (tmp_path / "Other").resolve()
    hub(other, "init")
    assert hub(one, "autostart", "register") == 0
    if settled:
        hub(other, "settings", "set", "--trash-days", "14")
    capsys.readouterr()

    assert hub(other, "autostart", "register") == 0

    said = capsys.readouterr().out
    assert f"no longer for {one} and does not start the Hub of that data root" in said
    assert "--admin-port" not in said


def test_register_compares_the_options_of_a_task_of_another_root_with_the_settings_of_that_root(registered, tmp_path, capsys):
    one, scheduler = registered
    other = (tmp_path / "Other").resolve()
    hub(other, "init")
    hub(one, "settings", "show")
    hub(other, "settings", "set", "--trash-days", "14")
    scheduler.tasks[autostart.TASK_NAME] += ["--trash-days", "14", "--web-snapshots"]
    capsys.readouterr()

    assert hub(other, "autostart", "register") == 0

    said = capsys.readouterr().out
    assert f"not in the settings of {one}: --trash-days 14 --web-snapshots" in said and "--admin-port" not in said


def test_register_names_the_root_whose_settings_may_lack_what_it_could_not_read(registered, tmp_path, capsys):
    one, scheduler = registered
    other = (tmp_path / "Other").resolve()
    hub(other, "init")
    hub(other, "settings", "set", "--trash-days", "14")
    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(one), "serve", "--backup-keep", "many"]
    capsys.readouterr()

    assert hub(other, "autostart", "register") == 0

    assert f"the settings of {one} lack: --backup-keep many" in capsys.readouterr().out


def test_register_shows_what_it_could_not_read_of_the_task_it_replaced_once_the_file_is_there(registered, capsys):
    root, scheduler = registered
    hub(root, "settings", "show")
    scheduler.tasks[autostart.TASK_NAME] = ["--root", str(root), "serve", "--trash-days", "365", "--backup-keep", "many"]
    capsys.readouterr()

    assert hub(root, "autostart", "register", "--trash-days", "365") == 0

    said = capsys.readouterr().out
    assert f"what of it the settings of {root} lack: --trash-days 365 --backup-keep many" in said


def test_the_sentence_of_the_next_start_does_not_stand_alone_while_a_task_comes_first(registered, capsys):
    root, _ = registered
    hub(root, "settings", "show")
    capsys.readouterr()

    assert hub(root, "settings", "set", "--trash-days", "14") == 0

    assert "next start\n" not in capsys.readouterr().out


def test_nothing_is_said_of_a_task_that_was_not_replaced_after_all(registered, tmp_path, capsys, monkeypatch):
    other = tmp_path / "Other"
    hub(other, "init")
    capsys.readouterr()

    def refused(task, name):
        raise autostart.AutostartFailed("schtasks /Create failed: access is denied")

    monkeypatch.setattr(autostart, "register", refused)

    assert hub(other, "autostart", "register") == 1

    assert "no longer" not in capsys.readouterr().out


def test_a_task_whose_data_root_is_refused_is_left_alone_and_not_said_to_run_something_else(registered, tmp_path, capsys, monkeypatch):
    root, scheduler = registered
    monkeypatch.setenv("OneDrive", str(tmp_path / "OneDrive"))
    theirs = scheduler.tasks[autostart.TASK_NAME] = ["--root", str(tmp_path / "OneDrive" / "CampusLife"), "serve", "--trash-days", "365"]
    capsys.readouterr()

    assert hub(root, "settings", "show") == 0
    assert "CampusLife Hub" not in capsys.readouterr().out
    assert hub(root, "autostart", "register") == 1

    said = capsys.readouterr().err
    assert "serves no Hub" not in said and "a data root the Hub refuses" in said
    assert scheduler.tasks[autostart.TASK_NAME] is theirs


def test_a_root_a_task_names_from_the_folder_it_starts_in_is_found(tmp_path):
    task = autostart.RegisteredTask("Mine", OLD_LAUNCHER, ("--root", "Campus Life", "serve"), str(tmp_path))

    assert task_settings.serving(task).root == (tmp_path / "Campus Life").resolve()


def test_open_looks_at_no_task_for_a_root_without_a_hub(registered, tmp_path, no_hub_starts):
    _, scheduler = registered

    hub(tmp_path / "Nowhere", "open", "--no-browser")

    assert scheduler.reads == 0 and len(no_hub_starts) == 1


@pytest.mark.parametrize(
    ("added", "kept"), [([], {}), ([*OLD, "--trash-days", "365"], {**KEPT, "trash-days": 365})],
    ids=["no older version", "with what the old task gives"],
)
def test_the_command_given_when_the_tasks_cannot_be_asked_works_as_the_reason_says(registered, capsys, no_hub_starts, added, kept):
    root, scheduler = registered
    scheduler.refuses = autostart.AutostartFailed("no answer")
    capsys.readouterr()
    assert hub(root, "open", "--no-browser") == 1
    said = capsys.readouterr().err
    [command] = [line for line in said.splitlines() if "-m campuslife_hub.cli" in line]
    program, _, arguments = command.strip().partition(" -I -m campuslife_hub.cli ")

    assert said.index("older version was ever set up") < said.index("they are lost") < said.index(command)
    assert Path(program.strip('"')).is_file() and Path(program.strip('"')).name != "pythonw.exe"
    assert main([*(autostart._split(arguments) if sys.platform == "win32" else shlex.split(arguments)), *added]) == 0
    assert settings_in(root) == kept

    hub(root, "open", "--no-browser")
    assert no_hub_starts == [root]


@pytest.mark.parametrize(
    "answer",
    [
        FileNotFoundError("powershell"),
        subprocess.TimeoutExpired("powershell", 60),
        subprocess.CompletedProcess([], 1, "", "access is denied"),
        subprocess.CompletedProcess([], 0, "a banner of the profile\n", ""),
    ],
    ids=["no PowerShell", "too slow", "it failed", "not the tasks"],
)
def test_a_powershell_that_does_not_list_the_tasks_is_not_taken_for_no_tasks(monkeypatch, answer):
    def run(*args, **kwargs):
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(autostart, "sys", SimpleNamespace(platform="win32", executable="python.exe"))
    monkeypatch.setattr(autostart.subprocess, "run", run)

    with pytest.raises(autostart.AutostartFailed):
        autostart.registered_tasks()


def test_a_first_unset_goes_back_to_the_default_of_what_the_old_task_gave(registered):
    root, _ = registered

    assert hub(root, "settings", "unset", "web-snapshots", "ffmpeg") == 0

    assert settings_in(root) == {"admin-port": 8800, "public-url": KEPT["public-url"]}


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


def given_by(name):
    """What the real task of that name gives the CLI; None when there is none."""
    found = [task for task in autostart.registered_tasks() if task.name == name]
    return list(found[0].hub_arguments()) if found else None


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
        assert given_by(name) == ["--root", str(root.resolve()), "serve"]
        assert hub(root, "autostart", "register", "--name", name, "--sync-port", "8830") == 0
        assert value(schtasks_query(name), "Actions/Exec/Arguments") == f'{SERVING} "{root.resolve()}" serve'
        assert settings_in(root) == {"admin-port": 8800, "sync-port": 8830}
    finally:
        assert hub(root, "autostart", "unregister", "--name", name) == 0
    assert schtasks_query(name) is None
    assert given_by(name) is None


@contextlib.contextmanager
def tasks_of_an_older_version(root, *options):
    """A real task for each set of options, under names of their own, removed afterwards."""
    launcher, names = Path(sys.executable).with_name("campuslife-hubw.exe"), []
    try:
        for each in options:
            names.append(f"CampusLife Hub test {uuid.uuid4()} 한글")
            autostart.register(LogonTask(str(launcher), ("--root", str(root), "serve", *each), str(root), autostart.this_user()), names[-1])
        yield names
    finally:
        for name in names:
            autostart.unregister(name)


@windows_only
@pytest.mark.parametrize("command", [["autostart", "register"], ["settings", "show"], ["open", "--no-browser"]], ids=["register", "show", "open"])
def test_the_options_of_a_real_task_are_kept_with_its_name_and_paths_in_korean(tmp_path, no_hub_starts, command):
    root, soffice = tmp_path / "캠퍼스 라이프", tmp_path / "한글 프로그램" / "LibreOffice 25" / "soffice.exe"
    hub(root, "init")
    with tasks_of_an_older_version(root, [*OLD, "--libreoffice", str(soffice)]) as [name]:
        hub(root, *command, *(["--name", name] if "register" in command else []))

        assert settings_in(root) == {**KEPT, "libreoffice": str(soffice)}
        assert given_by(name)[2:] == (["serve"] if "register" in command else ["serve", *OLD, "--libreoffice", str(soffice)])


@windows_only
def test_a_setting_says_that_a_real_task_comes_first_until_it_is_registered_anew(tmp_path, capsys):
    root = tmp_path / "캠퍼스 라이프"
    hub(root, "init")
    with tasks_of_an_older_version(root, ["--trash-days", "90"]) as [name]:
        hub(root, "settings", "show")
        capsys.readouterr()

        assert hub(root, "settings", "set", "--trash-days", "365") == 0
        said = capsys.readouterr().out
        assert name in said and "--trash-days 90" in said and "come first" in said

        assert hub(root, "autostart", "register", "--name", name) == 0
        capsys.readouterr()
        assert hub(root, "settings", "set", "--trash-days", "200") == 0
        assert capsys.readouterr().out == "kept; a running Hub takes it at its next start\n"


@windows_only
@pytest.mark.parametrize(
    "switch_off",
    [
        "Disable-ScheduledTask -TaskName '{name}'",
        "$task = Get-ScheduledTask -TaskName '{name}'; $task.Triggers[0].Enabled = $false; Set-ScheduledTask -InputObject $task",
    ],
    ids=["the task", "its trigger"],
)
def test_a_real_task_that_is_switched_off_gives_its_options_and_is_not_said_to_come_first(tmp_path, capsys, switch_off):
    root = tmp_path / "캠퍼스 라이프"
    hub(root, "init")
    with tasks_of_an_older_version(root, ["--trash-days", "90"]) as [name]:
        script = f"$ErrorActionPreference = 'Stop'; {switch_off.format(name=name)}"
        subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], check=True, capture_output=True, timeout=120)
        assert "False" in scheduled_task_state(name)
        capsys.readouterr()

        assert hub(root, "settings", "show") == 0
        said = capsys.readouterr().out
        assert "kept from the task" in said and "trash-days 90\n" in said and "come first" not in said

        assert hub(root, "settings", "set", "--trash-days", "365") == 0
        assert capsys.readouterr().out == "kept; a running Hub takes it at its next start\n"


@windows_only
def test_two_real_tasks_that_differ_stop_open_and_are_named(tmp_path, capsys, no_hub_starts):
    root = tmp_path / "캠퍼스 라이프"
    hub(root, "init")
    with tasks_of_an_older_version(root, OLD, ["--trash-days", "365"]) as names:
        assert hub(root, "open", "--no-browser") == 1

        said = capsys.readouterr().err
        assert all(name in said for name in names) and "--trash-days 365" in said
        assert not (root / "serve.json").exists() and no_hub_starts == []


@windows_only
def test_a_real_task_that_runs_another_program_is_left_alone(tmp_path, capsys):
    root = tmp_path / "CampusLife"
    name = f"CampusLife Hub test {uuid.uuid4()}"
    hub(root, "init")
    autostart.register(LogonTask(sys.executable, ("-c", "pass"), str(root), autostart.this_user()), name)
    try:
        assert hub(root, "autostart", "register", "--name", name) == 1
        assert "is not replaced" in capsys.readouterr().err
        [task] = [task for task in autostart.registered_tasks() if task.name == name]
        assert (list(task.arguments), task.hub_arguments()) == (["-c", "pass"], None)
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
