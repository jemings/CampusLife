"""What the provider sends cost, in the local UI (#8 decision 26): the admin listener only.

GET /costs?month=YYYY-MM: the sends of that month in the display zone (D11), this month by default, read by the time
index of the audit log and added up by the rule the gateway judges the budget by (providers.spending): a send costs
its result's cost, else its estimate. Grouped by model; by lecture session, through the job a send was for (a note is
about its session, a recording's or photo's job about the sessions its Blob is about, under each of them), one row per
session named by its title and course; questions
(qa: keys); summaries of a period (summary: keys); and the inputs since purged, whose job no longer goes by the key the send named. Then the latest sends,
each with its estimate, what its result cost, what the provider said it used, and a failure.
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Iterable, Mapping
from dataclasses import dataclass, field
from datetime import datetime
from decimal import Decimal
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import Response

from . import lectures, store
from .admin_page import page
from .clock import DISPLAY_ZONE, instant
from .db import Snapshot
from .item_form import in_display_zone
from .listing import lecture_session
from .providers.spending import Send, sends_between
from .review_admin import refused
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

MONTH = re.compile(r"([0-9]{4})-([0-9]{2})")
RECENT_SENDS = 200
QUESTIONS = "Questions"
SUMMARIES = "Period summaries"
PURGED = "Inputs since purged"
OTHER = "Other"
SESSION = "session:"
"""The prefix of a session's key among the groups, so a session titled like a fixed group stays its own row."""
FIRST_MONTH, LAST_MONTH = (1, 2), (9999, 11)
"""The first and last months whose whole range in the display zone converts to UTC: 0001-01 starts in the year 0 in UTC,
and 9999-12 ends in the year 10000."""
UNITS_NOTE = (
    "<p><small>An estimate counts the most a send may use: its whole output limit, and its input bytes as tokens. What "
    "the provider reports as used is in its own units and is usually less, so a send's estimate and its usage are not "
    "comparable one to one. A send with no result, a failed one, and one whose result does not say what it used count their "
    "estimate, as they may have been billed; their cost says (estimate).</small></p>"
)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _month_start(year: int, month: int) -> datetime:
    return datetime(year, month, 1, tzinfo=DISPLAY_ZONE)


def _next(year: int, month: int) -> tuple[int, int]:
    return (year + 1, 1) if month == 12 else (year, month + 1)


def _previous(year: int, month: int) -> tuple[int, int]:
    return (year - 1, 12) if month == 1 else (year, month - 1)


@dataclass
class _Sum:
    sends: int = 0
    usd: Decimal = field(default_factory=lambda: Decimal(0))

    def add(self, send: Send) -> None:
        self.sends += 1
        cost = send.cost
        self.usd += cost if cost is not None else 0


def _summed(sends: Iterable[Send], labels: Callable[[Send], Iterable[str]]) -> dict[str, _Sum]:
    sums: dict[str, _Sum] = {}
    for send in sends:
        for label in labels(send):
            sums.setdefault(label, _Sum()).add(send)
    return sums


def _sessions_of(snap: Snapshot, subject_ref: str) -> list[str]:
    """The lecture sessions a job's subject is about, by id: the session itself, or those its Blob is about."""
    kind, _, identifier = subject_ref.partition(":")
    if kind == Entity.ITEM.value:
        session_ids = [identifier]
    elif kind == "blob":
        held = [json.loads(data) for (data,) in snap.execute("SELECT data FROM attachments WHERE blob_sha256 = ?", (identifier,))]
        session_ids = lectures.sessions_about(snap, held)
    else:
        return []
    found = [(session_id, store.get(snap, EntityRef(Entity.ITEM, session_id))) for session_id in session_ids]
    return [session_id for session_id, item in found if item is not None and item.get("kind") == lectures.LECTURE_SESSION]


def _session_names(snap: Snapshot, session_ids: Iterable[str]) -> dict[str, str]:
    """Each session's row name: its title and course, its date too where two still read alike, and its id where even
    that does not tell them apart."""
    names = {}
    for session_id in session_ids:
        summary = lecture_session(snap, session_id)
        if summary is None:
            item = store.get(snap, EntityRef(Entity.ITEM, session_id)) or {}
            names[session_id] = (f"{item.get('title', session_id)} (in the trash)", "")
        else:
            names[session_id] = (" · ".join(part for part in (summary.title, summary.course) if part), summary.date)
    shown = {}
    for session_id, (name, day) in names.items():
        alike = [other for other, (other_name, _) in names.items() if other_name == name]
        if len(alike) > 1:
            name = " · ".join(part for part in (name, day) if part)
            if [other for other in alike if " · ".join(part for part in names[other] if part) == name] != [session_id]:
                name = f"{name} · {session_id[:8]}"
        shown[session_id] = name
    return shown


