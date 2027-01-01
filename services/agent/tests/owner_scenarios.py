"""What the owner vectors ask (D50): the inputs alone. owner_vectors.py has the Hub answer them and writes the files.

given is what the owner did before, in order, an hour earlier; the Hub's answer to it is the vector's before. Every row,
name and file here is made up.
"""

from __future__ import annotations

import hashlib
import io
import re
import struct
import tempfile
import unicodedata
import zipfile
import zlib
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

import cfb_writer
from campuslife_contracts import canonical_json, text_hash

from campuslife_hub.extract import formats, sniff

GIVEN_AT = "2026-03-02T00:00:00.000Z"
LATER = "2026-03-02T00:30:00.000Z"
NOW = "2026-03-02T01:00:00.000Z"
THIRTY_DAYS = "2026-04-01T00:00:00.000Z"
"""Thirty days after GIVEN_AT, to the millisecond."""
OVER_THIRTY_DAYS = "2026-04-01T00:00:00.001Z"
PHONE = "d0000000-0000-4000-8000-000000000001"


def _id(prefix: str, number: int) -> str:
    return f"{prefix}000000-0000-4000-8000-{number:012d}"


COURSE, SESSION, TASK, NOTE, CARD, OTHER_NOTE, THIRD_NOTE = (_id("10", number) for number in range(1, 8))
UNKNOWN = _id("10", 99)
CAPTURE, OTHER_CAPTURE = _id("c0", 1), _id("c0", 2)
FIRST_FILE, SECOND_FILE, THIRD_FILE = (_id("a0", number) for number in (1, 2, 3))
TAG, OTHER_TAG = _id("70", 1), _id("70", 2)
RECALL, OTHER_RECALL = _id("e0", 1), _id("e0", 2)
ARTIFACT, OTHER_ARTIFACT, KEPT_ARTIFACT = (_id("b0", number) for number in (1, 2, 3))
LAYER = _id("90", 1)
PHOTO, OTHER_PHOTO, AUDIO, OTHER_AUDIO, PDF, STROKES = (pair * 32 for pair in ("a1", "a2", "b1", "b2", "c1", "d1"))
BLOBS = (PHOTO, OTHER_PHOTO, AUDIO, OTHER_AUDIO, PDF, STROKES)


@dataclass(frozen=True)
class Purge:
    blob: str
    items: tuple[str, ...] = ()


@dataclass(frozen=True)
class PurgeCapture:
    capture: str


@dataclass(frozen=True)
class Apply:
    """A batch for the applier. lost: the Blobs named in it or given that the owner has no file of by then. forgotten: the
    answers to what was given are remembered no more. rows: a before no Mutation makes, in place of given."""

    about: str
    batch: tuple[dict, ...]
    given: tuple[dict | Purge | PurgeCapture, ...] = ()
    lost: tuple[str, ...] = ()
    forgotten: bool = False
    rows: Mapping | None = None


@dataclass(frozen=True)
class PurgeOf:
    """lost: the Blobs given whose files are gone since. held: Blobs the owner has a file of that nothing given names."""

    about: str
    purge: Purge
    given: tuple[dict | Purge, ...] = ()
    lost: tuple[str, ...] = ()
    held: tuple[str, ...] = ()


@dataclass(frozen=True)
class PurgeOfCapture:
    """lost: the Blobs given whose files are gone since."""

    about: str
    given: tuple[dict | Purge | PurgeCapture, ...]
    capture: str = CAPTURE
    lost: tuple[str, ...] = ()


@dataclass(frozen=True)
class At:
    """A step of given that the owner took at another time than GIVEN_AT."""

    now: str
    mutation: dict


@dataclass(frozen=True)
class Expire:
    """The look at the trash that the owner takes at now, or, with items, the user letting those go for good then."""

    about: str
    given: tuple[dict | At, ...]
    now: str = OVER_THIRTY_DAYS
    items: tuple[str, ...] | None = None


@dataclass(frozen=True)
class File:
    about: str
    parts: tuple[dict, ...]
    name: str | None = None
    declared: str | None = None


@dataclass(frozen=True)
class Json:
    about: str
    text: str = field(kw_only=True)


def m(number: int) -> str:
    """The mutation_id of the number-th Mutation of a vector."""
    return _id("f0", number)


def create(number: int, entity: str, id: str, data: dict) -> dict:
    return {"mutation_id": m(number), "op": "create", "entity": entity, "id": id, "data": data}


def item(number: int, id: str, kind: str, title: str, *, fields: dict | None = None, **columns: object) -> dict:
    return create(number, "item", id, {"kind": kind, "title": title, **columns, "fields": fields or {}})


def relation(number: int, from_: str, type: str, to: str) -> dict:
    return create(number, "relation", f"{from_}|{type}|{to}", {"from": from_, "type": type, "to": to})


def patch(number: int, entity: str, id: str, changes: dict[str, dict]) -> dict:
    return {"mutation_id": m(number), "op": "patch", "entity": entity, "id": id, "set": changes}


def delete(number: int, entity: str, id: str) -> dict:
    return {"mutation_id": m(number), "op": "delete", "entity": entity, "id": id}


def restore(number: int, entity: str, id: str) -> dict:
    return {"mutation_id": m(number), "op": "restore", "entity": entity, "id": id}


def resolve(number: int, record: str, entity: str, changes: dict[str, dict] | None = None) -> dict:
    said = {"mutation_id": m(number), "op": "conflict.resolve", "conflict_record_id": record, "entity": entity}
    return said if changes is None else {**said, "set": changes}


def commit(number: int, id: str, attachments: tuple[dict, ...] = (), about: tuple[str, ...] = (), **members: object) -> dict:
    capture = {
        "id": id, "created_at": GIVEN_AT, "origin": {"type": "share"}, **members,
        "links": [{"type": "about", "to": f"item:{target}"} for target in about], "attachments": list(attachments),
    }
    return {"mutation_id": m(number), "op": "capture.commit", "capture": capture}


def photo(id: str, blob: str, **members: object) -> dict:
    return {"id": id, "blob_sha256": blob, "role": "photo", "declared_mime": "image/jpeg", "cloud_policy": "local_only", **members}


def segment(id: str, blob: str, seq: int) -> dict:
    return {"id": id, "blob_sha256": blob, "role": "audio_segment", "seq": seq, "declared_mime": "audio/mp4", "cloud_policy": "local_only"}


def change(from_: object, to: object) -> dict:
    return {"from": from_, "to": to}


def text(before: str | None, to: str | None) -> dict:
    return {"from_hash": None if before is None else text_hash(before), "to": to}


def cites(*locators: dict) -> dict:
    return {"refs": [{"key": str(number), "locators": [{"v": 1, **locator}]} for number, locator in enumerate(locators, 1)]}


def day(date: str) -> dict:
    return {"date": date, "tz": "Asia/Seoul"}


COURSE_ITEM = item(1, COURSE, "course", "자료구조", fields={"room": "공학관 301"})
TASK_ITEM = item(1, TASK, "task", "복습하기", fields={"progress": "planned"})
NOTE_ITEM = item(1, NOTE, "note", "트리 순회", body="전위 순회\n중위 순회")
CARD_ITEM = item(1, CARD, "flashcard", "스택은 무엇인가?")
EXAM_TAG = create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"})
PHOTO_CAPTURE = commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),))
CITES_THE_PHOTO = cites({"kind": "image_region", "blob": PHOTO, "box": [0.1, 0.2, 0.5, 0.4]})
BOARD_NOTE = item(2, NOTE, "note", "칠판 정리", fields=CITES_THE_PHOTO)

PDF_CAPTURE = commit(1, CAPTURE, (photo(FIRST_FILE, PDF, role="file", declared_mime="application/pdf"),))
RECORDING = commit(
    1, CAPTURE,
    (
        {**segment(FIRST_FILE, AUDIO, 0), "captured_at": GIVEN_AT, "captured_at_precision": "exact", "captured_mono_ns": 9007199254740993},
        {**segment(SECOND_FILE, OTHER_AUDIO, 1), "captured_mono_ns": 9007799254740993},
    ),
    origin={"type": "record", "app": "campuslife.android"}, category_hint="lecture",
    timeline={
        "boot_id": "boot-1", "anchors": [{"wall_ms": 1772409600000, "mono_ns": 9007199254740993}], "start_uncertainty_ms": 40,
        "events": [{"type": "start", "mono_ns": 9007199254740993, "media_pos_ms": 0}],
    },
)
"""A recording in two parts, with every member a recorder sends. 9007199254740993 is 2^53 + 1, which no double holds."""

LOST_BODY = patch(3, "item", NOTE, {"body": text("전위 순회\n중위 순회", "후위 순회")})
CONFLICTED_NOTE = (NOTE_ITEM, patch(2, "item", NOTE, {"body": text("전위 순회\n중위 순회", "레벨 순회")}), LOST_BODY)
"""A note whose body changed first to one text, then, by a patch made before that, to another: m(3) names the record."""

DATED_TASK = item(1, TASK, "task", "보고서 쓰기", all_day=False, starts_at="2026-03-05T01:00:00.000Z", ends_at="2026-03-05T03:00:00.000Z", fields={"progress": "planned"})

SLOT = {"weekdays": [1, 3], "start": "10:30", "end": "11:45", "tz": "Asia/Seoul", "from_date": "2026-03-02", "until_date": "2026-06-19"}


def note_citing(number: int, **locator: object) -> dict:
    return item(number, _id("10", 20 + number), "note", "트리 순회", fields=cites({"blob": PDF, **locator}))


def note_marked(number: int, key: str) -> dict:
    refs = [{"key": key, "locators": [{"v": 1, "kind": "document", "blob": PDF}]}]
    return item(number, _id("10", 20 + number), "note", "트리 순회", fields={"refs": refs})


def course_with(number: int, **fields: object) -> dict:
    return item(number, _id("10", 20 + number), "course", "자료구조", fields=fields)


ONE_OF_EACH_OP = (
    commit(1, CAPTURE, user_note="강의실이 바뀜"),
    TASK_ITEM | {"mutation_id": m(2)},
    patch(3, "item", TASK, {"title": change("복습", "예습하기")}),
    resolve(4, m(3), "item"),
    delete(5, "item", TASK),
    restore(6, "item", TASK),
)

PURGED_ARTIFACTS = {
    "change_seq": 7,
    "entity_cache": [],
    "tombstone": [
        {"entity": "artifact", "id": ARTIFACT, "rev": 6, "purged_at": GIVEN_AT}, {"entity": "artifact", "id": OTHER_ARTIFACT, "rev": 7, "purged_at": LATER},
    ],
    "created_content": [],
}
TASK_GONE_FROM_THE_TRASH = {
    "change_seq": 7,
    "entity_cache": [],
    "tombstone": [{"entity": "conflict_record", "id": m(3), "rev": 6, "purged_at": None}, {"entity": "item", "id": TASK, "rev": 7, "purged_at": None}],
    "created_content": [{"entity": "item", "id": TASK, "content_sha256": hashlib.sha256(canonical_json(TASK_ITEM["data"])).hexdigest()}],
}

