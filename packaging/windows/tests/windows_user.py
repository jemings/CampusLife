"""A standard Windows user made for the tests, and programs run as that user with that user's profile. Needs an
administrator, as a GitHub runner is."""

from __future__ import annotations

import ctypes
import os
import secrets
import subprocess
import threading
import time
import uuid
from ctypes import wintypes
from dataclasses import dataclass
from pathlib import Path

LOGON_WITH_PROFILE = 1
CREATE_NO_WINDOW, CREATE_UNICODE_ENVIRONMENT = 0x08000000, 0x00000400


class _StartupInfo(ctypes.Structure):
    _fields_ = [
        ("cb", wintypes.DWORD), ("reserved", wintypes.LPWSTR), ("desktop", wintypes.LPWSTR), ("title", wintypes.LPWSTR),
        *[(name, wintypes.DWORD) for name in ("x", "y", "x_size", "y_size", "x_chars", "y_chars", "fill", "flags")],
        ("show_window", wintypes.WORD), ("cb_reserved2", wintypes.WORD), ("reserved2", ctypes.c_void_p),
        ("stdin", wintypes.HANDLE), ("stdout", wintypes.HANDLE), ("stderr", wintypes.HANDLE),
    ]


class _ProcessInformation(ctypes.Structure):
    _fields_ = [("process", wintypes.HANDLE), ("thread", wintypes.HANDLE), ("pid", wintypes.DWORD), ("tid", wintypes.DWORD)]


def powershell(script: str, **env: str) -> str:
    """script in Windows PowerShell, which finds none of its modules by the PSModulePath of a newer one it was started from."""
    finished = subprocess.run(
        ["powershell", "-NoProfile", "-NonInteractive", "-Command", f"$ErrorActionPreference = 'Stop'; [Console]::OutputEncoding = [Text.Encoding]::UTF8; {script}"],
        capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=300,
        env={**{name: value for name, value in os.environ.items() if name.upper() != "PSMODULEPATH"}, **env},
    )
    assert finished.returncode == 0, finished.stderr
    return finished.stdout.strip()


@dataclass(frozen=True)
class Finished:
    code: int
    said: str


class Started:
    def __init__(self, handle: int, pid: int, said: Path) -> None:
        self._handle, self.pid, self._said = handle, pid, said

    def wait(self, timeout_s: float = 600) -> Finished:
        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.WaitForSingleObject.argtypes = (wintypes.HANDLE, wintypes.DWORD)
        assert kernel32.WaitForSingleObject(self._handle, int(timeout_s * 1000)) == 0, f"program {self.pid} did not end within {timeout_s} s"
        code = wintypes.DWORD()
        kernel32.GetExitCodeProcess(wintypes.HANDLE(self._handle), ctypes.byref(code))
        return Finished(code.value, self._said.read_text(encoding="utf-8", errors="replace"))


