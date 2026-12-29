"""The tailscale command: where it is, and what it says to a question, bounded in time.

It is run by its whole path only. That is the first folder on PATH that has it, relative ones left out, as Windows would
otherwise look in the working directory first; or else the place the official Windows installer uses: a Hub that was running
when Tailscale was installed still has the PATH of before (https://tailscale.com/docs/install/windows/msi, INSTALLDIR).
isolate runs it, so it has no console window, and neither it nor what a shim in its place started outlives the call.
"""

from __future__ import annotations

import os
import re
import sys
from collections.abc import Callable, Sequence
from pathlib import Path
from urllib.parse import urlsplit

from . import isolate

PROGRAM = "tailscale.exe" if sys.platform == "win32" else "tailscale"
ANSWER_S = 15.0
MEM_BYTES = 4 << 30
"""The program is written in Go, which reserves far more addresses than memory, and where the bound is on addresses it
needs them."""
LINK_HOSTS = frozenset({"login.tailscale.com", "console.tailscale.com"})
"""Where Tailscale has a person sign in or switch a feature on: the first is what its programs print, the second where
its admin console is."""
_LINK = re.compile(r"https://\S+(?=\s)")


class TailscaleUnavailable(Exception):
    """The tailscale command is missing, failed, or answered something other than it does."""


class NotInstalled(TailscaleUnavailable):
    pass


class DidNotAnswer(TailscaleUnavailable):
    pass


class Failed(TailscaleUnavailable):
    def __init__(self, asked: str, said: str):
        super().__init__(f"{asked} failed: {said}")
        self.said = said


class OddAnswer(TailscaleUnavailable):
    pass


def _installed() -> list[Path]:
    """Where it is when PATH does not say."""
    return [Path(os.environ.get("ProgramFiles") or r"C:\Program Files", "Tailscale", PROGRAM)] if sys.platform == "win32" else []


def find() -> Path | None:
    folders = [Path(entry.strip('"')) for entry in os.environ.get("PATH", "").split(os.pathsep)]
    for program in [*(folder / PROGRAM for folder in folders), *_installed()]:
        if program.is_absolute() and program.is_file() and os.access(program, os.X_OK):
            return program
    return None


async def ask(arguments: Sequence[str], *, timeout_s: float = ANSWER_S, enough: Callable[[str], bool] | None = None) -> str:
    """What tailscale prints for the arguments, TailscaleUnavailable when it does not. Once enough says that what it
    printed is all that is wanted, it is ended and that comes back."""
    asked = f"tailscale {' '.join(arguments)}"
    program = find()
    if program is None:
        raise NotInstalled("no tailscale command on PATH or where its installer puts it; install Tailscale and sign in to the tailnet")
    stop = None if enough is None else lambda printed: enough(_text(printed))
    try:
        ran = await isolate.run(
            [str(program), *arguments], stdin=None, timeout_s=timeout_s, mem_bytes=MEM_BYTES, cwd=program.parent, enough=stop,
        )
    except (OSError, RuntimeError) as error:
        raise Failed(asked, str(error)) from None
    printed = _text(ran.stdout)
    if enough is not None and enough(printed):
        return printed
    if ran.timed_out:
        raise DidNotAnswer(f"{asked} did not answer within {timeout_s:.0f} seconds")
    if ran.exit_code != 0:
        raise Failed(asked, _text(ran.stderr_tail).strip() or printed.strip() or f"exit status {ran.exit_code}")
    return printed


def _text(printed: bytes) -> str:
    return printed.decode("utf-8", "replace")


def tailscale_link(said: str) -> str | None:
    """The first https link to a Tailscale host in what tailscale said, whole: something follows it. None for no such link."""
    return next((link for link in _LINK.findall(said) if is_tailscale_link(link)), None)


def is_tailscale_link(link: str) -> bool:
    try:
        parts = urlsplit(link)
        return parts.scheme == "https" and parts.netloc in LINK_HOSTS
    except ValueError:
        return False
