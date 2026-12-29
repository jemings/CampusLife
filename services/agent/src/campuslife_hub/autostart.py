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


@dataclass(frozen=True)
class LogonTask:
    launcher: str
    arguments: Sequence[str]
    working_directory: str
    user: str
    """Whose logon starts the task, and who it runs as: DOMAIN\\name or name."""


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
    _element(settings, "Enabled", "true")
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


def this_user(env: Mapping[str, str] | None = None) -> str:
    env = os.environ if env is None else env
    name = env.get("USERNAME") or getpass.getuser()
    return f"{env['USERDOMAIN']}\\{name}" if env.get("USERDOMAIN") else name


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

_READ_TASK = """
$ErrorActionPreference = 'Stop'
try {
    $service = New-Object -ComObject Schedule.Service
    $service.Connect()
    $xml = $service.GetFolder('\\').GetTask($env:CAMPUSLIFE_TASK).Xml
} catch {
    $why = $_.Exception.GetBaseException()
    if (@(-2147024894, -2147024893) -contains $why.HResult) { 'none'; exit 0 }
    [Console]::Error.WriteLine($why.Message)
    exit 1
}
[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($xml))
"""
"""Prints the task's XML in base64, or none (file or path not found). schtasks /Query prints it in the console's code
page, which loses the letters of a path that page does not have."""
READ_TIMEOUT_S = 60.0


def require_windows() -> None:
    if sys.platform != "win32":
        raise AutostartFailed("Task Scheduler is on Windows only; `campuslife-hub autostart xml` prints the task")


def _schtasks(*arguments: str) -> None:
    finished = subprocess.run(["schtasks", *arguments], capture_output=True, text=True, errors="replace", creationflags=NO_WINDOW)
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


def _registered_xml(name: str) -> str | None:
    """The XML Task Scheduler keeps for the task of that name; None when there is none."""
    try:
        finished = subprocess.run(
            ["powershell", "-NoProfile", "-NonInteractive", "-Command", _READ_TASK], capture_output=True, text=True, errors="replace",
            timeout=READ_TIMEOUT_S, creationflags=NO_WINDOW, env={**os.environ, "CAMPUSLIFE_TASK": name},
        )
    except (OSError, subprocess.TimeoutExpired) as error:
        raise AutostartFailed(f"Task Scheduler could not be asked: {error}") from None
    printed = finished.stdout.strip()
    if finished.returncode != 0 or not printed:
        raise AutostartFailed(f"Task Scheduler did not give it: {finished.stderr.strip() or f'powershell exited {finished.returncode}'}")
    if printed == "none":
        return None
    try:
        return base64.b64decode(printed, validate=True).decode("utf-8")
    except ValueError:
        raise AutostartFailed("Task Scheduler answered with something other than the task") from None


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


def registered_arguments(name: str) -> list[str] | None:
    """The arguments the task of that name gives the CLI, ENTRY left out; None when there is no such task, as off
    Windows. AutostartFailed when the task is there and cannot be read."""
    if sys.platform != "win32":
        return None
    xml = _registered_xml(name)
    if xml is None:
        return None
    try:
        actions = ET.fromstring(xml).findall(f"{{{TASK_NAMESPACE}}}Actions/{{{TASK_NAMESPACE}}}Exec")
        [run] = actions
        arguments = _split(run.findtext(f"{{{TASK_NAMESPACE}}}Arguments") or "")
    except (ET.ParseError, ValueError, OSError) as error:
        raise AutostartFailed(f"it is not a task this command registered: {error}") from None
    return arguments[len(ENTRY):] if tuple(arguments[: len(ENTRY)]) == ENTRY else arguments
