"""Whether a Hub of a data root still runs, itself or a program it started (`stop --wait`, #286 decision 5).

hub.lock says who may write the data root: a Hub takes it only after asking its tools their version, and lets it go
before its process ends. Until the process and every program it started have ended, Windows keeps the files they run from,
so whoever deletes the program's folder waits for this instead. It speaks of the Hub only: an `open` that waits for a Hub or
shows its window runs from that folder too, and so may what a Hub that died left. serve joins as it starts and never leaves:
- on Windows a Job Object named after the data root, which every program the Hub starts is in as well (isolate's own jobs
  nest in it);
- elsewhere, where the Hub runs only under test, a shared lock on the data root's directory, which ends with the process
  and says nothing of the programs it started.
"""

from __future__ import annotations

import os
import sys
from pathlib import Path
from typing import Self

_joined: list[int] = []
"""What this process joined, held until it ends."""

if sys.platform == "win32":
    import ctypes
    import hashlib
    from ctypes import wintypes

    _kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    _MAX_PROCESSES = 4096

    class _ProcessIds(ctypes.Structure):
        _fields_ = [("assigned", wintypes.DWORD), ("listed", wintypes.DWORD), ("ids", ctypes.c_size_t * _MAX_PROCESSES)]

    for _name, _restype, _argtypes in (
        ("CreateJobObjectW", wintypes.HANDLE, (ctypes.c_void_p, wintypes.LPCWSTR)),
        ("OpenJobObjectW", wintypes.HANDLE, (wintypes.DWORD, wintypes.BOOL, wintypes.LPCWSTR)),
        ("AssignProcessToJobObject", wintypes.BOOL, (wintypes.HANDLE, wintypes.HANDLE)),
        ("GetCurrentProcess", wintypes.HANDLE, ()),
        ("QueryInformationJobObject", wintypes.BOOL, (wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD, ctypes.c_void_p)),
        ("OpenProcess", wintypes.HANDLE, (wintypes.DWORD, wintypes.BOOL, wintypes.DWORD)),
        ("WaitForSingleObject", wintypes.DWORD, (wintypes.HANDLE, wintypes.DWORD)),
        ("CloseHandle", wintypes.BOOL, (wintypes.HANDLE,)),
    ):
        _function = getattr(_kernel32, _name)
        _function.restype, _function.argtypes = _restype, _argtypes

    _JOB_OBJECT_QUERY = 0x0004
    _JOB_OBJECT_BASIC_PROCESS_ID_LIST = 3
    _SYNCHRONIZE = 0x00100000
    _WAIT_OBJECT_0 = 0
    _ERROR_FILE_NOT_FOUND = 2

    def _job_name(root: Path) -> str:
        """Global, as hub.lock is: a Hub started in another session of this user is found too."""
        return "Global\\CampusLife Hub " + hashlib.sha256(os.path.normcase(str(root)).encode("utf-8", "surrogatepass")).hexdigest()

    def join(root: Path) -> None:
        job = _kernel32.CreateJobObjectW(None, _job_name(root))
        if not job or not _kernel32.AssignProcessToJobObject(job, _kernel32.GetCurrentProcess()):
            raise ctypes.WinError(ctypes.get_last_error())
        _joined.append(job)

    class Watch:
        """The processes of the Hub of root. Each one seen is held by a handle until it has ended whole: the job counts
        a process out before Windows lets go of the files it ran from. The job loses its name with the last handle to it,
        so a Watch first looked at after the Hub ended sees nothing; isolate's jobs end the Hub's programs with it."""

        def __init__(self, root: Path) -> None:
            self._name = _job_name(root)
            self._job: int | None = None
            self._processes: dict[int, int] = {}

        def ended(self) -> bool:
            listed = self._listed()
            for pid in listed:
                if pid not in self._processes and (process := _kernel32.OpenProcess(_SYNCHRONIZE, False, pid)):
                    self._processes[pid] = process
            for pid, process in list(self._processes.items()):
                if _kernel32.WaitForSingleObject(process, 0) == _WAIT_OBJECT_0:
                    _kernel32.CloseHandle(self._processes.pop(pid))
            return not listed and not self._processes

        def _listed(self) -> list[int]:
            if self._job is None:
                self._job = _kernel32.OpenJobObjectW(_JOB_OBJECT_QUERY, False, self._name)
                if self._job is None:
                    if ctypes.get_last_error() != _ERROR_FILE_NOT_FOUND:
                        raise ctypes.WinError(ctypes.get_last_error())
                    return []
            found = _ProcessIds()
            if not _kernel32.QueryInformationJobObject(self._job, _JOB_OBJECT_BASIC_PROCESS_ID_LIST, ctypes.byref(found), ctypes.sizeof(found), None):
                raise ctypes.WinError(ctypes.get_last_error())
            return list(found.ids[: found.listed])

        def close(self) -> None:
            for handle in (*self._processes.values(), *([self._job] if self._job else [])):
                _kernel32.CloseHandle(handle)
            self._processes, self._job = {}, None

        def __enter__(self) -> Self:
            return self

        def __exit__(self, *exc_info: object) -> None:
            self.close()

else:
    import fcntl

    def join(root: Path) -> None:
        fd = os.open(root, os.O_RDONLY)
        fcntl.flock(fd, fcntl.LOCK_SH)
        _joined.append(fd)

    class Watch:
        """The Hub of root, by its shared lock on the directory."""

        def __init__(self, root: Path) -> None:
            self._root = root

        def ended(self) -> bool:
            try:
                fd = os.open(self._root, os.O_RDONLY)
            except FileNotFoundError:
                return True
            try:
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            except BlockingIOError:
                return False
            finally:
                os.close(fd)
            return True

        def close(self) -> None:
            """Nothing is held between two looks."""

        def __enter__(self) -> Self:
            return self

        def __exit__(self, *exc_info: object) -> None:
            self.close()
