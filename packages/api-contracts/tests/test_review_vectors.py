"""The locator_text and inbox vectors (#64 decision 6), the agenda and reminder vectors (#117 decision 2) and the cards
vectors (#236 decision 4): well-formed, contract-valid inputs. The Hub's tests run its implementation, the Python reference, over the same files."""

import json

import pytest

from campuslife_contracts import Contract, bundled_contract, contract_root
from campuslife_contracts.fixtures import layout_problems
from campuslife_contracts.review_vectors import (
    cards_vector_problems,
    discover_cards_vectors,
    discover_done_vectors,
    discover_entries_vectors,
    discover_inbox_vectors,
    discover_late_vectors,
    discover_locator_text_vectors,
    discover_moved_vectors,
    done_vector_problems,
    entries_vector_problems,
    inbox_vector_problems,
    late_vector_problems,
    locator_text_vector_problems,
    moved_vector_problems,
)

from conftest import write_schema

LOCATOR_TEXT = discover_locator_text_vectors(contract_root())
INBOX = discover_inbox_vectors(contract_root())


@pytest.mark.parametrize("vector", LOCATOR_TEXT, ids=[f"locator_text/{v.name}" for v in LOCATOR_TEXT])
def test_locator_text_vector(vector):
    assert locator_text_vector_problems(vector, bundled_contract()) == []


@pytest.mark.parametrize("vector", INBOX, ids=[f"inbox/{v.name}" for v in INBOX])
def test_inbox_vector(vector):
    assert inbox_vector_problems(vector, bundled_contract()) == []


def test_the_locator_text_vectors_cover_every_known_kind_and_the_unknown():
    kinds = {json.loads(vector.path.read_text(encoding="utf-8"))["locator"]["kind"] for vector in LOCATOR_TEXT}
    assert kinds == {
        "pdf_page", "slide", "doc_path", "sheet_range", "media_time", "image_region", "web_snapshot", "line_range",
        "archive_member", "document", "annotation", "hologram",
    }
    assert {vector.name for vector in LOCATOR_TEXT} >= {
        "media_time_within_one_second", "media_time_past_99_hours", "doc_path_before_first_heading",
        "sheet_range_of_a_delimited_file", "a_later_version_of_a_known_kind", "unknown_kind_without_a_blob",
        "doc_path_largest_block_index", "doc_path_precomposed_heading",
    }


def test_the_inbox_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in INBOX} >= {
        "empty", "open_suggestions_last_written_first", "decided_and_superseded_suggestions_leave",
        "an_unknown_action_stays_open", "captures_last_taken_in_first", "a_relation_to_the_capture_classifies_it",
        "a_relation_from_the_capture_classifies_it", "a_relation_at_an_attachment_classifies_its_capture",
        "a_relation_between_blobs_classifies_the_capture", "captures_sharing_a_blob_both_leave",
        "a_capture_without_attachments_is_judged_by_its_own_anchor",
    }


SHA = "11" * 32
CAPTURE = "00000000-0000-4000-8000-000000000011"
SUGGESTION = "00000000-0000-4000-8000-000000000051"


def vector_at(tmp_path, directory, value, discover):
    path = tmp_path / "fixtures" / directory / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover(tmp_path)
    return vector


GOOD_LOCATOR = {"locator": {"v": 1, "kind": "pdf_page", "blob": SHA, "page": 2}, "text": "p.2"}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD_LOCATOR, None),
        ({"locator": GOOD_LOCATOR["locator"]}, "members must be exactly locator, text"),
        ({**GOOD_LOCATOR, "locator": {"v": 1, "kind": "pdf_page", "blob": SHA}}, "locator is not a Locator: /page required"),
        ({**GOOD_LOCATOR, "text": ""}, "text must be a non-empty string"),
        ({**GOOD_LOCATOR, "text": None}, "text must be a non-empty string"),
        ({**GOOD_LOCATOR, "note": "x"}, "members must be exactly locator, text"),
        ([GOOD_LOCATOR], "a vector is a JSON object"),
    ],
    ids=["passes", "missing-member", "not-a-locator", "empty-text", "no-text", "extra-member", "not-an-object"],
)
def test_a_malformed_locator_text_vector_has_a_problem(tmp_path, value, problem):
    vector = vector_at(tmp_path, "locator_text", value, discover_locator_text_vectors)
    assert locator_text_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])


