"""What keeps handwriting once it is stored (#17 decision 6): collection, backups and restores, and the migration of a Hub
that has none yet."""

import hashlib
import json
import os
import sqlite3
import stat
from contextlib import closing
from datetime import UTC, datetime, timedelta

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id, resolve, save
from test_capture_commit import blob_store
from test_user_data import ITEM, create_item

from campuslife_hub import backup, fsck, handwriting, mutations
from campuslife_hub.core import open_core
from campuslife_hub.data_root import Layout
from campuslife_hub.migrations import MIGRATIONS, migrate

__all__ = ["blob_store"]

LAYER_TABLES = ("annotation_layers", "annotation_layer_revisions", "lost_annotation_layers", "purged_annotation_layers", "carried_ink")
BEFORE_LAYERS = 19


@pytest.fixture
def bench(db, blob_store):
    return Bench(db, blob_store)


def long_after():
    return datetime.now(UTC) + timedelta(days=30)


async def a_history(bench):
    """A page with a layer of two revisions, one that lost, an adopted original and its copy; and a Blob nothing names."""
    pad, pdf, layer, sibling = await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, layer, pdf, 1, 2, base=(1,))
    await bench.write(await add_device(bench.db), layer, pdf, 3, mutation_id=sibling)
    rows = await bench.layers()
    results = await bench.send(pad, resolve(rows[sibling], rows[layer], "original"), adopt(layer, new_id()))
    assert results == [{"result": "applied"}] * 2
    named = set(bench.stored)
    return pad, pdf, layer, named, await bench.put(b"named by nothing")


async def test_collection_keeps_the_pdf_and_every_revision_and_takes_only_what_nothing_names(bench):
    pad, pdf, layer, named, unnamed = await a_history(bench)
    before = (bench.blobs.path_of(pdf).read_bytes(), await bench.feed())

    assert await bench.blobs.collect_garbage(long_after()) == []

    assert [sha for sha in bench.stored if not await bench.holds(sha)] == [unnamed]
    assert all(bench.blobs.path_of(sha).read_bytes() == bench.stored[sha] for sha in named)
    assert (bench.blobs.path_of(pdf).read_bytes(), await bench.feed()) == before


