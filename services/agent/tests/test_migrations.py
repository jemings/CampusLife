import asyncio
import json
import sqlite3

import pytest
from campuslife_contracts import validate

from campuslife_hub.data_root import Layout
from campuslife_hub.db import Database
from campuslife_hub.lock import HubLock
from campuslife_hub.migrations import MIGRATIONS, DatabaseTooNew, Migration, migrate


def user_version(conn):
    return conn.execute("PRAGMA user_version").fetchone()[0]


def connect():
    return sqlite3.connect(":memory:", isolation_level=None)


def test_a_new_database_gets_every_migration():
    conn = connect()
    migrate(conn)
    assert user_version(conn) == len(MIGRATIONS) >= 1


def test_migrating_twice_changes_nothing():
    conn = connect()
    migrate(conn)
    schema = conn.execute("SELECT sql FROM sqlite_schema ORDER BY name").fetchall()
    migrate(conn)
    assert conn.execute("SELECT sql FROM sqlite_schema ORDER BY name").fetchall() == schema


def test_only_pending_migrations_run():
    conn = connect()
    first = Migration(1, "first", "CREATE TABLE a (x)")
    second = Migration(2, "second", "CREATE TABLE b (x)")
    migrate(conn, [first])
    migrate(conn, [first, second])
    assert user_version(conn) == 2
    assert {row[0] for row in conn.execute("SELECT name FROM sqlite_schema")} == {"a", "b"}


def test_a_database_newer_than_the_code_is_refused():
    conn = connect()
    conn.execute(f"PRAGMA user_version = {len(MIGRATIONS) + 1}")
    with pytest.raises(DatabaseTooNew) as refused:
        migrate(conn)
    assert str(len(MIGRATIONS) + 1) in str(refused.value)


def test_a_failing_migration_leaves_the_database_at_the_last_good_version():
    conn = connect()
    good = Migration(1, "good", "CREATE TABLE a (x)")
    broken = Migration(2, "broken", "CREATE TABLE b (x); CREATE TABLE a (x)")
    with pytest.raises(sqlite3.Error):
        migrate(conn, [good, broken])
    assert user_version(conn) == 1
    assert {row[0] for row in conn.execute("SELECT name FROM sqlite_schema")} == {"a"}


def test_shipped_migrations_are_numbered_from_one_without_gaps():
    assert [migration.number for migration in MIGRATIONS] == list(range(1, len(MIGRATIONS) + 1))


DEVICE = "INSERT INTO devices (id, platform, device_name, app_version, state, created_at) VALUES ('d', 'android', 'n', '1', 'active', 't')"
TOKEN = "INSERT INTO device_tokens (token_sha256, device_id, status, created_at) VALUES ('{digest}', 'd', '{status}', 't')"
SECRET = "INSERT INTO pairing_secrets (secret_sha256, created_at, expires_at, device_id, used_at) VALUES ('{digest}', 't', 't', {device}, {used})"


@pytest.mark.parametrize(
    ("allowed", "refused"),
    [
        pytest.param([TOKEN.format(digest="a" * 64, status="current")], TOKEN.format(digest="b" * 64, status="current"), id="two current tokens"),
        pytest.param([TOKEN.format(digest="a" * 64, status="pending")], TOKEN.format(digest="b" * 64, status="pending"), id="two pending tokens"),
        pytest.param([], TOKEN.format(digest="a" * 63, status="current"), id="a token digest that is short"),
        pytest.param([], TOKEN.format(digest="A" * 64, status="current"), id="a token digest that is not lowercase hex"),
        pytest.param([], SECRET.format(digest="g" * 64, device="NULL", used="NULL"), id="a secret digest that is not hex"),
        pytest.param([SECRET.format(digest="a" * 64, device="NULL", used="NULL")], SECRET.format(digest="b" * 64, device="NULL", used="NULL"), id="two open offers"),
        pytest.param([], SECRET.format(digest="a" * 64, device="'d'", used="NULL"), id="a secret with a device and no use"),
        pytest.param([], SECRET.format(digest="a" * 64, device="NULL", used="'t'"), id="a secret used by no device"),
        pytest.param([], "UPDATE devices SET last_status = '{}' WHERE id = 'd'", id="a heartbeat without its time"),
    ],
)
def test_migration_0008_refuses_rows_the_device_code_never_writes(allowed, refused):
    conn = connect()
    migrate(conn)
    conn.execute("PRAGMA foreign_keys = ON")
    for statement in [DEVICE, *allowed]:
        conn.execute(statement)
    with pytest.raises(sqlite3.IntegrityError):
        conn.execute(refused)


