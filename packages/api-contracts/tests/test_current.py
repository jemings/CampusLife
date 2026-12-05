import json

import pytest

from campuslife_contracts import Contract, bundled_contract, contract_root, current_artifact
from campuslife_contracts.current import current_vector_problems, discover_current_vectors
from campuslife_contracts.fixtures import layout_problems

from conftest import write_schema

SEGMENT = "blob:" + "11" * 32
OTHER_SEGMENT = "blob:" + "12" * 32


def artifact(identifier, created_at, subject_ref=SEGMENT, artifact_type="transcript"):
    return {
        "id": identifier,
        "artifact_type": artifact_type,
        "subject_ref": subject_ref,
        "job_key": "33" * 32,
        "pipeline_version": "transcribe-1",
        "input_hashes": ["11" * 32],
        "content_blob": "44" * 32,
        "created_at": created_at,
    }


FIRST = "00000000-0000-4000-8000-000000000001"
SECOND = "00000000-0000-4000-8000-000000000002"
THIRD = "00000000-0000-4000-8000-000000000003"


def test_the_current_artifact_is_the_one_created_last():
    later, earlier = artifact(FIRST, "2026-03-02T01:00:00.000Z"), artifact(SECOND, "2026-03-02T00:59:59.999Z")
    assert current_artifact([later, earlier], SEGMENT, "transcript") == later


def test_artifacts_created_at_the_same_instant_are_ordered_by_id():
    same = "2026-03-02T01:00:00.000Z"
    larger = artifact(THIRD, same)
    assert current_artifact([artifact(SECOND, same), larger, artifact(FIRST, same)], SEGMENT, "transcript") == larger


def test_only_the_subjects_artifacts_of_the_type_count():
    mine = artifact(FIRST, "2026-03-02T01:00:00.000Z")
    others = [
        artifact(SECOND, "2026-03-03T01:00:00.000Z", subject_ref=OTHER_SEGMENT),
        artifact(THIRD, "2026-03-03T01:00:00.000Z", artifact_type="extraction"),
    ]
    assert current_artifact([*others, mine], SEGMENT, "transcript") == mine


def test_a_subject_without_an_artifact_of_the_type_has_no_current_one():
    assert current_artifact([artifact(FIRST, "2026-03-02T01:00:00.000Z")], SEGMENT, "lecture_note") is None


VECTORS = discover_current_vectors(contract_root())


@pytest.mark.parametrize("vector", VECTORS, ids=[f"current/{v.operation}/{v.name}" for v in VECTORS])
def test_current_vector(vector):
    assert current_vector_problems(vector, bundled_contract()) == []


def test_the_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in VECTORS} >= {
        "created_last", "same_instant_larger_id", "later_instant_beats_larger_id", "other_subjects_and_types",
        "none_of_the_type", "across_a_year", "same_instant_id_past_the_top_bit",
    }


def vector_at(tmp_path, value):
    path = tmp_path / "fixtures" / "current" / "pick" / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover_current_vectors(tmp_path)
    return vector


GOOD = {"artifacts": [artifact(FIRST, "2026-03-02T01:00:00.000Z")], "subject_ref": SEGMENT, "artifact_type": "transcript",
        "expected": FIRST}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD, None),
        ({**GOOD, "expected": None}, f"pick gives {FIRST}, the vector expects null"),
        ({**GOOD, "artifact_type": "lecture_note"}, f"pick gives null, the vector expects {FIRST}"),
        ({key: value for key, value in GOOD.items() if key != "expected"},
         "members must be exactly artifact_type, artifacts, expected, subject_ref"),
        ({**GOOD, "artifacts": [{**GOOD["artifacts"][0], "created_at": "2026-03-02T01:00:00Z"}]},
         "artifacts 0 is not an Artifact: /created_at pattern"),
        ({**GOOD, "artifacts": GOOD["artifacts"] * 2}, "artifacts 1 repeats an id"),
        ({**GOOD, "subject_ref": "blob"}, "subject_ref is not an entity_ref"),
        ({**GOOD, "artifact_type": "Transcript"}, "artifact_type is not an artifact_type"),
        ({**GOOD, "expected": "first"}, "expected is neither null nor a uuid"),
    ],
    ids=["passes", "expects-none", "expects-one", "missing-member", "not-an-artifact", "repeated-id", "bad-subject",
         "bad-type", "bad-expected"],
)
def test_a_vector_that_disagrees_or_is_malformed_has_a_problem(tmp_path, value, problem):
    problems = current_vector_problems(vector_at(tmp_path, value), bundled_contract())
    assert problems == ([] if problem is None else [problem])


def test_current_vectors_sit_under_an_operation(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in ("current/case.json", "current/latest/case.json", "current/pick/deeper/case.json",
                     "current/pick/notes.txt"):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/current/case.json: not one of pick",
        "fixtures/current/latest: not one of pick",
        "fixtures/current/pick/deeper: vectors sit directly under pick",
        "fixtures/current/pick/notes.txt: not a .json file",
    ]
