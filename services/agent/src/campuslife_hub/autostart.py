"""Starting the Hub at logon (D16, E21, D44): a Task Scheduler task that serves one data root.

The task runs `pythonw -I -m campuslife_hub.cli --root R serve` with the pythonw beside the python that registers it,
so the Hub has no console window, and its output goes to logs/hub.log. What it serves with is in the data root
(serve_settings), not in the task; a task an older version registered holds its options, and may name the gui-script
`campuslife-hubw`, which stays for it. The task starts the Hub when this user logs on, never stops it for time or
battery, and ignores a second start while it runs. Until the user logs on after a reboot there is no Hub (D16);
reminders do not need it (D19).

A Microsoft Store Python (installed under WindowsApps) redirects writes under %LOCALAPPDATA%, the
default data root, into its own package folder, so the Hub refuses to run on it.
"""

from __future__ import annotations

import base64
import ctypes
import getpass
import os
import re
import subprocess
import sys
import tempfile
import xml.etree.ElementTree as ET
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path, PureWindowsPath

from .db import StartupRefused

TASK_NAME = "CampusLife Hub"
ENTRY = ("-I", "-m", "campuslife_hub.cli")
"""The CLI as python runs it; the scripts beside python hold the absolute path of the folder they were installed in."""
TASK_NAMESPACE = "http://schemas.microsoft.com/windows/2004/02/mit/task"
STORE_PYTHON_FOLDER = "windowsapps"


class AutostartFailed(Exception):
    pass


class NotOurTask(AutostartFailed):
    pass


@dataclass(frozen=True)
class LogonTask:
    launcher: str
    arguments: Sequence[str]
    working_directory: str
    user: str
    """Whose logon starts the task, and who it runs as: DOMAIN\\name or name."""
    switched_on: bool = True


def _element(parent: ET.Element, tag: str, text: str | None = None, **attributes: str) -> ET.Element:
    child = ET.SubElement(parent, tag, attributes)
    child.text = text
    return child


def task_xml(task: LogonTask, *, declared: bool = True) -> str:
    """The Task Scheduler task (schema 1.2) for task, declared as the UTF-16 write_task writes it in; undeclared, for
    text whose encoding is not known here, such as what a console shows or a shell redirects."""
    root = ET.Element("Task", {"version": "1.2", "xmlns": TASK_NAMESPACE})
    _element(_element(root, "RegistrationInfo"), "Description", "Starts the CampusLife Hub when you log on (campuslife-hub autostart).")
    trigger = _element(_element(root, "Triggers"), "LogonTrigger")
    _element(trigger, "Enabled", "true")
    _element(trigger, "UserId", task.user)
    principal = _element(_element(root, "Principals"), "Principal", id="Author")
    _element(principal, "UserId", task.user)
    _element(principal, "LogonType", "InteractiveToken")
    _element(principal, "RunLevel", "LeastPrivilege")
    settings = _element(root, "Settings")
    _element(settings, "MultipleInstancesPolicy", "IgnoreNew")
    _element(settings, "DisallowStartIfOnBatteries", "false")
    _element(settings, "StopIfGoingOnBatteries", "false")
    _element(settings, "AllowStartOnDemand", "true")
    _element(settings, "Enabled", "true" if task.switched_on else "false")
    _element(settings, "ExecutionTimeLimit", "PT0S")
    run = _element(_element(root, "Actions", Context="Author"), "Exec")
    _element(run, "Command", task.launcher)
    _element(run, "Arguments", subprocess.list2cmdline(task.arguments))
    _element(run, "WorkingDirectory", task.working_directory)
    ET.indent(root)
    document = ET.tostring(root, encoding="unicode") + "\n"
    return '<?xml version="1.0" encoding="UTF-16"?>\n' + document if declared else document


def write_task(path: Path, task: LogonTask) -> None:
    """The file Task Scheduler reads: little-endian UTF-16 after its byte order mark, with the LF line ends task_xml
    has, so the same task gives the same bytes on every platform, untranslated by text mode."""
    path.write_bytes(b"\xff\xfe" + task_xml(task).encode("utf-16-le"))


def launcher() -> Path:
    """The python that serves without a console window: on Windows the pythonw beside the python running this."""
    running = Path(sys.executable)
    return running.with_name("pythonw.exe") if sys.platform == "win32" else running