STASHED = "INSERT INTO conflict_stash (id, mutation_id, device_id, entity, entity_id, field, change, theirs_rev, stashed_at) VALUES (?, ?, 'd', ?, ?, ?, ?, NULL, 't')"
PATCHED = "f47ac10b-58cc-4372-a567-0e02b2c3d479"
TAGGED = "6ba7b810-9dad-41d1-80b4-00c04fd430c8"
ITEM = "7c9e6679-7425-40de-944b-e07fc1f90ae7"
TAG = "0f8fad5b-d9cb-469f-a165-70867728950e"
PURGED_NOTE = "9b2e5c1a-7d34-4f6e-8a1b-2c3d4e5f6a7b"
PURGED_ATTACHMENT = "1e7f9a2b-3c4d-4e5f-9a6b-7c8d9e0f1a2b"
LATE_ON_NOTE = "0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d"
LATE_ON_ATTACHMENT = "5d6e7f80-91a2-4b3c-9d4e-5f6a7b8c9d0e"
LATE_TEXT = "퍼지뒤도착해스태시된글QWZX"
JOURNALED = "INSERT INTO purge_journal (id, target, registered_at) VALUES ('j', ?, 't')"
PURGE_TARGET = json.dumps({"artifacts": [], "attachments": [PURGED_ATTACHMENT], "blobs": [], "items": [PURGED_NOTE], "relations": [], "suggestions": []})


def without_repeats(pairs):
    """json_group_object keeps a key as often as it comes (E8), and json.loads would hide that by keeping the last."""
    keys = [key for key, _ in pairs]
    assert len(keys) == len(set(keys)), keys
    return dict(pairs)


def test_migration_0011_turns_the_stash_into_one_conflict_record_per_mutation():
    """D24 decision 8: duplicates of a key a resend stashed again go first (E8), and each record takes its own rev
    above change_seq in the order its first value was stashed. PATCHED sorts after TAGGED and was stashed both
    before and after it, so neither mutation_id order nor last-stashed order gives these revs. What a patch stashed
    for an Item or Attachment a purge removed is dropped before that (D24 decision 2)."""
    conn = connect()
    migrate(conn, MIGRATIONS[:10])
    conn.execute("INSERT INTO hub_state (singleton, hub_id, epoch, change_seq) VALUES (1, 'h', 'e', 5)")
    conn.execute("INSERT INTO sync_index (entity, id, rev, deleted) VALUES ('item', ?, 5, 0)", (ITEM,))
    conn.execute(JOURNALED, (PURGE_TARGET,))
    body = {"from_hash": None, "to": "다른 장치에서 쓴 글"}
    stash = [
        ("s0", LATE_ON_NOTE, "item", PURGED_NOTE, "body", {"from_hash": None, "to": LATE_TEXT}),
        ("s1", PATCHED, "item", ITEM, "body", body),
        ("s2", TAGGED, "tag", TAG, "color", {"from": "#ff8800", "to": "#0088ff"}),
        ("s3", PATCHED, "item", ITEM, "title", {"to": "과제 2", "from": "과제 제출"}),
        ("s4", LATE_ON_ATTACHMENT, "attachment", PURGED_ATTACHMENT, "cloud_policy", {"from": "local_only", "to": "blocked"}),
        ("s5", PATCHED, "item", ITEM, "body", body),
    ]
    for identifier, mutation_id, entity, entity_id, key, change in stash:
        conn.execute(STASHED, (identifier, mutation_id, entity, entity_id, key, json.dumps(change, ensure_ascii=False)))

    migrate(conn)

    records = {identifier: json.loads(data, object_pairs_hook=without_repeats) for identifier, data in conn.execute("SELECT id, data FROM conflict_records")}
    assert records == {
        PATCHED: {"id": PATCHED, "entity_ref": f"item:{ITEM}", "set": {"body": body, "title": {"from": "과제 제출", "to": "과제 2"}}},
        TAGGED: {"id": TAGGED, "entity_ref": f"tag:{TAG}", "set": {"color": {"from": "#ff8800", "to": "#0088ff"}}},
    }
    assert all(validate("conflict_record/conflict_record", record) == [] for record in records.values())
    assert conn.execute("SELECT entity, id, rev, deleted FROM sync_index WHERE rev > 5 ORDER BY rev").fetchall() == [
        ("conflict_record", PATCHED, 6, 0), ("conflict_record", TAGGED, 7, 0),
    ]
    assert conn.execute("SELECT change_seq FROM hub_state").fetchone() == (7,)
    assert conn.execute("SELECT name FROM sqlite_schema WHERE name = 'conflict_stash'").fetchall() == []


