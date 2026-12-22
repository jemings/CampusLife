"""When a flashcard is next reviewed, computed from its recalls (#66 decision 4), and its golden vectors.

The schedule is stored nowhere: every reader computes it from the same recalls, so two devices that reviewed one card
offline agree as soon as each has both recalls. It is SM-2 over integers, the ease in thousandths, so no language's
rounding of a fraction decides an interval.

fixtures/srs/schedule/<case>.json:
    {"recalls": [<recall/recall>, ...], "expected": {"ease", "reps", "lapses", "interval", "next_on"} | null}
"""

from __future__ import annotations

import json
from collections.abc import Iterable
from dataclasses import asdict, dataclass
from datetime import date, datetime

from .contract import Contract
from .jsonio import NotStrictJson, read_strict
from .time_rule import read_zone
from .vector_dirs import OperationVector, discover_operation_vectors, operation_layout_problems
from .violations import describe

SRS_DIR = "srs"
OPERATIONS = ("schedule",)
MEMBERS = {"recalls", "expected"}

NEW_EASE = 2500
LEAST_EASE = 1300
EASE_CHANGE = {"hard": -140, "good": 0, "easy": 100}
"""What each pass adds to the ease; again is not a pass and leaves it."""
LONGEST_INTERVAL = 36500
LAST_DAY = date.max.toordinal()
"""9999-12-31, the last date a next_on names. Days are counted as numbers, which go on past it."""


@dataclass(frozen=True)
class Schedule:
    """Where a card's recalls leave it. next_on is the local date (YYYY-MM-DD, Asia/Seoul) it is due on, None when that
    is past 9999-12-31."""

    ease: int
    reps: int
    lapses: int
    interval: int
    next_on: str | None


def _seoul_day(instant: str) -> int:
    """The ordinal of the date in Asia/Seoul at an instant: past LAST_DAY for the last nine hours of the year 9999."""
    try:
        return datetime.fromisoformat(instant).astimezone(read_zone("Asia/Seoul")).toordinal()
    except OverflowError:
        return LAST_DAY + 1


def _pass_interval(reps: int, interval: int, ease: int) -> int:
    match reps:
        case 0:
            return 1
        case 1:
            return 6
        case _:
            return min((interval * ease + 500) // 1000, LONGEST_INTERVAL)


def schedule(recalls: Iterable[dict]) -> Schedule | None:
    """The schedule one card's recalls leave it with, whatever order they come in; None for a card never recalled,
    which is due at once.

    again always counts and starts the card over at one day. A pass (hard, good, easy) counts from the day the card is
    due and is ignored before it, so cramming and two devices reviewing one card on one day do not stretch its
    interval. An interval grows by the ease before the pass.
    """
    ease, reps, lapses, interval, due = NEW_EASE, 0, 0, 0, None
    for recall in sorted(recalls, key=lambda recall: (recall["at"], recall["id"])):
        day = _seoul_day(recall["at"])
        if recall["rating"] == "again":
            reps, lapses, interval = 0, lapses + 1, 1
        elif due is None or day >= due:
            interval = _pass_interval(reps, interval, ease)
            reps, ease = reps + 1, max(ease + EASE_CHANGE[recall["rating"]], LEAST_EASE)
        else:
            continue
        due = day + interval
    if due is None:
        return None
    return Schedule(ease, reps, lapses, interval, None if due > LAST_DAY else date.fromordinal(due).isoformat())


def discover_srs_vectors(root) -> list[OperationVector]:
    return discover_operation_vectors(root, SRS_DIR, OPERATIONS)


def srs_layout_problems(root) -> dict:
    return operation_layout_problems(root, SRS_DIR, OPERATIONS)


def _input_problems(contract: Contract, recalls: object) -> list[str]:
    if not isinstance(recalls, list):
        return ["recalls must be a list"]
    problems, seen = [], set()
    for index, recall in enumerate(recalls):
        violations = contract.validate("recall/recall", recall)
        if violations:
            problems.append(f"recalls {index} is not a recall: {', '.join(describe(violation).strip() for violation in violations)}")
        elif recall["id"] in seen:
            problems.append(f"recalls {index} repeats an id")
        elif recall["item_id"] != recalls[0]["item_id"]:
            problems.append(f"recalls {index} is another card's")
        else:
            seen.add(recall["id"])
    return problems


def srs_vector_problems(vector: OperationVector, contract: Contract) -> list[str]:
    """Empty when schedule gives the vector's expected value; contract judges the recalls, all of one card."""
    try:
        data = read_strict(vector.path)
    except NotStrictJson as error:
        return [f"not strict JSON: {error}"]
    if not isinstance(data, dict):
        return ["a vector is a JSON object"]
    if set(data) != MEMBERS:
        return [f"members must be exactly {', '.join(sorted(MEMBERS))}"]
    problems = _input_problems(contract, data["recalls"])
    if problems:
        return problems
    computed = schedule(data["recalls"])
    actual = None if computed is None else asdict(computed)
    if actual != data["expected"]:
        return [f"{vector.operation} gives {json.dumps(actual)}, the vector expects {json.dumps(data['expected'])}"]
    return []