def capture_row(rev=1, identifier=CAPTURE):
    data = {"id": identifier, "device_id": "00000000-0000-4000-8000-00000000000d", "created_at": "2026-03-02T00:30:00.000Z",
            "origin": {"type": "manual"}}
    return {"entity": "capture", "id": identifier, "rev": rev, "data": data}


def suggestion_row(rev=2):
    data = {"id": SUGGESTION, "source_artifact_id": "00000000-0000-4000-8000-00000000000a", "action": "create_item",
            "proposed": {"kind": "task", "title": "과제", "fields": {"progress": "inbox"}}, "evidence": [],
            "fingerprint": SHA, "state": "open"}
    return {"entity": "suggestion", "id": SUGGESTION, "rev": rev, "data": data}


GOOD_INBOX = {"rows": [capture_row(), suggestion_row()], "suggestions": [SUGGESTION], "captures": [CAPTURE]}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD_INBOX, None),
        ({key: value for key, value in GOOD_INBOX.items() if key != "captures"},
         "members must be exactly captures, rows, suggestions"),
        ({**GOOD_INBOX, "note": "x"}, "members must be exactly captures, rows, suggestions"),
        ([GOOD_INBOX], "a vector is a JSON object"),
        ({**GOOD_INBOX, "rows": {}}, "rows must be a list"),
        ({**GOOD_INBOX, "rows": [{**capture_row(), "deleted": False}]}, "rows 0: members must be exactly data, entity, id, rev"),
        ({**GOOD_INBOX, "rows": [{**capture_row(), "entity": "device"}]}, "rows 0: entity device is not one an Inbox reads beside"),
        ({**GOOD_INBOX, "rows": [{**capture_row(), "rev": -1}]}, "rows 0: rev must be a non-negative integer"),
        ({**GOOD_INBOX, "rows": [{**capture_row(), "rev": True}]}, "rows 0: rev must be a non-negative integer"),
        ({**GOOD_INBOX, "rows": [{**capture_row(), "id": SUGGESTION}]}, "rows 0: id is not its data's id"),
        ({**GOOD_INBOX, "rows": [{**capture_row(), "data": {"id": CAPTURE}}]},
         "rows 0: data is not a capture: /created_at required, /device_id required, /origin required"),
        ({**GOOD_INBOX, "rows": [capture_row(), capture_row(rev=2)]}, "rows 1 repeats capture " + CAPTURE),
        ({**GOOD_INBOX, "rows": [capture_row(), suggestion_row(rev=1)]}, "rows 1 repeats rev 1"),
        ({**GOOD_INBOX, "suggestions": [CAPTURE]}, f"suggestions names {CAPTURE}, not a suggestion row"),
        ({**GOOD_INBOX, "captures": [CAPTURE, CAPTURE]}, "captures repeats " + CAPTURE),
        ({**GOOD_INBOX, "captures": "all"}, "captures must be a list"),
    ],
    ids=["passes", "missing-member", "extra-member", "not-an-object", "rows-not-a-list", "extra-row-member", "unknown-entity", "negative-rev", "boolean-rev",
         "id-not-the-data-id", "invalid-data", "repeated-row", "repeated-rev", "not-a-suggestion", "repeated-id",
         "ids-not-a-list"],
)
def test_a_malformed_inbox_vector_has_a_problem(tmp_path, value, problem):
    vector = vector_at(tmp_path, "inbox", value, discover_inbox_vectors)
    assert inbox_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])