APPLY: dict[str, Apply] = {
    # create
    "create_item": Apply(
        "The row is the data with id, schema_version and rev; the first content of the id is remembered by the sha256 of its canonical JSON.",
        (item(1, TASK, "task", "복습하기", due_at="2026-03-05T14:59:00.000Z", all_day=False, fields={"progress": "planned"}),),
    ),
    "create_items_with_fields_of_their_kind": Apply(
        "Every field the kind has is stored as it was sent, one with a list or an object in it as well.",
        (
            item(1, CARD, "flashcard", "나중에 넣은 것이 먼저 나오는 것은?", body="스택", fields={"mcq": {"choices": ["큐", "스택"], "answer": 1}}),
            item(2, COURSE, "course", "자료구조", fields={
                "credits": 3, "instructor": "담당 교수", "schedule_slots": [{"weekdays": [1, 3], "start": "10:30", "end": "11:45", "tz": "Asia/Seoul", "from_date": "2026-03-02", "until_date": "2026-06-19"}],
            }),
        ),
    ),
    "create_item_again": Apply(
        "The same content under another mutation_id, its members in another order, after the row was changed: applied, and nothing is written.",
        (create(3, "item", TASK, {"fields": {"progress": "planned"}, "title": "복습하기", "kind": "task"}),),
        given=(TASK_ITEM, patch(2, "item", TASK, {"title": change("복습하기", "예습하기")})),
    ),
    "create_item_with_an_id_in_use": Apply(
        "Other content under an id that was created: refused, and the row stays.",
        (item(2, TASK, "task", "빨래하기", fields={"progress": "planned"}),), given=(TASK_ITEM,),
    ),
    "create_item_of_an_unknown_kind": Apply(
        "The contract lets any kind name through and defines no fields for this one, so the owner refuses to create it, whatever else is wrong with it.",
        (item(1, NOTE, "document", "수강 확인서"), item(2, NOTE, "document", "수강 확인서", body="1쪽\r\n2쪽")),
    ),
    "create_item_with_a_carriage_return": Apply(
        "A body has LF line ends alone, which is said before an id in use is; any other text is taken as it is.",
        (
            item(2, OTHER_NOTE, "note", "트리 순회", body="전위\r\n중위"), item(3, NOTE, "note", "트리 순회", body="전위\r\n중위"),
            item(4, COURSE, "course", "자료구조", fields={"room": "공학관\r\n301"}),
        ),
        given=(NOTE_ITEM,),
    ),
    "create_courses_the_contract_refuses": Apply(
        "Each has one thing the contract refuses: a zone the tz database has not, a slot that ends as it begins, a weekday said twice, a weekday written 1.0, and credits past 99. The last has none.",
        (
            course_with(1, schedule_slots=[SLOT | {"tz": "Asia/Nowhere"}]), course_with(2, schedule_slots=[SLOT | {"end": "10:30"}]),
            course_with(3, schedule_slots=[SLOT | {"weekdays": [1, 1]}]), course_with(4, schedule_slots=[SLOT | {"weekdays": [1.0]}]),
            course_with(5, credits=100), course_with(6, credits=99, schedule_slots=[SLOT]),
        ),
    ),
    "create_notes_the_contract_refuses": Apply(
        "Each has one thing the contract refuses: a mark without a name, one of 65 letters, a box that leaves the page to the right, one that begins left of it, a range of cells from the bottom up, "
        "and a time in neither a Capture nor a file, or in both. The last has none.",
        (
            note_marked(1, ""), note_marked(2, "a" * 65), note_citing(3, kind="image_region", box=[0.6, 0.2, 0.5, 0.4]), note_citing(4, kind="image_region", box=[-0.1, 0.2, 0.5, 0.4]),
            note_citing(5, kind="sheet_range", a1="B2:A1"),
            item(6, _id("10", 26), "note", "트리 순회", fields=cites({"kind": "media_time", "start_ms": 0, "end_ms": 1000})),
            note_citing(7, kind="media_time", capture=CAPTURE, start_ms=0, end_ms=1000), note_marked(8, "a" * 64),
        ),
    ),
    "create_item_with_text_not_nfc": Apply("The title is the same word in decomposed letters (NFD).", (item(1, NOTE, "note", unicodedata.normalize("NFD", "순회")),)),
    "create_note_of_a_purged_artifact": Apply(
        "A note written from an Artifact that was purged arrives marked with the time of that purge, as the purge would have marked it.",
        (item(1, NOTE, "note", "트리 순회", fields={"forked_from_artifact": ARTIFACT}),), rows=PURGED_ARTIFACTS,
    ),
    "create_items_of_several_artifacts": Apply(
        "A note written from three Artifacts, two of them purged, is marked with the later purge; a card of the Artifact that was not purged is not marked.",
        (
            item(1, NOTE, "note", "트리 순회", fields={"input_artifacts": [OTHER_ARTIFACT, KEPT_ARTIFACT, ARTIFACT]}),
            item(2, CARD, "flashcard", "스택은 무엇인가?", fields={"forked_from_artifact": KEPT_ARTIFACT}),
        ),
        rows=PURGED_ARTIFACTS,
    ),
    "create_item_in_the_trash": Apply(
        "The same content again does not bring an Item out of the trash.", (TASK_ITEM | {"mutation_id": m(3)},), given=(TASK_ITEM, delete(2, "item", TASK)),
    ),
    "create_relation": Apply(
        "Both ends have to be there: an Item in the trash is, and so is a Blob the owner has the file of.",
        (relation(6, f"item:{TASK}", "tagged", f"tag:{TAG}"), relation(7, f"item:{NOTE}", "evidence", f"blob:{PHOTO}")),
        given=(TASK_ITEM, NOTE_ITEM | {"mutation_id": m(2)}, create(3, "tag", TAG, {"name": "시험", "color": "#ff8800"}), delete(4, "item", TASK), commit(5, CAPTURE, (photo(FIRST_FILE, PHOTO),))),
    ),
    "create_relation_again": Apply(
        "A Relation that is there is not written again; one that was deleted comes back, and its tombstone goes.",
        (relation(6, f"item:{TASK}", "tagged", f"tag:{TAG}"), relation(7, f"item:{TASK}", "tagged", f"tag:{OTHER_TAG}")),
        given=(
            TASK_ITEM, create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}), create(3, "tag", OTHER_TAG, {"name": "과제", "color": "#0088ff"}),
            relation(4, f"item:{TASK}", "tagged", f"tag:{TAG}"), relation(5, f"item:{TASK}", "tagged", f"tag:{OTHER_TAG}"),
            delete(8, "relation", f"item:{TASK}|tagged|tag:{OTHER_TAG}"),
        ),
    ),
    "create_relation_from_a_file_and_a_capture": Apply(
        "What came in is tied to a course afterwards: a file by its Attachment, and a Capture without a file by itself.",
        (relation(4, f"attachment:{FIRST_FILE}", "about", f"item:{COURSE}"), relation(5, f"capture:{OTHER_CAPTURE}", "about", f"item:{COURSE}")),
        given=(PHOTO_CAPTURE, commit(2, OTHER_CAPTURE, user_note="강의실이 바뀜"), COURSE_ITEM | {"mutation_id": m(3)}),
    ),
    "create_relation_to_bytes": Apply(
        "A Blob is there when its file is, whether or not an Attachment holds it. The photo's file is lost: its Attachment does not make up for it, nor does it that the Relation is there.",
        (relation(4, f"item:{NOTE}", "evidence", f"blob:{PDF}"), relation(5, f"item:{NOTE}", "evidence", f"blob:{PHOTO}")),
        given=(PHOTO_CAPTURE, NOTE_ITEM | {"mutation_id": m(2)}, relation(3, f"item:{NOTE}", "evidence", f"blob:{PHOTO}")), lost=(PHOTO,),
    ),
    "create_relation_to_nothing": Apply(
        "An end the owner has no row of, one it deleted, and a Blob it has no file of.",
        (relation(5, f"item:{UNKNOWN}", "tagged", f"tag:{OTHER_TAG}"), relation(6, f"item:{TASK}", "tagged", f"tag:{TAG}"), relation(7, f"item:{TASK}", "evidence", f"blob:{PDF}")),
        given=(TASK_ITEM, create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}), create(3, "tag", OTHER_TAG, {"name": "과제", "color": "#0088ff"}), delete(4, "tag", TAG)),
        lost=(PDF,),
    ),
    "create_tag": Apply(
        "A new Tag; the same content again, which writes nothing; and other content under its id.",
        (
            create(1, "tag", TAG, {"name": "시험", "color": "#ff8800"}), create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}),
            create(3, "tag", TAG, {"name": "과제", "color": "#ff8800"}),
        ),
    ),
    "create_tag_deleted_before": Apply(
        "An id keeps its first content after a delete: the same again is applied and writes nothing, and other content is refused.",
        (EXAM_TAG | {"mutation_id": m(4)}, create(5, "tag", TAG, {"name": "과제", "color": "#ff8800"})), given=(EXAM_TAG, delete(3, "tag", TAG)),
    ),
    "create_tag_whose_color_ends_a_line": Apply(
        "The end a pattern asks for is the end of the text, not of its last line.", (create(1, "tag", TAG, {"name": "시험", "color": "#ff8800\n"}),),
    ),
    "create_tag_with_text_not_nfc": Apply(
        "The name is the same word in decomposed letters (NFD).", (create(1, "tag", TAG, {"name": unicodedata.normalize("NFD", "시험"), "color": "#ff8800"}),),
    ),
    "create_recall_of_a_card_purged_since": Apply(
        "The same recall again is applied and writes nothing, though its card is gone; a new one has nothing to name.",
        (
            create(4, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": GIVEN_AT}), create(5, "recall", OTHER_RECALL, {"item_id": CARD, "rating": "good", "at": GIVEN_AT}),
        ),
        given=(
            PHOTO_CAPTURE, item(2, CARD, "flashcard", "이 그림은?", fields=CITES_THE_PHOTO), create(3, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": GIVEN_AT}),
            Purge(PHOTO, (CARD,)),
        ),
    ),
    "create_recall": Apply(
        "A recall of a card, which may be in the trash; the same again, which writes nothing; and another rating under its id.",
        (
            create(3, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": "2026-03-02T00:59:00.000Z"}),
            create(4, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": "2026-03-02T00:59:00.000Z"}),
            create(5, "recall", RECALL, {"item_id": CARD, "rating": "again", "at": "2026-03-02T00:59:00.000Z"}),
        ),
        given=(CARD_ITEM, delete(2, "item", CARD)),
    ),
    "create_recall_a_day_ahead": Apply(
        "A recall is taken up to 24 hours past the owner's clock, and refused a millisecond later.",
        (
            create(2, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": "2026-03-03T01:00:00.000Z"}),
            create(3, "recall", OTHER_RECALL, {"item_id": CARD, "rating": "good", "at": "2026-03-03T01:00:00.001Z"}),
        ),
        given=(CARD_ITEM,),
    ),
    "create_recall_of_no_card": Apply(
        "A recall names a flashcard: not a note, whatever its time, nor an Item the owner has no row of.",
        (
            create(2, "recall", RECALL, {"item_id": NOTE, "rating": "good", "at": "2026-03-09T01:00:00.000Z"}),
            create(3, "recall", OTHER_RECALL, {"item_id": UNKNOWN, "rating": "good", "at": NOW}),
        ),
        given=(NOTE_ITEM,),
    ),
    # patch
    "patch_item": Apply(
        "Each key wins when the row holds its from: a column, a field that is not there yet (from null), a field taken away (to null), and a long text by the hash of what it was.",
        (patch(2, "item", COURSE, {
            "title": change("자료구조", "자료구조론"), "fields.instructor": change(None, "담당 교수"), "fields.room": change("공학관 301", None), "body": text(None, "퀴즈는 매주"),
        }),),
        given=(COURSE_ITEM,),
    ),
    "patch_item_to_what_it_is": Apply(
        "A key whose to is already there wins whatever its from says, and a patch that changes nothing writes nothing.",
        (patch(2, "item", TASK, {"title": change("다른 제목", "복습하기")}),), given=(TASK_ITEM,),
    ),
    "patch_body_to_what_it_is": Apply(
        "The body is what the patch would write, so it wins though its from_hash is of another text, and nothing is written.",
        (patch(2, "item", NOTE, {"body": text("후위 순회", "전위 순회\n중위 순회")}),), given=(NOTE_ITEM,),
    ),
    "patch_fields_that_changed_since": Apply(
        "A field is compared as a column is: a room thought to be absent is there, and an instructor thought to be there was taken away.",
        (patch(3, "item", COURSE, {"fields.room": change(None, "공학관 302"), "fields.instructor": change("담당 교수", "다른 교수")}),),
        given=(item(1, COURSE, "course", "자료구조", fields={"room": "공학관 301", "instructor": "담당 교수"}), patch(2, "item", COURSE, {"fields.instructor": change("담당 교수", None)})),
    ),
    "patch_item_with_one_key_lost": Apply(
        "The title still held its from and is written; the body changed since and stays, and what was sent for it is kept in a ConflictRecord named by the mutation_id.",
        (patch(3, "item", NOTE, {"title": change("트리 순회", "트리 순회 정리"), "body": text("전위 순회\n중위 순회", "후위 순회")}),),
        given=CONFLICTED_NOTE[:2],
    ),
    "patch_item_with_every_key_lost": Apply(
        "Nothing is written to the Item.", (patch(3, "item", TASK, {"title": change("복습하기", "정리하기")}),),
        given=(TASK_ITEM, patch(2, "item", TASK, {"title": change("복습하기", "예습하기")})),
    ),
    "patch_item_dates_are_one": Apply(
        "all_day, starts_at, due_at and ends_at are written or held back together: starts_at lost, so ends_at stays as well, and the title is written.",
        (patch(3, "item", TASK, {
            "starts_at": change("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z"), "ends_at": change("2026-03-05T03:00:00.000Z", "2026-03-06T03:00:00.000Z"),
            "title": change("보고서 쓰기", "보고서 내기"),
        }),),
        given=(DATED_TASK, patch(2, "item", TASK, {"starts_at": change("2026-03-05T01:00:00.000Z", "2026-03-05T02:00:00.000Z")})),
    ),
    "patch_item_held_back_by_its_shape": Apply(
        "Beside a title that lost, a key that alone would leave a row nobody could create (an instant in an all-day Item) counts as lost too.",
        (patch(3, "item", TASK, {"title": change("복습하기", "정리하기"), "due_at": change(None, "2026-03-06T01:00:00.000Z"), "fields.priority": change(None, "high")}),),
        given=(item(1, TASK, "task", "복습하기", all_day=True, fields={"progress": "planned"}), patch(2, "item", TASK, {"title": change("복습하기", "예습하기")})),
    ),
    "patch_item_into_a_row_nobody_could_create": Apply(
        "Every from held, but the row would break the contract: an instant in an all-day Item, an end before its start, and a field the kind does not have.",
        (
            patch(2, "item", TASK, {"all_day": change(False, True)}),
            patch(3, "item", TASK, {"ends_at": change("2026-03-05T03:00:00.000Z", "2026-03-05T00:00:00.000Z")}),
            patch(4, "item", TASK, {"fields.room": change(None, "공학관 301")}),
        ),
        given=(DATED_TASK,),
    ),
    "patch_takes_away_what_the_kind_needs": Apply(
        "Every task has a progress and every lecture a course; no patch takes them away.",
        (patch(3, "item", TASK, {"fields.progress": change("planned", None)}), patch(4, "item", SESSION, {"fields.course_id": change(COURSE, None)})),
        given=(TASK_ITEM, item(2, SESSION, "lecture_session", "3주차", fields={"course_id": COURSE, "date": day("2026-03-02")})),
    ),
    "patch_dates_that_do_not_fit": Apply(
        "An end left without its start, a whole day in an Item that does not say all_day, one in an Item with times, and whole days that end before they start.",
        (
            patch(5, "item", TASK, {"starts_at": change("2026-03-05T01:00:00.000Z", None)}), patch(6, "item", NOTE, {"due_at": change(None, day("2026-03-05"))}),
            patch(7, "item", OTHER_NOTE, {"starts_at": change(None, day("2026-03-05"))}),
            patch(8, "item", THIRD_NOTE, {"starts_at": change(None, day("2026-03-06")), "ends_at": change(None, day("2026-03-05"))}),
        ),
        given=(
            DATED_TASK, item(2, NOTE, "note", "날짜 없음"), item(3, OTHER_NOTE, "note", "시각이 있음", all_day=False), item(4, THIRD_NOTE, "note", "종일", all_day=True),
        ),
    ),
    "patch_item_to_all_day": Apply(
        "The dates go over to whole days together.",
        (patch(2, "item", TASK, {
            "all_day": change(False, True), "starts_at": change("2026-03-05T01:00:00.000Z", day("2026-03-05")), "ends_at": change("2026-03-05T03:00:00.000Z", day("2026-03-05")),
        }),),
        given=(DATED_TASK,),
    ),
    "patch_item_all_day_lost": Apply(
        "all_day was said by a patch that did not know it had a value, so it lost, and starts_at, which held its from, is held back with it.",
        (patch(2, "item", TASK, {"all_day": change(None, True), "starts_at": change("2026-03-05T01:00:00.000Z", "2026-03-05T02:00:00.000Z")}),), given=(DATED_TASK,),
    ),
    "patch_item_due_at_is_held_too": Apply(
        "due_at belongs to the dates: its from held, and it stays because starts_at lost.",
        (patch(3, "item", TASK, {"starts_at": change("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z"), "due_at": change(None, "2026-03-09T01:00:00.000Z")}),),
        given=(DATED_TASK, patch(2, "item", TASK, {"starts_at": change("2026-03-05T01:00:00.000Z", "2026-03-05T02:00:00.000Z")})),
    ),
    "patch_body_thought_to_be_absent": Apply(
        "from_hash null says there was no body; there is one, so the patch loses.", (patch(2, "item", NOTE, {"body": text(None, "후위 순회")}),), given=(NOTE_ITEM,),
    ),
    "patch_what_the_item_no_longer_has": Apply(
        "A body and a field that are absent hold no from but null, so a hash of the old body and an old value lose.",
        (patch(3, "item", NOTE, {"body": text("전위 순회\n중위 순회", "후위 순회")}), patch(4, "item", NOTE, {"starts_at": change("2026-03-05T01:00:00.000Z", None), "due_at": change("2026-03-05T01:00:00.000Z", "2026-03-06T01:00:00.000Z")})),
        given=(NOTE_ITEM, patch(2, "item", NOTE, {"body": text("전위 순회\n중위 순회", None)})),
    ),
    "patch_item_takes_its_body_away": Apply(
        "to null removes a column: the row has no body, not a null one.", (patch(2, "item", NOTE, {"body": text("전위 순회\n중위 순회", None)}),), given=(NOTE_ITEM,),
    ),
    "patch_number_by_its_value": Apply(
        "3.0 is the 3 the row holds, in from and in to: the first patch writes 2, and the second finds 2.0 there already.",
        (patch(2, "item", COURSE, {"fields.credits": change(3.0, 2)}), patch(3, "item", COURSE, {"fields.credits": change(1, 2.0)})), given=(item(1, COURSE, "course", "자료구조", fields={"credits": 3}),),
    ),
    "patch_item_marked_by_a_purge": Apply(
        "A patch, the trash and the way back keep the time its evidence was purged at.",
        (patch(3, "item", NOTE, {"title": change("칠판 정리", "칠판")}), delete(4, "item", NOTE), restore(5, "item", NOTE)), given=(PHOTO_CAPTURE, BOARD_NOTE, Purge(PHOTO)),
    ),
    "patch_item_with_a_carriage_return": Apply(
        "The text a patch writes has LF line ends alone too, whatever its from_hash says; that is said before an Item that is not there is, and nothing is kept.",
        (patch(2, "item", NOTE, {"body": text("전위 순회\n중위 순회", "후위\r\n")}), patch(3, "item", UNKNOWN, {"body": text(None, "후위\r\n")})), given=(NOTE_ITEM,),
    ),
    "patch_what_is_not_there": Apply(
        "An Item in the trash, a deleted Tag, and an Item that was never there: refused, and every key sent is kept in a ConflictRecord.",
        (
            patch(5, "item", TASK, {"title": change("복습하기", "예습하기"), "fields.priority": change(None, "high")}),
            patch(6, "tag", TAG, {"name": change("시험", "기말")}), patch(7, "item", UNKNOWN, {"title": change("복습하기", "예습하기")}),
        ),
        given=(TASK_ITEM, create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}), delete(3, "item", TASK), delete(4, "tag", TAG)),
    ),
    "patch_capture_not_there": Apply("What was sent for a Capture the owner has no row of is kept too.", (patch(1, "capture", CAPTURE, {"cloud_policy": change(None, "blocked")}),)),
    "patch_file_that_was_purged": Apply(
        "What a purge took, the user destroyed: refused, and nothing of it is kept.",
        (patch(2, "attachment", FIRST_FILE, {"cloud_policy": change("local_only", "blocked")}),),
        given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), Purge(PHOTO)),
    ),
    "patch_file": Apply(
        "The cloud_policy of an Attachment changes and all else of it stays, and then a patch made before that loses.",
        (patch(2, "attachment", FIRST_FILE, {"cloud_policy": change("local_only", "cloud_allowed")}), patch(3, "attachment", FIRST_FILE, {"cloud_policy": change("local_only", "blocked")})),
        given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO, captured_at=GIVEN_AT, captured_at_precision="exact"),)),),
    ),
    "patch_file_title": Apply(
        "The user names a file, renames it and takes the name away. What it was called as it came is the client's to write, once, and no patch changes it.",
        (
            patch(2, "attachment", FIRST_FILE, {"title": change(None, "3주차 강의자료.png")}),
            patch(3, "attachment", FIRST_FILE, {"title": change("3주차 강의자료.png", "트리.png")}),
            patch(4, "attachment", FIRST_FILE, {"title": change("트리.png", None)}),
            patch(5, "attachment", FIRST_FILE, {"original_filename": change("week3.png", "트리.png")}),
        ),
        given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO, original_filename="week3.png"),)),),
    ),
    "patch_file_column_the_owner_fills": Apply(
        "detected_mime is not the user's to write.", (patch(2, "attachment", FIRST_FILE, {"detected_mime": change(None, "image/png")}),),
        given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)),),
    ),
    "patch_capture_of_a_recording": Apply(
        "Only the cloud_policy changes: the timeline and all else that came with the recording stay as they are.", (patch(2, "capture", CAPTURE, {"cloud_policy": change(None, "blocked")}),),
        given=(RECORDING,),
    ),
    "patch_refused_for_two_reasons": Apply(
        "rev is not the user's to write and the title is in decomposed letters (NFD): owner is said before not_canonical.",
        (patch(2, "item", NOTE, {"title": change("트리 순회", unicodedata.normalize("NFD", "순회")), "rev": change(1, 2)}),), given=(NOTE_ITEM,),
    ),
    "patch_from_a_name_not_nfc": Apply(
        "What the client saw is taken as it was, but a name in it is NFC like any other: here é is spelled in two letters.",
        (patch(2, "item", NOTE, {"fields.refs": change([{**cites({"kind": "document", "blob": PDF})["refs"][0], "e\u0301": 1}], cites({"kind": "document", "blob": PDF})["refs"])}),),
        given=(NOTE_ITEM,),
    ),
    "patch_no_owner_would_take": Apply(
        "rev is not the user's to write and a title is no number: schema is said before owner.",
        (patch(2, "item", NOTE, {"title": change("트리 순회", 3), "rev": change(1, 2)}),), given=(NOTE_ITEM,),
    ),
    "patch_capture": Apply(
        "The cloud_policy of a Capture, which has none until the user gives it one.",
        (patch(2, "capture", CAPTURE, {"cloud_policy": change(None, "blocked")}), patch(3, "capture", CAPTURE, {"cloud_policy": change(None, "local_only")})),
        given=(commit(1, CAPTURE, url="https://example.edu/notice/42", user_note="장학금 공지"),),
    ),
    "patch_tag": Apply(
        "A new name, then one from a patch made before it.",
        (patch(2, "tag", TAG, {"name": change("시험", "기말")}), patch(3, "tag", TAG, {"name": change("시험", "중간")})),
        given=(create(1, "tag", TAG, {"name": "시험", "color": "#ff8800"}),),
    ),
    "patch_relation": Apply(
        "No column of a Relation is the user's to change.", (patch(4, "relation", f"item:{TASK}|tagged|tag:{TAG}", {"type": change("tagged", "about")}),),
        given=(TASK_ITEM, create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}), relation(3, f"item:{TASK}", "tagged", f"tag:{TAG}")),
    ),
    "patch_deleted_item_that_has_the_value": Apply(
        "Every key sent to an Item in the trash is kept, one whose value it has already too.",
        (patch(3, "item", TASK, {"title": change("복습하기", "예습하기"), "body": text(None, "3장")}),),
        given=(item(1, TASK, "task", "예습하기", fields={"progress": "planned"}), delete(2, "item", TASK)),
    ),
    "patch_judged_again": Apply(
        "The answers were forgotten and two patches that lost come again: the first names the record it made, which stays open, and the second, whose record was resolved, names it as it stands.",
        (patch(3, "item", TASK, {"title": change("복습하기", "정리하기")}), patch(4, "item", TASK, {"title": change("복습하기", "외우기")})),
        given=(
            TASK_ITEM, patch(2, "item", TASK, {"title": change("복습하기", "예습하기")}), patch(3, "item", TASK, {"title": change("복습하기", "정리하기")}),
            patch(4, "item", TASK, {"title": change("복습하기", "외우기")}), resolve(5, m(4), "item"),
        ),
        forgotten=True,
    ),
    "patch_judged_again_after_the_trash": Apply(
        "The Item left the trash after its thirty days and took the resolved record of this patch with it: the record is not made again, and none is named.",
        (patch(3, "item", TASK, {"title": change("복습하기", "정리하기")}),), rows=TASK_GONE_FROM_THE_TRASH,
    ),
    "purged_item_stays_gone": Apply(
        "After a purge nothing brings the note or what was sent for it back: the same create writes nothing, a patch keeps nothing, there is nothing to restore or delete, and its record went with it.",
        (
            BOARD_NOTE | {"mutation_id": m(4)}, patch(5, "item", NOTE, {"title": change("칠판 정리", "칠판")}), restore(6, "item", NOTE), delete(7, "item", NOTE), resolve(8, m(3), "item"),
        ),
        given=(PHOTO_CAPTURE, BOARD_NOTE, patch(3, "item", NOTE, {"title": change("다른 제목", "칠판")}), Purge(PHOTO, (NOTE,))),
    ),
    # delete and restore
    "delete_item": Apply(
        "An Item goes to the trash: its row stays, with the time, and so do its Relations.", (delete(4, "item", NOTE),), given=(NOTE_ITEM, EXAM_TAG, relation(3, f"item:{NOTE}", "tagged", f"tag:{TAG}")),
    ),
    "delete_item_not_there": Apply(
        "Applied without a write: in the trash, where it keeps its first time, or never there.", (delete(3, "item", TASK), delete(4, "item", UNKNOWN)), given=(TASK_ITEM, delete(2, "item", TASK)),
    ),
    "delete_relation": Apply(
        "A Relation leaves a tombstone; deleted again, it writes nothing.",
        (delete(4, "relation", f"item:{TASK}|tagged|tag:{TAG}"), delete(5, "relation", f"item:{TASK}|tagged|tag:{TAG}")),
        given=(TASK_ITEM, create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}), relation(3, f"item:{TASK}", "tagged", f"tag:{TAG}")),
    ),
    "delete_tag": Apply(
        "Every Relation to the Tag goes with it, in the order of their ids, and the other Tag's stay; deleted again, it writes nothing.",
        (delete(7, "tag", TAG), delete(8, "tag", TAG)),
        given=(
            TASK_ITEM | {"mutation_id": m(1)}, NOTE_ITEM | {"mutation_id": m(2)}, create(3, "tag", TAG, {"name": "시험", "color": "#ff8800"}),
            create(4, "tag", OTHER_TAG, {"name": "과제", "color": "#0088ff"}), relation(5, f"item:{NOTE}", "tagged", f"tag:{TAG}"),
            relation(6, f"item:{TASK}", "tagged", f"tag:{TAG}"), relation(9, f"item:{TASK}", "tagged", f"tag:{OTHER_TAG}"),
        ),
    ),
    "delete_tag_a_relation_goes_from": Apply(
        "A Relation from the Tag goes with it as one to it does.", (delete(4, "tag", TAG),), given=(COURSE_ITEM, EXAM_TAG, relation(3, f"tag:{TAG}", "about", f"item:{COURSE}")),
    ),
    "delete_what_has_an_open_record": Apply(
        "The records of an Item in the trash and of a deleted Tag stay open: they hold the only copy of what was sent.",
        (delete(7, "item", TASK), delete(8, "tag", TAG)),
        given=(TASK_ITEM, EXAM_TAG, patch(3, "item", TASK, {"title": change("복습", "예습하기")}), patch(4, "tag", TAG, {"name": change("과제", "기말")})),
    ),
    "delete_file": Apply(
        "Attachments and Captures go by a purge alone.", (delete(2, "attachment", FIRST_FILE), delete(3, "capture", CAPTURE)), given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)),),
    ),
    "restore_item": Apply("Out of the trash as it went in; restored again, it writes nothing.", (restore(3, "item", NOTE), restore(4, "item", NOTE)), given=(NOTE_ITEM, delete(2, "item", NOTE))),
    "restore_item_not_there": Apply("There is nothing to bring back, and nothing to keep.", (restore(1, "item", UNKNOWN),)),
    "restore_tag": Apply("Only Items have a trash.", (restore(2, "tag", TAG),), given=(create(1, "tag", TAG, {"name": "시험", "color": "#ff8800"}),)),
    # capture.commit
    "commit_photos": Apply(
        "The Capture with the device that made it, its files in order, then a Relation from each file to each link.",
        (commit(3, CAPTURE, (photo(FIRST_FILE, PHOTO, captured_at=GIVEN_AT, captured_at_precision="exact"), photo(SECOND_FILE, OTHER_PHOTO)), about=(COURSE, SESSION), origin={"type": "camera"}),),
        given=(COURSE_ITEM, item(2, SESSION, "lecture_session", "3주차", fields={"course_id": COURSE, "date": day("2026-03-02")})),
    ),
    "commit_note_with_a_carriage_return": Apply("The note of a Capture is taken as it was typed: only an Item's body has LF line ends alone.", (commit(1, CAPTURE, user_note="강의실이 바뀜\r\n301호"),)),
    "commit_about_a_course_in_the_trash": Apply("A link to an Item in the trash holds, as it may come back.", (commit(3, CAPTURE, about=(COURSE,), url="https://example.edu/notice/42"),), given=(COURSE_ITEM, delete(2, "item", COURSE))),
    "commit_recording": Apply("All that comes with a recording is stored as it came: its timeline, and each part with its number and its time on the phone's clock, to the nanosecond.", (RECORDING,)),
    "commit_shared_file": Apply(
        "A file another app shared keeps where it came from and its name twice: in composed letters (NFC), and raw as it was (NFD).",
        (commit(1, CAPTURE, (photo(
            FIRST_FILE, PDF, role="file", declared_mime="application/pdf", original_filename="3주차.pdf", original_filename_raw=unicodedata.normalize("NFD", "3주차.pdf"),
        ),), origin={"type": "share", "uri": "content://com.example.files/3", "app": "com.example.files"}),),
    ),
    "commit_with_a_link_said_twice": Apply("One Relation is written for a link said twice.", (commit(2, CAPTURE, about=(COURSE, COURSE), url="https://example.edu/notice/42"),), given=(COURSE_ITEM,)),
    "commit_again_after_its_link_was_purged": Apply(
        "The same Capture again is applied and writes nothing, though the note it links to is gone.", (commit(5, OTHER_CAPTURE, about=(NOTE,), url="https://example.edu/notice/42"),),
        given=(PHOTO_CAPTURE, BOARD_NOTE, commit(3, OTHER_CAPTURE, about=(NOTE,), url="https://example.edu/notice/42"), Purge(PHOTO, (NOTE,))),
    ),
    "commit_link": Apply("Without a file, the Relations go from the Capture.", (commit(2, CAPTURE, about=(COURSE,), url="https://example.edu/notice/42"),), given=(COURSE_ITEM,)),
    "commit_again": Apply(
        "The same Capture under another mutation_id, after its file was changed, writes nothing; another Capture under its id is refused.",
        (commit(3, CAPTURE, (photo(FIRST_FILE, PHOTO),)), commit(4, CAPTURE, (photo(SECOND_FILE, PHOTO),))),
        given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), patch(2, "attachment", FIRST_FILE, {"cloud_policy": change("local_only", "blocked")})),
    ),
    "commit_with_a_file_id_in_use": Apply(
        "A file of another Capture has the id.", (commit(2, OTHER_CAPTURE, (photo(FIRST_FILE, OTHER_PHOTO),)),), given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)),),
    ),
    "writes_to_a_purged_capture": Apply(
        "A Capture the user destroyed does not come back: the same commit again is applied and writes nothing, other words under its id are refused, a change of it is refused and keeps nothing of what was sent, and nothing can be tied to it.",
        (
            commit(3, CAPTURE, user_note="강의실이 바뀜"), commit(4, CAPTURE, user_note="다른 글"), patch(5, "capture", CAPTURE, {"cloud_policy": change(None, "blocked")}),
            relation(6, f"item:{TASK}", "evidence", f"capture:{CAPTURE}"),
        ),
        given=(commit(1, CAPTURE, user_note="강의실이 바뀜"), TASK_ITEM | {"mutation_id": m(2)}, PurgeCapture(CAPTURE)),
    ),
    "commit_after_its_photo_was_purged": Apply(
        "The same Capture again is applied and writes nothing: the photo, whose file is gone, is not asked for. Another Capture may use the id of the purged file.",
        (PHOTO_CAPTURE | {"mutation_id": m(2)}, commit(3, OTHER_CAPTURE, (photo(FIRST_FILE, OTHER_PHOTO),))), given=(PHOTO_CAPTURE, Purge(PHOTO)),
    ),
    "commit_refused_before_its_files_are_asked_for": Apply(
        "None of these can be taken whatever file comes: a Capture under an id in use, a file under one, and two files under one.",
        (
            commit(2, CAPTURE, (photo(SECOND_FILE, OTHER_PHOTO),)), commit(3, OTHER_CAPTURE, (photo(FIRST_FILE, OTHER_PHOTO),)),
            commit(4, OTHER_CAPTURE, (photo(SECOND_FILE, OTHER_PHOTO), photo(SECOND_FILE, OTHER_PHOTO))),
        ),
        given=(PHOTO_CAPTURE,), lost=(OTHER_PHOTO,),
    ),
    "commit_with_one_id_for_two_files": Apply("No id names two files, and neither the Capture nor a file is written.", (commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(FIRST_FILE, OTHER_PHOTO))),)),
    "commit_about_nothing": Apply("The course has no row, so neither the Capture nor its file is written.", (commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),), about=(UNKNOWN,)),)),
    "commit_with_text_not_nfc": Apply("The note is the same word in decomposed letters (NFD).", (commit(1, CAPTURE, user_note=unicodedata.normalize("NFD", "순회")),)),
    "commit_with_a_raw_name_that_is_not_one": Apply(
        "The name as it was received is said only when it is not in NFC, and then it is the same name: neither the name again nor another one is taken.",
        (
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO, original_filename="칠판.jpg", original_filename_raw="칠판.jpg"),)),
            commit(2, CAPTURE, (photo(FIRST_FILE, PHOTO, original_filename="칠판.jpg", original_filename_raw=unicodedata.normalize("NFD", "공지.jpg")),)),
        ),
    ),
    "commit_without_its_files": Apply(
        "The owner has no file of two Blobs: retry names them in order and writes nothing, and what comes after waits. None of these answers is remembered.",
        (
            commit(2, CAPTURE, (photo(FIRST_FILE, OTHER_PHOTO), photo(SECOND_FILE, PHOTO), photo(THIRD_FILE, PDF))),
            item(3, NOTE, "note", "트리 순회"), patch(4, "item", TASK, {"title": change("복습하기", "예습하기")}), delete(5, "item", TASK), restore(6, "item", TASK),
            commit(7, OTHER_CAPTURE, user_note="강의실이 바뀜"), resolve(8, m(1), "item"),
        ),
        given=(TASK_ITEM,), lost=(PHOTO, OTHER_PHOTO),
    ),
    "commit_with_a_missing_file_and_link": Apply(
        "The file is asked for before the link is judged, and once, though two Attachments hold it.",
        (commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(SECOND_FILE, PHOTO)), about=(UNKNOWN,)),), lost=(PHOTO,),
    ),
    # conflict.resolve
    "resolve_keeping_what_is_there": Apply("Without set only the record changes: resolved, and what it kept is gone.", (resolve(4, m(3), "item"),), given=CONFLICTED_NOTE),
    "resolve_with_a_new_value": Apply("set is a patch of the record's entity, written with the record in one transaction.", (resolve(4, m(3), "item", {"body": text("레벨 순회", "레벨 순회\n후위 순회")}),), given=CONFLICTED_NOTE),
    "resolve_with_a_files_new_policy": Apply(
        "Any entity a patch may change has records: here a file whose cloud_policy was changed twice.",
        (resolve(4, m(3), "attachment", {"cloud_policy": change("cloud_allowed", "blocked")}),),
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), patch(2, "attachment", FIRST_FILE, {"cloud_policy": change("local_only", "cloud_allowed")}),
            patch(3, "attachment", FIRST_FILE, {"cloud_policy": change("local_only", "blocked")}),
        ),
    ),
    "resolve_with_a_tags_name": Apply(
        "The record of a Tag, resolved with the name it kept.", (resolve(5, m(4), "tag", {"name": change("기말", "중간")}),),
        given=(EXAM_TAG, patch(3, "tag", TAG, {"name": change("시험", "기말")}), patch(4, "tag", TAG, {"name": change("시험", "중간")})),
    ),
    "resolve_for_a_deleted_tag": Apply(
        "The Tag has no row: a set is refused and keeps nothing, and without set its record is resolved.",
        (resolve(6, m(4), "tag", {"name": change("기말", "중간")}), resolve(7, m(4), "tag")),
        given=(EXAM_TAG, patch(3, "tag", TAG, {"name": change("시험", "기말")}), patch(4, "tag", TAG, {"name": change("시험", "중간")}), delete(5, "tag", TAG)),
    ),
    "resolve_with_more_than_the_record_has": Apply(
        "set may have keys the record has not: the record is of the body, and the title is written with it.",
        (resolve(4, m(3), "item", {"title": change("트리 순회", "트리"), "body": text("레벨 순회", "후위 순회")}),), given=CONFLICTED_NOTE,
    ),
    "resolve_with_a_value_that_loses": Apply(
        "The body changed since: what set sent is kept in a record of this Mutation's own, and the first record is resolved.", (resolve(4, m(3), "item", {"body": text("전위 순회\n중위 순회", "후위 순회")}),), given=CONFLICTED_NOTE,
    ),
    "resolve_again": Apply(
        "A resolved record keeps its first resolution, and set is still a patch.", (resolve(5, m(3), "item", {"title": change("트리 순회", "트리")}),), given=(*CONFLICTED_NOTE, resolve(4, m(3), "item")),
    ),
    "resolve_no_record": Apply("No ConflictRecord has the id.", (resolve(2, m(9), "item"),), given=(TASK_ITEM,)),
    "resolve_naming_another_entity": Apply("The record is a note's.", (resolve(4, m(3), "tag"),), given=CONFLICTED_NOTE),
    "resolve_an_item_in_the_trash": Apply(
        "A set for an Item in the trash is refused, keeps nothing and leaves the record open, a carriage return being said first; without set the record is resolved.",
        (resolve(5, m(3), "item", {"body": text("레벨 순회", "후위 순회")}), resolve(6, m(3), "item", {"body": text("레벨 순회", "후위\r\n")}), resolve(7, m(3), "item")), given=(*CONFLICTED_NOTE, delete(4, "item", NOTE)),
    ),
    "resolve_with_a_set_that_is_refused": Apply(
        "A refused set leaves the record open: a field the kind does not have, a carriage return, and a column that is not the user's.",
        (
            resolve(4, m(3), "item", {"fields.room": change(None, "공학관 301")}), resolve(5, m(3), "item", {"body": text("레벨 순회", "후위\r\n")}),
            resolve(6, m(3), "item", {"rev": change(1, 2)}),
        ),
        given=CONFLICTED_NOTE,
    ),
    # what the applier answers by itself
    "resend_of_each_op": Apply(
        "Each of these was answered before: duplicate says the first answer again, and nothing is written.", ONE_OF_EACH_OP, given=ONE_OF_EACH_OP,
    ),
    "answered_mutation_after_a_retry": Apply(
        "After a retry nothing is looked at, not even whether it was answered before.", (commit(2, CAPTURE, (photo(FIRST_FILE, PHOTO),)), TASK_ITEM), given=(TASK_ITEM,), lost=(PHOTO,),
    ),
    "same_mutation_twice_in_a_batch": Apply(
        "An answer is remembered at once, a refusal as well: the second time each is a duplicate.",
        (TASK_ITEM, TASK_ITEM, patch(2, "item", TASK, {"title": change("복습", "예습")}), patch(2, "item", TASK, {"title": change("복습", "예습")}), restore(3, "tag", TAG), restore(3, "tag", TAG)),
    ),
}

