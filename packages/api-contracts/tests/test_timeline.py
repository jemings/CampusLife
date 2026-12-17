import json

import pytest

from campuslife_contracts import Contract, bundled_contract, capture_ms, contract_root, position_at, segment_at, segment_starts
from campuslife_contracts.timeline import position_at_wall, wall_at
from campuslife_contracts.fixtures import layout_problems
from campuslife_contracts.timeline import discover_timeline_vectors, timeline_vector_problems

from conftest import write_schema

MS = 1_000_000
BOOT = 1_000_000_000_000


def event(kind, ms, position):
    return {"type": kind, "mono_ns": BOOT + ms * MS, "media_pos_ms": position}


def timeline(*events):
    return {"boot_id": "b-1", "anchors": [{"wall_ms": 1772411400000, "mono_ns": BOOT}], "events": list(events)}


ANDROID = timeline(
    event("start", 0, 0),
    event("segment_open", 40, 0),
    event("pause", 100_040, 100_000),
    event("resume", 160_040, 100_000),
    event("segment_close", 360_040, 300_000),
    event("segment_open", 360_040, 300_000),
    event("interrupted", 400_040, 340_000),
    event("resume", 410_040, 350_000),
    event("stop", 500_040, 440_000),
    event("segment_close", 500_050, 440_000),
)
"""Android's recorder (Recordings.kt) opens its first segment with an event at 0."""

WITHOUT_FIRST_OPEN = timeline(
    event("start", 0, 0),
    event("segment_close", 600_000, 600_000),
    event("segment_open", 600_000, 600_000),
    event("stop", 1_200_000, 1_200_000),
)
"""The commit fixture's shape: the first segment has no segment_open of its own."""


def test_each_segment_starts_where_its_segment_open_is_on_the_recording():
    assert segment_starts(ANDROID, 2) == [0, 300_000]
    assert segment_starts(WITHOUT_FIRST_OPEN, 2) == [0, 600_000]


def test_starts_that_do_not_match_the_segments_are_none():
    assert segment_starts(ANDROID, 3) is None
    assert segment_starts(ANDROID, 1) is None


def test_a_moment_maps_to_the_recording_position_running_at_it():
    assert position_at(ANDROID, BOOT + 50_040 * MS) == 50_000
    assert position_at(ANDROID, BOOT + 170_040 * MS) == 110_000


def test_a_pause_holds_the_position_and_a_call_keeps_it_running():
    assert position_at(ANDROID, BOOT + 130_040 * MS) == 100_000
    assert position_at(ANDROID, BOOT + 405_040 * MS) == 345_000


def test_a_moment_outside_the_events_has_no_position():
    assert position_at(ANDROID, BOOT - MS) is None
    assert position_at(ANDROID, BOOT + 600_000 * MS) is None


def test_the_first_and_the_last_event_have_a_position():
    assert position_at(ANDROID, BOOT) == 0
    assert position_at(ANDROID, BOOT + 500_050 * MS) == 440_000


def test_the_events_are_taken_in_clock_order():
    listed = timeline(event("start", 0, 0), event("stop", 100_000, 90_000), event("pause", 50_000, 50_000),
                      event("resume", 60_000, 50_000))
    assert position_at(listed, BOOT + 55_000 * MS) == 50_000


def test_the_segment_opens_are_taken_in_clock_order():
    listed = timeline(event("start", 0, 0), event("segment_open", 600_000, 600_000),
                      event("segment_open", 300_000, 300_000), event("stop", 900_000, 900_000))
    assert segment_starts(listed, 3) == [0, 300_000, 600_000]
    assert capture_ms(listed, 3, 1, 1_000) == 301_000


def test_an_open_at_the_last_start_adds_no_segment():
    reopened = timeline(event("start", 0, 0), event("segment_open", 300_000, 300_000),
                        event("segment_open", 300_010, 300_000), event("stop", 400_010, 400_000))
    assert segment_starts(reopened, 2) == [0, 300_000]


def test_part_of_a_millisecond_is_dropped():
    assert position_at(ANDROID, BOOT + 50_040 * MS + MS - 1) == 50_000