@pytest.mark.parametrize(
    ("directory", "discover", "problems"),
    [("locator_text", discover_locator_text_vectors, locator_text_vector_problems),
     ("inbox", discover_inbox_vectors, inbox_vector_problems)],
    ids=["locator_text", "inbox"],
)
def test_a_vector_that_is_not_strict_json_has_a_problem(tmp_path, directory, discover, problems):
    """A repeated member is one each language may read differently (HARNESS "JSON 형식")."""
    path = tmp_path / "fixtures" / directory / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text('{"text": "p.2", "text": "p.3"}', encoding="utf-8")
    (vector,) = discover(tmp_path)

    assert problems(vector, bundled_contract()) == ["not strict JSON: duplicate member 'text'"]


def test_review_vectors_sit_directly_under_their_directories(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in ("locator_text/deeper/case.json", "locator_text/notes.txt", "inbox/deeper/case.json"):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/inbox/deeper: vectors sit directly under inbox",
        "fixtures/locator_text/deeper: vectors sit directly under locator_text",
        "fixtures/locator_text/notes.txt: not a .json file",
    ]


ENTRIES = discover_entries_vectors(contract_root())
LATE = discover_late_vectors(contract_root())
MOVED = discover_moved_vectors(contract_root())


@pytest.mark.parametrize("vector", ENTRIES, ids=[f"agenda/entries/{v.name}" for v in ENTRIES])
def test_agenda_entries_vector(vector):
    assert entries_vector_problems(vector, bundled_contract()) == []


@pytest.mark.parametrize("vector", LATE, ids=[f"reminders/late/{v.name}" for v in LATE])
def test_late_reminders_vector(vector):
    assert late_vector_problems(vector, bundled_contract()) == []


@pytest.mark.parametrize("vector", MOVED, ids=[f"reminders/moved/{v.name}" for v in MOVED])
def test_moved_reminders_vector(vector):
    assert moved_vector_problems(vector, bundled_contract()) == []


def test_the_agenda_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in ENTRIES} >= {
        "an_instant_before_midnight_in_seoul", "midnight_in_seoul_is_the_next_day", "a_local_date_on_its_own_date_whatever_its_zone",
        "a_time_ending_at_midnight_ends_the_day_before", "an_all_day_event_over_days", "the_ends_of_the_window",
        "the_roles_of_each_date", "the_trash_and_the_undated_are_not_entries", "the_order_of_a_day",
    }


def test_the_reminder_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in LATE} >= {
        "after_a_due_instant", "at_the_due_instant_is_not_late", "an_all_day_due_date_from_midnight_after_it",
        "no_due_date", "in_their_own_order",
    }
    assert {vector.name for vector in MOVED} >= {
        "by_the_length_of_an_instant_move", "across_midnight_in_seoul", "by_the_days_of_an_all_day_move",
        "an_all_day_move_keeps_the_wall_clock_across_summer_time", "a_date_to_a_time_has_no_length",
        "out_of_the_years_of_an_instant", "in_their_own_order", "a_wall_time_summer_time_repeats_is_its_first",
        "two_reminders_the_move_makes_one_keep_the_first", "two_on_one_day_stay_two", "a_move_past_the_last_year",
    }


TASK_ID = "00000000-0000-4000-8000-000000000071"
DAY_MS = "2026-04-01T14:59:59.999Z"


def task_item(identifier=TASK_ID, **columns):
    return {"id": identifier, "kind": "task", "schema_version": 1, "title": "과제", "fields": {"progress": "planned"},
            "rev": 1, **columns}


def operation_vector_at(tmp_path, directory, operation, value, discover):
    path = tmp_path / "fixtures" / directory / operation / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover(tmp_path)
    return vector


