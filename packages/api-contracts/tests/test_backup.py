"""The shape of a backup (D54, backup/README.md): enough to make the owner again, and refused when it is not one.

The fixtures are made by services/agent/tests/backup_fixtures.py, whose stores and answers are the Hub's.
"""

import json
import re
import sqlite3

import pytest
from backup_repository import BACKUP, LIMITS, MANIFEST, Refused, bytes_of, files_of, made_by_app, path_of, read, read_manifest, read_original
from test_ddl import DDL, columns, tables

from campuslife_contracts import canonical_json, contract_root
from campuslife_contracts.jsonio import read_strict

OWNER = contract_root() / "owner"
FIXTURES = {path.relative_to(BACKUP / "fixtures").as_posix().removesuffix(".json"): path for path in sorted((BACKUP / "fixtures").rglob("*.json"))}
README = (BACKUP / "README.md").read_text(encoding="utf-8")
STORES = {
    f"{path.relative_to(OWNER / 'vectors').as_posix()} {moment}": (path, moment)
    for operation in ("apply", "purge", "expire")
    for path in sorted((OWNER / "vectors" / operation).glob("*.json"))
    for moment in ("before", "after")
}
SAID = {
    "hub_id": "20000000-0000-4000-8000-000000000001", "epoch": "20000000-0000-4000-8000-000000000002",
    "backed_up_at": "2027-01-01T00:00:00.000Z", "device_name": "시험용 휴대폰",
}


def of(kind):
    return [name for name in FIXTURES if name.startswith(f"{kind}/")]


def fixture(name):
    """A fixture, its files as bytes."""
    loaded = read_strict(FIXTURES[name])
    if "files" in loaded:
        loaded["files"] = {path: text.encode() if isinstance(text, str) else bytes_of(text) for path, text in loaded["files"].items()}
    return loaded


@pytest.mark.parametrize("name", STORES)
def test_a_store_of_an_owner_vector_comes_back_from_its_files_alone(name):
    """The applier answers from these tables, the clock and the files, so an owner made again answers every vector as before."""
    path, moment = STORES[name]
    store = read_strict(path)[moment]
    store.pop("answered", None)

    assert read(files_of(store, SAID)) == store


@pytest.mark.parametrize(
    ("entity", "id", "path"),
    [
        ("tag", "70000000-0000-4000-8000-000000000001", "tag/d4/d4312aa5d4eb7d9d089a8b5bbf200dd0569c7b4888b0ffec545b0f09292d38cd"),
        ("relation", "item:10000000-0000-4000-8000-000000000004|tagged|tag:70000000-0000-4000-8000-000000000001", "relation/d4/d45057950413a1137113aa0f7d0cfada59055bcd4eb4716b720bfb67930ee297"),
        ("quiz", "../퀴즈|1", "quiz/3a/3a75bf8e66f9268530dc3713f4b827bcc9de7d84a743d2952e6beb12eb789c24"),
    ],
)
def test_a_file_is_named_by_the_sha256_of_the_id_whatever_the_entity(entity, id, path):
    assert path_of(entity, id) == f"campuslife/rows/{path}.json"


@pytest.mark.parametrize("name", of("written"))
def test_a_store_is_these_files_and_no_others(name):
    written = fixture(name)

    assert files_of(written["store"], json.loads(written["files"][MANIFEST])) == written["files"]


@pytest.mark.parametrize("name", [*of("written"), *of("read")])
def test_the_files_are_the_store_again(name):
    backup = fixture(name)

    assert read(backup["files"]) == backup["store"]


@pytest.mark.parametrize("name", of("read"))
def test_the_history_is_the_apps_to_erase_only_in_the_repository_it_made(name):
    backup = fixture(name)

    assert made_by_app(read_manifest(backup["files"]), backup["repository_id"]) is backup["made_by_app"]


def test_the_next_backup_changes_the_files_of_what_was_written_since_and_the_manifest():
    first, second = fixture("written/small"), fixture("written/after_a_purge")
    since = first["store"]["change_seq"]
    written = {path_of(row["entity"], row["id"]) for table in ("entity_cache", "tombstone") for row in second["store"][table] if row["rev"] > since}

    assert set(first["files"]) <= set(second["files"]), "a file never goes: a row leaves its deletion record"
    assert {path for path, data in second["files"].items() if data != first["files"].get(path)} == written | {MANIFEST}


def test_the_backup_after_a_purge_holds_no_word_of_what_it_took():
    first, second = fixture("written/small"), fixture("written/after_a_purge")

    def said_in(files, word):
        return [path for path, data in files.items() if word in f"{path}\n{data.decode()}"]

    assert second["forgotten"]
    for word in second["forgotten"]:
        assert said_in(first["files"], word)
        assert said_in(second["files"], word) == []


