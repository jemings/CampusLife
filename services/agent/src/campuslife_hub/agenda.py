"""What a range of local dates holds: the dated Items and the classes of the course timetables (#10 decision 11).

An Item's date columns and its kind decide each entry's role (ROLES); a course's schedule_slots are local_time_rules,
expanded with the contract's reference expansion only around the range asked for. Every entry falls on local dates in
DISPLAY_ZONE (D11): an instant on the day it is there, so 15:00:00.000Z is the next day, and a local_date on its own
date whatever its zone. A time that ends at 00:00 there after it starts ends on the day before. `days_of` places an Item's own dates the same way for the search dates filter (#11).
`reminders` finds the reminder instants of a range; they are not entries, as a reminder is not a date of its Item (D19).
"""

from __future__ import annotations

import json
from collections.abc import Iterator
from dataclasses import dataclass
from datetime import UTC, date, datetime, time, timedelta
from enum import StrEnum

from campuslife_contracts import expand_time_rule

from .clock import DISPLAY_ZONE, display_day
from .db import Snapshot


@dataclass(frozen=True)
class DateRange:
    """Local dates from first to last, both included; an end left None is open."""

    first: date | None = None
    last: date | None = None

    def __post_init__(self) -> None:
        if self.first is not None and self.last is not None and self.first > self.last:
            raise ValueError(f"a date range from {self.first} cannot end on {self.last}")

    def holds(self, day: date) -> bool:
        return (self.first is None or self.first <= day) and (self.last is None or day <= self.last)

    def meets(self, other: DateRange) -> bool:
        """Whether the two share a day."""
        return (self.first is None or other.last is None or self.first <= other.last) and (
            self.last is None or other.first is None or other.first <= self.last
        )


class Role(StrEnum):
    """What an entry's date is to its Item."""

    HAPPENS = "happens"
    """It takes place: starts_at, to ends_at when it has one."""
    OPENS = "opens"
    """Applications open: an opportunity's starts_at."""
    DUE = "due"
    """It is due: due_at."""
    SESSION = "session"
    """A lecture_session's date."""
    CLASS = "class"
    """One class of a course's timetable."""


ROLES: dict[str, dict[str, Role]] = {"opportunity": {"starts_at": Role.OPENS}}
"""The role of a starts_at that does not take place, by kind; any other kind's starts_at HAPPENS, and due_at is DUE."""

Moment = str | date
"""An instant as the contract writes it, or a local_date's date when the entry is all day."""


def _day(moment: Moment) -> date | None:
    return moment if isinstance(moment, date) else display_day(moment)