GOOD_ENTRIES = {
    "items": [task_item(due_at=DAY_MS)],
    "window": {"first": "2026-04-01", "last": "2026-04-01"},
    "entries": [{"id": TASK_ID, "role": "due", "first": "2026-04-01", "last": None}],
}
ENTRY = GOOD_ENTRIES["entries"][0]


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD_ENTRIES, None),
        ({**GOOD_ENTRIES, "note": "x"}, "members must be exactly entries, items, window"),
        ([GOOD_ENTRIES], "a vector is a JSON object"),
        ({**GOOD_ENTRIES, "items": {}}, "items must be a list"),
        ({**GOOD_ENTRIES, "items": [{**task_item(), "fields": {}}]}, "items 0: not an Item: /fields/progress required"),
        ({**GOOD_ENTRIES, "items": [{**task_item(), "kind": "course", "fields": {}}]},
         "items 0: a course's classes are the time_rule vectors', not these"),
        ({**GOOD_ENTRIES, "items": [task_item(), task_item()]}, f"items 1 repeats {TASK_ID}"),
        ({**GOOD_ENTRIES, "window": {"first": "2026-04-01"}}, "window members must be exactly first, last"),
        ({**GOOD_ENTRIES, "window": {"first": "2026-04-31", "last": "2026-05-01"}}, "window first must be a date YYYY-MM-DD"),
        ({**GOOD_ENTRIES, "window": {"first": "2026-04-02", "last": "2026-04-01"}}, "window must not end before it starts"),
        ({**GOOD_ENTRIES, "entries": "all"}, "entries must be a list"),
        ({**GOOD_ENTRIES, "entries": [{**ENTRY, "start": "x"}]}, "entries 0: members must be exactly first, id, last, role"),
        ({**GOOD_ENTRIES, "entries": [{**ENTRY, "id": CAPTURE}]}, f"entries 0: id {CAPTURE} is not one of the items"),
        ({**GOOD_ENTRIES, "entries": [{**ENTRY, "role": "class"}]}, "entries 0: role must be one of due, happens, opens, session"),
        ({**GOOD_ENTRIES, "entries": [{**ENTRY, "first": "2026-4-1"}]}, "entries 0: first must be a date YYYY-MM-DD"),
        ({**GOOD_ENTRIES, "entries": [{**ENTRY, "last": "2026-03-31"}]}, "entries 0: last must be null or a date YYYY-MM-DD on or after first"),
        ({**GOOD_ENTRIES, "entries": [ENTRY, ENTRY]}, f"entries 1 repeats the due of {TASK_ID}"),
    ],
    ids=["passes", "extra-member", "not-an-object", "items-not-a-list", "not-an-item", "a-course", "repeated-item",
         "window-members", "window-not-a-date", "window-backwards", "entries-not-a-list", "entry-members", "unknown-id",
         "unknown-role", "first-not-a-date", "last-before-first", "repeated-entry"],
)
def test_a_malformed_agenda_vector_has_a_problem(tmp_path, value, problem):
    vector = operation_vector_at(tmp_path, "agenda", "entries", value, discover_entries_vectors)
    assert entries_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])


LATER = "2026-04-01T15:00:00.000Z"
GOOD_LATE = {"due_at": DAY_MS, "reminders": [LATER, "2026-04-01T09:00:00.000Z"], "late": [LATER]}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD_LATE, None),
        ({**GOOD_LATE, "due_at": None, "late": []}, None),
        ({**GOOD_LATE, "due_at": {"date": "2026-04-01", "tz": "Asia/Seoul"}}, None),
        ({key: value for key, value in GOOD_LATE.items() if key != "late"}, "members must be exactly due_at, late, reminders"),
        ({**GOOD_LATE, "due_at": "2026-04-01T14:59:59Z"}, "due_at must be null or a date value: pattern"),
        ({**GOOD_LATE, "due_at": {"date": "2026-04-01"}}, "due_at must be null or a date value: /tz required"),
        ({**GOOD_LATE, "reminders": [LATER, LATER]}, "reminders are not reminders: uniqueItems"),
        ({**GOOD_LATE, "late": "all"}, "late must be a list of the reminders in their order"),
        ({**GOOD_LATE, "late": ["2026-04-02T00:00:00.000Z"]}, "late must be a list of the reminders in their order"),
        ({**GOOD_LATE, "reminders": [LATER, "2026-04-02T00:00:00.000Z"], "late": ["2026-04-02T00:00:00.000Z", LATER]},
         "late must be a list of the reminders in their order"),
    ],
    ids=["passes", "no-due-date", "all-day", "missing-member", "due-not-an-instant", "due-not-a-local-date",
         "repeated-reminder", "late-not-a-list", "late-not-a-reminder", "late-out-of-order"],
)
def test_a_malformed_late_vector_has_a_problem(tmp_path, value, problem):
    vector = operation_vector_at(tmp_path, "reminders", "late", value, discover_late_vectors)
    assert late_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])