PURGE: dict[str, PurgeOf] = {
    "photo": PurgeOf(
        "The file, its Relations and the bytes go. The Capture and its other photo stay, and so does the note that cites the photo, marked.",
        Purge(PHOTO),
        given=(
            COURSE_ITEM, commit(2, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(SECOND_FILE, OTHER_PHOTO)), about=(COURSE,)),
            item(3, NOTE, "note", "칠판 정리", body="그림[^1]", fields=CITES_THE_PHOTO), item(4, OTHER_NOTE, "note", "다른 노트"),
        ),
    ),
    "photo_with_what_was_written_from_it": PurgeOf(
        "The user chose the card and the note written from the photo: they go with their Relations, recalls and ConflictRecords, the file's own among them.",
        Purge(PHOTO, (CARD, NOTE)),
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), item(2, CARD, "flashcard", "이 그림은?", fields=CITES_THE_PHOTO), item(3, NOTE, "note", "칠판 정리", fields=CITES_THE_PHOTO),
            create(4, "tag", TAG, {"name": "시험", "color": "#ff8800"}), relation(5, f"item:{CARD}", "tagged", f"tag:{TAG}"),
            create(6, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": GIVEN_AT}),
            patch(7, "item", NOTE, {"title": change("다른 제목", "칠판")}), patch(8, "attachment", FIRST_FILE, {"cloud_policy": change("blocked", "cloud_allowed")}),
        ),
    ),
    "photo_of_every_kind_of_source": PurgeOf(
        "Whatever was written from the photo is marked, in the order of the ids: a note in the trash, a card, a note that cites it second, and one that cites it beside another place. The card keeps its recall.",
        Purge(PHOTO),
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(SECOND_FILE, OTHER_PHOTO))), BOARD_NOTE, item(3, CARD, "flashcard", "이 그림은?", fields=CITES_THE_PHOTO),
            item(4, OTHER_NOTE, "note", "두 그림", fields=cites({"kind": "document", "blob": OTHER_PHOTO}, {"kind": "document", "blob": PHOTO})),
            item(5, THIRD_NOTE, "note", "한 줄", fields={"refs": [{"key": "1", "locators": [{"v": 1, "kind": "document", "blob": OTHER_PHOTO}, {"v": 1, "kind": "document", "blob": PHOTO}]}]}),
            create(6, "recall", RECALL, {"item_id": CARD, "rating": "good", "at": GIVEN_AT}), delete(7, "item", NOTE),
        ),
    ),
    "photo_of_a_note_marked_before": PurgeOf(
        "The note lost its first photo already and has the time of that; losing the second gives it the new one. Its open record stays.",
        Purge(PHOTO),
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(SECOND_FILE, OTHER_PHOTO))),
            item(2, NOTE, "note", "두 그림", fields=cites({"kind": "document", "blob": OTHER_PHOTO}, {"kind": "document", "blob": PHOTO})),
            patch(3, "item", NOTE, {"title": change("다른 제목", "그림")}), Purge(OTHER_PHOTO),
        ),
    ),
    "photo_with_a_note_in_the_trash": PurgeOf(
        "The chosen note goes from the trash, and so do a Relation that ends at it and its record, though that is resolved. The task stays.",
        Purge(PHOTO, (NOTE,)),
        given=(
            PHOTO_CAPTURE, BOARD_NOTE, TASK_ITEM | {"mutation_id": m(3)}, relation(4, f"item:{TASK}", "about", f"item:{NOTE}"),
            patch(5, "item", NOTE, {"title": change("다른 제목", "칠판")}), resolve(6, m(5), "item"), delete(7, "item", NOTE),
        ),
    ),
    "photo_beside_a_cited_recording": PurgeOf(
        "A note cites a time of the recording. The photo is a file of the same Capture and no part of the recording, so the note is not marked.",
        Purge(PHOTO),
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), segment(SECOND_FILE, AUDIO, 0)), origin={"type": "record"}),
            item(2, NOTE, "note", "3주차 정리", fields=cites({"kind": "media_time", "capture": CAPTURE, "start_ms": 6200, "end_ms": 14800})),
        ),
    ),
    "photo_whose_file_is_lost": PurgeOf("The Attachment is there and the bytes are not: purged all the same, and its Blob is among those to remove.", Purge(PHOTO), given=(PHOTO_CAPTURE,), lost=(PHOTO,)),
    "bytes_nothing_names": PurgeOf("The bytes are there and no Attachment holds them: they go, and no row changes.", Purge(PDF), held=(PDF,)),
    "strokes_a_note_cites": PurgeOf(
        "A note cites handwriting by the PDF and by its strokes: it is marked when the strokes go.",
        Purge(STROKES),
        given=(item(1, NOTE, "note", "필기 정리", fields=cites({"kind": "annotation", "blob": PDF, "page": 1, "layer": LAYER, "strokes": STROKES})),),
    ),
    "photo_two_captures_share": PurgeOf(
        "The bytes are one Blob, so the files of both Captures go, and so does a Relation that ends at the Blob.",
        Purge(PHOTO),
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), commit(2, OTHER_CAPTURE, (photo(SECOND_FILE, PHOTO),)), NOTE_ITEM | {"mutation_id": m(3)},
            relation(4, f"item:{NOTE}", "evidence", f"blob:{PHOTO}"),
        ),
    ),
    "part_of_a_recording": PurgeOf(
        "A note cites a time of the recording, which is named by its Capture: losing one part marks it.",
        Purge(AUDIO),
        given=(
            commit(1, CAPTURE, (segment(FIRST_FILE, AUDIO, 0), segment(SECOND_FILE, OTHER_AUDIO, 1)), origin={"type": "record"}),
            item(2, NOTE, "note", "3주차 정리", body="삽입[^1]", fields=cites({"kind": "media_time", "capture": CAPTURE, "start_ms": 6200, "end_ms": 14800})),
        ),
    ),
    "part_of_a_recording_cited_by_its_bytes": PurgeOf(
        "A note cites a time of one file, named by its Blob.", Purge(AUDIO),
        given=(RECORDING, item(2, NOTE, "note", "3주차 정리", fields=cites({"kind": "media_time", "blob": AUDIO, "start_ms": 6200, "end_ms": 14800}))),
    ),
    "pdf_cited_by_a_page_and_by_handwriting": PurgeOf(
        "Every Locator that names the PDF counts: a page of it, and handwriting on it.", Purge(PDF),
        given=(
            PDF_CAPTURE, item(2, NOTE, "note", "2쪽", fields=cites({"kind": "pdf_page", "blob": PDF, "page": 2})),
            item(3, OTHER_NOTE, "note", "필기 정리", fields=cites({"kind": "annotation", "blob": PDF, "page": 1, "layer": LAYER, "strokes": STROKES})),
        ),
    ),
    "an_item_that_is_not_there": PurgeOf("A chosen Item the owner has no row of was not written from what goes either: refused whole.", Purge(PHOTO, (UNKNOWN,)), given=(PHOTO_CAPTURE,)),
    "nothing_held": PurgeOf("The owner has neither the bytes nor a file of them: refused.", Purge(PDF), given=(TASK_ITEM,)),
    "an_item_not_written_from_it": PurgeOf(
        "An Item goes only when it was written from what goes: refused whole, and the photo stays.", Purge(PHOTO, (TASK,)), given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), TASK_ITEM | {"mutation_id": m(2)}),
    ),
}

