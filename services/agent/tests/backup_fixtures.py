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
from backup_repository import BACKUP, MANIFEST, Refused, files_of, folders_of, next_backup, path_of  # noqa: E402
from owner_hub import EMPTY, Hub  # noqa: E402
from owner_vectors import _text_of  # noqa: E402

from campuslife_hub.store import Entity  # noqa: E402

FIXTURES = BACKUP / "fixtures"
Files = dict[str, str | list[dict]]
"""The tree of a commit: the text of each file by its path, or the pieces of one too long to write out."""

HUB_ID = "20000000-0000-4000-8000-000000000001"
EPOCH = "20000000-0000-4000-8000-000000000002"
NEW_PHONE = "d0000000-0000-4000-8000-000000000002"
NEW_EPOCH = "30000000-0000-4000-8000-000000000003"
REPOSITORY, ANOTHER_REPOSITORY = 9_000_000_000_000_001, 9_000_000_000_000_002
SAID = {"hub_id": HUB_ID, "epoch": EPOCH, "device_name": "시험용 휴대폰", "backed_up_at": given.GIVEN_AT, "made_repository_id": REPOSITORY}

BOARD, FIRST_PART, SECOND_PART = "가짜 칠판 사진\n", "가짜 녹음 1\n", "가짜 녹음 2\n"


def sha256(text: str) -> str:
    return hashlib.sha256(text.encode()).hexdigest()


COPIED = given._id("10", 8)
TO_BE_FORGOTTEN = ("비밀 칠판", "4815162342", "칠판에서 옮긴 글", sha256(BOARD))
"""What the purge of the photo takes: its name, the words written from it into a note the user chose to delete along, and its sha256 as the original's."""
STAYS = ("시험에 나온다고 함",)
"""The user's own words about the Capture the photo came in with."""
NAMED = "트리를 그린 칠판"
"""The title the user gave the photo."""

