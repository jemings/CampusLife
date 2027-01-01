"""The generator of owner_cases.py: its answers are the Hub's, and its cases reach far enough to be worth comparing (D50)."""

import json
from collections import Counter

import owner_cases
import owner_vectors
import pytest
from owner_hub import Hub
from test_owner_vectors import ANSWERS

from campuslife_hub.extract import formats, sniff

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
    _, counts = owner_cases.written(SEED, [("apply", number) for number in range(120)] + [("purge", number) for number in range(40)] + [("purge_capture", number) for number in range(40)])
    reached = {(op, reason or result) for operation, op, _, result, reason in (key for key in counts if key[0] == "apply")}

    assert {op for op, _ in reached} >= {op for op, _ in ANSWERS}
    assert {answer for _, answer in reached} >= set().union(*ANSWERS.values())
    assert {("purge", "purged", ""), ("purge", "refused", "nothing_held"), ("purge", "refused", "item_not_reached")} <= counts.keys()
    assert {("purge_capture", "purged", ""), ("purge_capture", "refused", "nothing_held")} <= counts.keys()


@pytest.mark.parametrize("operation", ["purge", "purge_capture"])
def test_a_purge_takes_what_an_answered_mutation_wrote(operation):
    """Else nothing would ask whether the Outbox loses its content too (D50)."""
    lines, _ = owner_cases.written(owner_cases.SEED, [(operation, number) for number in range(300)])
    taken = 0
    for _, line in lines:
        case = json.loads(line)
        applied = {result["mutation_id"] for result in case["results"] if result["result"] == "applied"}
        created = {mutation.get("id") or mutation["capture"]["id"] for mutation in case["batch"] if mutation["mutation_id"] in applied and mutation["op"] in {"create", "capture.commit"}}
        taken += any(gone["id"] in created and gone["purged_at"] == case["now"] for gone in case["after"]["tombstone"])

    assert taken > 0


def test_the_seed_is_the_same_unless_another_is_said(tmp_path, capsys):
    said = []
    for run in ("one", "two"):
        owner_cases.main([str(tmp_path / run), "--only", "canonical_json/1"])
        said.append((tmp_path / run / "canonical_json.jsonl").read_bytes())

    assert said[0] == said[1]
    assert f"seed {owner_cases.SEED}\n" in capsys.readouterr().out


def test_a_file_the_hub_has_no_memory_for_is_refused(tmp_path, monkeypatch):
    """In the Hub it ends the process the file has to itself, and the Attachment has no detected_mime (extract/cfb.py)."""
    def run_out(*_):
        raise MemoryError

    monkeypatch.setattr(sniff, "identify", run_out)

    assert Hub(tmp_path).media_type({"bytes": [{"text": "a"}], "original_filename": None, "declared_mime": None}) == {"detected_mime": None}


def test_the_trash_lets_none_go_and_some_and_more_than_one():
    _, counts = owner_cases.written(SEED, [("expire", number) for number in range(60)])

    assert {("expire", how, count) for how in ("over", "chosen") for count in "012"} <= counts.keys()


def test_every_operation_has_its_share():
    asked = Counter(operation for operation, _ in owner_cases.numbers(6000))

    assert asked == {"apply": 3000, "purge": 900, "media_type": 1800, "canonical_json": 300, "expire": 900, "purge_capture": 900}


def test_the_files_are_of_every_family_and_some_are_refused():
    _, counts = owner_cases.written(SEED, [("media_type", number) for number in range(900)])

    assert {answer for _, answer in counts} >= {"None", *(each.family for each in formats.FORMATS)}


def test_a_case_without_an_answer_is_named(monkeypatch):
    def fail(self, vector):
        raise ZeroDivisionError

    monkeypatch.setattr(owner_cases.OneDatabase, "canonical_json", fail)

    with pytest.raises(RuntimeError, match="canonical_json/3 of seed 7"):
        owner_cases.written(7, [("canonical_json", 3)])