def test_migration_0011_leaves_no_text_of_a_stash_it_drops_in_the_database_file(tmp_path, monkeypatch):
    """The Hub's writer migrates with secure_delete on whatever the build defaults to, so once its WAL is emptied the
    text of a stash row kept for a purged Note is not in the file."""
    layout = Layout(tmp_path)
    layout.database.parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(layout.database, isolation_level=None)
    migrate(conn, MIGRATIONS[:10])
    conn.execute("INSERT INTO hub_state (singleton, hub_id, epoch, change_seq) VALUES (1, 'h', 'e', 5)")
    conn.execute(JOURNALED, (PURGE_TARGET,))
    conn.execute(STASHED, ("s0", LATE_ON_NOTE, "item", PURGED_NOTE, "body", json.dumps({"from_hash": None, "to": LATE_TEXT}, ensure_ascii=False)))
    conn.close()
    assert LATE_TEXT.encode() in layout.database.read_bytes()
    real = sqlite3.connect

    def secure_delete_off(*args, **kwargs):
        opened = real(*args, **kwargs)
        opened.execute("PRAGMA secure_delete = OFF")
        return opened

    monkeypatch.setattr(sqlite3, "connect", secure_delete_off)

    async def open_the_hub():
        with HubLock.acquire(layout.lock_file) as lock:
            db = await Database.open(layout, lock=lock, create=False)
            try:
                kept = await db.read(lambda snap: snap.execute("SELECT count(*) FROM conflict_records").fetchone())
                return kept, await db.truncate_wal()
            finally:
                await db.close()

    assert asyncio.run(open_the_hub()) == ((0,), True)
    wal = layout.database.with_name(layout.database.name + "-wal")
    assert LATE_TEXT.encode() not in b"".join(path.read_bytes() for path in (layout.database, wal) if path.exists())


def test_migration_0013_leaves_a_hub_restored_at_null():
    """A Hub migrated to 0013 was never restored since: a restore writes restored_at itself."""
    conn = connect()
    migrate(conn, MIGRATIONS[:12])
    conn.execute("INSERT INTO hub_state (singleton, hub_id, epoch, change_seq) VALUES (1, 'h', 'e', 5)")

    migrate(conn)

    assert conn.execute("SELECT hub_id, epoch, change_seq, restored_at FROM hub_state").fetchall() == [("h", "e", 5, None)]


