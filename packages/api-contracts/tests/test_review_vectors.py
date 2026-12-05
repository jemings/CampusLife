"""The locator_text and inbox vectors (#64 decision 6): well-formed, contract-valid inputs. The Hub's tests run its
implementation, the Python reference, over the same files."""

import json

import pytest

from campuslife_contracts import Contract, bundled_contract, contract_root
from campuslife_contracts.fixtures import layout_problems
from campuslife_contracts.review_vectors import (
    discover_inbox_vectors,
    discover_locator_text_vectors,
    inbox_vector_problems,
    locator_text_vector_problems,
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
