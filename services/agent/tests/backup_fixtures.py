"""Writes the backup fixtures, packages/api-contracts/backup/fixtures (backup/README.md, D54).

    uv run python tests/backup_fixtures.py

The Hub makes the stores and answers what is written to them after a restore; the files of a backup are what the reference
beside the contract's tests (backup_repository.py) makes of a store. The files are the same bytes each time. A fixture is
changed here and never by hand. Every name, number and byte is made up.
"""

from __future__ import annotations

import hashlib
import json
import sys
import tempfile
import unicodedata
from collections.abc import Callable, Iterator, Mapping, Sequence
from pathlib import Path

from campuslife_contracts import contract_root

sys.path.append(str(contract_root() / "tests"))

import owner_scenarios as given  # noqa: E402
from backup_repository import BACKUP, MANIFEST, files_of, path_of  # noqa: E402
from owner_hub import EMPTY, Hub  # noqa: E402
from owner_vectors import _text_of  # noqa: E402

from campuslife_hub.store import Entity  # noqa: E402

FIXTURES = BACKUP / "fixtures"
Files = dict[str, str | list[dict]]
"""The tree of a commit: the text of each file by its path, or the pieces of one too long to write out."""

HUB_ID = "20000000-0000-4000-8000-000000000001"
EPOCH = "20000000-0000-4000-8000-000000000002"
NEW_PHONE = "d0000000-0000-4000-8000-000000000002"
REPOSITORY, ANOTHER_REPOSITORY = 9_000_000_000_000_001, 9_000_000_000_000_002
SAID = {"hub_id": HUB_ID, "epoch": EPOCH, "device_name": "시험용 휴대폰", "backed_up_at": given.GIVEN_AT, "made_repository_id": REPOSITORY}

BOARD, FIRST_PART, SECOND_PART = "가짜 칠판 사진\n", "가짜 녹음 1\n", "가짜 녹음 2\n"


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode()).hexdigest()


COPIED = given._id("10", 8)
TO_BE_FORGOTTEN = ("비밀 칠판", "4815162342", "칠판에서 옮긴 글", sha256(BOARD))
"""What the purge of the photo takes: its name, the words written from it into a note the user chose to delete along, and its sha256 as the original's."""

BOARD_PHOTO = given.commit(
    4, given.CAPTURE,
    (given.photo(given.FIRST_FILE, sha256(BOARD), original_filename="비밀 칠판.jpg", original_filename_raw=unicodedata.normalize("NFD", "비밀 칠판.jpg")),),
    about=(given.SESSION,),
)
PASSWORD = given.item(5, COPIED, "note", "칠판에서 옮긴 글", body="암호 4815162342", fields=given.cites({"kind": "document", "blob": sha256(BOARD)}))
HISTORY = (
    given.COURSE_ITEM,
    given.item(2, given.SESSION, "lecture_session", "3주차", fields={"course_id": given.COURSE, "date": given.day("2026-03-02")}),
    given.patch(3, "item", given.COURSE, {"title": given.change("자료구조", "알고리즘")}),
    BOARD_PHOTO,
    PASSWORD,
    given.commit(
        6, given.OTHER_CAPTURE, (given.segment(given.SECOND_FILE, sha256(FIRST_PART), 0), given.segment(given.THIRD_FILE, sha256(SECOND_PART), 1)),
        about=(given.SESSION,), user_note="강의실이 바뀜",
    ),
    given.create(7, "tag", given.TAG, {"name": "시험", "color": "#ff8800"}),
    given.create(8, "tag", given.OTHER_TAG, {"name": "과제", "color": "#0088ff"}),
    given.item(9, given.NOTE, "note", "트리 순회", body="전위 순회\n중위 순회", fields={"refs": [{"key": "1", "locators": [{"v": 1, "kind": "media_time", "capture": given.OTHER_CAPTURE, "start_ms": 0, "end_ms": 1000}]}]}),
    given.relation(10, f"item:{given.NOTE}", "tagged", f"tag:{given.TAG}"),
    given.relation(11, f"item:{given.NOTE}", "tagged", f"tag:{given.OTHER_TAG}"),
    given.item(12, given.CARD, "flashcard", "스택은 무엇인가?", body="나중에 넣은 것이 먼저 나온다"),
    given.create(13, "recall", given.RECALL, {"item_id": given.CARD, "rating": "good", "at": given.GIVEN_AT}),
    given.patch(14, "item", given.NOTE, {"title": given.change("다른 제목", "순회 셋")}),
    given.patch(15, "item", given.CARD, {"title": given.change("다른 제목", "스택이란?")}),
    given.resolve(16, given.m(15), "item"),
    given.item(17, given.TASK, "task", "복습하기", fields={"progress": "planned"}),
    given.delete(18, "item", given.TASK),
    given.delete(19, "tag", given.OTHER_TAG),
)
GONE = given.item(20, given.OTHER_NOTE, "note", "휴지통에서 사라진 글")