def _by_whom(snap: Snapshot, sends: list[Send]) -> tuple[Callable[[Send], list[str]], dict[str, str]]:
    keys = sorted({send.sent.get("job_key") for send in sends if isinstance(send.sent.get("job_key"), str)})
    subjects = dict(snap.execute(
        "SELECT job_key, subject_ref FROM processing_jobs WHERE job_key IN (SELECT value FROM json_each(?))", (json.dumps(keys),),
    ).fetchall())
    sessions = {key: [SESSION + session_id for session_id in _sessions_of(snap, subject)] for key, subject in subjects.items()}
    named = _session_names(snap, {session.removeprefix(SESSION) for found in sessions.values() for session in found})

    def labels(send: Send) -> list[str]:
        key = send.sent.get("job_key")
        if not isinstance(key, str):
            return [OTHER]
        if key.startswith("qa:"):
            return [QUESTIONS]
        if key.startswith("summary:"):
            return [SUMMARIES]
        if key not in subjects:
            return [PURGED]
        return sessions[key] or [OTHER]

    return labels, {SESSION + session_id: name for session_id, name in named.items()}


def _table(title: str, sums: dict[str, _Sum], order: Iterable[str] | None = None, names: Mapping[str, str] | None = None) -> str:
    labels = list(order) if order is not None else sorted(sums)
    named = names or {}
    rows = "".join(f"<tr><td>{escape(named.get(label, label))}</td><td>{sums[label].sends}</td><td>{sums[label].usd}</td></tr>" for label in labels if label in sums)
    return f"<h2>{escape(title)}</h2><table><tr><th></th><th>Sends</th><th>USD</th></tr>{rows}</table>" if rows else ""


def _cost(send: Send) -> str:
    """What the send counts for (spending.cost), and whether that is its estimate."""
    if send.cost is None:
        return "not known"
    return escape(str(send.cost)) + ("" if (send.result or {}).get("cost_usd") else " (estimate)")


def _recent(sends: list[Send]) -> str:
    rows = []
    for send in sends[:RECENT_SENDS]:
        sent, result = send.sent, send.result or {}
        usage = result.get("usage")
        rows.append(
            f"<tr><td>{escape(in_display_zone(send.at))}</td><td>{escape(str(sent.get('capability', '')))}</td>"
            f"<td>{escape(str(sent.get('provider', '')))} {escape(str(sent.get('model', '')))}</td><td>{escape(str(sent.get('job_key') or ''))}</td>"
            f"<td>{escape(str(sent.get('estimate_usd') or 'not known'))}</td><td>{_cost(send)}</td>"
            f"<td>{escape(json.dumps(usage, sort_keys=True)) if usage else ''}</td>"
            f"<td>{escape(str(result['failed'])) if 'failed' in result else ('no result' if send.result is None else '')}</td></tr>"
        )
    return ("<h2>Latest sends</h2><table><tr><th>At</th><th>Capability</th><th>Model</th><th>For</th><th>Estimate, USD</th>"
            "<th>Cost, USD</th><th>Usage</th><th>Failed</th></tr>" + "".join(rows) + "</table>")


@router.get("/costs")
async def costs_page(request: Request) -> Response:
    admin = _admin(request)
    asked = request.query_params.get("month")
    if asked is None:
        now = admin.clock().astimezone(DISPLAY_ZONE)
        year, month = now.year, now.month
    else:
        matched = MONTH.fullmatch(asked)
        if matched is None or not 1 <= int(matched[2]) <= 12 or not FIRST_MONTH <= (int(matched[1]), int(matched[2])) <= LAST_MONTH:
            return refused("Name a month as YYYY-MM.")
        year, month = int(matched[1]), int(matched[2])
    since, until = instant(_month_start(year, month)), instant(_month_start(*_next(year, month)))

    def read(snap: Snapshot) -> tuple[list[Send], Callable[[Send], list[str]], dict[str, str]]:
        sends = sends_between(snap, since, until)
        return sends, *_by_whom(snap, sends)

    sends, labels, names = await admin.core.db.read(read)
    total = _summed(sends, lambda send: ["all"]).get("all", _Sum())
    models = _summed(sends, lambda send: [f"{send.sent.get('provider', '')} {send.sent.get('model', '')}"])
    whom = _summed(sends, labels)
    sessions = sorted((label for label in whom if label.startswith(SESSION)), key=lambda label: (names[label], label))
    before, after = _previous(year, month), _next(year, month)
    links = [f'<a href="/costs?month={there[0]:04d}-{there[1]:02d}">{name}</a>'
             for there, name in ((before, "Earlier month"), (after, "Later month")) if FIRST_MONTH <= there <= LAST_MONTH]
    return page(f"Costs {year:04d}-{month:02d}", (
        f"<p>{' · '.join(links)}</p>"
        f"<p>Total: {total.usd} USD in {total.sends} send{'s' if total.sends != 1 else ''}</p>"
        + _table("By model", models)
        + _table("By session, question, summary and purged input", whom, [*sessions, QUESTIONS, SUMMARIES, PURGED, OTHER], names)
        + UNITS_NOTE + (_recent(sends) if sends else "<p>No sends this month.</p>")
    ))
