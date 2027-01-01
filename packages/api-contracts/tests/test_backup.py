"""The shape of a backup (D54, backup/README.md): enough to make the owner again, and refused when it is not one.

The fixtures are made by services/agent/tests/backup_fixtures.py, whose stores and answers are the Hub's.
"""

import copy
import json
import os
import re
import sqlite3
import subprocess

import pytest
from backup_repository import (
    BACKUP, LIMITS, MANIFEST, ROWS, Refused, blob_sha, bundles, bytes_of, changes, fetched, files_of, folders_of, made_by_app, next_backup, path_of, read, read_manifest, read_original, store_of, tree_sha,
)
from test_ddl import DDL, columns, tables

from campuslife_contracts import canonical_json, contract_root
from campuslife_contracts.jsonio import read_strict

OWNER = contract_root() / "owner"
FIXTURES = {path.relative_to(BACKUP / "fixtures").as_posix().removesuffix(".json"): path for path in sorted((BACKUP / "fixtures").rglob("*.json"))}
README = (BACKUP / "README.md").read_text(encoding="utf-8")
STORES = {
    f"{path.relative_to(OWNER / 'vectors').as_posix()} {moment}": (path, moment)
    for path in sorted((OWNER / "vectors").rglob("*.json"))
    for moment in ("before", "after") if moment in read_strict(path)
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
    for tree in ("head", "sent"):
        if loaded.get(tree) is not None:
            loaded[tree] = {path: text if text is None else text.encode() for path, text in loaded[tree].items()}
    return loaded


def committed(head, sent):
    """The tree GitHub makes of a base and what is sent: None takes a file away."""
    return {path: data for path, data in {**head, **(sent or {})}.items() if data is not None}


def rows_in(files):
    return {path: data for path, data in files.items() if path.startswith(ROWS)}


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


@pytest.mark.parametrize("name", of("next"))
def test_the_next_commit_holds_the_rows_of_this_phone_and_nothing_else_or_the_user_is_asked(name):
    asked = fixture(name)
    try:
        sent = next_backup(asked["commit"], asked["head"], asked["store"], asked["manifest"], asked["over"])
    except Refused as why:
        assert asked == {**asked, "reason": why.reason} and "sent" not in asked
        return

    assert sent == asked["sent"]
    after = committed(asked["head"], sent)
    assert rows_in(after) == rows_in(files_of(asked["store"], asked["manifest"]))
    assert read_manifest(after)["epoch"] == asked["manifest"]["epoch"]
    assert read(after) == asked["store"]
    assert {path: data for path, data in after.items() if not path.startswith("campuslife/")} == {path: data for path, data in asked["head"].items() if not path.startswith("campuslife/")}
    assert folders_of(after)["campuslife"].get("rows", (None, None))[1] == asked["rows_tree"]


def test_when_the_user_is_asked():
    """Said here too, as the generator takes the reasons from the reference."""
    assert {name.removeprefix("next/"): fixture(name)["reason"] for name in of("next") if "reason" in fixture(name)} == {
        "takeover_of_a_newer_commit": "another_phone", "old_phone_after_a_takeover": "another_phone", "behind_its_own_backup": "behind",
        "lost_a_row_and_wrote_as_many": "behind", "row_added_by_another": "behind", "only_a_file_of_another_among_the_rows": "unreadable_head",
        "manifest_too_long": "newer_format", "manifest_too_long_chosen": "newer_format",
        "manifest_cut_short": "unreadable_head", "manifest_taken_away": "unreadable_head", "written_by_a_newer_app": "newer_format",
    }
    assert [name for name in of("next") if fixture(name).get("sent", "") is None] == ["next/nothing_new"]


OLD, NEW = {**SAID}, {**SAID, "epoch": "30000000-0000-4000-8000-000000000003"}


def written_on(store, index, title):
    """One more write, in the Item at index."""
    store = copy.deepcopy(store)
    store["change_seq"] += 1
    row = [row for row in sorted(store["entity_cache"], key=lambda row: row["id"]) if row["entity"] == "item"][index]
    row["rev"] = row["data"]["rev"] = store["change_seq"]
    row["data"]["title"] = title
    store["entity_cache"].sort(key=lambda row: row["rev"])
    return store


def written_times(store, writes):
    for index in range(writes):
        store = written_on(store, index + 1, f"다음 글 {index}")
    return store


@pytest.mark.parametrize("writes", [0, 1, 2])
@pytest.mark.parametrize("why", ["restored from the commit before an unreadable head", "restored before the old phone wrote once more"])
def test_a_restored_phone_asks_before_it_writes_over_what_it_was_not_restored_from(writes, why):
    store = fixture("written/small")["store"]
    head = files_of(written_on(store, 0, "옛 휴대폰의 글"), OLD)
    if why.startswith("restored from"):
        head[path_of("recall", next(row["id"] for row in store["entity_cache"] if row["entity"] == "recall"))] = b"{"
    mine = written_times(store, writes)

    with pytest.raises(Refused, match="another_phone"):
        next_backup("b" * 40, head, mine, NEW, over="a" * 40)
    chosen = committed(head, next_backup("b" * 40, head, mine, NEW, over="b" * 40))

    assert read(chosen) == mine
    again = written_on(mine, 0, "그 뒤의 글")
    assert read(committed(chosen, next_backup("c" * 40, chosen, again, NEW))) == again


@pytest.mark.parametrize("writes", [0, 1, 2])
def test_a_phone_whose_last_writes_were_lost_asks_or_backs_up_what_it_has(writes):
    """owner.sql: a -wal cut short takes the newest rows with nothing said, and the epoch stays."""
    store = fixture("written/small")["store"]
    head = files_of(written_on(store, 0, "잃은 글"), OLD)
    mine = written_times(store, writes)
    if mine["change_seq"] < read_manifest(head)["change_seq"]:
        with pytest.raises(Refused, match="behind"):
            next_backup("b" * 40, head, mine, OLD)
        over = "b" * 40
    else:
        over = None

    assert read(committed(head, next_backup("b" * 40, head, mine, OLD, over=over))) == mine


def lost_row_and(writes):
    """A commit with an Item the phone wrote and lost, and the phone after that many writes more."""
    store = fixture("written/small")["store"]
    more = copy.deepcopy(store)
    row = copy.deepcopy(next(row for row in more["entity_cache"] if row["entity"] == "item"))
    row["id"] = row["data"]["id"] = "10000000-0000-4000-8000-0000000000ff"
    more["change_seq"] = row["rev"] = row["data"]["rev"] = store["change_seq"] + 1
    more["entity_cache"].append(row)
    more["created_content"].append({"entity": "item", "id": row["id"], "content_sha256": "0" * 64})
    return files_of(more, OLD), row, written_times(store, writes)


@pytest.mark.parametrize("new_row", [False, True])
@pytest.mark.parametrize("writes", [0, 1, 2])
def test_a_phone_that_lost_a_new_row_asks_before_it_takes_it_out_of_the_backup(writes, new_row):
    """Also when it wrote a new row since, so that the two have as many."""
    head, lost, mine = lost_row_and(writes)
    if new_row:
        other = "10000000-0000-4000-8000-0000000000fe"
        mine["change_seq"] += 1
        mine["entity_cache"].append({**lost, "id": other, "rev": mine["change_seq"], "data": {**lost["data"], "id": other, "rev": mine["change_seq"]}})
        mine["created_content"].append({"entity": "item", "id": other, "content_sha256": "1" * 64})

    with pytest.raises(Refused, match="behind"):
        next_backup("b" * 40, head, mine, OLD)
    after = read(committed(head, next_backup("b" * 40, head, mine, OLD, over="b" * 40)))
    assert lost["id"] not in {row["id"] for row in after["entity_cache"]} and after["change_seq"] == mine["change_seq"]


@pytest.mark.parametrize(
    "path",
    ["item/{h}.json", "item/00/{h}.json", "item/{h2}/{h}.JSON", "item/{h2}/{h}.json.txt", "item/{h2}/x{h}.json", "Item/{h2}/{h}.json", "a/item/{h2}/{h}.json", "item/{h2}/{upper}.json"],
)
def test_what_is_no_name_of_a_row_is_taken_out_without_asking(path):
    store = fixture("written/small")["store"]
    h = "7f" + "a" * 62
    stray = ROWS + path.format(h=h, h2=h[:2], upper=h.upper())
    head = {**files_of(store, OLD), stray: b"{}"}

    assert next_backup("b" * 40, head, store, OLD)[stray] is None


@pytest.mark.parametrize("path", sorted({path for path, _ in STORES.values()}), ids=lambda path: path.stem)
def test_no_row_leaves_the_owner_without_a_record(path):
    """What lets a file of a row the phone does not have mean a lost row, in one epoch."""
    vector = read_strict(path)
    before, after = ({(row["entity"], row["id"]) for table in ("entity_cache", "tombstone") for row in vector[moment][table]} if moment in vector else set() for moment in ("before", "after"))

    assert "after" not in vector or before <= after


@pytest.mark.parametrize("over", [None, "b" * 40])
def test_a_manifest_longer_than_any_format_has_is_never_written_over(over):
    store = fixture("written/small")["store"]
    head = {**files_of(store, OLD), MANIFEST: json.dumps({"format": 2, "more": "a" * LIMITS["manifest_bytes"]}).encode()}

    with pytest.raises(Refused, match="newer_format"):
        next_backup("b" * 40, head, store, OLD, over)


def test_what_goes_is_sent_before_what_comes():
    store = fixture("written/small")["store"]
    mine = files_of(store, OLD)
    first, *_, last = rows_in(mine)
    folder = first.rpartition("/")[0]
    head = {path: data for path, data in mine.items() if not path.startswith(f"{folder}/") and path != last} | {folder: b"a file", f"{last}/a": b""}

    sent = next_backup("b" * 40, head, store, OLD)

    assert list(sent)[:2] == sorted([folder, f"{last}/a"])
    assert {folder, f"{last}/a"} == {path for path, data in sent.items() if data is None}


@pytest.mark.parametrize("change", [{"change_seq": 1}, {"rows": 1}, {"epoch": NEW["epoch"]}])
def test_a_manifest_that_says_something_else_of_the_rows_is_written_again(change):
    store = fixture("written/small")["store"]
    head = files_of(store, OLD)
    head[MANIFEST] = json.dumps({**json.loads(head[MANIFEST]), **change}).encode()

    assert set(next_backup("b" * 40, head, store, OLD, over="b" * 40)) == {MANIFEST}


def test_the_number_of_the_repository_is_written_once_it_is_known():
    store = fixture("written/small")["store"]

    assert set(next_backup("b" * 40, files_of(store, OLD), store, {**OLD, "made_repository_id": 9_000_000_000_000_001})) == {MANIFEST}


def test_another_name_of_the_phone_alone_is_no_commit():
    store = fixture("written/small")["store"]

    assert next_backup("b" * 40, files_of(store, OLD), store, {**OLD, "device_name": "다른 이름"}) is None


def put(db, store):
    """Makes the database hold store, in one transaction."""
    db.execute("BEGIN IMMEDIATE")
    for table in ("owner", "entity_cache", "tombstone", "created_content"):
        db.execute(f"DELETE FROM {table}")  # noqa: S608
    db.execute("INSERT INTO owner VALUES (0, ?, ?, 'a phone', ?)", (OLD["hub_id"], OLD["epoch"], store["change_seq"]))
    db.executemany("INSERT INTO entity_cache VALUES (:entity, :id, :rev, :data)", [{**row, "data": canonical_json(row["data"]).decode()} for row in store["entity_cache"]])
    db.executemany("INSERT INTO tombstone VALUES (:entity, :id, :rev, :purged_at)", store["tombstone"])
    db.executemany("INSERT INTO created_content VALUES (:entity, :id, :content_sha256)", store["created_content"])
    db.execute("COMMIT")


@pytest.mark.parametrize("until", range(4))
@pytest.mark.parametrize("name", ["apply/create_tag", "apply/delete_tag", "apply/patch_capture"])
def test_a_write_while_the_rows_are_read_is_in_this_backup_or_the_next_and_never_in_part(tmp_path, name, until):
    vector = read_strict(OWNER / "vectors" / f"{name}.json")
    before, after = ({key: value for key, value in vector[moment].items() if key != "answered"} for moment in ("before", "after"))
    assert before != after
    reader, writer = (sqlite3.connect(tmp_path / "owner.db", isolation_level=None) for _ in range(2))
    try:
        writer.execute("PRAGMA journal_mode = WAL")
        for ddl in (DDL, OWNER / "owner.sql"):
            writer.executescript(ddl.read_text(encoding="utf-8"))
        put(writer, before)
        asked = []

        def writes(statement):
            if statement.startswith("SELECT"):
                if len(asked) == until:
                    put(writer, after)
                asked.append(statement)

        reader.set_trace_callback(writes)
        store = store_of(reader)
    finally:
        reader.close()
        writer.close()

    assert len(asked) == 4
    assert store in (before, after)
    assert read(files_of(store, OLD)) == store


@pytest.mark.parametrize("torn", ["the rows after a write and change_seq before it", "change_seq after a write and the rows before it", "a row and its record"])
def test_rows_that_are_of_no_one_moment_are_not_sent(torn):
    store = fixture("written/small")["store"]
    if torn.startswith("the rows"):
        store = {**written_on(store, 0, "새 글"), "change_seq": store["change_seq"]}
    elif torn.startswith("change_seq"):
        store["change_seq"] += 1
    else:
        row = store["entity_cache"][0]
        store["tombstone"].append({"entity": row["entity"], "id": row["id"], "rev": store["change_seq"] + 1, "purged_at": None})
        store["change_seq"] += 1

    with pytest.raises(ValueError, match="of one moment"):
        files_of(store, OLD)


def test_what_git_calls_a_file_and_a_folder(tmp_path):
    files = {
        **fixture("read/from_a_newer_app")["files"], "campuslife/rows/item.txt": b"before item/ in git's order\n", "campuslife/rows/item0": b"", "campuslife/rows/가나다.md": "줄\r\n".encode(),
    }
    env = {name: value for name, value in os.environ.items() if not name.startswith("GIT_")}

    def git(*args, given=b""):
        return subprocess.run(["git", "-C", str(tmp_path), *args], input=given, capture_output=True, check=True, env=env).stdout.decode().strip()

    git("init", "-q")
    shas = {path: git("hash-object", "-w", "--stdin", "--no-filters", given=data) for path, data in files.items()}
    git("update-index", "--index-info", given="".join(f"100644 {sha}\t{path}\n" for path, sha in shas.items()).encode())
    top = git("write-tree")
    folders = folders_of(files)

    assert {path: blob_sha(data) for path, data in files.items()} == shas
    assert {path: tree_sha(entries) for path, entries in folders.items()} == {path: git("rev-parse", f"{top}:{path}") for path in folders}


def test_a_file_where_a_folder_belongs_and_a_folder_where_a_file_does_make_way():
    mine = files_of(fixture("written/small")["store"], OLD)
    first, second, *_ = rows_in(mine)
    folder = first.rpartition("/")[0]
    head = {path: data for path, data in mine.items() if not path.startswith(f"{folder}/") and path != second} | {folder: b"a file", f"{second}/a": b"", f"{second}/b": b""}

    sent = changes(lambda path: folders_of(head)[path], mine)

    assert sent == {folder: None, f"{second}/a": None, f"{second}/b": None} | {path: data for path, data in mine.items() if path not in head}


def test_a_row_that_is_a_link_or_a_program_is_sent_anew():
    """git lists the same bytes under another mode."""
    files = files_of(fixture("written/small")["store"], OLD)
    row, *_ = rows_in(files)
    for mode in ("100755", "120000"):
        folders = folders_of(files)
        folder, _, name = row.rpartition("/")
        folders[folder][name] = (mode, folders[folder][name][1])
        while "/" in folder:
            (above, _, held) = folder.rpartition("/")
            folders[above][held] = ("40000", tree_sha(folders[folder]))
            folder = above

        assert changes(folders.__getitem__, files) == {row: files[row]}


def many_rows(count):
    """Rows as long as the 14,240 of a term that were made up for #312, 540 bytes each."""
    return {f"{ROWS}item/{number % 256:02x}/{number:064x}.json": b"a" * 540 for number in range(count)}


def test_a_first_backup_of_15000_rows_fits_what_github_lets_create_in_a_minute():
    sent = bundles({**many_rows(15_000), MANIFEST: b"{}"})

    assert len(sent) + 2 == 33, "the README says so: the trees, the commit and the ref"
    assert len(sent) + 2 <= 80
    assert {path: data for request in sent for path, data in request.items()} == {**many_rows(15_000), MANIFEST: b"{}"}


def test_no_request_has_over_a_megabyte_of_text_but_that_of_one_row_which_has():
    sizes = [400_000, 600_000, 1, 2_000_000, 1]

    assert [[len(data) for data in request.values()] for request in bundles({str(number): b"a" * size for number, size in enumerate(sizes)})] == [[400_000, 600_000], [1], [2_000_000], [1]]


def test_only_the_folders_that_differ_are_asked_for():
    """A request each: what is the same is known by the sha of the folder above it."""
    store = fixture("written/small")["store"]
    head, mine = files_of(store, OLD), written_on(store, 0, "새 글")
    (changed,) = [path for path in rows_in(files_of(mine, OLD)) if files_of(mine, OLD)[path] != head[path]]
    asked = []

    def listing(folder):
        asked.append(folder)
        return folders_of(head)[folder]

    assert set(changes(listing, files_of(mine, OLD))) == {changed}
    assert asked == ["campuslife", "campuslife/rows", "campuslife/rows/item", changed.rpartition("/")[0]]
    asked.clear()
    assert changes(listing, head) == {}
    assert asked == ["campuslife"]


def test_a_file_the_archive_changed_or_left_out_is_fetched_as_the_commit_has_it():
    """.gitattributes of the repository's owner: ident and export-subst change a text, export-ignore leaves it out."""
    files = fixture("written/small")["files"]
    changed, missing, *_ = rows_in(files)
    archive = {path: data for path, data in files.items() if path != missing} | {changed: files[changed] + b"$Id$", "README.md": b"not ours"}
    blobs = {path: blob_sha(data) for path, data in files.items()}
    asked = []

    def blob(sha):
        asked.append(sha)
        return next(data for data in files.values() if blob_sha(data) == sha)

    assert fetched(blobs, archive, blob) == files
    assert sorted(asked) == sorted([blobs[changed], blobs[missing]])
    with pytest.raises(ValueError, match="fetched again"):
        fetched(blobs, archive, lambda sha: b"cut short")


def test_the_next_backup_changes_the_files_of_what_was_written_since_and_the_manifest():
    first, second = fixture("written/small"), fixture("written/after_a_purge")
    since = first["store"]["change_seq"]
    written = {path_of(row["entity"], row["id"]) for table in ("entity_cache", "tombstone") for row in second["store"][table] if row["rev"] > since}

    assert set(first["files"]) <= set(second["files"]), "a file never goes: a row leaves its deletion record"
    assert {path for path, data in second["files"].items() if data != first["files"].get(path)} == written | {MANIFEST}


@pytest.mark.parametrize(("before", "name"), [
    ("written/small", "written/after_a_purge"), ("written/small", "written/after_a_purge_that_keeps"),
    ("written/after_a_file_is_named", "written/after_a_capture_purge"),
])
def test_the_backup_after_a_purge_holds_no_word_of_what_it_took_and_those_of_what_stays(before, name):
    first, second = fixture(before), fixture(name)

    def said_in(files, word):
        return [path for path, data in files.items() if word in f"{path}\n{data.decode()}"]

    assert second["forgotten"]
    for word in second["forgotten"]:
        assert said_in(first["files"], word)
        assert said_in(second["files"], word) == []
    for word in second["stays"]:
        assert said_in(first["files"], word)
        assert said_in(second["files"], word)


def test_the_title_of_a_file_and_the_record_of_a_deleted_capture_are_in_the_backup():
    """Both came with D55: the title is of the row, and the record says when it went and the hash of what it first was, and no word of it."""
    capture, photo = "c0000000-0000-4000-8000-000000000001", "a0000000-0000-4000-8000-000000000001"
    named, gone = fixture("written/after_a_file_is_named")["files"], fixture("written/after_a_capture_purge")["files"]

    assert json.loads(named[path_of("attachment", photo)])["data"]["title"] == "트리를 그린 칠판"
    for entity, id in (("capture", capture), ("attachment", photo)):
        record = json.loads(gone[path_of(entity, id)])
        assert (record["deleted"], "data" in record) == (True, False)
        assert "purged_at" in record
        assert ("content_sha256" in record) == (entity == "capture")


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
    shown = {fixture(name)["reason"] for name in [*of("refused"), *of("next")] if "reason" in fixture(name)} | {fixture(name)["answer"] for name in of("originals")} - {"whole"}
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
