"""One copy of the database as it was before a migration (#286 decision 6): the way back to the version before, which
does not open a database a newer one migrated (D21 E3).

It is `database/campuslife-schema-<N>.sqlite3`, N the schema it holds, made through SQLite's Backup API only when a
migration is to run on a database that has a schema, and checked before the first migration runs. There is one at most: a
new one replaces the one before. A migration that fails part way leaves the database at a schema the version before does
not know either, so the copy made before it stays through every further try, until the migrations are done.

It holds everything the database did. So a purge removes it (core), and the Hub does KEPT_FOR after it was made, at a start
and in its maintenance; until then it still has an Item that left the trash since. No backup holds it, and fsck reads only
blobs/.
"""

from __future__ import annotations

import errno
import logging
import os
import re
import shutil
import sqlite3
from contextlib import closing
from datetime import datetime, timedelta
from pathlib import Path

from .files import fsync_directory, with_lock_retry

KEPT_FOR = timedelta(days=30)
UNDER_WAY = "migration-under-way"
"""An empty file beside the database from before the first migration to after the last one."""
PARTIAL = ".part"
_COPY = re.compile(r"campuslife-schema-(\d+)\.sqlite3")
_OURS = re.compile(_COPY.pattern + rf"({re.escape(PARTIAL)})?(-journal|-wal|-shm)?")

log = logging.getLogger(__name__)


class MigrationCopyFailed(Exception):
    """No copy could be made, so no migration ran."""


class NoRoomForCopy(MigrationCopyFailed):
    pass


class CopyDamaged(MigrationCopyFailed):
    """The copy, which SQLite made page by page, does not pass its check: nor would the database."""


def _held(directory: Path) -> list[Path]:
    """The copy and whatever an unfinished one left."""
    return [entry for entry in directory.iterdir() if _OURS.fullmatch(entry.name) and entry.is_file()] if directory.is_dir() else []


def _schema(path: Path) -> int | None:
    named = _COPY.fullmatch(path.name)
    return None if named is None else int(named[1])


def remove(database: Path) -> None:
    """Remove the copy beside database, and what an unfinished one left."""
    for path in _held(database.parent):
        with_lock_retry(lambda path=path: path.unlink(missing_ok=True))


def _remove_or_leave(path: Path) -> None:
    try:
        with_lock_retry(lambda: path.unlink(missing_ok=True))
    except OSError as error:
        log.warning("left %s, a copy of the database, for the next start: %s", path, error)


def remove_outlived(database: Path, now: datetime) -> None:
    """Remove a copy made more than KEPT_FOR ago, one a newer copy replaced and what an unfinished one left; one that
    cannot go now goes at a later time. Nothing goes while migrations are under way."""
    if database.with_name(UNDER_WAY).exists():
        return
    held = _held(database.parent)
    newest = max((schema for path in held if (schema := _schema(path)) is not None), default=None)
    for path in held:
        try:
            outlived = now.timestamp() - path.stat().st_mtime > KEPT_FOR.total_seconds()
        except FileNotFoundError:  # a purge took it meanwhile
            continue
        if outlived or _schema(path) is None or _schema(path) != newest:
            _remove_or_leave(path)


def before_migrating(conn: sqlite3.Connection, database: Path, schema: int) -> None:
    """Keep a copy of the database conn has open, at schema, before migrations run on it; MigrationCopyFailed, with the
    database as it was, when that cannot be done. A copy made before migrations that did not finish stays instead."""
    directory, under_way = database.parent, database.with_name(UNDER_WAY)
    if under_way.exists() and any((held := _schema(path)) is not None and held < schema for path in _held(directory)):
        return
    copy = directory / f"campuslife-schema-{schema}.sqlite3"
    partial = copy.with_name(copy.name + PARTIAL)
    try:
        for left in _held(directory):
            if _schema(left) is None:
                left.unlink()
        _copy(conn, partial, schema)
        with_lock_retry(lambda: os.replace(partial, copy))
        under_way.touch()
        fsync_directory(directory)
    except (OSError, sqlite3.Error, CopyDamaged) as error:
        for left in _held(directory):
            if _schema(left) is None:
                left.unlink(missing_ok=True)
        raise _not_migrated(error, conn, directory) from error
    for older in _held(directory):
        if older != copy:
            _remove_or_leave(older)


def after_migrating(database: Path) -> None:
    """The database is at the last schema: from now on the copy is that of a finished update."""
    database.with_name(UNDER_WAY).unlink(missing_ok=True)


def _not_migrated(error: Exception, conn: sqlite3.Connection, directory: Path) -> MigrationCopyFailed:
    unchanged = "the database was not migrated to this version and is as it was"
    if isinstance(error, CopyDamaged):
        return CopyDamaged(
            f"{unchanged}: the copy kept first does not pass its check ({error}), so the database itself is probably damaged. Go on with"
            " the version before, or restore a backup into a new data root"
        )
    needed, free = _size(conn), shutil.disk_usage(directory).free
    full = getattr(error, "errno", None) == errno.ENOSPC or getattr(error, "sqlite_errorcode", 0) & 0xFF == sqlite3.SQLITE_FULL
    if full or free < needed:
        return NoRoomForCopy(
            f"{unchanged}: there is no room for the copy kept first in {directory} ({error}). It takes {_mb(needed)} MB and the drive has"
            f" {_mb(free)} MB free; make room there and start again"
        )
    return MigrationCopyFailed(
        f"{unchanged}: the copy kept first could not be written in {directory} ({error}). See that this folder and what is in it can be"
        " written to, and start again"
    )


def _copy(conn: sqlite3.Connection, partial: Path, schema: int) -> None:
    with closing(sqlite3.connect(partial, isolation_level=None)) as copy:
        conn.backup(copy)
        copy.execute("PRAGMA journal_mode = DELETE")
        (copied,) = copy.execute("PRAGMA user_version").fetchone()
        (found,) = copy.execute("PRAGMA integrity_check(1)").fetchone()
    if copied != schema or found != "ok":
        raise CopyDamaged(found if found != "ok" else f"it holds schema {copied}, not {schema}")
    with open(partial, "rb+") as file:
        os.fsync(file.fileno())


def _size(conn: sqlite3.Connection) -> int:
    return conn.execute("PRAGMA page_count").fetchone()[0] * conn.execute("PRAGMA page_size").fetchone()[0]


def _mb(size: int) -> int:
    return -(-size // 1_000_000)