QUICK_NOTE = commit(1, CAPTURE, user_note="강의실이 바뀜")
CITES_THE_RECORDING = cites({"kind": "media_time", "capture": CAPTURE, "start_ms": 6200, "end_ms": 14800})

PURGE_CAPTURE: dict[str, PurgeOfCapture] = {
    "quick_note": PurgeOfCapture(
        "What was typed is in the row alone, and the row goes. The task made of it stays as it is, in the trash too, and is not marked: no field of it names the Capture. Its Relation goes.",
        given=(
            QUICK_NOTE, TASK_ITEM | {"mutation_id": m(2)}, relation(3, f"item:{TASK}", "evidence", f"capture:{CAPTURE}"),
            NOTE_ITEM | {"mutation_id": m(4)}, relation(5, f"item:{NOTE}", "evidence", f"capture:{CAPTURE}"), delete(6, "item", NOTE),
            commit(7, OTHER_CAPTURE, user_note="남는 메모"),
        ),
    ),
    "address_with_an_open_record": PurgeOfCapture(
        "An open record of the Capture does not keep it, as one of a file does not: the user destroyed it. The record goes with it, and so does the Relation to its lecture.",
        given=(COURSE_ITEM, commit(2, CAPTURE, url="https://example.invalid/notice/17", about=(COURSE,)), patch(3, "capture", CAPTURE, {"cloud_policy": change("blocked", "cloud_allowed")})),
    ),
    "note_with_its_photos": PurgeOfCapture(
        "Its files go with it, and with them the bytes no other Capture holds. Of the photo that another holds the bytes stay, and so does that Capture's file of them. The note that cites what went is marked, the one that cites what stays is not.",
        given=(
            commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(SECOND_FILE, OTHER_PHOTO)), user_note="칠판"), commit(2, OTHER_CAPTURE, (photo(THIRD_FILE, PHOTO),)),
            BOARD_NOTE | {"mutation_id": m(3)}, item(4, OTHER_NOTE, "note", "다른 칠판", fields=cites({"kind": "document", "blob": OTHER_PHOTO})),
            relation(5, f"item:{NOTE}", "evidence", f"attachment:{FIRST_FILE}"), relation(6, f"item:{NOTE}", "about", f"item:{OTHER_NOTE}"),
            patch(7, "attachment", FIRST_FILE, {"cloud_policy": change("blocked", "cloud_allowed")}),
        ),
    ),
    "the_same_photo_twice_in_it": PurgeOfCapture(
        "Two of its files are one Blob that no other Capture holds: it goes once.",
        given=(commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO), photo(SECOND_FILE, PHOTO)), user_note="두 번"),),
    ),
    "recording": PurgeOfCapture(
        "A recording goes with its parts and the photo taken in it. The note that cites a time of it is marked.",
        given=(
            commit(1, CAPTURE, (segment(FIRST_FILE, AUDIO, 0), segment(SECOND_FILE, OTHER_AUDIO, 1), photo(THIRD_FILE, PHOTO)), origin={"type": "record"}, user_note="3주차"),
            item(2, NOTE, "note", "3주차 정리", fields=CITES_THE_RECORDING),
        ),
    ),
    "recording_whose_sound_another_holds": PurgeOfCapture(
        "The sound stays with the other Capture, and the recording a note cites is gone all the same: the note is marked. One that cites the bytes still has them.",
        given=(
            commit(1, CAPTURE, (segment(FIRST_FILE, AUDIO, 0),), origin={"type": "record"}), commit(2, OTHER_CAPTURE, (segment(SECOND_FILE, AUDIO, 0),), origin={"type": "import"}),
            item(3, NOTE, "note", "3주차 정리", fields=CITES_THE_RECORDING), item(4, OTHER_NOTE, "note", "소리", fields=cites({"kind": "media_time", "blob": AUDIO, "start_ms": 0, "end_ms": 1})),
        ),
    ),
    "recording_whose_sound_went_before": PurgeOfCapture(
        "The note that cites a time of it was marked as its sound went, and keeps the time of that: nothing it was written from goes now. The one written since is marked now.",
        given=(
            commit(1, CAPTURE, (segment(FIRST_FILE, AUDIO, 0),), origin={"type": "record"}, user_note="3주차"), item(2, NOTE, "note", "3주차 정리", fields=CITES_THE_RECORDING),
            Purge(AUDIO), item(3, OTHER_NOTE, "note", "늦은 정리", fields=CITES_THE_RECORDING),
        ),
    ),
    "one_whose_file_was_purged": PurgeOfCapture("Its file was purged before, and the row of what was typed with it is what is left to go.", given=(
        commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),), user_note="칠판"), Purge(PHOTO),
    )),
    "one_whose_file_is_lost": PurgeOfCapture("The bytes are not there and are among those to remove, as in a purge of them.", given=(PHOTO_CAPTURE,), lost=(PHOTO,)),
    "one_that_is_gone": PurgeOfCapture("It is gone already: refused, and nothing changes.", given=(QUICK_NOTE, PurgeCapture(CAPTURE), commit(2, OTHER_CAPTURE, user_note="남는 메모"))),
    "one_that_never_was": PurgeOfCapture("The owner has no such Capture: refused.", given=(TASK_ITEM,)),
}

