"""Places on a recording's timeline (D15, D33, #8 decisions 2 and 14) and their golden vectors.

A capture-anchored media_time is a position on the recording a Capture's timeline describes, its audio_segment
Attachments joined in seq order. These functions turn a segment's own offset and a photo's shutter time into such a
position, a position back into its segment and offset (segment_at, which has no vectors: #8 decision 22), and a
wall-clock time into a position and back (position_at_wall and wall_at, which have none either: #8 PR6c). The caller makes sure a mono_ns comes from the timeline's boot: the clock restarts with each boot, and the
functions cannot tell. All three read the events in mono_ns order, events of the same mono_ns as listed (a stable
sort). capture_ms is null past int64, which no language holds.

fixtures/timeline/segment_starts/<case>.json: {"timeline", "segments", "expected": [ms, ...] | null}
fixtures/timeline/position/<case>.json: {"timeline", "mono_ns", "expected": ms | null}
fixtures/timeline/capture_ms/<case>.json: {"timeline", "segments", "seq", "local_ms", "expected": ms | null}
"""

from __future__ import annotations

import json
from bisect import bisect_right

from .contract import Contract
from .jsonio import NotStrictJson, read_strict
from .vector_dirs import OperationVector, discover_operation_vectors, operation_layout_problems
from .violations import describe

TIMELINE_DIR = "timeline"
NS_PER_MS = 1_000_000
INT64_MAX = 2**63 - 1


def _in_clock_order(timeline: dict) -> list[dict]:
    return sorted(timeline["events"], key=lambda event: event["mono_ns"])


def segment_starts(timeline: dict, segments: int) -> list[int] | None:
    """Where each of the recording's segments begins on it, in seq order; None when the timeline does not give one
    start for each of the segments.

    The first segment begins at 0, whether or not a segment_open marks it. Each later one begins at the media_pos_ms
    of a segment_open past 0, in clock order; an open at the start the last one gave adds none.
    """
    starts = [0]
    for event in _in_clock_order(timeline):
        position = event["media_pos_ms"]
        if event["type"] == "segment_open" and position > 0 and position != starts[-1]:
            starts.append(position)
    return starts if len(starts) == segments else None


def position_at(timeline: dict, mono_ns: int) -> int | None:
    """The position on the recording at the monotonic time mono_ns, in whole milliseconds; None before the first
    event or after the last one.

    Between two events in clock order the position runs with the clock from the earlier one's, but never past the
    later one's: it holds still through a pause and keeps running through a call.
    """
    events = _in_clock_order(timeline)
    if mono_ns < events[0]["mono_ns"] or mono_ns > events[-1]["mono_ns"]:
        return None
    for here, after in zip(events, events[1:]):
        if here["mono_ns"] <= mono_ns <= after["mono_ns"]:
            ran = (mono_ns - here["mono_ns"]) // NS_PER_MS
            return here["media_pos_ms"] + min(ran, after["media_pos_ms"] - here["media_pos_ms"])
    return events[-1]["media_pos_ms"]


def capture_ms(timeline: dict, segments: int, seq: int, local_ms: int) -> int | None:
    """The position on the recording of local_ms into the segment of seq; None when the timeline gives no start for
    that segment (segment_starts) or the position is past int64."""
    starts = segment_starts(timeline, segments)
    if starts is None or not 0 <= seq < len(starts):
        return None
    place = starts[seq] + local_ms
    return place if place <= INT64_MAX else None


def segment_at(timeline: dict, segments: int, place_ms: int) -> tuple[int, int] | None:
    """The segment (seq) a position on the recording is in and the offset into it, capture_ms the other way round:
    the last segment that starts at or before it, so a position where a segment starts is in that segment. None when
    the timeline gives no start for each of the segments, or the position is before the recording."""
    starts = segment_starts(timeline, segments)
    if starts is None or place_ms < 0:
        return None
    seq = bisect_right(starts, place_ms) - 1
    return seq, place_ms - starts[seq]