def serving(root: Path) -> tuple[str, ...]:
    """The arguments with which launcher() serves root."""
    return (*ENTRY, "--root", str(root), "serve")


def command_line(root: Path, *arguments: str) -> str:
    """The CLI for root as a person types it at a prompt, also where no `campuslife-hub` is on the path."""
    running = Path(sys.executable)
    console = running.with_name("python.exe") if sys.platform == "win32" else running
    return subprocess.list2cmdline([str(console), *ENTRY, "--root", str(root), *arguments])


def this_user(env: Mapping[str, str] | None = None) -> str:
    env = os.environ if env is None else env
    name = env.get("USERNAME") or getpass.getuser()
    return f"{env['USERDOMAIN']}\\{name}" if env.get("USERDOMAIN") else name


def logon_task(root: Path, *, switched_on: bool = True) -> LogonTask:
    """The task that serves root with the python that runs this, at the logon of whoever runs it."""
    return LogonTask(str(launcher()), serving(root), str(root), this_user(), switched_on)


def store_python(paths: Iterable[str]) -> str | None:
    """The first of paths inside a WindowsApps folder, where the Microsoft Store installs Python and its aliases."""
    for path in paths:
        if any(part.lower() == STORE_PYTHON_FOLDER for part in PureWindowsPath(path).parts):
            return path
    return None


def refuse_store_python() -> None:
    running = [sys.executable, getattr(sys, "_base_executable", ""), sys.base_prefix]
    found = store_python(path for path in running if path)
    if found is not None:
        raise StartupRefused([
            f"{found} is a Microsoft Store Python, which redirects what the Hub writes under %LOCALAPPDATA% into its own"
            " package folder; install Python 3.12 with `uv python install 3.12` or from python.org and run `uv sync --frozen` again"
        ])


NO_WINDOW = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0

_READ_TASKS = """
$ErrorActionPreference = 'Stop'
function Encoded($text) { [Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($text)) }
$service = New-Object -ComObject Schedule.Service
$service.Connect()
$hidden = 1
foreach ($task in $service.GetFolder('\').GetTasks($hidden)) {
    try { $name = $task.Name; $xml = $task.Xml } catch { continue }
    if ($name -and $xml) { "$(Encoded $name) $(Encoded $xml)" }
}
"""
"""Prints the name and the XML of each task in the root folder this user may read, in base64: schtasks /Query prints them
in the console's code page, which loses the letters of a path that page does not have."""
READ_TIMEOUT_S = 60.0
SCHTASKS = ("schtasks",)
SCHTASKS_TIMEOUT_S = 60.0
"""As long as for reading. A whole setup takes half a minute where Task Scheduler works, and nobody can cancel it while it waits."""


def require_windows() -> None:
    if sys.platform != "win32":
        raise AutostartFailed("Task Scheduler is on Windows only; `campuslife-hub autostart xml` prints the task")


def _schtasks(*arguments: str) -> None:
    try:
        finished = subprocess.run(
            [*SCHTASKS, *arguments], capture_output=True, text=True, errors="replace", timeout=SCHTASKS_TIMEOUT_S, creationflags=NO_WINDOW,
        )
    except subprocess.TimeoutExpired:
        raise AutostartFailed(f"schtasks {arguments[0]} did not answer within {SCHTASKS_TIMEOUT_S:.0f} s") from None
    if finished.returncode != 0:
        said = (finished.stderr or finished.stdout).strip()
        raise AutostartFailed(f"schtasks {arguments[0]} failed: {said}")


def require_launcher(task: LogonTask) -> None:
    if not Path(task.launcher).is_file():
        raise AutostartFailed(f"no {task.launcher} beside the python that runs this; the task needs a Python installation that has it")


def register(task: LogonTask, name: str = TASK_NAME) -> None:
    """Add the task under name, replacing a task of that name."""
    require_windows()
    require_launcher(task)
    with tempfile.TemporaryDirectory() as folder:
        written = Path(folder) / "task.xml"
        write_task(written, task)
        _schtasks("/Create", "/TN", name, "/XML", str(written), "/F")


def unregister(name: str = TASK_NAME) -> None:
    require_windows()
    _schtasks("/Delete", "/TN", name, "/F")


def _expanded(text: str) -> str:
    import winreg

    return winreg.ExpandEnvironmentStrings(text)


