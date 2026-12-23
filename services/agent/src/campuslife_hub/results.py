"""How a job keeps what it made: the one place that stores a result and records it (#245).

A result is stored before a row names it. A purge of what it was made of, or a Cancel, can come between the two and refuse
the record (artifacts.record), or the record itself finds that another job was first; then nothing the job made may stay
on disk (U2). BlobStore.result sees to it, for a Hub that dies between the two as well.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from pathlib import Path
from typing import TYPE_CHECKING

from .db import Tx

if TYPE_CHECKING:
    from .job_runner import JobContext


async def keep[T](context: JobContext, made: bytes | Path, record: Callable[[Tx, str], T]) -> T:
    """Store what a job made and have record, given the transaction and the stored Blob, name it there; what record returns
    or raises. A Blob it leaves unnamed goes at once, unless something else names it or an app was told that it is here.
    A handler cancelled meanwhile, as a purge and a Cancel cancel one, ends only after that."""

    async def kept() -> T:
        async with context.blobs.result(made) as stored:
            return await context.db.write(lambda tx: record(tx, stored.sha256))

    task = asyncio.create_task(kept())
    try:
        return await asyncio.shield(task)
    except asyncio.CancelledError:
        await asyncio.wait({task})
        if not task.cancelled():
            task.exception()
        raise
