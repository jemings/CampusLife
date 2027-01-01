"""The contract of the device that owns the data (D50): owner/owner.sql, and that owner/vectors are what it can hold.

The Hub answers the vectors in its own tests (services/agent/tests/test_owner_vectors.py). Here each is held to the
schemas and to the tables, so a reader of either can take the other as it is.
"""

import json
import sqlite3
from pathlib import Path

import pytest
from test_ddl import DDL, assert_only_what_room_can_declare, columns, tables

from campuslife_contracts import Rule, canonical_json, validate
from campuslife_contracts.jsonio import loads_strict, read_strict

OWNER = Path(__file__).resolve().parents[1] / "owner"
VECTORS = {path.relative_to(OWNER / "vectors").as_posix(): path for path in sorted((OWNER / "vectors").rglob("*")) if path.is_file()}

ROWS = {"change_seq", "entity_cache", "tombstone", "created_content"}
MEMBERS = {
    "apply": {"about", "now", "device_id", "stored_blobs", "answered", "before", "batch", "results", "after"},
    "purge": {"about", "now", "stored_blobs", "before", "purge", "result", "removed_blobs", "after"},
    "purge_capture": {"about", "now", "stored_blobs", "before", "capture_id", "result", "removed_blobs", "after"},
    "expire": {"about", "now", "before", "expired", "after"},
    "media_type": {"about", "bytes", "original_filename", "declared_mime", "detected_mime"},
    "canonical_json": {"about", "json", "canonical", "sha256"},
}
# The Items the user lets go of now; without them, those whose thirty days are over.
MAY_HAVE = {"expire": {"item_ids"}}
ROW_SCHEMAS = {
    "capture": "capture/capture", "attachment": "capture/attachment", "item": "item/item", "relation": "relation/relation", "tag": "tag/tag",
    "recall": "recall/recall", "conflict_record": "conflict_record/conflict_record",
}


def of(*operations):
    return [name for name in VECTORS if name.split("/")[0] in operations]


KEY_1, KEY_2, SET, MAY_BE_NULL = "key 1", "key 2", "set", "may be null"
TEXT, INTEGER = "TEXT", "INTEGER"


def described(db, table):
    """What each column of a table is: its type, and its place in the primary key or whether it is always set."""
    described = {}
    for _, name, type_, not_null, _, key in db.execute(f"PRAGMA table_info({table})"):
        assert not_null or not key, "a key is never null"
        described[name] = type_, f"key {key}" if key else SET if not_null else MAY_BE_NULL
    return described


def read(name):
    return read_strict(VECTORS[name])


@pytest.fixture
def db():
    connection = sqlite3.connect(":memory:")
    for ddl in (DDL, OWNER / "owner.sql"):
        connection.executescript(ddl.read_text(encoding="utf-8"))
    yield connection
    connection.close()


def test_the_owner_has_six_tables_beside_a_clients(db):
    of_a_client = {"meta", "entity_cache", "mutation_outbox", "blob_transfer", "local_capture", "local_attachment"}

    of_the_owner = ("owner", "tombstone", "created_content", "owner_look", "purged_blob", "emptied_log")
    assert tables(db) - of_a_client == set(of_the_owner)
    assert {table: described(db, table) for table in of_the_owner} == {
        "owner": {"id": (INTEGER, KEY_1), "hub_id": (TEXT, SET), "epoch": (TEXT, SET), "device_id": (TEXT, SET), "change_seq": (INTEGER, SET)},
        "tombstone": {"entity": (TEXT, KEY_1), "id": (TEXT, KEY_2), "rev": (INTEGER, SET), "purged_at": (TEXT, MAY_BE_NULL)},
        "created_content": {"entity": (TEXT, KEY_1), "id": (TEXT, KEY_2), "content_sha256": (TEXT, SET)},
        "owner_look": {"steady_ms": (INTEGER, KEY_1), "elapsed_ms": (INTEGER, SET), "change_seq": (INTEGER, SET), "outbox_seq": (INTEGER, SET)},
        "purged_blob": {"sha256": (TEXT, KEY_1), "written_ms": (INTEGER, SET)},
        "emptied_log": {"id": (INTEGER, KEY_1), "change_seq": (INTEGER, SET)},
    }


