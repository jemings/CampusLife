"""The tailscale command: where it is, and what it says to a question, bounded in time.

It is run by its whole path only. That is the first folder on PATH that has it, relative ones left out, as Windows would
otherwise look in the working directory first; or else the place the official Windows installer uses: a Hub that was running
when Tailscale was installed still has the PATH of before (https://tailscale.com/docs/install/windows/msi, INSTALLDIR).
isolate runs it, so it has no console window, and neither it nor what a shim in its place started outlives the call.
"""

from __future__ import annotations

import asyncio
import os
import sys
from collections.abc import Callable, Sequence
from pathlib import Path
from urllib.parse import urlsplit

from . import isolate

PROGRAM = "tailscale.exe" if sys.platform == "win32" else "tailscale"
ANSWER_S = 15.0
ANSWER_BYTES = 256 << 10
"""The longest answer taken. `status --json` without the peers is a few KB, and a serve config about 100 bytes for each
thing served. What is longer is no answer of tailscale's, and reading it would hold the event loop."""
SAID_CHARS = 8 << 10
"""How much of what it printed is searched for a link while it runs, or kept as its reason for failing."""
MEM_BYTES = 4 << 30
"""The program is written in Go, which reserves far more addresses than memory, and where the bound is on addresses it
needs them."""
LINK_HOSTS = frozenset({"login.tailscale.com", "console.tailscale.com"})
"""Where Tailscale has a person sign in or switch a feature on: the first is what its programs print, the second where
its admin console is."""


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
        # Path.is_file raises for a folder this user may not look into; that is one without the program.
        if program.is_absolute() and os.path.isfile(program) and os.access(program, os.X_OK):
            return program
    return None


async def ask(arguments: Sequence[str], *, timeout_s: float = ANSWER_S, enough: Callable[[str], bool] | None = None) -> str:
    """What tailscale prints for the arguments, up to ANSWER_BYTES, TailscaleUnavailable when it does not. Once enough says
    that what it printed is all that is wanted, it is ended and that comes back; enough sees the first SAID_CHARS. Finding the
    program and running it have timeout_s each."""
    asked = f"tailscale {' '.join(arguments)}"
    try:
        # A folder on PATH may be on a share that is gone, which takes its time to say so.
        program = await asyncio.wait_for(asyncio.to_thread(find), timeout_s)
    except TimeoutError:
        raise DidNotAnswer(f"looking for the tailscale command in the folders on PATH took more than {timeout_s:.0f} seconds") from None
    if program is None:
        raise NotInstalled("no tailscale command on PATH or where its installer puts it; install Tailscale and sign in to the tailnet")
    stop = None if enough is None else lambda printed: enough(_text(printed[:SAID_CHARS]))
    try:
        ran = await isolate.run(
            [str(program), *arguments], stdin=None, timeout_s=timeout_s, mem_bytes=MEM_BYTES, stdout_max_bytes=ANSWER_BYTES,
            cwd=program.parent, enough=stop,
        )
    except (OSError, RuntimeError) as error:
        raise Failed(asked, str(error)) from None
    printed = _text(ran.stdout)
    if stop is not None and stop(ran.stdout):
        return printed
    if ran.timed_out:
        raise DidNotAnswer(f"{asked} did not answer within {timeout_s:.0f} seconds")
    if ran.stdout_exceeded:
        raise OddAnswer(f"{asked} printed more than {ANSWER_BYTES >> 10} KB")
    if ran.exit_code != 0:
        raise Failed(asked, _text(ran.stderr_tail).strip()[-SAID_CHARS:] or printed[-SAID_CHARS:].strip() or f"exit status {ran.exit_code}")
    return printed


def _text(printed: bytes) -> str:
    return printed.decode("utf-8", "replace")


def tailscale_link(said: str) -> str | None:
    """The first https link to a Tailscale host in what tailscale said, whole: something follows it. None for no such link."""
    words = said.split()
    if words and not said[-1].isspace():
        words.pop()
    links = (word[word.index("https://"):] for word in words if "https://" in word)
    return next((link for link in links if is_tailscale_link(link)), None)


def is_tailscale_link(link: str) -> bool:
    try:
        parts = urlsplit(link)
        return parts.scheme == "https" and parts.netloc in LINK_HOSTS
    except ValueError:
        return False