def wall_at(timeline: dict, mono_ns: int) -> int:
    """The wall-clock time (Unix ms) at the monotonic time mono_ns, read through the anchor nearest it in clock
    order (the first of equals): its wall_ms moved by the monotonic time between them, whole milliseconds down.
    No vectors (#8 PR6c decision 13)."""
    anchor = min(timeline["anchors"], key=lambda each: abs(each["mono_ns"] - mono_ns))
    return anchor["wall_ms"] + (mono_ns - anchor["mono_ns"]) // NS_PER_MS


def position_at_wall(timeline: dict, wall_ms: int) -> int | None:
    """The position on the recording at the wall-clock time wall_ms (Unix ms), position_at of the monotonic time the
    anchor nearest it (the first of equals) gives; None outside the recording. An image's time, which is a wall
    clock's, is placed on a recording this way (#8 PR6c decision 8). No vectors (#8 PR6c decision 13)."""
    anchor = min(timeline["anchors"], key=lambda each: abs(each["wall_ms"] - wall_ms))
    mono_ns = anchor["mono_ns"] + (wall_ms - anchor["wall_ms"]) * NS_PER_MS
    return None if mono_ns < 0 else position_at(timeline, mono_ns)


OPERATIONS = {
    "segment_starts": (("segments",), lambda data: segment_starts(data["timeline"], data["segments"])),
    "position": (("mono_ns",), lambda data: position_at(data["timeline"], data["mono_ns"])),
    "capture_ms": (
        ("segments", "seq", "local_ms"),
        lambda data: capture_ms(data["timeline"], data["segments"], data["seq"], data["local_ms"]),
    ),
}
"""Each operation's integer inputs beside timeline and expected, and the function it checks."""


def discover_timeline_vectors(root) -> list[OperationVector]:
    return discover_operation_vectors(root, TIMELINE_DIR, tuple(OPERATIONS))


def timeline_layout_problems(root) -> dict:
    return operation_layout_problems(root, TIMELINE_DIR, tuple(OPERATIONS))


def _is_count(contract: Contract, value: object) -> bool:
    return contract.validate("common/int64", value) == [] and value >= 0


def _expected_problem(contract: Contract, operation: str, expected: object) -> str | None:
    if expected is None:
        return None
    if operation == "segment_starts":
        if isinstance(expected, list) and all(_is_count(contract, start) for start in expected):
            return None
        return "expected is neither null nor a list of non-negative int64"
    return None if _is_count(contract, expected) else "expected is neither null nor a non-negative int64"


def _input_problems(contract: Contract, operation: str, data: dict) -> list[str]:
    violations = contract.validate("capture/timeline", data["timeline"])
    problems = [f"timeline is not a recording timeline: {', '.join(map(describe, violations))}"] if violations else []
    integers, _ = OPERATIONS[operation]
    problems += [f"{name} is not a non-negative int64" for name in integers if not _is_count(contract, data[name])]
    expected = _expected_problem(contract, operation, data["expected"])
    return problems + ([expected] if expected else [])


def timeline_vector_problems(vector: OperationVector, contract: Contract) -> list[str]:
    """Empty when the operation's function gives the vector's expected value; contract judges the timeline."""
    try:
        data = read_strict(vector.path)
    except NotStrictJson as error:
        return [f"not strict JSON: {error}"]
    if not isinstance(data, dict):
        return ["a vector is a JSON object"]
    integers, run = OPERATIONS[vector.operation]
    members = {"timeline", "expected", *integers}
    if set(data) != members:
        return [f"members must be exactly {', '.join(sorted(members))}"]
    problems = _input_problems(contract, vector.operation, data)
    if problems:
        return problems
    actual = run(data)
    if actual != data["expected"]:
        return [f"{vector.operation} gives {json.dumps(actual)}, the vector expects {json.dumps(data['expected'])}"]
    return []