async def test_a_restored_hub_has_every_revision_and_goes_on_from_where_the_backup_was(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        bench = Bench(core.db, core.blobs)
        pad, pdf, layer, named, _ = await a_history(bench)
        before = await bench.feed()
        assert (await backup.back_up(core, tmp_path / "drive")).missing == ()
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        restored = Bench(core.db, core.blobs, bench.stored)
        assert await restored.feed() == before
        assert all(core.blobs.path_of(sha).read_bytes() == bench.stored[sha] for sha in named)
        assert await restored.write(pad, layer, pdf, 1, 2, 7, base=(1, 2)) == {"result": "applied"}
        assert {1, 2, 7} in [row["ink"] for row in (await restored.layers()).values()]
        assert await fsck.check(core) == []


def every_row(conn):
    tables = [name for (name,) in conn.execute("SELECT name FROM sqlite_schema WHERE type = 'table' ORDER BY name")]
    return {table: conn.execute(f"SELECT * FROM {table}").fetchall() for table in tables if table not in LAYER_TABLES}


def as_before_layers(database):
    """Take a Hub's database back to the schema before 0020, as the Hub before this one left it."""
    os.chmod(database, stat.S_IRUSR | stat.S_IWUSR)
    with closing(sqlite3.connect(database, isolation_level=None)) as conn:
        for table in LAYER_TABLES:
            conn.execute(f"DROP TABLE {table}")
        conn.execute(f"PRAGMA user_version = {BEFORE_LAYERS}")
        return every_row(conn)


async def a_hub_in_use(root):
    async with open_core(root, create=True, sync_roots=[]) as core:
        await mutations.apply(core.db, [create_item(ITEM)], core.hub_device)
        await core.blobs.put_bytes(b"%PDF-1.7 synthetic slides")
        return core.identity


async def can_write_on(core):
    bench = Bench(core.db, core.blobs)
    return await bench.write(await add_device(core.db), new_id(), await bench.pdf(), 1)


async def test_a_hub_from_before_handwriting_opens_with_every_row_as_it_was_and_takes_layers(tmp_path):
    identity = await a_hub_in_use(tmp_path / "root")
    held = as_before_layers(Layout(tmp_path / "root").database)
    assert held["items"] and held["blobs"] and held["applied_mutations"]

    async with open_core(tmp_path / "root", create=False, sync_roots=[]) as core:
        assert core.identity == identity
        assert await core.db.read(every_row) == held
        assert await can_write_on(core) == {"result": "applied"}


async def test_a_backup_from_before_handwriting_is_restored_by_this_hub(tmp_path):
    await a_hub_in_use(tmp_path / "root")
    as_before_layers(Layout(tmp_path / "root").database)
    drive = tmp_path / "drive"
    async with open_core(tmp_path / "root", create=False, sync_roots=[]) as core:
        made = await backup.back_up(core, drive)
    snapshot, manifest_file = drive / "generations" / made.name / "campuslife.sqlite3", drive / "generations" / made.name / "manifest.json"
    held = as_before_layers(snapshot)
    manifest = json.loads(manifest_file.read_text(encoding="utf-8"))
    manifest["database"]["sha256"] = hashlib.sha256(snapshot.read_bytes()).hexdigest()
    manifest_file.write_text(json.dumps(manifest), encoding="utf-8")

    await backup.restore(drive, tmp_path / "restored", sync_roots=[])

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        assert (await core.db.read(every_row))["items"] == held["items"]
        assert await can_write_on(core) == {"result": "applied"}


@pytest.mark.parametrize("done", range(1, 10))
def test_migration_0020_that_died_after_any_of_its_statements_runs_again_from_the_start(tmp_path, done):
    statements = [each for each in MIGRATIONS[BEFORE_LAYERS].sql.split(";") if each.strip()]
    assert len(statements) == 9
    database = tmp_path / "hub.sqlite3"
    with closing(sqlite3.connect(database, isolation_level=None)) as conn:
        migrate(conn, MIGRATIONS[:BEFORE_LAYERS])
        conn.execute("INSERT INTO items (id, data) VALUES ('i', '{\"kind\": \"task\"}')")
        held = every_row(conn)
        conn.execute("BEGIN IMMEDIATE")
        for statement in statements[:done]:
            conn.execute(statement)
        assert conn.in_transaction
    with closing(sqlite3.connect(database, isolation_level=None)) as conn:
        assert conn.execute("PRAGMA user_version").fetchone() == (BEFORE_LAYERS,) and every_row(conn) == held
        migrate(conn)
        assert conn.execute("PRAGMA user_version").fetchone() == (len(MIGRATIONS),) and every_row(conn) == held
        assert [conn.execute(f"SELECT count(*) FROM {table}").fetchone() for table in LAYER_TABLES] == [(0,)] * 5


@pytest.mark.parametrize("done", [1, 2, 3, 4])
def test_migration_0021_that_died_after_any_of_its_statements_runs_again_from_the_start(tmp_path, done):
    before = BEFORE_LAYERS + 1
    statements = [each for each in MIGRATIONS[before].sql.split(";") if each.strip()]
    assert len(statements) == 4
    with closing(sqlite3.connect(tmp_path / "hub.sqlite3", isolation_level=None)) as conn:
        migrate(conn, MIGRATIONS[:before])
        conn.execute("BEGIN IMMEDIATE")
        for statement in statements[:done]:
            conn.execute(statement)
    with closing(sqlite3.connect(tmp_path / "hub.sqlite3", isolation_level=None)) as conn:
        migrate(conn)
        assert conn.execute("PRAGMA user_version").fetchone() == (len(MIGRATIONS),)
        with pytest.raises(sqlite3.IntegrityError):
            conn.execute("INSERT INTO carried_ink (source, target) VALUES ('a', 'a')")


async def test_a_resend_the_hub_has_forgotten_loses_no_ink_though_the_app_may_be_refused(bench):
    """forget_old_results: past its retention a result is judged again."""
    pad, other, pdf, layer = await add_device(bench.db), await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)
    (one, _), (two, drawing), (three, another) = await bench.ink(1), await bench.ink(1, 2), await bench.ink(3)
    went_on, beside, copied = save(layer, pdf, two, drawing, one), save(layer, pdf, three, another), adopt(layer, new_id())
    assert await bench.send(pad, went_on) + await bench.send(other, beside, copied) == [{"result": "applied"}] * 3

    await mutations.forget_old_results(bench.db, datetime.now(UTC) + timedelta(days=100))
    refused = {"result": "rejected", "reason": "id_reuse"}
    assert await bench.send(pad, went_on) + await bench.send(other, beside, copied) == [{"result": "applied"}, refused, refused]
    assert sorted(sorted(row["ink"]) for row in (await bench.layers()).values()) == [[1, 2], [1, 2], [1, 2], [3]]


class Planned:
    """Runs queries and keeps the plan SQLite makes of each."""

    def __init__(self, runner):
        self.runner, self.plans = runner, []

    def execute(self, sql, params=()):
        self.plans += [row[-1] for row in self.runner.execute(f"EXPLAIN QUERY PLAN {sql}", params)]
        return self.runner.execute(sql, params)


@pytest.mark.parametrize("ask", [
    lambda runner, pdf, strokes: handwriting.pages_on(runner, [pdf]),
    lambda runner, pdf, strokes: handwriting.pages_holding(runner, strokes),
    lambda runner, pdf, strokes: handwriting.layers_on(runner, [handwriting.Page(pdf, 1)]),
], ids=["pages_on", "pages_holding", "layers_on"])
async def test_what_the_policy_of_every_blob_asks_reads_no_layer_table_whole(bench, ask):
    """policy asks for each Blob it traces, handwriting or not, and a gateway call asks it in its write transaction."""
    pdf = await bench.pdf()
    await bench.write(await add_device(bench.db), new_id(), pdf, 1)
    strokes = (await bench.ink(1))[0]
    planned = await bench.db.read(lambda snap: (spy := Planned(snap), ask(spy, pdf, strokes))[0])
    assert planned.plans and not [step for step in planned.plans if step.startswith("SCAN") and "json_each" not in step]
