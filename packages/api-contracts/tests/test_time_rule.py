import json

import pytest

from campuslife_contracts import Contract, bundled_contract, contract_root, expand_time_rule
from campuslife_contracts.fixtures import layout_problems
from campuslife_contracts.time_rule import discover_time_rule_vectors, time_rule_vector_problems

from conftest import write_schema


def rule(weekdays, start, end, tz, from_date, until_date):
    return {"weekdays": weekdays, "start": start, "end": end, "tz": tz, "from_date": from_date, "until_date": until_date}


def test_each_chosen_weekday_from_the_first_date_to_the_last_is_an_occurrence():
    assert expand_time_rule(rule([1, 3], "09:00", "10:15", "Asia/Seoul", "2026-03-02", "2026-03-09")) == [
        {"start": "2026-03-02T00:00:00.000Z", "end": "2026-03-02T01:15:00.000Z"},
        {"start": "2026-03-04T00:00:00.000Z", "end": "2026-03-04T01:15:00.000Z"},
        {"start": "2026-03-09T00:00:00.000Z", "end": "2026-03-09T01:15:00.000Z"},
    ]


def test_weekdays_are_counted_in_the_rules_zone():
    """Monday 08:00 in Seoul is Sunday 23:00 in UTC, and still a Monday occurrence."""
    assert expand_time_rule(rule([1], "08:00", "09:00", "Asia/Seoul", "2026-03-01", "2026-03-03")) == [
        {"start": "2026-03-01T23:00:00.000Z", "end": "2026-03-02T00:00:00.000Z"},
    ]


def test_a_wall_time_the_clocks_skip_moves_on_by_the_gap():
    """America/New_York skips 02:00-03:00 on 2026-03-08: 02:30 is read as 03:30 EDT."""
    assert expand_time_rule(rule([7], "02:30", "04:00", "America/New_York", "2026-03-08", "2026-03-08")) == [
        {"start": "2026-03-08T07:30:00.000Z", "end": "2026-03-08T08:00:00.000Z"},
    ]


def test_a_wall_time_the_clocks_repeat_is_the_first_one():
    """America/New_York repeats 01:00-02:00 on 2026-11-01: 01:30 is the earlier, EDT one."""
    assert expand_time_rule(rule([7], "01:30", "01:45", "America/New_York", "2026-11-01", "2026-11-01")) == [
        {"start": "2026-11-01T05:30:00.000Z", "end": "2026-11-01T05:45:00.000Z"},
    ]


def test_an_end_the_gap_leaves_before_its_moved_start_ends_at_that_start():
    """02:30 moves on to 03:30 EDT, after the end 03:15 EDT."""
    assert expand_time_rule(rule([7], "02:30", "03:15", "America/New_York", "2026-03-08", "2026-03-08")) == [
        {"start": "2026-03-08T07:30:00.000Z", "end": "2026-03-08T07:30:00.000Z"},
    ]


def test_an_occurrence_outside_the_instants_years_is_left_out():
    """00:30 on 0001-01-01 at UTC+9 (Etc/GMT-9) is in year 0 in UTC, which no instant can name."""
    assert expand_time_rule(rule([1, 2, 3, 4, 5, 6, 7], "00:30", "10:00", "Etc/GMT-9", "0001-01-01", "0001-01-02")) == [
        {"start": "0001-01-01T15:30:00.000Z", "end": "0001-01-02T01:00:00.000Z"},
    ]


def test_a_skipped_day_does_not_double_an_occurrence():
    """Pacific/Apia skipped 2011-12-30: its 09:00 moves on by the day to the instant of 2011-12-31 09:00 (+14), which is
    one occurrence, not two."""
    assert expand_time_rule(rule([4, 5, 6], "09:00", "10:00", "Pacific/Apia", "2011-12-29", "2011-12-31")) == [
        {"start": "2011-12-29T19:00:00.000Z", "end": "2011-12-29T20:00:00.000Z"},
        {"start": "2011-12-30T19:00:00.000Z", "end": "2011-12-30T20:00:00.000Z"},
    ]


