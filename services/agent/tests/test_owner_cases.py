"""The generator of owner_cases.py: its answers are the Hub's, and its cases reach far enough to be worth comparing (D50)."""

import json

import owner_cases
import owner_vectors
import pytest
from owner_hub import Hub
from test_owner_vectors import ANSWERS

SEED = 1


@pytest.mark.filterwarnings("ignore:Empty unicode path extra field")
def test_a_case_is_the_same_each_time_and_answered_as_by_a_database_of_its_own(tmp_path):
    asked = [(operation, number) for operation in owner_cases.CASES for number in range(12)]
    lines, _ = owner_cases.written(SEED, asked)
    hub = Hub(tmp_path)

    for operation, line in lines:
        assert owner_vectors.answered(hub, operation, json.loads(line)) == json.loads(line)
    assert owner_cases.written(SEED, asked[::-1])[0] == lines[::-1]


def test_the_cases_reach_every_answer():
    """An answer never reached would mean that the comparison says nothing of its rule."""
    _, counts = owner_cases.written(SEED, [("apply", number) for number in range(120)] + [("purge", number) for number in range(20)])
    reached = {(op, reason or result) for operation, op, _, result, reason in (key for key in counts if key[0] == "apply")}

    assert {op for op, _ in reached} >= {op for op, _ in ANSWERS}
    assert {answer for _, answer in reached} >= set().union(*ANSWERS.values())
    assert {("purge", "purged"), ("purge", "refused")} <= counts.keys()