def test_the_owners_ddl_uses_only_what_room_can_declare(db):
    assert_only_what_room_can_declare(db)


def test_every_file_is_a_vector_of_a_known_operation():
    assert {name.split("/")[0] for name in VECTORS} == set(MEMBERS)
    assert [name for name in VECTORS if name.count("/") != 1 or not name.endswith(".json")] == []


@pytest.mark.parametrize("name", VECTORS)
def test_a_vector_has_the_members_of_its_operation_and_says_what_it_shows(name):
    vector = read(name)

    operation = name.split("/")[0]
    assert set(vector) - MAY_HAVE.get(operation, set()) == MEMBERS[operation]
    assert vector["about"].endswith(".")


@pytest.mark.parametrize("moment", ["before", "after"])
@pytest.mark.parametrize("name", of("apply", "purge", "purge_capture", "expire"))
def test_the_tables_hold_the_rows_of_a_vector_as_they_are(db, name, moment):
    rows = read(name)[moment]

    assert set(rows) == ROWS | ({"answered"} if name.startswith("apply/") and moment == "after" else set())
    for table in ("entity_cache", "tombstone", "created_content"):
        for row in rows[table]:
            assert set(row) == set(columns(db, table))
            values = [json.dumps(value, ensure_ascii=False) if name == "data" else value for name, value in row.items()]
            db.execute(f"INSERT INTO {table} ({', '.join(row)}) VALUES ({', '.join('?' * len(row))})", values)

    here = [(row["entity"], row["id"]) for table in ("entity_cache", "tombstone") for row in rows[table]]
    revs = [row["rev"] for table in ("entity_cache", "tombstone") for row in rows[table]]
    assert len(set(here)) == len(here), "a row is there or it is deleted"
    assert len(set(revs)) == len(revs)
    assert rows["change_seq"] == max(revs, default=0), "every write gives a row or a tombstone the next change_seq"


@pytest.mark.parametrize("name", of("apply", "purge", "purge_capture", "expire"))
def test_the_rows_of_a_vector_are_those_of_the_changes_feed(name):
    vector = read(name)

    for row in [*vector["before"]["entity_cache"], *vector["after"]["entity_cache"]]:
        assert validate(ROW_SCHEMAS[row["entity"]], row["data"]) == []
        assert row["data"]["id"] == row["id"]
        assert row["data"].get("rev") == (row["rev"] if row["entity"] == "item" else None)


@pytest.mark.parametrize("name", of("apply"))
def test_a_mutation_breaks_the_contract_only_where_its_vector_says_so(name):
    """Of several reasons schema is said first and then owner."""
    vector = read(name)

    for mutation, result in zip(vector["batch"], vector["results"], strict=True):
        assert validate("mutation/result", result) == []
        assert result["mutation_id"] == mutation["mutation_id"]
        broken = {getattr(violation, "rule", None) for violation in validate("mutation/mutation", mutation)}
        reason = "schema" if broken - {Rule.OWNER, Rule.NFC} else "owner" if Rule.OWNER in broken else "not_canonical"
        assert not broken or result["reason"] == reason


@pytest.mark.parametrize("name", of("apply"))
def test_what_a_vector_remembers_is_what_was_answered(name):
    """Every answer but retry and not_attempted, which are said again when the Mutation comes again, and no duplicate."""
    vector = read(name)
    given = {answer["mutation_id"]: answer for answer in vector["answered"]}
    new = {result["mutation_id"]: result for result in vector["results"] if result["result"] not in ("retry", "not_attempted", "duplicate")}

    assert {answer["mutation_id"]: answer for answer in vector["after"]["answered"]} == given | new


@pytest.mark.parametrize("name", of("canonical_json"))
def test_the_reference_gives_the_canonical_form_of_a_vector(name):
    vector = read(name)

    assert canonical_json(loads_strict(vector["json"])).decode("utf-8") == vector["canonical"]
