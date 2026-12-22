"""What a layer's strokes_blob holds (#17), looked at once where it enters the Hub.

A device made the file, and it may be up to MAX_BYTES of anything. A small one is read here (strokes_file), in a thread. A
larger one is read by a child under a memory bound, because the parser builds an array whole and holds the interpreter's
lock while it does: in a thread of the Hub that would stop the event loop.
"""

from __future__ import annotations

import asyncio
import enum
import os
import sys

from . import isolate
from .blobs import BlobStore
from .extract.running import WINDOWS_ENV
from .strokes_file import Ink, Said, read

MAX_BYTES = 32 * 1024 * 1024
"""HARNESS "strokes.v1의 좌표와 점": the bound the schema cannot say."""
INLINE_BYTES = 1024 * 1024
"""The largest file read in the Hub. The worst of the hostile files tried held the event loop 24 ms (local, synthetic)."""
READ_BYTES = 768 * 1024 * 1024
"""The memory of a child. Files of MAX_BYTES full of points needed at most 228 MiB, and 504 with each point an array, as a
later version may write them (local, synthetic)."""
READ_SECONDS = 60.0
"""The worst file takes some 4 s (local, synthetic); past this the Hub is what is slow."""


class NoInk(enum.Enum):
    """Why a strokes_blob says nothing of its ink."""

    ABSENT = "absent"
    """The Hub does not hold the Blob."""
    UNREADABLE = "unreadable"
    """It holds it, and it is larger than MAX_BYTES, no strokes, or needs more than READ_BYTES to read."""


class ReadFailed(Exception):
    """The child ended without an answer. That says nothing of the file, so the Mutation gets no result to remember."""


_SAID = {Said.INK: Ink(True), Said.NO_INK: Ink(False), Said.UNREADABLE: NoInk.UNREADABLE, Said.ABSENT: NoInk.ABSENT}


async def _read_in_child(blobs: BlobStore, sha256: str) -> Ink | NoInk:
    ran = await isolate.run(
        [sys.executable, "-I", "-m", "campuslife_hub.strokes_file", str(blobs.path_of(sha256))], stdin=None, timeout_s=READ_SECONDS,
        mem_bytes=READ_BYTES, stdout_max_bytes=1024, env={name: os.environ[name] for name in WINDOWS_ENV if name in os.environ},
    )
    if ran.mem_exceeded:
        return NoInk.UNREADABLE
    try:
        if ran.timed_out or ran.exit_code != 0:
            raise ValueError("no answer")
        said = Said(ran.stdout.decode("ascii").strip())
        if said is not Said.OUT_OF_MEMORY:
            return _SAID[said]
        if not isolate.TELLS_MEM_EXCEEDED:
            return NoInk.UNREADABLE
        raise ReadFailed(f"the reader of strokes {sha256} got no more memory below its own limit of {READ_BYTES} bytes")
    except ValueError as error:
        ended = f"ran past {READ_SECONDS} s" if ran.timed_out else f"exited {ran.exit_code}: {ran.stderr_tail.decode('utf-8', 'replace')[-500:]}"
        raise ReadFailed(f"the reader of strokes {sha256} {ended}") from error


async def look(blobs: BlobStore, sha256: str) -> Ink | NoInk:
    """What the Blob holds. A Blob's bytes never change, so the answer stands for as long as the Hub holds it."""
    opened = await blobs.open_blob(sha256)
    if opened is None:
        return NoInk.ABSENT
    stored, handle = opened
    with handle:
        if stored.size > MAX_BYTES:
            return NoInk.UNREADABLE
        if stored.size > INLINE_BYTES:
            return await _read_in_child(blobs, sha256)
        return await asyncio.to_thread(lambda: read(handle.read())) or NoInk.UNREADABLE