EXPIRE: dict[str, Expire] = {
    "after_thirty_days": Expire("A task a millisecond longer than thirty days in the trash goes for good; a note that is not in the trash stays.", (TASK_ITEM, NOTE_ITEM | {"mutation_id": m(2)}, delete(3, "item", TASK))),
    "at_thirty_days": Expire("Thirty days to the millisecond are not over yet.", (TASK_ITEM, delete(2, "item", TASK)), now=THIRTY_DAYS),
    "with_all_that_hangs_on_it": Expire(
        "The card goes with its resolved record, the Relations at either end of it and its recalls, in this order and each by id. What the Relations led to stays.",
        (
            item(1, CARD, "flashcard", "이 그림은?"), create(2, "tag", TAG, {"name": "시험", "color": "#ff8800"}), NOTE_ITEM | {"mutation_id": m(3)},
            relation(4, f"item:{NOTE}", "about", f"item:{CARD}"), relation(5, f"item:{CARD}", "tagged", f"tag:{TAG}"),
            create(6, "recall", OTHER_RECALL, {"item_id": CARD, "rating": "good", "at": GIVEN_AT}), create(7, "recall", RECALL, {"item_id": CARD, "rating": "again", "at": GIVEN_AT}),
            patch(8, "item", CARD, {"title": change("다른 제목", "그림")}), resolve(9, m(8), "item"), delete(10, "item", CARD),
        ),
    ),
    "with_an_open_record": Expire(
        "The user has not settled the note's conflict, so the note stays in the trash with it. The task beside it goes.",
        (
            NOTE_ITEM, TASK_ITEM | {"mutation_id": m(2)}, patch(3, "item", NOTE, {"title": change("다른 제목", "트리")}),
            delete(4, "item", NOTE), delete(5, "item", TASK),
        ),
    ),
    "in_the_order_they_were_deleted": Expire(
        "The one deleted first goes first, and of two deleted at the same time the one of the lower id. A Relation of two that go is taken by the first.",
        (
            TASK_ITEM, NOTE_ITEM | {"mutation_id": m(2)}, item(3, OTHER_NOTE, "note", "다른 노트"), relation(4, f"item:{TASK}", "about", f"item:{NOTE}"),
            At("2026-03-01T00:00:00.000Z", delete(5, "item", OTHER_NOTE)), delete(6, "item", NOTE), delete(7, "item", TASK),
        ),
    ),
    "restored_and_deleted_again": Expire(
        "The days are counted from the last delete.",
        (At("2026-01-01T00:00:00.000Z", TASK_ITEM), At("2026-01-01T00:00:00.000Z", delete(2, "item", TASK)), At("2026-01-02T00:00:00.000Z", restore(3, "item", TASK)), delete(4, "item", TASK)),
        now=THIRTY_DAYS,
    ),
    "deleted_by_a_clock_that_was_ahead": Expire(
        "The clock was a year ahead when the task was deleted: it stays until that time is over too.", (TASK_ITEM, At("2027-03-02T00:00:00.000Z", delete(2, "item", TASK))),
    ),
    "session_of_a_recording": Expire(
        "The lecture goes, and with it only the Relation: the recording is no Item, and its Capture and its file stay.",
        (
            COURSE_ITEM, item(2, SESSION, "lecture_session", "3주차", fields={"course_id": COURSE, "date": day("2026-03-02")}),
            commit(3, CAPTURE, (segment(FIRST_FILE, AUDIO, 0),), about=(SESSION,), origin={"type": "record"}), delete(4, "item", SESSION),
        ),
    ),
    "what_a_purge_marked": Expire(
        "A note in the trash lost its photo to a purge later. It goes with the time the others go, and its tombstone is of no purge.",
        (commit(1, CAPTURE, (photo(FIRST_FILE, PHOTO),)), BOARD_NOTE, delete(3, "item", NOTE), Purge(PHOTO)),
    ),
    "chosen_by_the_user": Expire(
        "The user lets the card and the note go a moment after they came to the trash: each goes with all that hangs on it, by id. The task beside them in the trash was not chosen. "
        "The lecture was, and is not in the trash; and of the last one chosen there is no row.",
        (
            item(1, CARD, "flashcard", "이 그림은?"), NOTE_ITEM | {"mutation_id": m(2)}, TASK_ITEM | {"mutation_id": m(3)}, COURSE_ITEM | {"mutation_id": m(4)},
            item(5, SESSION, "lecture_session", "3주차", fields={"course_id": COURSE, "date": day("2026-03-02")}),
            relation(6, f"item:{NOTE}", "about", f"item:{CARD}"), relation(7, f"item:{NOTE}", "about", f"item:{SESSION}"),
            create(8, "recall", RECALL, {"item_id": CARD, "rating": "again", "at": GIVEN_AT}),
            patch(9, "item", CARD, {"title": change("다른 제목", "그림")}), resolve(10, m(9), "item"),
            delete(11, "item", CARD), delete(12, "item", NOTE), delete(13, "item", TASK),
        ),
        now=NOW, items=(CARD, NOTE, SESSION, UNKNOWN),
    ),
    "chosen_after_the_clock_was_ahead": Expire(
        "The clock was a year ahead when the task was deleted. The user says that it goes, and no clock is asked.",
        (TASK_ITEM, At("2027-03-02T00:00:00.000Z", delete(2, "item", TASK))), now=NOW, items=(TASK,),
    ),
    "chosen_with_an_open_record": Expire(
        "The user has not settled the note's conflict, so the note stays though it was chosen. The task goes.",
        (
            NOTE_ITEM, TASK_ITEM | {"mutation_id": m(2)}, patch(3, "item", NOTE, {"title": change("다른 제목", "트리")}),
            delete(4, "item", NOTE), delete(5, "item", TASK),
        ),
        now=NOW, items=(NOTE, TASK),
    ),
}