JOB_COLUMNS = (
    "id", "job_key", "job_type", "subject_ref", "inputs", "params", "pipeline_version", "provider", "model", "prompt_version",
    "state", "outcome_code", "attempts", "next_attempt_at", "error", "created_at", "updated_at",
)
OLD_JOBS = [
    ("j1", "k1", "extract.text", "blob:" + "a" * 64, '["' + "a" * 64 + '"]', "{}", "text-1", None, None, None, "succeeded", None, 1, None, None, "t0", "t1"),
    ("j2", "k2", "extract.pdf", "blob:" + "b" * 64, '["' + "b" * 64 + '"]', '{"n":2}', "pdf-1", None, None, None, "succeeded", "partial", 1, None, None, "t0", "t1"),
    ("j3", "k3", "stt", "blob:" + "c" * 64, '["' + "c" * 64 + '"]', "{}", "stt-1", "openai", "m", "1", "blocked", "policy_blocked", 1, None, "local_only", "t0", "t1"),
    ("j4", "k4", "note", "item:x", "[]", "{}", "note-1", "openai", "m", "2", "blocked", "budget_blocked", 2, None, "over", "t0", "t1"),
    ("j5", "k5", "extract.text", "blob:" + "d" * 64, '["' + "d" * 64 + '"]', "{}", "text-1", None, None, None, "pending", None, 0, "t0", None, "t0", "t0"),
    ("j6", "k6", "extract.text", "blob:" + "e" * 64, '["' + "e" * 64 + '"]', "{}", "text-1", None, None, None, "failed", "corrupt", 5, None, "bad", "t0", "t1"),
    ("j7", "released:j7", "extract.text", "blob:" + "f" * 64, '["' + "f" * 64 + '"]', "{}", "text-1", None, None, None, "cancelled", None, 0, None, None, "t0", "t1"),
]


def jobs_in(conn):
    return conn.execute(f"SELECT {', '.join(JOB_COLUMNS)} FROM processing_jobs ORDER BY id").fetchall()


def test_migration_0014_keeps_every_job_row_as_it_was_and_lets_a_job_wait_for_confirmation():
    """#8 decision 9: confirmation_required is a new outcome, and SQLite changes a CHECK only by making the table again."""
    conn = connect()
    migrate(conn, MIGRATIONS[:13])
    conn.executemany(f"INSERT INTO processing_jobs ({', '.join(JOB_COLUMNS)}) VALUES ({', '.join('?' * len(JOB_COLUMNS))})", OLD_JOBS)

    migrate(conn)

    assert jobs_in(conn) == OLD_JOBS
    conn.execute("UPDATE processing_jobs SET outcome_code = 'confirmation_required', error = 'ask first' WHERE id = 'j4'")
    assert conn.execute("SELECT state, outcome_code FROM processing_jobs WHERE id = 'j4'").fetchone() == ("blocked", "confirmation_required")
    with pytest.raises(sqlite3.IntegrityError):
        conn.execute("UPDATE processing_jobs SET outcome_code = 'waiting' WHERE id = 'j4'")
    with pytest.raises(sqlite3.IntegrityError):
        conn.execute("UPDATE processing_jobs SET state = 'paused' WHERE id = 'j4'")
    with pytest.raises(sqlite3.IntegrityError):
        conn.execute("INSERT INTO processing_jobs SELECT * FROM processing_jobs WHERE id = 'j1'")


def test_migration_0014_lets_a_job_wait_for_a_provider_to_be_set_up():
    """#8: not_set_up is apart from policy_blocked, whose retry decision 10 offers with a cloud permission."""
    conn = connect()
    migrate(conn, MIGRATIONS[:13])
    conn.executemany(f"INSERT INTO processing_jobs ({', '.join(JOB_COLUMNS)}) VALUES ({', '.join('?' * len(JOB_COLUMNS))})", OLD_JOBS)

    migrate(conn)

    conn.execute("UPDATE processing_jobs SET outcome_code = 'not_set_up', error = 'no key' WHERE id = 'j4'")
    assert conn.execute("SELECT state, outcome_code FROM processing_jobs WHERE id = 'j4'").fetchone() == ("blocked", "not_set_up")