def test_a_rule_whose_days_hold_none_of_its_weekdays_has_no_occurrence():
    assert expand_time_rule(rule([6], "09:00", "10:00", "Asia/Seoul", "2026-03-02", "2026-03-06")) == []


VECTORS = discover_time_rule_vectors(contract_root())


@pytest.mark.parametrize("vector", VECTORS, ids=[f"time_rule/{v.operation}/{v.name}" for v in VECTORS])
def test_time_rule_vector(vector):
    assert time_rule_vector_problems(vector, bundled_contract()) == []


def test_the_vectors_cover_what_each_language_must_agree_on():
    assert {vector.name for vector in VECTORS} >= {
        "both_ends_included", "weekday_in_the_rules_zone", "new_york_gap", "new_york_fold", "seoul_gap_1987",
        "seoul_fold_1987", "end_before_the_moved_start", "beyond_instant_years",
        "a_skipped_day_does_not_double_an_occurrence",
    }


def vector_at(tmp_path, value):
    path = tmp_path / "fixtures" / "time_rule" / "expand" / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover_time_rule_vectors(tmp_path)
    return vector


SLOT = rule([1], "09:00", "10:00", "Asia/Seoul", "2026-03-02", "2026-03-02")


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        ({"rule": SLOT, "occurrences": []}, "expand gives 1 occurrences, the vector expects 0"),
        ({"rule": SLOT}, "members must be exactly occurrences, rule"),
        ({"rule": {**SLOT, "end": "08:00"}, "occurrences": []}, "rule is not a local_time_rule: /end rule range_order"),
        ({"rule": SLOT, "occurrences": [{"start": "2026-03-02T00:00:00.000Z", "end": "2026-03-02T01:00:00Z"}]},
         "occurrences 0 is not {start, end} instants"),
    ],
    ids=["wrong-count", "missing-member", "rule-out-of-order", "occurrence-not-instant"],
)
def test_a_vector_that_disagrees_or_is_malformed_has_a_problem(tmp_path, value, problem):
    assert time_rule_vector_problems(vector_at(tmp_path, value), bundled_contract()) == [problem]


def test_a_wrong_occurrence_is_named(tmp_path):
    value = {"rule": SLOT, "occurrences": [{"start": "2026-03-02T00:00:00.000Z", "end": "2026-03-02T02:00:00.000Z"}]}
    assert time_rule_vector_problems(vector_at(tmp_path, value), bundled_contract()) == [
        "occurrence 0: expand gives 2026-03-02T00:00:00.000Z-2026-03-02T01:00:00.000Z, "
        "the vector expects 2026-03-02T00:00:00.000Z-2026-03-02T02:00:00.000Z"
    ]


def test_time_rule_vectors_sit_under_an_operation(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in ("time_rule/case.json", "time_rule/later/case.json", "time_rule/expand/deeper/case.json",
                     "time_rule/expand/notes.txt"):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/time_rule/case.json: not one of expand",
        "fixtures/time_rule/expand/deeper: vectors sit directly under expand",
        "fixtures/time_rule/expand/notes.txt: not a .json file",
        "fixtures/time_rule/later: not one of expand",
    ]


def test_a_wall_time_is_the_moment_that_reads_back_as_it_in_the_zone():
    """America/Nuuk keeps -02:00 through 2023-10-29 01:00Z, only its isdst flag changes; CPython reads 23:15 from the
    PyPI tzdata file as -01:00 (00:15Z), but the moment that reads back as 23:15 is 01:15Z."""
    occurrences = [
        expand_time_rule(rule([6], start, end, "America/Nuuk", "2023-10-28", "2023-10-28"))[0]
        for start, end in (("23:00", "23:10"), ("23:15", "23:45"), ("23:59", "23:59"))
    ]
    assert occurrences == [
        {"start": "2023-10-29T01:00:00.000Z", "end": "2023-10-29T01:10:00.000Z"},
        {"start": "2023-10-29T01:15:00.000Z", "end": "2023-10-29T01:45:00.000Z"},
        {"start": "2023-10-29T01:59:00.000Z", "end": "2023-10-29T01:59:00.000Z"},
    ]