AFTER_A_RESTORE = (
    given.create(31, "item", given.COURSE, given.COURSE_ITEM["data"]),
    given.create(32, "item", given.COURSE, {**given.COURSE_ITEM["data"], "title": "운영체제"}),
    BOARD_PHOTO | {"mutation_id": given.m(33)},
    given.commit(34, given.OTHER_CAPTURE, user_note="다른 글"),
    given.create(35, "tag", given.OTHER_TAG, {"name": "과제", "color": "#0088ff"}),
    given.create(36, "recall", given.RECALL, {"item_id": given.CARD, "rating": "again", "at": given.GIVEN_AT}),
    given.patch(37, "item", given.OTHER_NOTE, {"title": given.change("휴지통에서 사라진 글", "늦은 제목")}),
    given.patch(38, "item", given.COURSE, {"title": given.change("자료구조", "이산수학")}),
    given.resolve(39, given.m(14), "item", {"title": given.change("트리 순회", "순회 셋")}),
    given.relation(40, f"item:{given.NOTE}", "tagged", f"tag:{given.OTHER_TAG}"),
    given.restore(41, "item", given.TASK),
    given.item(42, given.UNKNOWN, "task", "새 할 일", fields={"progress": "planned"}),
)
AFTER_A_PURGE = (
    given.patch(51, "item", COPIED, {"title": given.change("칠판에서 옮긴 글", "늦은 제목")}),
    BOARD_PHOTO | {"mutation_id": given.m(52)},
    PASSWORD | {"mutation_id": given.m(53)},
)
"""A patch of what a purge took keeps nothing of what it sent, where one of what left the trash does."""


_DELETED_CAPTURES = {
    "change_seq": 4,
    "entity_cache": [],
    "tombstone": [{"entity": "capture", "id": id, "rev": rev, "purged_at": given.LATER} for id, rev in ((given.CAPTURE, 3), (given.OTHER_CAPTURE, 4))],
    "created_content": [{"entity": "capture", "id": given.CAPTURE, "content_sha256": sha256("처음 내용")}],
}
"""No rule of the owner deletes a Capture yet (#311 PR6), so this store is not the Hub's."""


def _stores(hub: Hub) -> dict[str, dict]:
    asked = {"now": given.GIVEN_AT, "device_id": given.PHONE, "stored_blobs": [sha256(BOARD), sha256(FIRST_PART), sha256(SECOND_PART)], "answered": []}

    def applied(rows: Mapping, *batch: dict) -> dict:
        said = hub.apply({**asked, "before": rows, "batch": batch})
        refused = [each for each in said["results"] if each["result"] not in ("applied", "conflict")]
        if refused:
            raise ValueError(f"the history is refused: {refused}")
        said["after"].pop("answered")
        return said["after"]

    rows = hub.expire({"now": given.OVER_THIRTY_DAYS, "before": applied(EMPTY, GONE, given.delete(21, "item", given.OTHER_NOTE))})["after"]
    small = applied(rows, *HISTORY)
    purge = {"blob_sha256": sha256(BOARD), "item_ids": [COPIED]}
    purged = hub.purge({"now": given.LATER, "stored_blobs": asked["stored_blobs"], "before": small, "purge": purge})["after"]
    return {"small": small, "after_a_purge": purged}


def _written(about: str, store: Mapping, said: Mapping) -> dict:
    return {"about": about, "store": store, "files": {path: data.decode() for path, data in files_of(store, said).items()}}