def test_migration_0014_keeps_the_indexes_and_the_trigger_that_releases_a_gone_blobs_jobs():
    conn = connect()
    migrate(conn, MIGRATIONS[:13])
    before = conn.execute("SELECT type, name, tbl_name FROM sqlite_schema WHERE tbl_name IN ('processing_jobs', 'blobs') ORDER BY name").fetchall()
    conn.executemany(f"INSERT INTO processing_jobs ({', '.join(JOB_COLUMNS)}) VALUES ({', '.join('?' * len(JOB_COLUMNS))})", OLD_JOBS)

    migrate(conn)
    conn.execute("INSERT INTO blobs (sha256, size, stored_at) VALUES (?, 1, 't0')", ("a" * 64,))
    conn.execute("DELETE FROM blobs WHERE sha256 = ?", ("a" * 64,))

    after = conn.execute("SELECT type, name, tbl_name FROM sqlite_schema WHERE tbl_name IN ('processing_jobs', 'blobs') ORDER BY name").fetchall()
    assert after == before
    assert conn.execute("SELECT job_key FROM processing_jobs WHERE id = 'j1'").fetchone() == ("released:j1",)
    assert {row[1] for row in conn.execute("PRAGMA index_list(processing_jobs)")} >= {
        "processing_jobs_due", "processing_jobs_by_subject", "processing_jobs_running",
    }


def test_migration_0015_leaves_every_job_as_it_was_owing_no_end_hook():
    """#8: a job a restart fails owes its end hooks until a runner's start runs them; a job from before owes none."""
    conn = connect()
    migrate(conn, MIGRATIONS[:14])
    conn.executemany(f"INSERT INTO processing_jobs ({', '.join(JOB_COLUMNS)}) VALUES ({', '.join('?' * len(JOB_COLUMNS))})", OLD_JOBS)

    migrate(conn)

    assert jobs_in(conn) == OLD_JOBS
    assert conn.execute("SELECT DISTINCT end_hooks_owed FROM processing_jobs").fetchall() == [(0,)]
    with pytest.raises(sqlite3.IntegrityError):
        conn.execute("UPDATE processing_jobs SET end_hooks_owed = 2 WHERE id = 'j6'")


def test_migration_0016_gives_every_job_an_empty_estimate_and_a_new_database_the_column():
    """#8 decision 20: the Estimate a blocked job waits to have approved is kept on its row; the jobs from before have
    none, and the column holds JSON or nothing."""
    old = connect()
    migrate(old, MIGRATIONS[:15])
    old.executemany(f"INSERT INTO processing_jobs ({', '.join(JOB_COLUMNS)}) VALUES ({', '.join('?' * len(JOB_COLUMNS))})", OLD_JOBS)
    new = connect()

    migrate(old)
    migrate(new)

    assert jobs_in(old) == OLD_JOBS
    assert old.execute("SELECT DISTINCT estimate FROM processing_jobs").fetchall() == [(None,)]
    for conn in (old, new):
        assert "estimate" in [row[1] for row in conn.execute("PRAGMA table_info(processing_jobs)")]
    with pytest.raises(sqlite3.IntegrityError):
        old.execute("UPDATE processing_jobs SET estimate = 'not json' WHERE id = 'j4'")


def test_migration_0014_makes_the_hub_local_provider_tables_with_nothing_allowed():
    """#8 decisions 9 and 16: settings and approvals are the Hub's own, never synced; a new Hub sends to no provider."""
    conn = connect()
    migrate(conn)

    tables = {row[0] for row in conn.execute("SELECT name FROM sqlite_schema WHERE type = 'table'")}
    assert {"provider_settings", "provider_allowed", "provider_routes", "provider_prices", "provider_approvals"} <= tables
    assert [row[1] for row in conn.execute("PRAGMA table_info(provider_approvals)")] == ["job_key", "kind", "estimate", "approved_at"]
    assert conn.execute("SELECT confirm_each_send, monthly_budget_usd, job_cap_usd FROM provider_settings").fetchall() == [(0, None, None)]
    assert [conn.execute(f"SELECT count(*) FROM {table}").fetchone()[0] for table in ("provider_allowed", "provider_routes", "provider_prices", "provider_approvals")] == [0, 0, 0, 0]


