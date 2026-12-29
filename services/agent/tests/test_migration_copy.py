"""The copy of the database kept before a migration (#286 decision 6)."""

import asyncio
import errno
import os
import sqlite3
import subprocess
import sys
from contextlib import closing
from datetime import UTC, datetime, timedelta
from types import SimpleNamespace

import pytest

from campuslife_hub import db as hub_db
from campuslife_hub import backup, fsck, migration_copy, purge
from campuslife_hub.cli import main
from campuslife_hub.core import open_core
from campuslife_hub.listing import list_captures
from campuslife_hub.migration_copy import KEPT_FOR, UNDER_WAY, remove_outlived
from campuslife_hub.migrations import MIGRATIONS, Migration, migrate

NOW = len(MIGRATIONS)
"""The schema of the version that is replaced; the version that replaces it has migrations past it."""
NEXT = Migration(NOW + 1, "next", "CREATE TABLE added_next (x)")
AFTER = Migration(NOW + 2, "after", "CREATE TABLE added_after (x)")
BROKEN = Migration(NOW + 2, "broken", "CREATE TABLE added_after (x); CREATE TABLE added_next (x)")


def hub(root, *args):
    return main(["--root", str(root), *args])


def updated(monkeypatch, *migrations):
    """The Hub updated to a version with these migrations past NOW; with none, the version before."""
    known = [*MIGRATIONS, *migrations]
    monkeypatch.setattr(hub_db, "MIGRATIONS", known)
    monkeypatch.setattr(backup, "migrate", lambda conn: migrate(conn, known))


@pytest.fixture
def root(tmp_path):
    """A data root of the version before, holding one Capture of one file."""
    root, handout = tmp_path / "Campus Life", tmp_path / "handout.txt"
    handout.write_text("synthetic handout", encoding="utf-8")
    assert hub(root, "init") == 0
    assert hub(root, "import", str(handout)) == 0
    return root


def copies(root):
    return sorted(path.name for path in (root / "database").iterdir() if not path.name.startswith("campuslife.sqlite3"))


def copy_of(schema):
    return f"campuslife-schema-{schema}.sqlite3"


def held(path, sql="SELECT count(*) FROM captures"):
    with closing(sqlite3.connect(path)) as conn:
        return conn.execute(sql).fetchone()[0]


def schema_of(path):
    return held(path, "PRAGMA user_version")


def test_an_update_that_migrates_keeps_a_copy_of_the_database_as_it_was(root, monkeypatch):
    updated(monkeypatch, NEXT, AFTER)

    assert hub(root, "init") == 0

    assert copies(root) == [copy_of(NOW)]
    copy = root / "database" / copy_of(NOW)
    assert (schema_of(copy), held(copy)) == (NOW, 1)
    assert held(copy, "PRAGMA integrity_check") == "ok"
    assert held(copy, "SELECT epoch FROM hub_state") == held(root / "database" / "campuslife.sqlite3", "SELECT epoch FROM hub_state")
    assert schema_of(root / "database" / "campuslife.sqlite3") == NOW + 2


def test_a_new_data_root_and_an_update_without_a_migration_make_no_copy(root, tmp_path, monkeypatch):
    assert hub(root, "init") == 0
    assert copies(root) == []

    updated(monkeypatch, NEXT)
    new = tmp_path / "New"
    assert hub(new, "init") == 0
    assert copies(new) == []


def test_the_next_update_leaves_only_its_own_copy(root, monkeypatch):
    updated(monkeypatch, NEXT)
    hub(root, "init")
    updated(monkeypatch, NEXT, AFTER)

    assert hub(root, "init") == 0

    assert copies(root) == [copy_of(NOW + 1)]


def test_a_copy_that_cannot_be_made_stops_the_migration_and_says_why(root, capsys, monkeypatch):
    updated(monkeypatch, NEXT)
    (root / "database" / f"{copy_of(NOW)}.part").mkdir()
    before = (root / "database" / "campuslife.sqlite3").read_bytes()
    capsys.readouterr()

    assert hub(root, "init") == 1

    said = capsys.readouterr().err
    assert "was not migrated" in said and str(root / "database") in said and "could not be written" in said and "make room" not in said
    assert (root / "database" / "campuslife.sqlite3").read_bytes() == before
    assert copies(root) == [f"{copy_of(NOW)}.part"]


FULL_DRIVE = """
import resource, sys
from campuslife_hub import db
from campuslife_hub.cli import main
from campuslife_hub.migrations import MIGRATIONS, Migration
db.MIGRATIONS = [*MIGRATIONS, Migration(len(MIGRATIONS) + 1, "next", "CREATE TABLE added_next (x)")]
resource.setrlimit(resource.RLIMIT_FSIZE, (1 << 20, 1 << 20))
sys.exit(main(["--root", sys.argv[1], "init"]))
"""