class WindowsUser:
    def __init__(self, name: str) -> None:
        self.name, self._password = name, f"aA1!{secrets.token_urlsafe(16)}"
        powershell(
            f"New-LocalUser -Name '{name}' -Password (ConvertTo-SecureString $env:NEW_PASSWORD -AsPlainText -Force) -PasswordNeverExpires | Out-Null;"
            f" Add-LocalGroupMember -SID S-1-5-32-545 -Member '{name}'",
            NEW_PASSWORD=self._password,
        )
        self.shared = Path(r"C:\Users\Public") / f"설치 시험 {uuid.uuid4().hex[:8]}"
        self.shared.mkdir()
        powershell(f"icacls '{self.shared}' /grant '{name}:(OI)(CI)F' | Out-Null")
        self.profile = Path(self.run("cmd", "/c", "echo %USERPROFILE%").said.strip())

    def start(self, *command: object, cwd: Path | None = None, heard: bool = True) -> Started:
        """command in a batch file, as CreateProcessWithLogonW takes 1024 characters. Unless it is heard it has nowhere to
        write to, like a program of the Start menu."""
        name = self.shared / uuid.uuid4().hex
        said, batch = name.with_suffix(".txt"), name.with_suffix(".cmd")
        said.touch()
        line = subprocess.list2cmdline([str(part) for part in command])
        batch.write_text(f'@chcp 65001 >nul\n@{line} > "{said}" 2>&1\n@exit /b %errorlevel%\n', encoding="utf-8")
        shell = ctypes.create_unicode_buffer(f'cmd.exe /d /s /c ""{batch}""' if heard else line)
        startup, started = _StartupInfo(), _ProcessInformation()
        startup.cb = ctypes.sizeof(startup)
        advapi32 = ctypes.WinDLL("advapi32", use_last_error=True)
        if not advapi32.CreateProcessWithLogonW(
            ctypes.c_wchar_p(self.name), ctypes.c_wchar_p("."), ctypes.c_wchar_p(self._password), LOGON_WITH_PROFILE, None, shell,
            CREATE_NO_WINDOW | CREATE_UNICODE_ENVIRONMENT, None, ctypes.c_wchar_p(str(cwd or self.shared)), ctypes.byref(startup), ctypes.byref(started),
        ):
            raise ctypes.WinError(ctypes.get_last_error())
        return Started(started.process, started.pid, said)

    def run(self, *command: object, timeout_s: float = 600, cwd: Path | None = None) -> Finished:
        return self.start(*command, cwd=cwd).wait(timeout_s)

    def may_only_wait_for(self, pid: int) -> None:
        """Leaves this user the rights on a program of theirs that they would have on one run as an administrator."""
        sid = powershell(f"(Get-LocalUser '{self.name}').SID.Value")
        synchronize_and_query_limited, write_dac, dacl = 0x00101000, 0x00040000, 4
        kernel32, advapi32 = ctypes.WinDLL("kernel32", use_last_error=True), ctypes.WinDLL("advapi32", use_last_error=True)
        kernel32.OpenProcess.restype = wintypes.HANDLE
        descriptor, program = ctypes.c_void_p(), wintypes.HANDLE(kernel32.OpenProcess(write_dac, False, pid))
        rules = f"D:P(A;;{synchronize_and_query_limited:#x};;;{sid})(A;;GA;;;SY)(A;;GA;;;BA)"
        if not (
            program
            and advapi32.ConvertStringSecurityDescriptorToSecurityDescriptorW(ctypes.c_wchar_p(rules), 1, ctypes.byref(descriptor), None)
            and advapi32.SetKernelObjectSecurity(program, dacl, descriptor)
        ):
            raise ctypes.WinError(ctypes.get_last_error())
        kernel32.LocalFree(descriptor)
        kernel32.CloseHandle(program)

    def powershell(self, script: str) -> str:
        """script as this user, in a file, as a command line spoils its quotes."""
        path = self.shared / f"{uuid.uuid4().hex}.ps1"
        path.write_text(f"$ErrorActionPreference = 'Stop'; [Console]::OutputEncoding = [Text.Encoding]::UTF8\n{script}\n", encoding="utf-8-sig")
        finished = self.run("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", path)
        assert finished.code == 0, finished.said
        return finished.said.strip()


def programs_from(folder: Path) -> dict[int, str]:
    """The command line of each program that runs from the folder, by its pid."""
    listed = powershell(
        "Get-CimInstance Win32_Process | Where-Object { $_.ExecutablePath } | ForEach-Object { \"$($_.ProcessId)`t$($_.ExecutablePath)`t$($_.CommandLine)\" }"
    )
    found = {}
    for line in listed.splitlines():
        pid, path, command = line.split("\t", 2)
        if Path(path).is_relative_to(folder):
            found[int(pid)] = command
    return found


class ConsoleWindows:
    """The title of each console window that is on the screen at any time within it and was not before."""

    CLASSES = ("ConsoleWindowClass", "CASCADIA_HOSTING_WINDOW_CLASS")

    def __enter__(self) -> list[str]:
        self._before, self._found, self._over, self._failed = self._now(), {}, threading.Event(), None
        self.titles: list[str] = []
        self._thread = threading.Thread(target=self._look)
        self._thread.start()
        return self.titles

    def __exit__(self, *exc_info: object) -> None:
        self._over.set()
        self._thread.join()
        if self._failed is not None:
            raise self._failed

    def _look(self) -> None:
        try:
            while not self._over.wait(0.01):
                for window, title in self._now().items():
                    if window not in self._before and window not in self._found:
                        self._found[window] = title
                        self.titles.append(title)
        except Exception as error:
            self._failed = error

    def _now(self) -> dict[int, str]:
        user32, found = ctypes.WinDLL("user32"), {}
        text = ctypes.create_unicode_buffer(300)

        def look(window: int, _: int) -> bool:
            user32.GetClassNameW(wintypes.HWND(window), text, len(text))
            if text.value in self.CLASSES and user32.IsWindowVisible(wintypes.HWND(window)):
                user32.GetWindowTextW(wintypes.HWND(window), text, len(text))
                found[window] = text.value
            return True

        user32.EnumWindows(ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)(look), 0)
        return found


def until(what, within_s: float = 60):
    deadline = time.monotonic() + within_s
    while not (found := what()):
        assert time.monotonic() < deadline, f"not within {within_s} s"
        time.sleep(0.2)
    return found
