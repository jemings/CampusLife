"""The local UI's planner (#10 PR4): a week, a month or a list of the dates Items hold, the coming deadlines and
reminders, and the trash.

- GET /planner?view=week|month&date=YYYY-MM-DD: the Monday-to-Sunday week, or the month, holding date (today in
  DISPLAY_ZONE when left out), each day with the agenda's entries on it (D11).
- GET /planner?view=list&from=…&to=…: the days of a range of at most LIST_LIMIT days that hold something; from today for
  LIST_DAYS days when left out.
- The week, the month and the list end with the deadlines and the reminders from now to the end of the
  UPCOMING_DAYS-th day; this is the Hub's only reminder (#10 decision 6).
- GET /planner?trash=1: the Items in the trash, each with its restore form.

The agenda expands course timetables over the days asked for, so every range here is closed (#10 PR2).
"""

from __future__ import annotations

import json
import re
from collections.abc import Iterator
from datetime import date, timedelta
from html import escape

from fastapi import APIRouter, Request
from fastapi.responses import Response

from . import agenda
from .admin_page import page
from .agenda import DateRange, Entry
from .clock import DISPLAY_ZONE, instant
from .db import Snapshot
from .item_form import hidden, in_display_zone, local, new_id
from .review_admin import refused

router = APIRouter()

LIST_DAYS = 28
UPCOMING_DAYS = 14
LIST_LIMIT = 366
"""The most days a list covers: a year of a timetable's classes at most."""
TRASH_SHOWN = 200
DONE = frozenset({"completed", "cancelled"})
"""The progress of an Item whose deadline and reminders no longer come."""
ISO_DATE = re.compile(r"\d{4}-\d{2}-\d{2}")


def _admin(request: Request):
    return request.app.state.admin


class Unreadable(ValueError):
    """A query the planner cannot draw."""


def _date(text: str | None, default: date) -> date:
    if text is None:
        return default
    if not ISO_DATE.fullmatch(text):
        raise Unreadable(f"{text!r} is not a date as YYYY-MM-DD.")
    try:
        return date.fromisoformat(text)
    except ValueError:
        raise Unreadable(f"There is no date {text}.") from None


def _plus(day: date, days: int) -> date | None:
    try:
        return day + timedelta(days=days)
    except OverflowError:
        return None


def _month_after(first: date) -> date | None:
    if first.month < 12:
        return first.replace(month=first.month + 1)
    return date(first.year + 1, 1, 1) if first.year < date.max.year else None


def _month_before(first: date) -> date | None:
    if first.month > 1:
        return first.replace(month=first.month - 1)
    return date(first.year - 1, 12, 1) if first.year > date.min.year else None


def _link(view: str, day: date | None, text: str) -> str:
    return "" if day is None else f'<a href="/planner?view={view}&amp;date={day.isoformat()}">{escape(text)}</a> '


def _clock(moment: str) -> str:
    seen = local(moment)
    return seen.strftime("%H:%M") if seen is not None else moment


def _when(entry: Entry, day: date) -> str:
    """When on day an entry is, in DISPLAY_ZONE: all day, its times, or an ellipsis for an end on another day."""
    if entry.all_day or isinstance(entry.start, date):
        return "all day"
    days = entry.days
    start = _clock(entry.start) if days is not None and days.first == day else "…"
    if entry.end is None:
        return start
    end = _clock(entry.end) if days is not None and days.last == day else "…"
    return f"{start}–{end}"


def _item_link(item: dict) -> str:
    return f'<a href="/items/{escape(item["id"])}">{escape(item.get("title") or "(untitled)")}</a>'


def _about(item: dict, role: str | None = None) -> str:
    said = [item["kind"], *([role] if role else []), *([item["fields"]["progress"]] if isinstance(item["fields"].get("progress"), str) else [])]
    return f" <small>{escape(' · '.join(said))}</small>"


def _on_days(found: list[Entry], window: DateRange) -> dict[date, list[Entry]]:
    """The entries on each day of window, an entry over several days on each of them."""
    by_day: dict[date, list[Entry]] = {}
    for entry in found:
        days = entry.days
        if days is None:
            continue
        day = max(days.first, window.first)
        last = min(days.last, window.last)
        while day <= last:
            by_day.setdefault(day, []).append(entry)
            if (day := _plus(day, 1)) is None:
                break
    return by_day


def _day(day: date, entries: list[Entry]) -> str:
    lines = "".join(f'<li><span class="when">{escape(_when(entry, day))}</span> {_item_link(entry.item)}{_about(entry.item, entry.role)}</li>'
                    for entry in entries)
    return f'<section class="day" id="d{day.isoformat()}"><h2>{day.strftime("%a")} {day.isoformat()}</h2>' + (
        f"<ul>{lines}</ul>" if lines else "") + "</section>"


def _days(first: date, last: date) -> Iterator[date]:
    day: date | None = first
    while day is not None and day <= last:
        yield day
        day = _plus(day, 1)


def _grid(window: DateRange, by_day: dict[date, list[Entry]]) -> str:
    """window's days in weeks from Monday, a cell of each week before its first or after its last day left empty."""
    cells = ["<td></td>"] * window.first.weekday() + [f"<td>{_day(day, by_day.get(day, []))}</td>" for day in _days(window.first, window.last)]
    cells += ["<td></td>"] * (-len(cells) % 7)
    head = "".join(f"<th>{name}</th>" for name in ("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"))
    rows = "".join("<tr>" + "".join(cells[at:at + 7]) + "</tr>" for at in range(0, len(cells), 7))
    return f'<table class="calendar"><tr>{head}</tr>{rows}</table>'