BOARD_PHOTO = given.commit(
    4, given.CAPTURE,
    (given.photo(given.FIRST_FILE, sha256(BOARD), original_filename="비밀 칠판.jpg", original_filename_raw=unicodedata.normalize("NFD", "비밀 칠판.jpg")),),
    about=(given.SESSION,), user_note="시험에 나온다고 함",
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
OLD_PHONES = given.patch(22, "item", given.COURSE, {"title": given.change("알고리즘", "옛 휴대폰의 글")})
NEW_PHONES = (
    given.patch(23, "item", given.SESSION, {"title": given.change("3주차", "새 휴대폰의 글")}),
    given.patch(24, "item", given.SESSION, {"title": given.change("새 휴대폰의 글", "새 휴대폰의 둘째 글")}),
)
NEW_ROW = given.item(25, given.UNKNOWN, "note", "잃은 새 노트")
OTHER_NEW_ROW = given.item(26, given._id("10", 9), "note", "그 뒤의 새 노트")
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
AFTER_A_CAPTURE_PURGE = (
    BOARD_PHOTO | {"mutation_id": given.m(72)},
    given.commit(73, given.CAPTURE, user_note="다른 글"),
    given.patch(74, "attachment", given.FIRST_FILE, {"title": given.change(NAMED, "늦은 이름")}),
)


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
    kept = hub.purge({"now": given.LATER, "stored_blobs": asked["stored_blobs"], "before": small, "purge": {**purge, "item_ids": []}})["after"]
    named = applied(small, given.patch(71, "attachment", given.FIRST_FILE, {"title": given.change(None, NAMED)}))
    whole = hub.purge_capture({"now": given.LATER, "stored_blobs": asked["stored_blobs"], "before": named, "capture_id": given.CAPTURE})["after"]
    return {"small": small, "named": named, "after_a_capture_purge": whole, "after_a_purge": purged, "after_a_purge_that_keeps": kept, "one_more_write": applied(small, OLD_PHONES), "two_other_writes": applied(small, *NEW_PHONES), "one_new_row": applied(small, NEW_ROW), "another_new_row": applied(small, OTHER_NEW_ROW)}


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
        "campuslife/rows/.DS_Store": "\u0000\u0001Bud1",
        "campuslife/rows/item/NOTES.JSON": "{}",
        "campuslife/rows/item/README.md": "여기 파일은 고치지 마세요.\n",
    }
    store = json.loads(json.dumps(small))
    store["change_seq"] = quiz["rev"]
    store["entity_cache"].append({key: quiz[key] for key in ("entity", "id", "rev", "data")})
    (held,) = [row["data"] for row in store["entity_cache"] if row["id"] == given.NOTE]
    held["starred"] = True
    held["fields"]["mood"] = "좋음"
    return {
        "about": "A row of an entity this app does not know, whose id is no UUID and would be a path, a member and a field of an Item it does not know: they come back as they are. "
        "What it does not know beside them, in a row's file, in the manifest and as a file of its own, is passed over, as is a file among the rows whose name does not end in .json, and so are the user's other files.",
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


def _next(stores: Mapping[str, dict], files: Files) -> Iterator[tuple[str, dict]]:
    small, one_more, two_others = stores["small"], stores["one_more_write"], stores["two_other_writes"]
    restored, newer, later = "a" * 40, "b" * 40, {"backed_up_at": given.LATER}
    mine, new = {**SAID, **later}, {**SAID, **later, "epoch": NEW_EPOCH, "device_name": "시험용 새 휴대폰"}
    old_phones = {path: data.decode() for path, data in files_of(one_more, SAID).items()}
    tag, note, course = path_of("tag", given.TAG), path_of("item", given.NOTE), path_of("item", given.COURSE)

    def after(about: str, commit: str | None, head: Files, store: Mapping, said: Mapping, over: str | None = None) -> dict:
        """commit is the head and over the one commit this phone may write over whatever is in it."""
        asked = {"about": about, "commit": commit, "head": head, "over": over, "store": store, "manifest": said}
        bytes_there = {path: text.encode() for path, text in head.items()}
        try:
            sent = next_backup(commit, bytes_there, store, said, over)
        except Refused as why:
            return {**asked, "reason": why.reason}
        rows = folders_of(files_of(store, said))["campuslife"].get("rows")
        return {**asked, "sent": None if sent is None else {path: None if data is None else data.decode() for path, data in sent.items()}, "rows_tree": rows and rows[1]}

    others = {"README.md": "사용자의 다른 파일\n", "campuslife/settings.json": "{}"}
    yield "first_of_all", after("The repository has other files, which stay.", newer, others, small, mine)
    yield "first_of_all_with_no_rows", after("An app that holds nothing yet.", newer, others, EMPTY, mine)
    yield "nothing_new", after("The head is what this phone has: no commit, though the time is another.", newer, files, small, mine)
    yield "one_row_written", after("Only the file of the row and the manifest are sent.", newer, files, one_more, mine)
    yield "takeover_of_the_restored_commit", after("Nothing was written since the restore, and the new epoch is committed at once: the old phone sees it and stops.", restored, files, small, new, restored)
    yield "takeover_after_two_writes", after("Two writes came before the first backup of the restored phone.", restored, files, two_others, new, restored)
    yield "takeover_of_a_newer_commit", after("The old phone backed up once more after the restore, or the restore was from an earlier commit: the head has a row this phone never had.", newer, old_phones, two_others, new, restored)
    yield "takeover_of_a_newer_commit_chosen", after("The user was asked about this very commit and goes on with what the phone has: the old phone's row goes back too.", newer, old_phones, two_others, new, newer)
    yield "old_phone_after_a_takeover", after("The old phone sees an epoch that is not its own.", newer, {path: data.decode() for path, data in files_of(small, new).items()}, one_more, mine)
    yield "behind_its_own_backup", after("The phone lost its last write and its epoch is the same.", newer, old_phones, small, mine)
    yield "behind_its_own_backup_chosen", after("The user goes on with what the phone has: the manifest's change_seq goes back with the rows.", newer, old_phones, small, mine, newer)
    with_lost = {path: data.decode() for path, data in files_of(stores["one_new_row"], SAID).items()}
    yield "lost_a_row_and_wrote_as_many", after(
        "The phone lost a new row and has written another: change_seq and the number of rows are the same, and the head has the file of a row the phone has neither row nor record of.",
        newer, with_lost, stores["another_new_row"], mine,
    )
    yield "lost_a_row_and_wrote_as_many_chosen", after("The user goes on with what the phone has.", newer, with_lost, stores["another_new_row"], mine, newer)
    yield "lost_a_write_and_wrote_on", after("The phone lost a change of a row and has written more than it lost: nothing tells it, the backup is made the phone's, and the lost change is in the commit before.", newer, old_phones, two_others, mine)
    touched = {
        **files, tag: _changed(files[tag], lambda row: row["data"].update(name="남이 고친 이름")), course: None,
        "campuslife/rows/.DS_Store": "\u0000\u0001Bud1", "campuslife/rows/quiz/00/notes.txt": "남의 파일\n", "campuslife/README.md": "이 폴더는 CampusLife의 백업입니다.\n",
    }
    yield "changed_by_another", after(
        "Somebody changed a row, took one away, and put two other files among them: the next backup puts all of it right, though nothing was written here. A file beside the rows stays.",
        newer, {path: text for path, text in touched.items() if text is not None}, small, mine,
    )
    added = _changed(files[tag], lambda row: (row.update(id=given.UNKNOWN), row["data"].update(id=given.UNKNOWN)))
    yield "row_added_by_another", after(
        "Somebody put a row among them. A phone that lost the row itself would see the same, so the user is asked.", newer, {**files, path_of("tag", given.UNKNOWN): added}, small, mine,
    )
    yield "only_a_file_of_another_among_the_rows", after("No manifest, and the folder of the rows holds something.", newer, {"campuslife/rows/notes.txt": "남의 파일\n"}, small, mine)
    yield "laid_out_anew", after("An editor laid a row out anew: the same row, and not the same file.", newer, {**files, note: json.dumps(json.loads(files[note]), indent=2)}, small, mine)
    yield "manifest_counts_wrong", after("The rows are right and the manifest counts one too many.", newer, {**files, MANIFEST: _changed(files[MANIFEST], lambda said: said.update(rows=said["rows"] + 1))}, small, mine)
    yield "manifest_cut_short", after("Whose backup it is cannot be read.", newer, {**files, MANIFEST: files[MANIFEST][:-40]}, small, mine)
    yield "manifest_taken_away", after("There are rows and nothing says whose.", newer, {path: text for path, text in files.items() if path != MANIFEST}, small, mine)
    yield "manifest_cut_short_chosen", after("The user goes on with what the phone has.", newer, {**files, MANIFEST: files[MANIFEST][:-40]}, small, mine, newer)
    long = {**files, MANIFEST: json.dumps({"format": 2, "more": "a" * 10_000})}
    yield "manifest_too_long", after("No app of any format writes one this long and this app cannot say what it is: it is written over in no case.", newer, long, small, mine)
    yield "manifest_too_long_chosen", after("Nor when the user would go on.", newer, long, small, mine, newer)
    yield "written_by_a_newer_app", after("This app cannot know what it would destroy, so the user is not asked: the app is to be updated.", newer, {**files, MANIFEST: '{"format":2}'}, small, mine, newer)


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
    for member, unsaid in {
        "hub_id": "Whose data this is", "epoch": "Which owner wrote it", "change_seq": "Up to which write it goes", "rows": "How many rows there are",
        "backed_up_at": "When it was made", "device_name": "Which phone made it",
    }.items():
        yield f"manifest_without_{member}", refused(f"{unsaid} is not said.", "broken_manifest", MANIFEST, {MANIFEST: lambda said, member=member: said.pop(member)})
    yield "manifest_with_a_long_device_name", refused("A name has 64 characters at most.", "broken_manifest", MANIFEST, {MANIFEST: lambda said: said.update(device_name="가" * 65)})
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
    for entity, id in (("item", given.NOTE), ("tag", given.TAG), ("recall", given.RECALL), ("capture", given.CAPTURE)):
        at = path_of(entity, id)
        yield f"{entity}_without_its_first_content", refused(
            f"Without the sha256 of what the {entity} was created from, a create that comes again would write over it.", "broken_row", at, {at: lambda row: row.pop("content_sha256")},
        )
    at = path_of("capture", given.OTHER_CAPTURE)
    yield "deleted_tag_without_its_first_content", refused("A deleted row too.", "broken_row", gone, {gone: lambda row: row.pop("content_sha256")})
    yield "deleted_capture_without_its_first_content", refused(
        "A Capture the user destroyed leaves it too.", "broken_row", at, {at: lambda row: (row.pop("content_sha256"), row.pop("data"), row.update(deleted=True))},
    )
    yield "row_whose_first_content_is_no_hash", refused("It is the sha256 in lowercase hex.", "broken_row", tag, {tag: lambda row: row.update(content_sha256=row["content_sha256"].upper())})
    yield "row_purged_at_no_time", refused("The time of a purge is an instant.", "broken_row", gone, {gone: lambda row: row.update(purged_at="2026-03-02")})
    yield "row_with_half_a_character", refused("A lone surrogate is no text.", "broken_row", tag, {tag: files[tag][:-1] + r',"note":"\ud800"}'})
    yield "row_with_a_line_end_in_a_text", refused("JSON writes a control character in a text as an escape.", "broken_row", tag, {tag: files[tag][:-1] + ',"note":"a\nb"}'})
    yield "row_purged_and_there", refused("A row a purge took is not there.", "broken_row", tag, {tag: lambda row: row.update(purged_at=given.LATER)})
    for entity in ("capture", "attachment", "item", "tag", "artifact", "suggestion", "conflict_record", "recall", "annotation_layer"):
        at = path_of(entity, "../../../notes")
        yield f"deleted_{entity}_whose_id_is_no_uuid", refused(
            "A deletion record has no data to hold its id to. The file is where the hash of the id puts it, so nothing but the id is wrong.", "broken_row", at,
            {gone: None, at: _changed(files[gone], lambda row, entity=entity: row.update(entity=entity, id="../../../notes"))},
        )
    long = "퀴즈" * 125 + "!"
    yield "row_whose_id_is_too_long", refused(
        "An id has 250 characters at most, of an entity this app does not know too.", "broken_row", path_of("quiz", long),
        {path_of("quiz", long): _changed(files[gone], lambda row: row.update(entity="quiz", id=long))},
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
    yield "json_that_is_no_row", refused("Among the rows a file whose name ends in .json is a row.", "broken_row", "campuslife/rows/notes.json", {"campuslife/rows/notes.json": "{}"})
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
    yield "in_a_release_of_nearly_the_name", asked("Nor is this one the app's.", "not_there", (f"{one}x", [_asset(name, original)]), ("campuslife-originals-0", [_asset(name, original)]))
    yield "part_of_nearly_the_name", asked("An asset whose name only begins as a part's is none.", "not_there", (one, [_asset(f"{name}.1of2.tmp", first)]))
    yield "upload_that_stopped", asked("GitHub keeps an empty asset of an upload that broke off.", "not_there", (one, [_asset(name, "", state="starter")]))
    yield "part_missing", asked("The names say there are three.", "missing_parts", (one, [parts[0], parts[2]]))
    yield "other_bytes", asked("The name is the sha256 of other bytes.", "wrong_bytes", (one, [_asset(name, "다른 것\n")]))
    two_wrong = [_asset(f"{name}.1of3", "다른 "), _asset(f"{name}.3of3", "것\n")]
    yield "beside_other_bytes_of_its_name", asked("Two releases have an asset of the name, and the second is another thing.", "whole", (one, [_asset(name, original)]), (two, [_asset(name, "다른 것\n")]))
    yield "after_other_bytes_of_its_name", asked("The same the other way round.", "whole", (one, [_asset(name, "다른 것\n")]), (two, [_asset(name, original)]))
    yield "parts_beside_others_of_their_names", asked(
        "Each release has a part that is another thing, so neither alone is the original.", "whole", (one, [two_wrong[0], *parts[1:]]), (two, [parts[0], two_wrong[1]]),
    )
    letters = "가나다라마바사아자차"
    ten = hashlib.sha256(letters.encode()).hexdigest()
    right, wrong = ([_asset(f"{ten}.{number}of10", letter + end) for number, letter in enumerate(letters, 1)] for end in ("", "?"))
    yield "many_parts_beside_others_of_their_names", {
        **asked("Every part has another of its name in the release before. Each release is tried by itself first.", "whole", (one, wrong), (two, right)), "sha256": ten,
    }
    yield "many_parts_mixed", {
        **asked("The right parts are spread over two releases that each have others of their names: 2 to the 10th ways, of which the reader tries no more than limits.json says.", "wrong_bytes",
                (one, [*wrong[:5], *right[5:]]), (two, [*right[:5], *wrong[5:]])), "sha256": ten,
    }
    yield "parts_beside_a_wrong_whole", asked("An asset of the whole name is another thing and the parts are right.", "whole", (one, [_asset(name, "다른 것\n"), *parts]))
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
    yield "written/after_a_purge", _written(
        "The next backup of written/small, after the photo was purged with the note the user chose: only what was written since differs.", purged, {**SAID, "backed_up_at": given.LATER},
    ) | {"forgotten": list(TO_BE_FORGOTTEN), "stays": list(STAYS)}
    yield "written/after_a_purge_that_keeps", _written(
        "The same purge where the user kept the note written from the photo: the note is marked, and its words and the sha256 in its Locator stay.",
        stores["after_a_purge_that_keeps"], {**SAID, "backed_up_at": given.LATER},
    ) | {"forgotten": [TO_BE_FORGOTTEN[0]], "stays": [*STAYS, *TO_BE_FORGOTTEN[1:]]}
    yield "written/after_a_file_is_named", _written("The next backup of written/small, after the user gave the photo a title.", stores["named"], SAID)
    yield "written/after_a_capture_purge", _written(
        "The next backup of written/after_a_file_is_named, after the Capture was deleted with its note and its photo: a deletion record of each is left, and the note the user kept.",
        stores["after_a_capture_purge"], {**SAID, "backed_up_at": given.LATER},
    ) | {"forgotten": [NAMED, TO_BE_FORGOTTEN[0], *STAYS], "stays": list(TO_BE_FORGOTTEN[1:])}
    read = dict(_read(small, written["files"]))
    for name, fixture in read.items():
        yield f"read/{name}", fixture
    for name, fixture in _refused(written["files"]):
        yield f"refused/{name}", fixture
    for name, fixture in _next(stores, written["files"]):
        yield f"next/{name}", fixture
    for name, fixture in _originals():
        yield f"originals/{name}", fixture
    blobs = [sha256(BOARD), sha256(FIRST_PART), sha256(SECOND_PART)]
    yield "answered/small", answered(hub, "A phone made from the backup answers what comes next as the first phone would.", "written/small", small, blobs, AFTER_A_RESTORE)
    yield "answered/after_a_purge", answered(hub, "What a purge took does not come back to a phone made from the backup.", "written/after_a_purge", purged, blobs[1:], AFTER_A_PURGE)
    yield "answered/after_a_capture_purge", answered(
        hub, "A deleted Capture does not come back to a phone made from the backup: the same commit again writes nothing, and other words under its id and a new title of its photo are refused.",
        "written/after_a_capture_purge", stores["after_a_capture_purge"], blobs[1:], AFTER_A_CAPTURE_PURGE,
    )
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