def a_send(call_id, inputs, *, local=False):
    details = {"call_id": call_id, "job_key": None, "capability": "generate", "provider": "local" if local else "fake", "model": "m",
               "local": local, "inputs": inputs, "bytes": 1, "policy": "cloud_allowed", "confirmed": False, "budget_approved": False,
               "estimate_usd": None}
    return ("2026-03-02T01:00:00Z", "provider_send", None, json.dumps(details))


SHA_A, SHA_B, SHA_C = "a" * 64, "b" * 64, "c" * 64
NOTE_ID = "6f1e8a52-3b7c-4d2e-9a10-5c4b3a291899"


def sends_reached(conn):
    return sorted(conn.execute("SELECT call_id, sha256 FROM provider_send_blobs").fetchall())


def test_migration_0017_records_the_blobs_every_earlier_external_send_reached():
    """#8 decision 30: 0017 backfills what the sends before it reached, once, in SQL: a blob: input is its Blob, an
    artifact: input the Blobs it was made of (input_hashes); a send to a provider on this computer is not counted, and
    an artifact the Hub no longer holds reaches nothing."""
    conn = connect()
    migrate(conn, MIGRATIONS[:16])
    conn.execute("INSERT INTO artifacts (id, data) VALUES (?, ?)", (NOTE_ID, json.dumps({"id": NOTE_ID, "input_hashes": [SHA_A, SHA_B]})))
    conn.executemany("INSERT INTO audit_log (at, event, subject, details_json) VALUES (?, ?, ?, ?)", [
        a_send("s1", [f"blob:{SHA_A}"]),
        a_send("s2", [f"artifact:{NOTE_ID}", f"blob:{SHA_C}"]),
        a_send("s3", [f"blob:{SHA_B}"], local=True),
        a_send("s4", ["artifact:00000000-0000-4000-8000-000000000000"]),
        ("2026-03-02T01:00:01Z", "provider_result", None, json.dumps({"call_id": "s1", "failed": "ProviderFailed"})),
    ])

    migrate(conn)

    assert sends_reached(conn) == [("s1", SHA_A), ("s2", SHA_A), ("s2", SHA_B), ("s2", SHA_C)]


def test_migration_0017_gives_a_new_database_an_empty_append_only_record_found_by_blob():
    old, new = connect(), connect()
    migrate(old, MIGRATIONS[:16])

    migrate(old)
    migrate(new)

    for conn in (old, new):
        assert user_version(conn) == len(MIGRATIONS) and sends_reached(conn) == []
        assert [row[1] for row in conn.execute("PRAGMA table_info(provider_send_blobs)")] == ["call_id", "sha256"]
        assert "provider_send_blobs_by_blob" in {row[1] for row in conn.execute("PRAGMA index_list(provider_send_blobs)")}
        conn.execute("INSERT INTO provider_send_blobs (call_id, sha256) VALUES ('s1', ?)", (SHA_A,))
        with pytest.raises(sqlite3.IntegrityError):
            conn.execute("INSERT INTO provider_send_blobs (call_id, sha256) VALUES ('s1', ?)", (SHA_A,))
        with pytest.raises(sqlite3.IntegrityError, match="append-only"):
            conn.execute("UPDATE provider_send_blobs SET sha256 = ?", (SHA_B,))
        with pytest.raises(sqlite3.IntegrityError, match="append-only"):
            conn.execute("DELETE FROM provider_send_blobs")