def test_a_row_is_the_same_bytes_however_its_members_and_numbers_were_written():
    store = fixture("written/small")["store"]
    turned = {**store, "entity_cache": [dict(reversed(row.items())) | {"data": dict(reversed(row["data"].items()))} for row in reversed(store["entity_cache"])]}

    assert files_of(turned, SAID) == files_of(store, SAID)
    for path, data in files_of(store, SAID).items():
        assert canonical_json(json.loads(data)) == data, path


@pytest.mark.parametrize("name", of("refused"))
def test_what_is_no_whole_backup_is_refused(name):
    refused = fixture(name)

    with pytest.raises(Refused) as why:
        read(refused["files"])

    assert (why.value.reason, why.value.path) == (refused["reason"], refused["path"])


@pytest.mark.parametrize("name", of("originals"))
def test_an_original_is_taken_whole_or_not_at_all(name):
    asked = fixture(name)
    try:
        read_original(asked["sha256"], asked["releases"])
        answer = "whole"
    except Refused as why:
        answer = why.reason

    assert answer == asked["answer"]


@pytest.mark.parametrize(("size", "refused"), [(2_000_000, False), (2_000_001, True)])
def test_a_row_as_long_as_the_store_reads_back_fits_and_one_byte_more_does_not(size, refused):
    """The app's store refuses to write a row whose data is over 2,000,000 bytes (RoomOwnerStore)."""
    store = fixture("written/small")["store"]
    row = next(row for row in store["entity_cache"] if row["entity"] == "item")
    row["data"]["title"] = ""
    row["data"]["title"] = "a" * (size - len(canonical_json(row["data"])))
    files = files_of(store, SAID)

    if refused:
        with pytest.raises(Refused, match="too_large"):
            read(files)
    else:
        assert read(files) == store


def test_what_stands_beside_the_data_of_a_row_fits_in_the_rest_of_its_file():
    """An id of 250 characters that JSON writes in six bytes each."""
    beside = {"entity": "a" * 64, "id": "\x01" * 250, "rev": 2**63 - 1, "deleted": False, "data": {}, "content_sha256": "0" * 64}

    assert LIMITS["data_bytes"] + len(canonical_json(beside)) <= LIMITS["row_bytes"]


def test_every_reason_is_shown_by_a_fixture_and_has_words_for_the_user():
    shown = {fixture(name)["reason"] for name in of("refused")} | {fixture(name)["answer"] for name in of("originals")} - {"whole"}
    said = dict(re.findall(r"^\| `([a-z_]+)` \| \"(.+?)\"", README, re.MULTILINE))

    assert shown == set(said)


def test_the_readme_says_of_every_column_of_the_owner_where_it_is():
    db = sqlite3.connect(":memory:")
    for ddl in (DDL, OWNER / "owner.sql"):
        db.executescript(ddl.read_text(encoding="utf-8"))
    there = {(table, column) for table in tables(db) for column in columns(db, table)}
    db.close()
    rows = re.findall(r"^\| `(\w+)` \| ((?:`\w+`(?:, )?)+) \| (?:백업|새로 만듦|두고 감)", README, re.MULTILINE)
    placed = [(table, column) for table, listed in rows for column in re.findall(r"`(\w+)`", listed)]

    assert sorted(placed) == sorted(there)


def test_no_account_and_no_repository_is_named():
    """The owner of this project's own repository is the one real account a mistake would bring in."""
    texts = {path.relative_to(BACKUP).as_posix(): path.read_text(encoding="utf-8") for path in BACKUP.rglob("*") if path.is_file()}
    texts["DECISIONS D54"] = (contract_root().parents[1] / "docs" / "DECISIONS.md").read_text(encoding="utf-8").split("\n## D54.")[1].split("\n## ")[0]
    (account,) = set(re.findall(r"github\.com/([\w-]+)/CampusLife\b", (contract_root().parents[1] / "README.md").read_text(encoding="utf-8")))
    real = re.compile(rf"\b{re.escape(account)}\b|github\.com/|\bgh[a-z]_\w|github_pat_|[\w.]+@[\w-]+\.\w", re.IGNORECASE)

    assert {name: found.group() for name, text in texts.items() if (found := real.search(text))} == {}
    numbers = {int(number) for text in texts.values() for number in re.findall(r'repository_id\\?": ?(\d+)', text)}
    assert numbers and min(numbers) >= 9 * 10**15, "GitHub has given out no number near these"