def _split(command_line: str) -> list[str]:
    """The arguments a Windows program started with command_line after its name is given."""
    count = ctypes.c_int()
    split = ctypes.WinDLL("shell32", use_last_error=True).CommandLineToArgvW
    split.restype, split.argtypes = ctypes.POINTER(ctypes.c_wchar_p), (ctypes.c_wchar_p, ctypes.POINTER(ctypes.c_int))
    found = split(f"program {command_line}", ctypes.byref(count))
    if not found:
        raise ctypes.WinError(ctypes.get_last_error())
    try:
        return found[1:count.value]
    finally:
        free = ctypes.WinDLL("kernel32").LocalFree
        free.restype, free.argtypes = ctypes.c_void_p, (ctypes.c_void_p,)
        free(ctypes.cast(found, ctypes.c_void_p))


_SCRIPT = re.compile(r"campuslife-hubw?(\.exe)?", re.IGNORECASE)
_PYTHON = re.compile(r"(pyw?|pythonw?[\d.]*?)(\.exe)?", re.IGNORECASE)


@dataclass(frozen=True)
class RegisteredTask:
    """One program a task in Task Scheduler runs."""

    name: str
    command: str
    arguments: Sequence[str]
    working_directory: str
    switched_on: bool = True
    """Whether Task Scheduler starts it by itself: the task is on, and so is a trigger of it."""

    def hub_arguments(self) -> Sequence[str] | None:
        """What it gives the CLI of the Hub; None when it runs another program."""
        program = PureWindowsPath(self.command.strip('"')).name
        if _SCRIPT.fullmatch(program):
            return self.arguments
        if not _PYTHON.fullmatch(program):
            return None
        rest = list(self.arguments)
        while rest and rest[0].startswith("-") and rest[0] not in ("-m", "-c", "-"):
            del rest[: 2 if rest[0] in ("-X", "-W") else 1]
        return rest[2:] if rest[:2] == list(ENTRY[-2:]) else None


def running(command_line: str) -> RegisteredTask:
    """A program that runs, by its command line, as the task that would run it. Where it was started is not known."""
    program, *arguments = _split(command_line)
    return RegisteredTask("", program, arguments, "")


def registered_tasks() -> list[RegisteredTask]:
    """What the tasks in Task Scheduler's root folder run, those this user may not read left out; none off Windows.
    AutostartFailed when Task Scheduler cannot be asked."""
    if sys.platform != "win32":
        return []
    try:
        finished = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", _READ_TASKS], capture_output=True, text=True, errors="replace",
            timeout=READ_TIMEOUT_S, creationflags=NO_WINDOW,
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise AutostartFailed(f"PowerShell did not list the tasks: {error}") from None
    if finished.returncode != 0:
        raise AutostartFailed(f"PowerShell did not list the tasks: {finished.stderr.strip() or f'it exited {finished.returncode}'}")
    try:
        listed = [[base64.b64decode(part, validate=True).decode("utf-8") for part in line.split()] for line in finished.stdout.splitlines()]
        return [run for name, xml in listed for run in _runs(name, xml)]
    except ValueError:
        raise AutostartFailed("PowerShell answered with something other than the tasks") from None


def _runs(name: str, xml: str) -> list[RegisteredTask]:
    try:
        task = ET.fromstring(xml)
    except ET.ParseError:
        return []
    of = f"{{{TASK_NAMESPACE}}}"
    switched_on = _is_on(task.find(f"{of}Settings")) and any(_is_on(trigger) for trigger in task.findall(f"{of}Triggers/*"))
    runs = []
    for action in task.findall(f"{of}Actions/{of}Exec"):
        # Task Scheduler puts the values of environment variables in all three.
        command, arguments, directory = (
            _expanded(action.findtext(f"{of}{part}") or "") for part in ("Command", "Arguments", "WorkingDirectory")
        )
        runs.append(RegisteredTask(name, command, _split(arguments), directory or _expanded(r"%SystemRoot%\System32"), switched_on))
    return runs


def _is_on(part: ET.Element | None) -> bool:
    """Of a task's settings or one of its triggers; Task Scheduler leaves Enabled out where it is true."""
    said = None if part is None else part.findtext(f"{{{TASK_NAMESPACE}}}Enabled")
    return said is None or said.strip() not in ("false", "0")