def _text(value: str, times: int = 1) -> dict:
    return {"text": value} if times == 1 else {"text": value, "times": times}


def _hex(value: str, times: int = 1) -> dict:
    return {"hex": value} if times == 1 else {"hex": value, "times": times}


SPELLING = re.compile(rb"(?P<run>(?s:(.)\2{15,}))|(?P<word>[ -~]{6,})|(?P<rest>(?s:(?!(.)\5{15}|[ -~]{6}).)+)")


def _spelled(data: bytes) -> tuple[dict, ...]:
    """data as the parts of a media_type vector: long runs of one byte, words of ASCII as text, the rest in hex."""
    parts = []
    for part in SPELLING.finditer(data):
        if part["run"]:
            parts.append(_hex(part["run"][:1].hex(), len(part["run"])))
        elif part["word"]:
            parts.append(_text(part["word"].decode("ascii")))
        else:
            parts.append(_hex(part["rest"].hex()))
    return tuple(parts)


def _zip_file(members: Mapping[str, str], extra: bytes = b"") -> bytes:
    """A ZIP of members, stored as they are, whose bytes depend on nothing but them. extra goes with each of them."""
    held = io.BytesIO()
    with zipfile.ZipFile(held, "w", zipfile.ZIP_STORED) as archive:
        for name, content in members.items():
            entry = zipfile.ZipInfo(name, (2026, 3, 2, 0, 0, 0))
            entry.filename = name  # ZipInfo made a slash of a backslash on Windows
            entry.create_system = 3
            entry.extra = extra
            archive.writestr(entry, content)
    return held.getvalue()