@pytest.mark.skipif(sys.platform == "win32", reason="RLIMIT_FSIZE stands for a full drive on POSIX only")
def test_a_copy_that_runs_out_of_space_leaves_the_database_as_it_was_and_nothing_of_itself(root):
    database = root / "database" / "campuslife.sqlite3"
    with closing(sqlite3.connect(database)) as conn, conn:
        conn.execute("CREATE TABLE filler (x)")
        conn.execute("INSERT INTO filler VALUES (zeroblob(3000000))")

    finished = subprocess.run([sys.executable, "-c", FULL_DRIVE, str(root)], capture_output=True, text=True, timeout=60)

    assert finished.returncode == 1 and "was not migrated" in finished.stderr
    assert (schema_of(database), held(database)) == (NOW, 1)
    assert copies(root) == []


def test_a_full_drive_is_told_from_the_other_ways_a_copy_fails(root, capsys, monkeypatch):
    def copied_to_a_full_drive(conn, partial, schema):
        with closing(sqlite3.connect(partial)) as copy:
            copy.execute("PRAGMA max_page_count = 1")
            copy.execute("CREATE TABLE more_than_a_page (x)")

    updated(monkeypatch, NEXT)
    monkeypatch.setattr(migration_copy, "_copy", copied_to_a_full_drive)

    assert hub(root, "init") == 1

    said = capsys.readouterr().err
    assert "is full" in said and "make room" in said and "MB free" in said
    assert copies(root) == []


@pytest.mark.parametrize(("code", "free"), [(errno.ENOSPC, 10**12), (errno.EACCES, 0)], ids=["the drive says so", "too little is free"])
def test_a_lack_of_space_is_known_by_the_drives_word_or_by_what_is_free(root, capsys, monkeypatch, code, free):
    def fails(conn, partial, schema):
        raise OSError(code, os.strerror(code))

    updated(monkeypatch, NEXT)
    monkeypatch.setattr(migration_copy, "_copy", fails)
    monkeypatch.setattr(migration_copy.shutil, "disk_usage", lambda path: SimpleNamespace(free=free))

    assert hub(root, "init") == 1

    assert "make room" in capsys.readouterr().err


def test_a_copy_that_does_not_pass_its_check_stops_the_migration(root, capsys, monkeypatch):
    database = root / "database" / "campuslife.sqlite3"
    with closing(sqlite3.connect(database)) as conn, conn:
        conn.execute("CREATE TABLE checked (x CHECK (x > 0))")
        conn.execute("PRAGMA ignore_check_constraints = ON")
        conn.execute("INSERT INTO checked VALUES (-1)")
    updated(monkeypatch, NEXT)

    assert hub(root, "init") == 1

    said = capsys.readouterr().err
    assert "CHECK constraint failed in checked" in said and "damaged" in said and "make room" not in said
    assert schema_of(database) == NOW
    assert copies(root) == []


def test_a_migration_that_fails_part_way_leaves_the_copy_the_version_before_can_open(root, monkeypatch):
    """A second try starts from a schema the version before does not know: a copy of that would replace the way back."""
    updated(monkeypatch, NEXT, BROKEN)
    database = root / "database" / "campuslife.sqlite3"
    for _ in range(2):
        assert hub(root, "init") == 1
        assert schema_of(database) == NOW + 1
        assert schema_of(root / "database" / copy_of(NOW)) == NOW

    updated(monkeypatch, NEXT, AFTER)
    assert hub(root, "init") == 0
    assert copies(root) == [copy_of(NOW)]

    updated(monkeypatch, NEXT, AFTER, Migration(NOW + 3, "third", "CREATE TABLE added_third (x)"))
    assert hub(root, "init") == 0
    assert copies(root) == [copy_of(NOW + 2)]


def test_a_version_that_served_between_two_updates_has_its_changes_in_the_copy(root, tmp_path, monkeypatch):
    updated(monkeypatch, Migration(NOW + 1, "broken", "CREATE TABLE captures (x)"))
    assert hub(root, "init") == 1
    updated(monkeypatch)
    assert hub(root, "import", str(tmp_path / "handout.txt")) == 0

    updated(monkeypatch, NEXT)
    assert hub(root, "init") == 0

    assert held(root / "database" / copy_of(NOW)) == 2


def test_changes_made_by_a_version_that_knows_no_marker_are_in_the_next_copy(root, tmp_path, monkeypatch):
    updated(monkeypatch, Migration(NOW + 1, "broken", "CREATE TABLE captures (x)"))
    assert hub(root, "init") == 1
    updated(monkeypatch)
    assert hub(root, "import", str(tmp_path / "handout.txt")) == 0
    (root / "database" / UNDER_WAY).touch()  # a version before D44 leaves it

    updated(monkeypatch, NEXT)
    assert hub(root, "init") == 0

    assert held(root / "database" / copy_of(NOW)) == 2