def _upcoming(snap: Snapshot, today: date, now: str) -> str:
    window = DateRange(today, _plus(today, UPCOMING_DAYS - 1) or date.max)
    due = [entry for entry in agenda.entries(snap, window) if entry.role is agenda.Role.DUE and entry.item["fields"].get("progress") not in DONE
           and (isinstance(entry.start, date) or entry.start >= now)]
    due_lines = "".join(
        f'<li><span class="when">{escape(entry.start.isoformat() + " all day" if isinstance(entry.start, date) else in_display_zone(entry.start))}'
        f"</span> {_item_link(entry.item)}{_about(entry.item)}</li>"
        for entry in due
    )
    coming = [(moment, item) for moment, item in agenda.reminders(snap, window) if moment >= now and item["fields"].get("progress") not in DONE]
    reminder_lines = "".join(f'<li><span class="when">{escape(in_display_zone(moment))}</span> {_item_link(item)}{_about(item)}</li>'
                             for moment, item in coming)
    return (
        f'<section id="upcoming"><h2>Due in the next {UPCOMING_DAYS} days</h2>'
        + (f"<ul>{due_lines}</ul>" if due_lines else "<p>Nothing is due.</p>") + "</section>"
        f'<section id="reminders"><h2>Reminders in the next {UPCOMING_DAYS} days</h2>'
        + (f"<ul>{reminder_lines}</ul>" if reminder_lines else "<p>No reminders.</p>")
        + "<p><small>The phone and the iPad ring the reminders as they last synced them; a change made here since "
        "reaches them at their next sync.</small></p></section>"
    )


def _trash(snap: Snapshot, trash_after: timedelta) -> str:
    rows = snap.execute(
        "SELECT data FROM items WHERE json_extract(data, '$.deleted_at') IS NOT NULL "
        "ORDER BY json_extract(data, '$.deleted_at') DESC, id LIMIT ?", (TRASH_SHOWN,)
    ).fetchall()
    lines = []
    for (data,) in rows:
        item = json.loads(data)
        lines.append(
            f"<li>{_item_link(item)}{_about(item)} <small>in the trash since {escape(in_display_zone(item['deleted_at']))}</small> "
            f'<form method="post" action="/items/{escape(item["id"])}/restore">{hidden("mutation_id", new_id())}<button>Restore</button></form></li>'
        )
    return (
        f"<p>Up to the {TRASH_SHOWN} Items deleted last, newest first. Each leaves the trash for good {trash_after.days} days after it was "
        "deleted at the earliest.</p>" + (f"<ul>{''.join(lines)}</ul>" if lines else "<p>The trash is empty.</p>")
    )


def _views(view: str, day: date) -> str:
    """Links to the other views, each opening on day."""
    names = {"week": ("Week", "date"), "month": ("Month", "date"), "list": ("List", "from")}
    links = " ".join(f'<a href="/planner?view={name}&amp;{key}={day.isoformat()}">{text}</a>' if name != view else f"<strong>{text}</strong>"
                     for name, (text, key) in names.items())
    trash = '<strong>Trash</strong>' if view == "trash" else '<a href="/planner?trash=1">Trash</a>'
    return f"<p>{links} {trash}</p>"


@router.get("/planner")
async def planner(request: Request) -> Response:
    admin = _admin(request)
    moment = admin.clock()
    today, now = moment.astimezone(DISPLAY_ZONE).date(), instant(moment)
    query = request.query_params
    if query.get("trash") == "1":
        body = await admin.core.db.read(lambda snap: _trash(snap, admin.trash_after))
        return page("Planner", _views("trash", today) + body)
    view = query.get("view", "week")
    try:
        if view == "week":
            day = _date(query.get("date"), today)
            first = day - timedelta(days=day.weekday())
            window = DateRange(first, _plus(first, 6) or date.max)
            moves = _link("week", _plus(first, -7), "← Week before") + _link("week", _plus(first, 7), "Week after →")
        elif view == "month":
            first = _date(query.get("date"), today).replace(day=1)
            after = _month_after(first)
            window = DateRange(first, after - timedelta(days=1) if after is not None else date.max)
            moves = _link("month", _month_before(first), "← Month before") + _link("month", after, "Month after →")
        elif view == "list":
            start = _date(query.get("from"), today)
            window = DateRange(start, _date(query.get("to"), _plus(start, LIST_DAYS - 1) or date.max))
            if (window.last - window.first).days >= LIST_LIMIT:
                raise Unreadable(f"A list covers at most {LIST_LIMIT} days.")
            moves = ""
        else:
            raise Unreadable(f"There is no view {view!r}; there are week, month and list.")
    except ValueError as why:
        return refused(str(why))

    def drawn(snap: Snapshot) -> str:
        by_day = _on_days(agenda.entries(snap, window), window)
        if view == "list":
            calendar = "".join(_day(day, by_day[day]) for day in sorted(by_day)) or "<p>Nothing on these days.</p>"
            span = f"<p>{window.first.isoformat()} to {window.last.isoformat()}</p>"
        else:
            calendar, span = _grid(window, by_day), ""
        return span + calendar + _upcoming(snap, today, now)

    body = await admin.core.db.read(drawn)
    return page("Planner", _views(view, window.first) + (f"<p>{moves}</p>" if moves else "") + body)