def _changed(text: str, change: Callable[[dict], object]) -> str:
    """The JSON of text after change, written as a person's editor may write it."""
    value = json.loads(text)
    change(value)
    return json.dumps(value, ensure_ascii=False)


def _of_a_newer_app(small: Mapping, files: Files) -> dict:
    id = "../퀴즈|1"
    quiz = {"entity": "quiz", "id": id, "rev": small["change_seq"] + 1, "deleted": False, "data": {"id": id, "asks": ["스택", 1.5]}}
    note = path_of("item", given.NOTE)
    changed = {
        **files,
        MANIFEST: _changed(files[MANIFEST], lambda said: said.update(rows=said["rows"] + 1, change_seq=quiz["rev"], theme="dark")),
        note: _changed(files[note], lambda row: (row.update(pinned=True), row["data"].update(starred=True), row["data"]["fields"].update(mood="좋음"))),
        path_of("quiz", id): json.dumps(quiz, ensure_ascii=False),
        "campuslife/settings.json": "{}",
        "campuslife/README.md": "이 폴더는 CampusLife의 백업입니다.\n",
        "README.md": "사용자의 다른 파일\n",
        "notes/campuslife/rows/item.json": "{}\n",
    }
    store = json.loads(json.dumps(small))
    store["change_seq"] = quiz["rev"]
    store["entity_cache"].append({key: quiz[key] for key in ("entity", "id", "rev", "data")})
    (held,) = [row["data"] for row in store["entity_cache"] if row["id"] == given.NOTE]
    held["starred"] = True
    held["fields"]["mood"] = "좋음"
    return {
        "about": "A row of an entity this app does not know, whose id is no UUID and would be a path, a member and a field of an Item it does not know: they come back as they are. "
        "What it does not know beside them, in a row's file, in the manifest and as a file of its own, is passed over, and so are the user's other files.",
        "repository_id": REPOSITORY, "made_by_app": True, "store": store, "files": changed,
    }


def _read(small: Mapping, files: Files) -> Iterator[tuple[str, dict]]:
    yield "from_a_newer_app", _of_a_newer_app(small, files)
    yield "copied_into_another_repository", {
        "about": "The same folder in a repository the app did not make: it is restored, and the app never offers to erase the history there.",
        "repository_id": ANOTHER_REPOSITORY, "made_by_app": False, "store": small, "files": files,
    }
    chosen = _changed(files[MANIFEST], lambda said: said.pop("made_repository_id"))
    laid_out = json.dumps(json.loads(files[path_of("item", given.COURSE)]), ensure_ascii=False, indent=2) + "\n"
    yield "in_a_repository_the_user_chose", {
        "about": "The user chose a repository that was there. A row somebody's editor laid out anew is the same row; what is stored of it is the canonical JSON of its data.",
        "repository_id": REPOSITORY, "made_by_app": False, "store": small, "files": {**files, MANIFEST: chosen, path_of("item", given.COURSE): laid_out},
    }