def test_a_segment_offset_lands_at_its_segments_start():
    assert capture_ms(ANDROID, 2, 1, 12_500) == 312_500
    assert capture_ms(ANDROID, 2, 0, 12_500) == 12_500


def test_a_segment_offset_without_its_segment_start_has_no_place():
    assert capture_ms(ANDROID, 3, 1, 12_500) is None
    assert capture_ms(ANDROID, 2, 2, 0) is None


def test_a_place_past_int64_has_none():
    """Every language answers null rather than a bignum, a wrapped negative or a trap."""
    assert capture_ms(ANDROID, 2, 0, 2**63 - 1) == 2**63 - 1
    assert capture_ms(ANDROID, 2, 1, 2**63 - 1 - 300_000) == 2**63 - 1
    assert capture_ms(ANDROID, 2, 1, 2**63 - 300_000) is None


def test_a_place_on_the_recording_is_in_the_last_segment_starting_at_or_before_it():
    """The inverse of capture_ms (#8 decision 22): a place at a segment's start is in that segment, not the one before."""
    assert segment_at(ANDROID, 2, 0) == (0, 0)
    assert segment_at(ANDROID, 2, 299_999) == (0, 299_999)
    assert segment_at(ANDROID, 2, 300_000) == (1, 0)
    assert segment_at(ANDROID, 2, 312_500) == (1, 12_500)


def test_a_place_on_a_recording_whose_segments_the_timeline_does_not_start_has_no_segment():
    assert segment_at(ANDROID, 3, 312_500) is None
    assert segment_at(ANDROID, 2, -1) is None


def test_a_segment_offset_and_its_place_on_the_recording_turn_into_each_other():
    listed = timeline(event("start", 0, 0), event("segment_open", 300_000, 300_000), event("segment_open", 600_000, 600_000),
                      event("stop", 900_000, 900_000))
    for seq, local_ms in ((0, 0), (0, 299_999), (1, 0), (1, 1_000), (2, 0), (2, 299_999)):
        assert segment_at(listed, 3, capture_ms(listed, 3, seq, local_ms)) == (seq, local_ms)


VECTORS = discover_timeline_vectors(contract_root())


@pytest.mark.parametrize("vector", VECTORS, ids=[f"timeline/{v.operation}/{v.name}" for v in VECTORS])
def test_timeline_vector(vector):
    assert timeline_vector_problems(vector, bundled_contract()) == []


def test_the_vectors_are_the_probes_cases_and_more():
    assert {(vector.operation, vector.name) for vector in VECTORS} >= {
        ("segment_starts", "android_two_segments"), ("segment_starts", "count_mismatch"),
        ("segment_starts", "first_segment_without_an_open"),
        ("position", "fifty_seconds_after_the_first_open"), ("position", "during_a_pause"),
        ("position", "after_a_resume"), ("position", "during_a_call"), ("position", "before_the_start"),
        ("position", "after_the_last_event"), ("position", "mono_above_2_pow_53"),
        ("capture_ms", "second_segment"), ("capture_ms", "seq_past_the_segments"),
        ("segment_starts", "an_open_repeated_at_the_same_place"), ("position", "events_listed_out_of_order"),
        ("position", "at_the_first_event"), ("position", "at_the_last_event"), ("position", "part_of_a_millisecond"),
        ("segment_starts", "events_listed_out_of_order"), ("capture_ms", "past_int64"),
    }


def vector_at(tmp_path, operation, value):
    path = tmp_path / "fixtures" / "timeline" / operation / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover_timeline_vectors(tmp_path)
    return vector