def _zip(members: Mapping[str, str], extra: bytes = b"") -> tuple[dict, ...]:
    return _spelled(_zip_file(members, extra))


def _written_over(data: bytes, after: bytes, *changes: tuple[int, bytes]) -> bytes:
    """data with each change written so many bytes from where after begins."""
    changed = bytearray(data)
    for at, new in changes:
        start = data.index(after) + at
        changed[start : start + len(new)] = new
    return bytes(changed)


LISTED = b"PK\x01\x02"
"""How a member begins in the list at the end of a ZIP."""


def _unicode_name(listed: str, name: str) -> bytes:
    """The extra field that gives a member another name than the one it is listed under."""
    said = struct.pack("<BL", 1, zlib.crc32(listed.encode())) + name.encode()
    return struct.pack("<HH", 0x7075, len(said)) + said


def _zip_64(members: Mapping[str, str]) -> bytes:
    """The same ZIP with the end record of a large one, to which the usual record leaves what it says of the list."""
    usual = _zip_file(members)
    count, size, at = struct.unpack("<HLL", usual[-12:-2])
    end = struct.pack("<4sQHHLLQQQQ", b"PK\x06\x06", 44, 45, 45, 0, 0, count, count, size, at)
    locator = struct.pack("<4sLQL", b"PK\x06\x07", 0, len(usual) - 22, 1)
    return usual[:-22] + end + locator + b"PK\x05\x06" + bytes(4) + b"\xff" * 12 + bytes(2)


def _compound_file(*streams: str, **storages: tuple[str, ...]) -> bytes:
    """An OLE compound file with these streams under its root, and these storages with their streams."""
    tree = {stream: b"" for stream in streams} | {storage: {stream: b"" for stream in within} for storage, within in storages.items()}
    with tempfile.TemporaryDirectory() as directory:
        return cfb_writer.write(Path(directory) / "file", tree).read_bytes()


def _compound(*streams: str, **storages: tuple[str, ...]) -> tuple[dict, ...]:
    return _spelled(_compound_file(*streams, **storages))