GOOD_MOVED = {"reminders": [DAY_MS], "from": DAY_MS, "to": LATER, "moved": ["2026-04-01T15:00:00.000Z"]}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD_MOVED, None),
        ({**GOOD_MOVED, "to": {"date": "2026-04-02", "tz": "Asia/Seoul"}, "moved": None}, None),
        ({**GOOD_MOVED, "extra": 1}, "members must be exactly from, moved, reminders, to"),
        ({**GOOD_MOVED, "from": None}, "from must be a date value: type"),
        ({**GOOD_MOVED, "to": "tomorrow"}, "to must be a date value: pattern"),
        ({**GOOD_MOVED, "reminders": "soon"}, "reminders are not reminders: type"),
        ({**GOOD_MOVED, "reminders": [DAY_MS, LATER], "moved": [LATER]}, None),
        ({**GOOD_MOVED, "moved": [LATER, LATER]}, "moved must be null or reminders, one to as many as reminders: uniqueItems"),
        ({**GOOD_MOVED, "moved": []}, "moved must be null or reminders, one to as many as reminders"),
        ({**GOOD_MOVED, "moved": [LATER, DAY_MS]}, "moved must be null or reminders, one to as many as reminders"),
    ],
    ids=["passes", "no-length", "extra-member", "from-null", "to-not-a-date-value", "reminders-not-reminders",
         "two-made-one", "moved-repeats", "moved-empty", "moved-longer"],
)
def test_a_malformed_moved_vector_has_a_problem(tmp_path, value, problem):
    vector = operation_vector_at(tmp_path, "reminders", "moved", value, discover_moved_vectors)
    assert moved_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])


def test_agenda_and_reminder_vectors_sit_in_their_operations(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in ("agenda/entries/deeper/case.json", "agenda/days/case.json", "reminders/case.json", "reminders/late/notes.txt"):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/agenda/days: not one of entries",
        "fixtures/agenda/entries/deeper: vectors sit directly under entries",
        "fixtures/reminders/case.json: not one of late, moved",
        "fixtures/reminders/late/notes.txt: not a .json file",
    ]


DONE = discover_done_vectors(contract_root())


def test_the_done_progress_is_one_vector():
    assert [vector.name for vector in DONE] == ["progress"]
    assert done_vector_problems(DONE[0], bundled_contract()) == []


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        ({"progress": ["cancelled", "completed"]}, None),
        ({"progress": ["completed", "cancelled"]}, "progress must be progress values, sorted and each once"),
        ({"progress": ["completed", "completed"]}, "progress must be progress values, sorted and each once"),
        ({"progress": ["done"]}, "progress must be progress values, sorted and each once"),
        ({"progress": []}, "progress must be progress values, sorted and each once"),
        ({"progress": "completed"}, "progress must be progress values, sorted and each once"),
        ({"states": []}, "members must be exactly progress"),
        ([], "a vector is a JSON object"),
    ],
    ids=["passes", "unsorted", "repeated", "not-a-progress", "empty", "not-a-list", "wrong-member", "not-an-object"],
)
def test_a_malformed_done_vector_has_a_problem(tmp_path, value, problem):
    vector = vector_at(tmp_path, "done", value, discover_done_vectors)
    assert done_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])