def _last_day(start: Moment, end: Moment) -> date | None:
    """The day end falls on, or the day before when it is a time after start at 00:00 in DISPLAY_ZONE (orchestrator
    decision 2026-12-05)."""
    last = _day(end)
    if last is None or isinstance(end, date) or isinstance(start, date) or end <= start:
        return last
    wall = datetime.strptime(end, "%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=UTC).astimezone(DISPLAY_ZONE)
    return last - timedelta(days=1) if wall.time() == time() else last


@dataclass(frozen=True)
class Entry:
    """One date of an Item on the agenda."""

    item: dict
    role: Role
    start: Moment
    end: Moment | None
    all_day: bool

    @property
    def days(self) -> DateRange | None:
        """The local dates it falls on; None when it starts past the years DISPLAY_ZONE can hold, and open at the end
        when only its end does."""
        first = _day(self.start)
        if first is None:
            return None
        last = _last_day(self.start, self.end) if self.end is not None else first
        return DateRange(first, last if last is not None else date.max)


def _moment(value: object) -> Moment | None:
    if isinstance(value, dict) and isinstance(value.get("date"), str):
        return date.fromisoformat(value["date"])
    return value if isinstance(value, str) else None


def _own(item: dict) -> Iterator[Entry]:
    """The entries of an Item's own dates: its date columns, and a lecture_session's date."""
    all_day = item.get("all_day") is True
    start, end, due = (_moment(item.get(column)) for column in ("starts_at", "ends_at", "due_at"))
    if start is not None:
        yield Entry(item, ROLES.get(item["kind"], {}).get("starts_at", Role.HAPPENS), start, end, all_day)
    if due is not None:
        yield Entry(item, Role.DUE, due, None, all_day)
    session = _moment(item["fields"].get("date")) if item["kind"] == "lecture_session" else None
    if isinstance(session, date):
        yield Entry(item, Role.SESSION, session, None, True)


def days_of(item: dict) -> list[DateRange]:
    """The local dates of each of an Item's own dates, in DISPLAY_ZONE (D11). A course's timetable repeats and is not
    one of them."""
    return [days for entry in _own(item) if (days := entry.days) is not None]


ZONE_SPREAD = timedelta(days=2)
"""How far a class's date in DISPLAY_ZONE can be from its date in its rule's zone. DISPLAY_ZONE's UTC offset
(+8:27:52 to +10) less the rule zone's (-15:56:08 to +15:02) runs from -6:34:08 to +25:56:08, and a wall-clock time is
under 24 hours, so the date moves by -1 to +2 days."""


def _shifted(day: date, by: timedelta) -> date:
    try:
        return day + by
    except OverflowError:
        return date.max if by > timedelta(0) else date.min


def _cut(rule: dict, window: DateRange) -> dict | None:
    """rule over the days of its own zone that can fall in window, or None when none can."""
    first, last = date.fromisoformat(rule["from_date"]), date.fromisoformat(rule["until_date"])
    if window.first is not None:
        first = max(first, _shifted(window.first, -ZONE_SPREAD))
    if window.last is not None:
        last = min(last, _shifted(window.last, ZONE_SPREAD))
    return {**rule, "from_date": first.isoformat(), "until_date": last.isoformat()} if first <= last else None


def _classes(course: dict, window: DateRange) -> Iterator[Entry]:
    for rule in course["fields"].get("schedule_slots", []):
        cut = _cut(rule, window)
        for occurrence in expand_time_rule(cut) if cut is not None else ():
            yield Entry(course, Role.CLASS, occurrence["start"], occurrence["end"], False)


def _order(entry: Entry) -> tuple:
    days = entry.days
    return (days.first if days is not None else date.max, not entry.all_day, str(entry.start), entry.role, entry.item["id"])


def entries(snap: Snapshot, window: DateRange) -> list[Entry]:
    """Every entry of an Item out of the trash that falls on a day of window, by its first day, all-day ones first, then
    by start. window must be closed at both ends: a timetable is expanded over it."""
    if window.first is None or window.last is None:
        raise ValueError("the agenda takes a range closed at both ends")
    found = []
    for (data,) in snap.execute("SELECT data FROM items WHERE json_extract(data, '$.deleted_at') IS NULL"):
        item = json.loads(data)
        candidates = [*_own(item), *(_classes(item, window) if item["kind"] == "course" else ())]
        found.extend(entry for entry in candidates if (days := entry.days) is not None and window.meets(days))
    return sorted(found, key=_order)


def reminders(snap: Snapshot, window: DateRange) -> list[tuple[str, dict]]:
    """Each reminder instant of an Item out of the trash, of any kind, that falls on a day of window in DISPLAY_ZONE, with
    its Item, in time order."""
    found = []
    query = "SELECT data FROM items WHERE json_extract(data, '$.deleted_at') IS NULL AND json_extract(data, '$.fields.reminders') IS NOT NULL"
    for (data,) in snap.execute(query):
        item = json.loads(data)
        for moment in item["fields"]["reminders"]:
            day = display_day(moment) if isinstance(moment, str) else None
            if day is not None and window.holds(day):
                found.append((moment, item))
    return sorted(found, key=lambda found: (found[0], found[1]["id"]))
