"""Replacing and removing files that last, past what Windows and its scanners hold open for a moment."""

from __future__ import annotations

import os
import sys
import tempfile
import time
from collections.abc import Callable
from pathlib import Path

LOCK_RETRY_ATTEMPTS = 8
LOCK_RETRY_FIRST_DELAY_S = 0.05
# ERROR_ACCESS_DENIED and ERROR_SHARING_VIOLATION: what Windows reports while
# Defender or the indexer holds a file open for a moment.
TRANSIENT_WINERRORS = frozenset({5, 32})


def is_sharing_violation(error: OSError) -> bool:
    return getattr(error, "winerror", None) in TRANSIENT_WINERRORS


def with_lock_retry[T](
    fn: Callable[[], T],
    *,
    attempts: int = LOCK_RETRY_ATTEMPTS,
    sleep: Callable[[float], None] = time.sleep,
) -> T:
    for attempt in range(attempts):
        try:
            return fn()
        except OSError as error:
            if not is_sharing_violation(error) or attempt == attempts - 1:
                raise
            sleep(LOCK_RETRY_FIRST_DELAY_S * 2**attempt)
    raise AssertionError("unreachable: the last attempt returns or raises")


def fsync_directory(path: Path) -> None:
    if sys.platform == "win32":
        return
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def replace_whole(path: Path, written: bytes) -> None:
    """Put written at path whole or, when that fails, leave what is there."""
    fd, staged = tempfile.mkstemp(prefix=f"{path.name}.", suffix=".new", dir=path.parent)
    try:
        with open(fd, "wb") as file:
            file.write(written)
            file.flush()
            os.fsync(file.fileno())
        with_lock_retry(lambda: os.replace(staged, path))
    except BaseException:
        os.unlink(staged)
        raise
    fsync_directory(path.parent)
