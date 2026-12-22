"""Reference expansion of a local_time_rule into its occurrences (D11, #10 decision 11) and its golden vectors.

fixtures/time_rule/expand/<case>.json:
    {"rule": <local_time_rule>, "occurrences": [{"start": <instant>, "end": <instant>}, ...]}
"""

from __future__ import annotations

from dataclasses import dataclass
from datetime import UTC, date, datetime, time, timedelta
from functools import cache
from importlib.resources import files
from pathlib import Path
from zoneinfo import ZoneInfo

from .contract import Contract
from .jsonio import NotStrictJson, read_strict
from .violations import describe

TIME_RULE_DIR = "time_rule"
OPERATIONS = ("expand",)


@cache
def read_zone(name: str) -> ZoneInfo:
    # The PyPI tzdata package, as rule tz_exists judges zones by, so every platform reads the same transitions.
    with files("tzdata").joinpath("zoneinfo", *name.split("/")).open("rb") as data:
        return ZoneInfo.from_file(data, key=name)


def _instant(moment: datetime) -> str:
    """YYYY-MM-DDTHH:MM:SS.sssZ of a UTC moment, its year in four digits as strftime's %Y does not give everywhere."""
    return moment.isoformat(timespec="milliseconds").removesuffix("+00:00") + "Z"


def _utc(day: date, wall: str, zone: ZoneInfo) -> datetime | None:
    """The moment a wall-clock time on a day in a zone names, None outside the years 0001-9999 an instant holds.

    It is the moment that reads back as that wall time in the zone: of the two readings (fold 0 and fold 1) the first
    whose UTC moment converts back to the same wall time. A wall time the clocks repeat reads back both ways, so it is
    the first (fold 0). One the clocks skip reads back neither way and is read with the offset before the change, so
    it moves on by the gap.
    """
    local = datetime.combine(day, time.fromisoformat(wall))
    try:
        first = local.replace(tzinfo=zone, fold=0).astimezone(UTC)
        if first.astimezone(zone).replace(tzinfo=None) == local:
            return first
        second = local.replace(tzinfo=zone, fold=1).astimezone(UTC)
        return second if second.astimezone(zone).replace(tzinfo=None) == local else first
    except OverflowError:
        return None


def expand_time_rule(rule: dict) -> list[dict[str, str]]:
    """Each occurrence {start, end} of a contract-valid local_time_rule, as instants in start order.

    Its days run from from_date to until_date, both included, and a day is one of its weekdays (ISO, Monday = 1) as
    counted in the rule's tz. An end that a skipped wall time leaves before its start's moved instant is that start.
    An occurrence whose start or end falls outside the instant's years 0001-9999 is left out, and one a skipped day
    moves onto another's start and end is that one (Pacific/Apia's 2011-12-30).
    """
    zone = read_zone(rule["tz"])
    weekdays = set(rule["weekdays"])
    day, last = date.fromisoformat(rule["from_date"]), date.fromisoformat(rule["until_date"])
    occurrences: set[tuple[datetime, datetime]] = set()
    while day <= last:
        if day.isoweekday() in weekdays:
            start, end = _utc(day, rule["start"], zone), _utc(day, rule["end"], zone)
            if start is not None and end is not None:
                occurrences.add((start, max(start, end)))
        if day == date.max:
            break
        day += timedelta(days=1)
    return [{"start": _instant(start), "end": _instant(end)} for start, end in sorted(occurrences)]


@dataclass(frozen=True)
class TimeRuleVector:
    operation: str
    name: str
    path: Path


def discover_time_rule_vectors(root: Path) -> list[TimeRuleVector]:
    base = Path(root) / "fixtures" / TIME_RULE_DIR
    return [
        TimeRuleVector(operation, path.stem, path)
        for operation in OPERATIONS
        for path in sorted((base / operation).glob("*.json"))
    ]


def _occurrence_problems(contract: Contract, occurrences: object) -> list[str]:
    if not isinstance(occurrences, list):
        return ["occurrences must be a list"]
    problems = []
    for index, occurrence in enumerate(occurrences):
        if not (isinstance(occurrence, dict) and set(occurrence) == {"start", "end"}
                and all(contract.validate("common/instant", value) == [] for value in occurrence.values())):
            problems.append(f"occurrences {index} is not {{start, end}} instants")
    return problems


def time_rule_vector_problems(vector: TimeRuleVector, contract: Contract) -> list[str]:
    """Empty when expand_time_rule gives the vector's occurrences; contract judges the rule and the instants."""
    try:
        data = read_strict(vector.path)
    except NotStrictJson as error:
        return [f"not strict JSON: {error}"]
    if not isinstance(data, dict):
        return ["a vector is a JSON object"]
    if set(data) != {"rule", "occurrences"}:
        return ["members must be exactly occurrences, rule"]
    violations = contract.validate("common/local_time_rule", data["rule"])
    if violations:
        return [f"rule is not a local_time_rule: {', '.join(describe(violation) for violation in violations)}"]
    problems = _occurrence_problems(contract, data["occurrences"])
    if problems:
        return problems
    actual, expected = expand_time_rule(data["rule"]), data["occurrences"]
    if len(actual) != len(expected):
        return [f"expand gives {len(actual)} occurrences, the vector expects {len(expected)}"]
    return [
        f"occurrence {index}: expand gives {got['start']}-{got['end']}, the vector expects {want['start']}-{want['end']}"
        for index, (got, want) in enumerate(zip(actual, expected))
        if got != want
    ]


def time_rule_layout_problems(root: Path) -> dict[Path, str]:
    base = Path(root) / "fixtures" / TIME_RULE_DIR
    problems: dict[Path, str] = {}
    for entry in base.iterdir() if base.is_dir() else ():
        if entry.name not in OPERATIONS or not entry.is_dir():
            problems[entry] = f"not one of {', '.join(OPERATIONS)}"
            continue
        for path in entry.iterdir():
            if path.is_dir():
                problems[path] = f"vectors sit directly under {entry.name}"
            elif path.suffix != ".json":
                problems[path] = "not a .json file"
    return problems