def _refused(files: Files) -> Iterator[tuple[str, dict]]:
    course, note, session = (path_of("item", id) for id in (given.COURSE, given.NOTE, given.SESSION))
    tag, gone = path_of("tag", given.TAG), path_of("tag", given.OTHER_TAG)
    recall = path_of("recall", given.RECALL)
    seq = json.loads(files[MANIFEST])["change_seq"]
    newest = next(path for path in files if path != MANIFEST and json.loads(files[path])["rev"] == seq)

    def refused(about: str, reason: str, path: str, change: Mapping[str, object]) -> dict:
        """change: what stands at a path instead: a text, pieces, or what is done to the JSON there. None takes the file away."""
        changed = {**files}
        for at, new in change.items():
            changed[at] = _changed(files[at], new) if callable(new) else new
        return {"about": about, "reason": reason, "path": path, "files": {at: text for at, text in changed.items() if text is not None}}

    def moved(path: str, to: str) -> dict:
        return {path: None, to: files[path]}

    def spaced(path: str, times: int) -> list[dict]:
        return [{"text": files[path][:-1]}, {"text": " ", "times": times}, {"text": "}"}]

    def long_title(row: dict) -> None:
        row["data"]["title"] = "@"

    before, after = _changed(files[note], long_title).split("@")

    yield "no_manifest", refused("The commit has rows and no manifest.", "no_backup", MANIFEST, {MANIFEST: None})
    yield "manifest_of_a_newer_format", refused(
        "Said before anything else of the manifest is read, as a newer format may have none of what this one has.", "newer_format", MANIFEST, {MANIFEST: '{"format":2}'},
    )
    yield "manifest_whose_format_is_a_text", refused("A format that is no number is no newer one.", "broken_manifest", MANIFEST, {MANIFEST: lambda said: said.update(format="2")})
    yield "manifest_cut_short", refused("The manifest ends in the middle.", "broken_manifest", MANIFEST, {MANIFEST: files[MANIFEST][:-40]})
    yield "manifest_without_an_epoch", refused("Whose rows these are is not said.", "broken_manifest", MANIFEST, {MANIFEST: lambda said: said.pop("epoch")})
    yield "manifest_too_large", refused("A manifest longer than any the app writes is not read.", "too_large", MANIFEST, {MANIFEST: spaced(MANIFEST, 10_000)})
    yield "row_too_large", refused("A file longer than any row's is not read.", "too_large", note, {note: spaced(note, 2_002_000)})
    yield "row_with_too_much_in_it", refused(
        "The file is short enough and its data is longer than the store can read back.", "too_large", note,
        {note: [{"text": before}, {"text": "a", "times": 2_000_000}, {"text": after}]},
    )
    yield "row_cut_short", refused("The file ends in the middle.", "broken_row", note, {note: files[note][:-20]})
    yield "row_that_says_a_member_twice", refused("Two readers could take it for two rows.", "broken_row", tag, {tag: files[tag][:-1] + ',"rev":1}'})
    yield "row_that_breaks_its_schema", refused("An Item without a title.", "broken_row", note, {note: lambda row: row["data"].pop("title")})
    yield "row_without_a_rev", refused("Where it stands among the writes is not said.", "broken_row", tag, {tag: lambda row: row.pop("rev")})
    yield "row_without_its_first_content", refused(
        "Without the sha256 of what the Tag was created from, a create that comes again would write over it.", "broken_row", tag, {tag: lambda row: row.pop("content_sha256")},
    )
    capture = path_of("capture", given.CAPTURE)
    yield "capture_without_its_first_content", refused(
        "Only a Capture that was deleted may be without it.", "broken_row", capture, {capture: lambda row: row.pop("content_sha256")},
    )
    yield "deleted_row_without_its_first_content", refused(
        "Without it a create that comes again would bring the deleted Tag back.", "broken_row", gone, {gone: lambda row: row.pop("content_sha256")},
    )
    yield "row_purged_and_there", refused("A row a purge took is not there.", "broken_row", tag, {tag: lambda row: row.update(purged_at=given.LATER)})
    yield "row_whose_id_is_a_path", refused(
        "A Tag's id is a UUID. The file is where the hash of this one puts it, so nothing but the id is wrong.", "broken_row", path_of("tag", "../../../notes"),
        {gone: None, path_of("tag", "../../../notes"): _changed(files[gone], lambda row: row.update(id="../../../notes"))},
    )
    yield "relation_whose_id_names_no_ends", refused(
        "A deleted Relation has no data to hold its id to.", "broken_row", path_of("relation", "a|b|c/../d"),
        {path_of("relation", "a|b|c/../d"): _changed(files[gone], lambda row: row.update(entity="relation", id="a|b|c/../d"))},
    )
    yield "row_whose_entity_is_a_path", refused(
        "The name of an entity is the name of a folder, of one this app does not know too: lowercase letters and _.", "broken_row", "campuslife/rows/../notes/row.json",
        {"campuslife/rows/../notes/row.json": _changed(files[gone], lambda row: row.update(entity="../notes"))},
    )
    yield "row_whose_entity_is_too_long", refused(
        "A folder has no name of more than 64 letters.", "broken_row", path_of("a" * 65, given.OTHER_TAG),
        {path_of("a" * 65, given.OTHER_TAG): _changed(files[gone], lambda row: row.update(entity="a" * 65))},
    )
    yield "row_that_holds_another", refused("The data is that of another Tag.", "broken_row", tag, {tag: lambda row: row["data"].update(id=given.OTHER_TAG)})
    yield "row_whose_revs_differ", refused("An Item says its rev twice, and here not the same.", "broken_row", note, {note: lambda row: row["data"].update(rev=1)})
    yield "row_under_another_id", refused("The file stands where another Tag's does.", "wrong_path", gone, {tag: None, gone: files[tag]})
    yield "row_under_another_entity", refused(
        "The path says a Tag and the content a recall.", "wrong_path", path_of("tag", given.RECALL), moved(recall, path_of("tag", given.RECALL)),
    )
    beside, by_id = f"campuslife/rows/item/{Path(course).name}", f"campuslife/rows/item/{given.COURSE[:2]}/{given.COURSE}.json"
    yield "row_beside_its_folder", refused("The folder is not the first two characters of the hash.", "wrong_path", beside, moved(course, beside))
    yield "row_named_by_its_id", refused("The name of the file is the hash of the id and not the id.", "wrong_path", by_id, moved(course, by_id))
    outside = "campuslife/rows/tag/../../../notes.json"
    yield "row_outside_its_folder", refused("The row is right and its path leaves the folder of the rows.", "wrong_path", outside, moved(gone, outside))
    yield "row_newer_than_the_manifest", refused("The row was written after what the manifest says the commit goes up to.", "newer_row", tag, {tag: lambda row: row.update(rev=seq + 1)})
    yield "row_missing", refused("The manifest counts one row more.", "not_whole", MANIFEST, {session: None})
    yield "row_too_many", refused("The manifest counts one row less.", "not_whole", MANIFEST, {MANIFEST: lambda said: said.update(rows=said["rows"] - 1)})
    yield "two_rows_of_one_rev", refused(
        "Every write has a rev of its own.", "not_whole", MANIFEST, {tag: lambda row: row.update(rev=json.loads(files[recall])["rev"])},
    )
    yield "last_write_missing", refused("There are as many rows as the manifest says, and none is of the last write.", "not_whole", MANIFEST, {newest: lambda row: row.update(rev=1)})


