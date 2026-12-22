"""The flashcard schedule (#66 decision 4). The vectors hold the rule in every language; these tests hold the vectors."""

import json

import pytest

from campuslife_contracts import Contract, Schedule, bundled_contract, contract_root, schedule
from campuslife_contracts.fixtures import layout_problems
from campuslife_contracts.srs import discover_srs_vectors, srs_vector_problems

from conftest import write_schema

CARD = "1b4e28ba-2fa1-4d2e-883f-0016d3cca427"
GOOD = {"id": "00000001-5a34-4f0b-8c6d-3e1f2a4b5c6d", "item_id": CARD, "rating": "good", "at": "2026-03-02T00:30:00.000Z"}
FIRST = {"ease": 2500, "reps": 1, "lapses": 0, "interval": 1, "next_on": "2026-03-03"}
VECTORS = discover_srs_vectors(contract_root())


@pytest.mark.parametrize("vector", VECTORS, ids=[f"srs/{v.operation}/{v.name}" for v in VECTORS])
def test_srs_vector(vector):
    assert srs_vector_problems(vector, bundled_contract()) == []


def test_the_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in VECTORS} >= {
        "no_recalls", "again_starts_over_and_keeps_the_ease", "an_early_pass_is_ignored", "an_early_again_counts",
        "the_ease_stops_at_its_floor", "the_interval_uses_the_ease_before_the_pass", "half_a_day_rounds_up",
        "midnight_in_seoul_is_the_next_day", "the_last_moment_of_a_day_in_seoul_is_that_day",
        "seoul_summer_time_moves_the_day", "the_same_time_in_the_order_of_the_ids", "listed_in_another_order",
        "the_longest_interval", "due_on_the_last_date", "due_past_the_last_date",
        "a_pass_before_a_due_day_past_the_last_date_is_early", "recalled_past_the_last_date_in_seoul",
        "the_time_comes_before_the_id", "a_late_pass_counts_from_its_own_day", "a_late_again_counts_from_its_own_day",
        "the_ease_has_no_ceiling",
        "midnight_in_seoul_before_1970", "an_early_pass_past_the_last_date_in_seoul",
    }


def test_the_recalls_may_come_as_any_iterable():
    assert schedule(iter([GOOD])) == Schedule(**FIRST)


def vector_at(tmp_path, value):
    path = tmp_path / "fixtures" / "srs" / "schedule" / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover_srs_vectors(tmp_path)
    return vector


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        ({"recalls": [GOOD], "expected": FIRST}, None),
        ({"recalls": [], "expected": FIRST}, f"schedule gives null, the vector expects {json.dumps(FIRST)}"),
        ({"recalls": [GOOD]}, "members must be exactly expected, recalls"),
        ([], "a vector is a JSON object"),
        ({"recalls": {}, "expected": None}, "recalls must be a list"),
        ({"recalls": [{**GOOD, "rating": "perfect"}], "expected": None}, "recalls 0 is not a recall: /rating enum"),
        ({"recalls": [GOOD, GOOD], "expected": None}, "recalls 1 repeats an id"),
        ({"recalls": [GOOD, {**GOOD, "id": CARD, "item_id": GOOD["id"]}], "expected": None}, "recalls 1 is another card's"),
    ],
    ids=["passes", "disagrees", "missing-member", "not-an-object", "not-a-list", "not-a-recall", "repeated-id", "two-cards"],
)
def test_a_vector_that_disagrees_or_is_malformed_has_a_problem(tmp_path, value, problem):
    assert srs_vector_problems(vector_at(tmp_path, value), bundled_contract()) == ([] if problem is None else [problem])


def test_srs_vectors_sit_under_an_operation(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in ("srs/case.json", "srs/schedule/deeper/case.json", "srs/schedule/notes.txt"):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/srs/case.json: not one of schedule",
        "fixtures/srs/schedule/deeper: vectors sit directly under schedule",
        "fixtures/srs/schedule/notes.txt: not a .json file",
    ]