def test_what_is_only_in_the_write_ahead_log_is_in_the_copy(root, monkeypatch):
    database = root / "database" / "campuslife.sqlite3"
    with closing(sqlite3.connect(database, isolation_level=None)) as crashed:
        crashed.execute("PRAGMA wal_autocheckpoint = 0")
        crashed.execute("CREATE TABLE only_in_the_wal (x)")
        crashed.execute("INSERT INTO only_in_the_wal VALUES (7)")
        assert (root / "database" / "campuslife.sqlite3-wal").stat().st_size > 0
        updated(monkeypatch, NEXT)

        assert hub(root, "init") == 0

    assert held(root / "database" / copy_of(NOW), "SELECT x FROM only_in_the_wal") == 7


async def test_a_purge_removes_the_copy(root, monkeypatch):
    updated(monkeypatch, NEXT)
    async with open_core(root, create=False) as core:
        assert copies(root) == [copy_of(NOW)]
        [capture] = await core.db.read(list_captures)

        purged = await purge.purge_blob(core.db, core.blobs, capture.attachments[0].blob_sha256, hooks=core.purge_hooks)

        assert purged.finished
        assert copies(root) == []


def made_ago(path, age):
    made = path.stat().st_mtime - age.total_seconds()
    os.utime(path, (made, made))


def test_the_hub_removes_a_copy_older_than_30_days_when_it_starts(root, monkeypatch):
    updated(monkeypatch, NEXT)
    hub(root, "init")
    copy = root / "database" / copy_of(NOW)
    assert KEPT_FOR == timedelta(days=30)

    made_ago(copy, KEPT_FOR - timedelta(hours=1))
    hub(root, "init")
    assert copies(root) == [copy_of(NOW)]

    made_ago(copy, timedelta(hours=2))
    hub(root, "init")
    assert copies(root) == []


def test_no_copy_goes_while_migrations_are_under_way(root, monkeypatch):
    updated(monkeypatch, NEXT)
    hub(root, "init")
    database = root / "database" / "campuslife.sqlite3"
    made_ago(root / "database" / copy_of(NOW), KEPT_FOR * 2)
    (root / "database" / UNDER_WAY).touch()

    remove_outlived(database, datetime.now(UTC))
    assert copy_of(NOW) in copies(root)

    (root / "database" / UNDER_WAY).unlink()
    remove_outlived(database, datetime.now(UTC))
    assert copies(root) == []


def test_a_copy_that_a_crash_left_unfinished_goes_at_the_next_start(root):
    for name in (f"{copy_of(NOW)}.part", f"{copy_of(NOW)}.part-journal"):
        (root / "database" / name).write_bytes(b"part of a database")

    assert hub(root, "init") == 0

    assert copies(root) == []


async def test_fsck_backup_and_restore_go_on_beside_a_copy(root, tmp_path, monkeypatch):
    updated(monkeypatch, NEXT)
    async with open_core(root, create=False) as core:
        assert await fsck.check(core) == []
    drive, restored = tmp_path / "drive", tmp_path / "Restored"

    assert await asyncio.to_thread(hub, root, "backup", "--to", str(drive)) == 0
    assert [path.name for path in drive.rglob("*.sqlite3")] == ["campuslife.sqlite3"]
    updated(monkeypatch, NEXT, AFTER)
    assert await asyncio.to_thread(hub, restored, "restore", "--from", str(drive)) == 0
    assert copies(restored) == []


def test_the_copy_goes_back_through_a_backup_and_a_restore_by_the_version_before(root, tmp_path, monkeypatch, capsys):
    """README "되돌리기": restore is the command that gives a new epoch (D3), and it takes a generation, which the version
    before makes of the copy without ever serving it."""
    updated(monkeypatch, NEXT)
    hub(root, "init")
    database = root / "database" / "campuslife.sqlite3"
    epoch = held(database, "SELECT epoch FROM hub_state")
    updated(monkeypatch)
    assert hub(root, "init") == 1
    assert "run a newer Hub" in capsys.readouterr().err

    for left in ("campuslife.sqlite3-wal", "campuslife.sqlite3-shm"):
        (root / "database" / left).unlink(missing_ok=True)
    (root / "database" / copy_of(NOW)).replace(database)
    drive, restored = tmp_path / "back", tmp_path / "Restored"
    assert hub(root, "backup", "--to", str(drive)) == 0
    assert hub(restored, "restore", "--from", str(drive)) == 0

    back = restored / "database" / "campuslife.sqlite3"
    assert (schema_of(back), held(back)) == (NOW, 1)
    assert held(back, "SELECT epoch FROM hub_state") != epoch
    assert hub(restored, "fsck") == 0