def _asset(name: str, text: str, **members: object) -> dict:
    data = text.encode()
    return {"name": name, "state": "uploaded", "size": len(data), "digest": f"sha256:{hashlib.sha256(data).hexdigest()}", "bytes": [{"text": text}], **members}


def _originals() -> Iterator[tuple[str, dict]]:
    original, first, middle, last = "처음 가운데 끝\n", "처음 ", "가운데 ", "끝\n"
    name = sha256(original)

    def asked(about: str, answer: str, *releases: tuple[str, Sequence[dict]]) -> dict:
        return {"about": about, "sha256": name, "releases": [{"tag_name": tag, "assets": list(assets)} for tag, assets in releases], "answer": answer}

    one, two = "campuslife-originals-1", "campuslife-originals-2"
    parts = [_asset(f"{name}.{number}of3", text) for number, text in enumerate((first, middle, last), 1)]
    yield "in_one", asked("The asset has the name of the original, which is its sha256.", "whole", (one, [_asset(name, original)]))
    yield "in_parts", asked("The parts are put together in the order of their numbers, not of the list.", "whole", (one, parts[::-1]))
    yield "in_parts_of_two_releases", asked("The first release was full after the second part.", "whole", (one, parts[:2]), (two, parts[2:]))
    yield "cut_in_two_ways", asked(
        "An upload stopped, and the next version of the app cut the original otherwise: only parts of one cut belong together.", "whole",
        (one, [parts[0], parts[1], _asset(f"{name}.1of2", first + middle), _asset(f"{name}.2of2", last)]),
    )
    yield "not_uploaded", asked("The rows go up before the originals do, so this is no fault of the backup.", "not_there", (one, [_asset(sha256(BOARD), BOARD)]))
    yield "in_a_release_of_the_user", asked("Only releases of the app's own name are read.", "not_there", ("v1", [_asset(name, original)]))
    yield "upload_that_stopped", asked("GitHub keeps an empty asset of an upload that broke off.", "not_there", (one, [_asset(name, "", state="starter")]))
    yield "part_missing", asked("The names say there are three.", "missing_parts", (one, [parts[0], parts[2]]))
    yield "other_bytes", asked("The name is the sha256 of other bytes.", "wrong_bytes", (one, [_asset(name, "다른 것\n")]))
    yield "part_of_other_bytes", asked("Every part is there and what they make is not the original.", "wrong_bytes", (one, [parts[0], _asset(f"{name}.2of3", "다른 것 "), parts[2]]))