def test_migration_0017_records_a_blob_an_earlier_send_reached_twice_once():
    """Review #6: an Ask that sent a transcript and the AI note made of it, and named the segment too, reached the
    segment three ways; the backfill writes it once, so the migration does not stop on the primary key."""
    segment, transcript, note = "d" * 64, "11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222"
    conn = connect()
    migrate(conn, MIGRATIONS[:16])
    for artifact_id in (transcript, note):
        conn.execute("INSERT INTO artifacts (id, data) VALUES (?, ?)", (artifact_id, json.dumps({"id": artifact_id, "input_hashes": [segment]})))
    conn.execute("INSERT INTO audit_log (at, event, subject, details_json) VALUES (?, ?, ?, ?)",
                 a_send("q1", [f"artifact:{transcript}", f"artifact:{note}", f"blob:{segment}", f"blob:{segment}"]))

    migrate(conn)

    assert sends_reached(conn) == [("q1", segment)]


def test_migration_0018_gives_a_new_and_an_older_database_an_empty_append_only_record_of_course_default_saves():
    """#8 decision 32(b): the Hub's own record of each course default its Item form saved, one row a form."""
    old, new = connect(), connect()
    migrate(old, MIGRATIONS[:17])

    migrate(old)
    migrate(new)

    for conn in (old, new):
        assert user_version(conn) == len(MIGRATIONS)
        assert [row[1] for row in conn.execute("PRAGMA table_info(course_default_policy_saves)")] == [
            "mutation_id", "course_id", "from_policy", "to_policy", "confirmed", "at"]
        assert conn.execute("SELECT count(*) FROM course_default_policy_saves").fetchone() == (0,)
        row = (NOTE_ID, NOTE_ID, "local_only", "cloud_allowed", 1, "2026-03-02T01:00:00.000Z")
        conn.execute("INSERT INTO course_default_policy_saves VALUES (?, ?, ?, ?, ?, ?)", row)
        with pytest.raises(sqlite3.IntegrityError):
            conn.execute("INSERT INTO course_default_policy_saves VALUES (?, ?, ?, ?, ?, ?)", row)
        with pytest.raises(sqlite3.IntegrityError, match="append-only"):
            conn.execute("UPDATE course_default_policy_saves SET confirmed = 0")
        with pytest.raises(sqlite3.IntegrityError, match="append-only"):
            conn.execute("DELETE FROM course_default_policy_saves")
        with pytest.raises(sqlite3.IntegrityError, match="CHECK"):
            conn.execute("INSERT INTO course_default_policy_saves VALUES (?, ?, 'local_only', 'cloud_allowed', 0, ?)", (SHA_A, NOTE_ID, row[5]))


def test_migration_0019_adds_the_recalls_and_leaves_every_row_a_hub_holds_as_it_was():
    """#66 decision 2: a Hub that holds cards already, made before it took recalls, keeps them and its feed."""
    old, new = connect(), connect()
    migrate(old, MIGRATIONS[:18])
    card = json.dumps({"id": NOTE_ID, "kind": "flashcard", "title": "스택의 연산은?", "fields": {}, "rev": 1})
    old.execute("INSERT INTO items (id, data) VALUES (?, ?)", (NOTE_ID, card))
    old.execute("INSERT INTO sync_index (entity, id, rev, deleted) VALUES ('item', ?, 1, 0)", (NOTE_ID,))
    held = [old.execute(f"SELECT * FROM {table}").fetchall() for table in ("items", "sync_index", "hub_state")]

    migrate(old)
    migrate(new)

    assert [old.execute(f"SELECT * FROM {table}").fetchall() for table in ("items", "sync_index", "hub_state")] == held
    for conn in (old, new):
        assert user_version(conn) == len(MIGRATIONS)
        assert conn.execute("SELECT count(*) FROM recalls").fetchone() == (0,)
        conn.execute("INSERT INTO recalls (id, data) VALUES ('r', ?)", (json.dumps({"id": "r", "item_id": NOTE_ID, "rating": "good"}),))
        assert conn.execute("SELECT id FROM recalls WHERE item_id = ?", (NOTE_ID,)).fetchall() == [("r",)]
        [(*_, plan)] = conn.execute("EXPLAIN QUERY PLAN SELECT id FROM recalls WHERE item_id = ?", (NOTE_ID,)).fetchall()
        assert "recalls_by_item" in plan