CARDS = discover_cards_vectors(contract_root())


@pytest.mark.parametrize("vector", CARDS, ids=[f"cards/{v.name}" for v in CARDS])
def test_cards_vector(vector):
    assert cards_vector_problems(vector, bundled_contract()) == []


def test_the_cards_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in CARDS} >= {
        "a_question_and_a_quiz", "no_course_no_evidence_and_no_explanation", "white_space_at_the_ends", "what_is_no_white_space_stays",
        "carriage_returns", "footnotes_are_taken_out", "footnotes_beside_combining_marks", "text_is_nfc", "long_text",
        "blocks_that_make_no_card", "choices_that_are_not_text", "two_blocks_of_one_question",
        "one_text_with_other_choices_or_another_answer", "an_edited_card_is_known_by_its_block",
        "a_card_without_its_block_is_known_by_what_it_asks_now", "a_card_in_the_trash_is_none", "a_card_of_another_note_is_none",
        "white_space_beside_footnotes", "questions_that_differ_only_in_case", "a_question_with_the_payload_of_a_quiz",
        "a_card_of_a_block_the_note_does_not_offer_is_none", "an_item_of_another_kind_is_none", "a_purged_note_keeps_its_cards_blocks",
    }


NOTE, BLOCK = "0f8fad5b-d9cb-469f-a165-70867728950e", "ab" * 32
CARD_DATA = {"kind": "flashcard", "title": "스택은?", "fields": {"forked_from_artifact": NOTE, "forked_from_block": BLOCK}}
CARD = {"id": CAPTURE, "schema_version": 1, "rev": 1, **CARD_DATA}
GOOD_CARDS = {
    "artifact_id": NOTE, "course_id": None, "blocks": [{"id": BLOCK, "block_type": "question", "text": "스택은?", "refs": []}],
    "cards": [CARD], "expected": {"data": {BLOCK: CARD_DATA}, "made": [BLOCK]},
}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD_CARDS, None),
        ({key: value for key, value in GOOD_CARDS.items() if key != "course_id"}, "members must be exactly artifact_id, blocks, cards, course_id, expected"),
        ({**GOOD_CARDS, "artifact_id": None}, "artifact_id is not an id: type"),
        ({**GOOD_CARDS, "course_id": "x"}, "course_id is not an id: pattern"),
        ({**GOOD_CARDS, "blocks": [{"id": BLOCK, "block_type": "question", "refs": []}]}, "blocks are not an Artifact body's: /blocks/0/text required"),
        ({**GOOD_CARDS, "cards": {}}, "cards must be a list"),
        ({**GOOD_CARDS, "cards": [CARD, CARD]}, f"cards: items 1 repeats {CAPTURE}"),
        ({**GOOD_CARDS, "expected": {"data": {}}}, "expected members must be exactly data, made"),
        ({**GOOD_CARDS, "expected": {"data": {BLOCK: {**CARD_DATA, "title": ""}}, "made": []}},
         f"expected data of {BLOCK} is not a create's: /data/title minLength"),
        ({**GOOD_CARDS, "expected": {"data": {"cd" * 32: CARD_DATA}, "made": []}}, "expected data must be of the blocks, each once"),
        ({**GOOD_CARDS, "expected": {"data": {BLOCK: CARD_DATA}, "made": [BLOCK, BLOCK]}},
         "made must name blocks that make a card, in the order of the blocks"),
    ],
    ids=["good", "a-member-missing", "no-note", "no-course-id", "no-text", "no-list", "a-card-twice", "made-missing", "no-create", "no-block", "made-twice"],
)
def test_a_malformed_cards_vector_has_a_problem(tmp_path, value, problem):
    vector = vector_at(tmp_path, "cards", value, discover_cards_vectors)
    assert cards_vector_problems(vector, bundled_contract()) == ([] if problem is None else [problem])