def answered(hub: Hub, about: str, backup: str, store: Mapping, blobs: Sequence[str], batch: Sequence[dict]) -> dict:
    """The Hub has no table for an entity it does not know: a row of one is set aside while it answers, as nothing here writes to it."""
    asked = {"now": given.NOW, "device_id": NEW_PHONE, "stored_blobs": list(blobs), "answered": [], "batch": list(batch)}
    unknown = [row for row in store["entity_cache"] if row["entity"] not in Entity]
    said = hub.apply({**asked, "before": {**store, "entity_cache": [row for row in store["entity_cache"] if row not in unknown]}})
    said["after"]["entity_cache"] = sorted([*said["after"]["entity_cache"], *unknown], key=lambda row: row["rev"])
    return {"about": about, "backup": backup, **asked, **said}


def generated(hub: Hub) -> Iterator[tuple[str, str]]:
    """Every fixture file, by its path below FIXTURES, with its text."""
    for name, fixture in _fixtures(hub):
        yield f"{name}.json", _text_of(fixture) + "\n"


def _fixtures(hub: Hub) -> Iterator[tuple[str, dict]]:
    stores = _stores(hub)
    small, purged = stores["small"], stores["after_a_purge"]
    written = _written("A row of every entity a phone writes, in the trash too, and deletion records of each way to go.", small, SAID)
    yield "written/empty", _written("The first backup of an app that holds nothing yet.", EMPTY, SAID)
    yield "written/small", written
    yield "written/deleted_captures", _written("Two Captures deleted for good: the first content of one is still remembered and that of the other is not.", _DELETED_CAPTURES, SAID)
    yield "written/after_a_purge", _written(
        "The next backup of written/small, after the photo was purged with the note the user chose: only what was written since differs.", purged, {**SAID, "backed_up_at": given.LATER},
    ) | {"forgotten": list(TO_BE_FORGOTTEN)}
    read = dict(_read(small, written["files"]))
    for name, fixture in read.items():
        yield f"read/{name}", fixture
    for name, fixture in _refused(written["files"]):
        yield f"refused/{name}", fixture
    for name, fixture in _originals():
        yield f"originals/{name}", fixture
    blobs = [sha256(BOARD), sha256(FIRST_PART), sha256(SECOND_PART)]
    yield "answered/small", answered(hub, "A phone made from the backup answers what comes next as the first phone would.", "written/small", small, blobs, AFTER_A_RESTORE)
    yield "answered/after_a_purge", answered(hub, "What a purge took does not come back to a phone made from the backup.", "written/after_a_purge", purged, blobs[1:], AFTER_A_PURGE)
    yield "answered/from_a_newer_app", answered(
        hub, "An Item with a member this app does not know can be deleted and restored and not changed: the change is refused, and nothing of it is lost.",
        "read/from_a_newer_app", read["from_a_newer_app"]["store"], blobs,
        (given.patch(61, "item", given.NOTE, {"title": given.change("트리 순회", "새 제목")}), given.delete(62, "item", given.NOTE), given.restore(63, "item", given.NOTE)),
    )


def on_disk(directory: Path = FIXTURES) -> list[Path]:
    return sorted(path for path in directory.rglob("*") if path.is_file())


def write(directory: Path = FIXTURES) -> list[str]:
    """Write every fixture under directory and remove what is none; the paths written."""
    with tempfile.TemporaryDirectory() as scratch:
        texts = dict(generated(Hub(Path(scratch))))
    for path in on_disk(directory):
        if path.relative_to(directory).as_posix() not in texts:
            path.unlink()
    for name, text in texts.items():
        path = directory / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(text, encoding="utf-8", newline="\n")
    return list(texts)


if __name__ == "__main__":
    print(f"{len(write())} fixtures in {FIXTURES}")