@pytest.mark.parametrize(
    ("operation", "value", "problem"),
    [
        ("segment_starts", {"timeline": ANDROID, "segments": 2, "expected": [0, 300_000]}, None),
        ("segment_starts", {"timeline": ANDROID, "segments": 2, "expected": None},
         "segment_starts gives [0, 300000], the vector expects null"),
        ("position", {"timeline": ANDROID, "mono_ns": BOOT, "expected": 1}, "position gives 0, the vector expects 1"),
        ("capture_ms", {"timeline": ANDROID, "segments": 3, "seq": 0, "local_ms": 0, "expected": 0},
         "capture_ms gives null, the vector expects 0"),
        ("position", {"timeline": ANDROID, "expected": 1}, "members must be exactly expected, mono_ns, timeline"),
        ("position", {"timeline": {**ANDROID, "events": []}, "mono_ns": BOOT, "expected": None},
         "timeline is not a recording timeline: /events minItems"),
        ("position", {"timeline": ANDROID, "mono_ns": -1, "expected": None}, "mono_ns is not a non-negative int64"),
        ("capture_ms", {"timeline": ANDROID, "segments": 2, "seq": 1.0, "local_ms": 0, "expected": None},
         "seq is not a non-negative int64"),
        ("segment_starts", {"timeline": ANDROID, "segments": 2, "expected": [0, "300000"]},
         "expected is neither null nor a list of non-negative int64"),
        ("position", {"timeline": ANDROID, "mono_ns": BOOT, "expected": "0"},
         "expected is neither null nor a non-negative int64"),
    ],
    ids=["passes", "starts-disagree", "position-disagrees", "capture-disagrees", "missing-member", "bad-timeline",
         "negative-mono", "fractional-seq", "bad-starts", "bad-position"],
)
def test_a_vector_that_disagrees_or_is_malformed_has_a_problem(tmp_path, operation, value, problem):
    problems = timeline_vector_problems(vector_at(tmp_path, operation, value), bundled_contract())
    assert problems == ([] if problem is None else [problem])


def test_timeline_vectors_sit_under_an_operation(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in ("timeline/case.json", "timeline/convert/case.json", "timeline/position/deeper/case.json",
                     "timeline/position/notes.txt"):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/timeline/case.json: not one of segment_starts, position, capture_ms",
        "fixtures/timeline/convert: not one of segment_starts, position, capture_ms",
        "fixtures/timeline/position/deeper: vectors sit directly under position",
        "fixtures/timeline/position/notes.txt: not a .json file",
    ]


# #8 PR6c decision 8: an image's wall-clock time on a recording (Python only, no vectors, as segment_at).

WALL = 1772411400000
"""ANDROID's one anchor: its start (mono BOOT) at this wall-clock time."""


def test_a_wall_clock_time_is_placed_on_the_recording_through_its_anchor():
    assert position_at_wall(ANDROID, WALL + 50_040) == 50_000
    assert position_at_wall(ANDROID, WALL + 130_040) == 100_000
    assert position_at_wall(ANDROID, WALL + 500_040) == 440_000


def test_a_wall_clock_time_outside_the_recording_has_no_place():
    assert position_at_wall(ANDROID, WALL - 1) is None
    assert position_at_wall(ANDROID, WALL + 500_051) is None
    assert position_at_wall(ANDROID, 0) is None


def test_the_anchor_nearest_the_time_is_read():
    """A recording whose clock drifted from the wall clock has a second anchor; a time near it is read through it."""
    drifted = {**ANDROID, "anchors": [{"wall_ms": WALL, "mono_ns": BOOT}, {"wall_ms": WALL + 400_000, "mono_ns": BOOT + 410_040 * MS}]}

    assert position_at_wall(drifted, WALL + 400_000) == 350_000
    assert position_at_wall(drifted, WALL + 50_040) == 50_000
    assert wall_at(drifted, BOOT + 410_040 * MS) == WALL + 400_000
    assert wall_at(drifted, BOOT + 50_040 * MS) == WALL + 50_040


def test_a_monotonic_time_reads_as_the_wall_clock_time_of_its_anchor():
    assert wall_at(ANDROID, BOOT) == WALL
    assert wall_at(ANDROID, BOOT + 50_040 * MS + 999_999) == WALL + 50_040
    assert wall_at(ANDROID, BOOT - 2 * MS) == WALL - 2


def test_a_wall_clock_time_and_its_place_turn_into_each_other():
    for ms in (0, 50_040, 99_000, 360_040, 450_000):
        mono = BOOT + ms * MS
        assert position_at_wall(ANDROID, wall_at(ANDROID, mono)) == position_at(ANDROID, mono)