def _with_a_list_of_tables(tables: int, after: int, sectors: int = 1) -> bytes:
    """A .doc that says it has so many allocation tables, and one more sector to list those past the 109 of the header. after is what
    that sector says comes after it, of as many sectors as the header says there are."""
    usual = _compound_file("WordDocument")
    lists = struct.pack("<LL", len(usual) // 512 - 1, sectors)
    return _written_over(usual, cfb_writer.MAGIC, (44, struct.pack("<L", tables)), (68, lists)) + b"\xff" * 508 + struct.pack("<L", after)


CONTENT_TYPES = "[Content_Types].xml"
BRANDS = {".mp4": "isom", ".m4a": "M4A ", ".mov": "qt  "}
"""The brand a file of each name usually has."""

MEDIA_TYPE: dict[str, File] = {
    "pdf": File("The bytes say a PDF.", (_text("%PDF-1.7\n"),), "강의 3주차.pdf", "application/pdf"),
    "pdf_named_txt": File("The bytes outrank the name and the declared type.", (_text("%PDF-1.7\n"),), "3주차.txt", "text/plain"),
    "pdf_after_other_bytes": File("A PDF header within the first 1024 bytes, after bytes that are no text.", (_hex("00", 1019), _text("%PDF-1.7\n")), "scan.pdf"),
    "pdf_header_too_far_in": File("A PDF header that starts at byte 1020 does not end within the first 1024.", (_hex("00", 1020), _text("%PDF-1.7\n")), "scan.pdf"),
    "text_about_pdf": File("Text that mentions a PDF header is text.", (_text("PDF 파일은 %PDF-1.7로 시작합니다.\n"),), "노트.txt"),
    "png": File("The eight bytes every PNG starts with.", (_hex("89504e470d0a1a0a"),), "캡처.png", "image/png"),
    "jpeg": File("Neither a name nor a declared type is needed.", (_hex("ffd8ffe0"),)),
    "jpeg_of_a_camera": File("The fourth byte is E1 where a camera wrote it, and any other elsewhere.", (_hex("ffd8ffe1"),), "IMG_0002.jpg"),
    "jpeg_named_jpeg": File("Three bytes say a JPEG.", (_hex("ffd8ffdb"),), "칠판.jpeg", "image/jpeg"),
    "webp": File("A RIFF file that says WEBP.", (_text("RIFF"), _hex("00000000"), _text("WEBPVP8 ")), "사진.webp"),
    "wav": File("A RIFF file that says WAVE.", (_text("RIFF"), _hex("00000000"), _text("WAVEfmt ")), "메모.wav"),
    "heic": File("An ISO media file whose brand is a picture's.", (_hex("00000018"), _text("ftypheic")), "IMG_0001.HEIC", "image/heic"),
    "mp4_declared": File("The declared type comes before the name.", (_hex("00000018"), _text("ftypisom")), "녹음.m4a", "video/mp4"),
    "recording_without_a_name": File("The declared type is enough.", (_hex("00000018"), _text("ftypmp42")), None, "audio/mp4"),
    "iso_media_without_a_name": File("With nothing to tell video from audio it stays an ISO media file.", (_hex("00000018"), _text("ftypmp42"))),
    "mp3_with_a_tag": File("An ID3 tag comes before the sound.", (_text("ID3"), _hex("04")), "강의.mp3"),
    "mp3_frame": File("The sync bits of an MPEG audio frame.", (_hex("fffb9064"),), "강의.mp3"),
    "mp3_of_another_layer": File("The first eleven bits say MPEG audio, whatever its version and layer.", (_hex("fff39064"),), "강의.mp3"),
    "aac_with_a_checksum": File("Raw AAC of MPEG-2 with a CRC; the first twelve bits and the layer 00 count.", (_hex("fff85080"),), "강의.aac"),
    "aac": File("The sync bits of raw AAC, which no MPEG audio frame has.", (_hex("fff15080"),), "강의.aac"),
    "docx": File("A ZIP with the parts of a Word document.", _zip({CONTENT_TYPES: "<Types/>", "word/document.xml": "<w:document/>"}), "보고서.docx"),
    "pptx": File("A ZIP with the parts of a PowerPoint presentation.", _zip({CONTENT_TYPES: "", "ppt/presentation.xml": ""}), "3주차.pptx"),
    "xlsx": File("A ZIP with the parts of an Excel workbook.", _zip({CONTENT_TYPES: "", "xl/workbook.xml": ""}), "성적.xlsx"),
    "hwpx": File("A ZIP whose mimetype member says HWPX, blanks around it aside.", _zip({"mimetype": "application/hwp+zip\n", "Contents/section0.xml": ""}), "공지.hwpx"),
    "zip": File("A ZIP of anything else.", _zip({"src/main.py": ""}), "과제.zip"),
    "zip_without_a_member": File("An empty ZIP is its end record alone.", (_hex("504b0506"), _hex("00", 18)), "과제.zip"),
    "zip_with_a_long_mimetype": File("A mimetype member of more than 256 bytes is not read.", _zip({"mimetype": "application/hwp+zip" + " " * 300}), "공지.hwpx"),
    "zip_cut_short": File("One that cannot be read is refused.", (_hex("504b0304"), _hex("00", 26)), "과제.zip"),
    "zip_named_docx": File("A ZIP without the parts of a Word document is a ZIP.", _zip({"word/document.xml": ""}), "보고서.docx"),
    "zip_with_a_path_that_leaves_it": File("An archive with a member that would be written outside it is refused, and the file has no detected_mime.", _zip({"../main.py": ""}), "과제.zip"),
    "zip_with_a_drive": File("A path that begins with a drive leaves the archive too.", _zip({"C:main.py": ""}), "과제.zip"),
    "zip_with_a_link": File("A member that is a link is refused.", _spelled(_written_over(_zip_file({"main.py": ""}), LISTED, (38, struct.pack("<L", 0o120777 << 16)))), "과제.zip"),
    "zip_with_a_password": File("An encrypted member is refused.", _spelled(_written_over(_zip_file({"main.py": ""}), LISTED, (8, b"\1"))), "과제.zip"),
    "zip_with_a_name_twice": File("Two members a person sees under one name are refused: a backslash parts folders as a slash does.", _zip({"src/main.py": "", "src\\main.py": ""}), "과제.zip"),
    "zip_with_a_member_without_a_name": File("A member without a name is refused.", _spelled(_zip_file({"x": ""}).replace(b"x", b"\0")), "과제.zip"),
    "zip_of_a_later_version": File(
        "A member that needs a later version of ZIP than 6.3 cannot be read.", _spelled(_written_over(_zip_file({"main.py": ""}), LISTED, (6, b"\x40"))), "과제.zip",
    ),
    "zip_with_a_damaged_extra_field": File(
        "An extra field that says to be longer than it is cannot be read.", _spelled(_written_over(_zip_file({"main.py": ""}, b"\x55\x54\1\0\0"), LISTED, (55, b"\2"))), "과제.zip",
    ),
    "zip_with_a_name_in_an_extra_field": File(
        "The name in the Unicode field of a member takes the place of the one it is listed under.", _zip({"a": ""}, _unicode_name("a", "../main.py")), "과제.zip",
    ),
    "hwpx_that_says_to_inflate_without_end": File(
        "A mimetype member that would inflate more than 200 times is not read, and the file is refused.",
        _spelled(_written_over(_zip_file({"mimetype": "application/hwp+zip"}), LISTED, (20, struct.pack("<LL", 1, 250)))), "공지.hwpx",
    ),
    "hwpx_with_a_damaged_mimetype": File(
        "A mimetype member that does not agree with its CRC says nothing.", _spelled(_written_over(_zip_file({"mimetype": "application/hwp+zip"}), LISTED, (16, bytes(4)))), "공지.hwpx",
    ),
    "hwpx_after_other_bytes": File(
        "Where a member begins is counted from where the archive does, which is after four other bytes here.", _spelled(b"PK\3\4" + _zip_file({"mimetype": "application/hwp+zip"})), "공지.hwpx",
    ),
    "hwpx_with_a_mimetype_longer_than_the_file": File(
        "A member that would end past where the next begins says nothing, however long it says to be.",
        _spelled(_written_over(_zip_file({"mimetype": "application/hwp+zip"}, struct.pack("<HHQ", 1, 8, 2**63 - 1)), LISTED, (20, b"\xff" * 4))), "공지.hwpx",
    ),
    "zip_with_a_name_in_cp949": File(
        "A name without the UTF-8 flag may be in CP949, as Windows in Korean writes it.",
        _spelled(_zip_file({"name.txt": ""}).replace(b"name", "강의".encode("cp949"))), "과제.zip",
    ),
    "hwpx_whose_mimetype_has_its_sizes_in_a_large_field": File(
        "Sizes and a place the list has no room for are in an extra field (ZIP64), also when they are small.",
        _spelled(_written_over(_zip_file({"mimetype": "application/hwp+zip"}, struct.pack("<HHQQQ", 1, 24, 19, 19, 0)), LISTED, (20, b"\xff" * 8), (42, b"\xff" * 4))),
        "공지.hwpx",
    ),
    "zip_with_a_large_field_too_short": File(
        "Such a field has to hold every number the list leaves to it.",
        _spelled(_written_over(_zip_file({"mimetype": "application/hwp+zip"}, struct.pack("<HHQ", 1, 8, 19)), LISTED, (20, b"\xff" * 8))), "공지.hwpx",
    ),
    "zip_64_on_a_second_disk": File(
        "An archive in several parts is refused.", _spelled(_written_over(_zip_64({"mimetype": "application/hwp+zip"}), b"PK\x06\x07", (4, b"\1"))), "공지.hwpx",
    ),
    "hwpx_with_the_end_of_a_large_zip": File("The end record of a ZIP past 4 GiB (ZIP64) is read too.", _spelled(_zip_64({"mimetype": "application/hwp+zip"})), "공지.hwpx"),
    "hwp": File(
        "An OLE compound file with a FileHeader entry in its root, among the others Hangul writes.",
        _compound("DocInfo", "PrvText", "PrvImage", "FileHeader", BodyText=("Section0",), DocOptions=("_LinkDoc",)), "공지.hwp",
    ),
    "doc": File("The names of root entries are compared whatever their case.", _compound("WORDDOCUMENT"), "보고서.doc"),
    "ppt": File("An OLE compound file with a PowerPoint Document entry in its root.", _compound("PowerPoint Document"), "3주차.ppt"),
    "xls": File("An OLE compound file with a Workbook entry in its root.", _compound("Workbook"), "성적.xls"),
    "xls_with_a_word_document_in_it": File("Only the entries of the root count, not those of a document inside.", _compound("Workbook", MBD0001=("WordDocument",)), "성적.xls"),
    "xls_of_an_old_excel": File("Excel 95 named the entry Book.", _compound("Book"), "성적.xls"),
    "compound_file_of_something_else": File("An OLE compound file with none of the root entries the owner knows.", _compound("__substg1.0_0037001F"), "메일.msg"),
    "docx_with_a_password": File("An encrypted Office file is refused.", _compound("EncryptedPackage"), "보고서.docx"),
    "docx_with_a_password_and_more": File("The encrypted package is looked for before any other entry.", _compound("EncryptedPackage", "WordDocument"), "보고서.docx"),
    "docx_with_rights": File("The other entry an encrypted Office file is known by.", _compound("\x06DataSpaces"), "보고서.docx"),
    "compound_file_cut_short": File("One that cannot be read is refused.", (_hex("d0cf11e0a1b11ae1"), _hex("00", 600)), "공지.hwp"),
    "doc_whose_entry_names_itself": File(
        "An entry that says to stand left of itself is read once.", _spelled(_written_over(_compound_file("WordDocument"), "WordDocument".encode("utf-16-le"), (68, struct.pack("<L", 1)))), "보고서.doc",
    ),
    "doc_with_a_list_of_tables_it_does_not_need": File(
        "The header counts a sector that lists allocation tables where they all fit in the header: it cannot be read.",
        _spelled(_written_over(_compound_file("WordDocument"), cfb_writer.MAGIC, (72, b"\1"))), "보고서.doc",
    ),
    "doc_with_a_second_table_past_the_end": File(
        "Every allocation table the header lists has to be in the file, also one the file is too short to need.",
        _spelled(_written_over(_compound_file("WordDocument"), cfb_writer.MAGIC, (80, struct.pack("<L", 0xFF00FFFF)))), "보고서.doc",
    ),
    "doc_with_sectors_of_four_bytes": File(
        "A sector of four bytes that lists allocation tables has room for the next such sector alone: it cannot be read.",
        _spelled(_written_over(_compound_file("WordDocument"), cfb_writer.MAGIC, (30, b"\2\0"), (68, bytes(4)), (72, b"\1"))[:512]), "보고서.doc",
    ),
    "doc_with_a_list_of_tables": File(
        "The allocation tables that do not fit in the header are listed in sectors of their own.", _spelled(_with_a_list_of_tables(110, 0xFFFFFFFE)), "보고서.doc",
    ),
    "doc_with_a_list_of_tables_that_does_not_add_up": File(
        "One such sector lists 127 tables, so 237 of them need two.", _spelled(_with_a_list_of_tables(237, 0xFFFFFFFE)), "보고서.doc",
    ),
    "doc_with_a_list_of_tables_without_an_end": File(
        "After the last such sector there is none.", _spelled(_with_a_list_of_tables(110, 0)), "보고서.doc",
    ),
    "doc_with_a_list_of_tables_that_goes_on_past_the_end": File(
        "The next such sector has to be in the file.", _spelled(_with_a_list_of_tables(237, 0xFF000000, sectors=2)), "보고서.doc",
    ),
    "doc_with_small_sectors_as_large_as_any": File(
        "The size of a small sector is never used, but past 2^14284 bytes the file cannot be read.",
        _spelled(_written_over(_compound_file("WordDocument"), cfb_writer.MAGIC, (32, struct.pack("<H", 14284)))), "보고서.doc",
    ),
    "doc_with_small_sectors_too_large": File(
        "One power of two more is refused.", _spelled(_written_over(_compound_file("WordDocument"), cfb_writer.MAGIC, (32, struct.pack("<H", 14285)))), "보고서.doc",
    ),
    "compound_file_with_an_entry_of_no_kind": File(
        "An entry of the root that is neither a stream nor a storage does not count.",
        _spelled(_written_over(_compound_file("WordDocument"), "WordDocument".encode("utf-16-le"), (66, b"\3"))), "보고서.doc",
    ),
    "text": File("Bytes without a signature that decode as UTF-8 and hold no NUL.", (_text("강의실이 바뀜\n"),), "메모.txt", "text/plain"),
    "text_in_cp949": File("Text that is no UTF-8 is read as CP949, which has letters EUC-KR has not (한글 문서 똠).", (_hex("c7d1b1db20b9aebcad208c63"),), "메모.txt"),
    "text_no_cp949_has": File("A2E8 is a place CP949 leaves empty, so these bytes are no text.", (_text("a"), _hex("a2e8")), "메모.txt"),
    "text_in_utf_8_written_too_long": File("E08080 spells NUL in three bytes, which UTF-8 does not allow.", (_text("a"), _hex("e08080")), "메모.txt"),
    "pdf_after_a_mark_with_half_a_pair": File("Half of a surrogate pair is no letter of UTF-16, so the rest is no text.", (_hex("fffe"), _text("%PDF-1"), _hex("00d86100")), "강의.pdf"),
    "text_in_utf_16": File("UTF-16 is known by its byte order mark alone (본문).", (_hex("fffef8bc38bb"),), "메모.txt"),
    "text_in_utf_16_big_endian": File("The other byte order mark of UTF-16 (본문).", (_hex("feffbcf8bb38"),), "메모.txt"),
    "text_after_a_mark_with_a_nul": File("After a byte order mark nothing else is asked, not even whether there is a NUL.", (_hex("efbbbf"), _text("가"), _hex("00")), "메모.txt"),
    "pdf_after_a_mark": File("A PDF header right after a byte order mark is a PDF when the rest is no text.", (_hex("efbbbf"), _text("%PDF-1.7\n"), _hex("e2e3cfd3")), "강의.pdf"),
    "text_about_pdf_after_a_mark": File("The same header is text when the rest is.", (_hex("efbbbf"), _text("%PDF-1.7로 시작합니다.\n")), "노트.txt"),
    "text_with_a_nul_past_the_sample": File("The NUL comes after the 64 KiB that are read.", (_text("a", 65536), _hex("00")), "메모.txt"),
    "text_in_utf_16_without_a_mark": File("UTF-16 without a byte order mark is not guessed.", (_hex("f8bc38bb2000"),), "메모.txt"),
    "text_cut_inside_a_letter": File("The first 64 KiB are read; a letter they end inside does not make it other than text.", (_text("가", 30000),), "메모.txt"),
    "empty": File("A file without a byte is text.", (), "메모.txt"),
    "markdown": File("Text is told apart by its name.", (_text("# 트리\n"),), "정리.MD"),
    "markdown_declared_as_text": File("The declared type says no more than the bytes do, so the name does.", (_text("# 트리\n"),), "정리.md", "text/plain"),
    "markdown_declared_as_unknown": File("A declared type that is no family of the bytes' is passed over.", (_text("# 트리\n"),), "정리.md", "application/octet-stream"),
    "name_that_is_only_an_extension": File("A name with nothing before its last dot has no extension.", (_text("# 트리\n"),), ".md"),
    "name_with_folders": File("Only the last part of a path is the name, and this one is .md alone.", (_text("# 트리\n"),), "과제/.md"),
    "name_with_windows_folders": File("A backslash parts folders too.", (_text("# 트리\n"),), "과제\\.md"),
    "csv_declared_as_excel": File("Windows declares a .csv file as the program it opens with.", (_text("a,b\n"),), "성적.csv", "application/vnd.ms-excel"),
    "riff_of_something_else": File("A RIFF file that says neither WEBP nor WAVE.", (_text("RIFF"), _hex("00000000"), _text("AVI LIST")), "영상.avi"),
    "unknown": File("A NUL and no signature.", (_hex("00010200"),), "data.bin"),
    **{
        f"heic_brand_{brand.decode('ascii')}": File("Each of these brands is a picture's.", (_hex("00000018"), _text(f"ftyp{brand.decode('ascii')}")), "IMG_0001.heif")
        for brand in sorted(sniff.HEIF_BRANDS - {b"heic"})
    },
    **{
        f"named{extension.replace('.', '_')}": File(f"A text file whose name ends in {extension}.", (_text("a\n"),), f"3주차{extension}")
        for each in formats.FORMATS if each.family == formats.TEXT
        for extension in each.extensions
    },
    **{
        f"named{extension.replace('.', '_')}": File(
            f"An ISO media file of the brand {BRANDS[extension]!r} whose name ends in {extension}.", (_hex("00000018"), _text(f"ftyp{BRANDS[extension]}")), f"3주차{extension}"
        )
        for each in formats.FORMATS if each.family == formats.ISO_MEDIA
        for extension in each.extensions
    },
}

CANONICAL_JSON: dict[str, Json] = {
    "members_in_order": Json("Members by code point, no blanks; a list keeps its order.", text='{ "b": [2, 1], "a": {"z": null, "Z": true}, "가": false }'),
    "members_beyond_the_bmp": Json("Code points, not UTF-16 units: U+FF5E comes before U+1F600, whose first unit is D83D.", text='{"😀": 1, "～": 2}'),
    "strings": Json(
        "Quotes, backslashes and the control characters below U+0020 are escaped, the five short ones short and the others in lower case; / and every other character stand as they are.",
        text=r'"\" \\ \/ \b\f\n\r\t \u0000\u001F \u007F \u2028 \uAC15 \uD83D\uDE00"',
    ),
    "letters_are_not_composed": Json("NFC and NFD of one letter stay two strings.", text=r'["\u00e9", "e\u0301"]'),
    "whole_numbers": Json("A number by its value; whole ones are exact past 2^53.", text="[0, -0, -0.0, 1, 1.0, 10e1, 9007199254740993, -9223372036854775808]"),
    "fractions": Json("The shortest digits that give the double back.", text="[0.1, 0.10, -1.50, 0.30000000000000004, 1e-7, 0.1000000000000000055]"),
    "digits_that_are_not_the_nearest": Json(
        "Of the shortest digits that give the double back, the nearest: here rounding it to so many digits gives another double.",
        text="[5.684341886080802e-14, 6.310887241768095e-30, 7.854549544476363e-90]",
    ),
    "large_and_small_numbers": Json("Plain up to 20 places from the point, and with an exponent past them.", text="[1e20, 1e21, 1.5e300, 1e-20, 1e-21, 100000000000000000000, 1000000000000000000000, 2e23]"),
    "empty": Json("An object, a list and a string with nothing in them.", text='[{}, [], ""]'),
    "absent_is_not_null": Json("A null member stays.", text='{"title": null}'),
}
