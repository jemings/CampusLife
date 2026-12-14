"""What the provider sends cost, in the local UI (#8 decision 26): the admin listener only.

GET /costs?month=YYYY-MM: the sends of that month in the display zone (D11), this month by default, read by the time
index of the audit log and added up by the rule the gateway judges the budget by (providers.spending): a send costs
its result's cost, else its estimate. Grouped by model; by lecture session, through the job a send was for (a note is
about its session, a recording's or photo's job about the sessions its Blob is about, under each of them); questions
(qa: keys); and the inputs since purged, whose job no longer goes by the key the send named. Then the latest sends,
each with its estimate, what its result cost, what the provider said it used, and a failure.
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Iterable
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
from .providers.spending import Send, sends_between
from .review_admin import refused
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

MONTH = re.compile(r"([0-9]{4})-([0-9]{2})")
RECENT_SENDS = 200
QUESTIONS = "Questions"
PURGED = "Inputs since purged"
OTHER = "Other"
UNITS_NOTE = (
    "<p><small>An estimate counts the most a send may use: its whole output limit, and its input bytes as tokens. What "
    "the provider reports as used is in its own units and is usually less, so a send's estimate and its usage are not "
    "comparable one to one. A send with no result counts its estimate, as it may have been billed.</small></p>"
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


def _session_titles(snap: Snapshot, subject_ref: str) -> list[str]:
    """The lecture sessions a job's subject is about, by title: the session itself, or those its Blob is about."""
    kind, _, identifier = subject_ref.partition(":")
    if kind == Entity.ITEM.value:
        session_ids = [identifier]
    elif kind == "blob":
        held = [json.loads(data) for (data,) in snap.execute("SELECT data FROM attachments WHERE blob_sha256 = ?", (identifier,))]
        session_ids = lectures.sessions_about(snap, held)
    else:
        return []
    found = [store.get(snap, EntityRef(Entity.ITEM, session_id)) for session_id in session_ids]
    return [item["title"] for item in found if item is not None and item.get("kind") == lectures.LECTURE_SESSION]


def _by_whom(snap: Snapshot, sends: list[Send]) -> Callable[[Send], list[str]]:
    keys = sorted({send.sent.get("job_key") for send in sends if isinstance(send.sent.get("job_key"), str)})
    subjects = dict(snap.execute(
        "SELECT job_key, subject_ref FROM processing_jobs WHERE job_key IN (SELECT value FROM json_each(?))", (json.dumps(keys),),
    ).fetchall())
    titles = {key: _session_titles(snap, subject) for key, subject in subjects.items()}

    def labels(send: Send) -> list[str]:
        key = send.sent.get("job_key")
        if not isinstance(key, str):
            return [OTHER]
        if key.startswith("qa:"):
            return [QUESTIONS]
        if key not in subjects:
            return [PURGED]
        return titles[key] or [OTHER]

    return labels


def _table(title: str, sums: dict[str, _Sum], order: Iterable[str] | None = None) -> str:
    labels = list(order) if order is not None else sorted(sums)
    rows = "".join(f"<tr><td>{escape(label)}</td><td>{sums[label].sends}</td><td>{sums[label].usd}</td></tr>" for label in labels if label in sums)
    return f"<h2>{escape(title)}</h2><table><tr><th></th><th>Sends</th><th>USD</th></tr>{rows}</table>" if rows else ""


def _recent(sends: list[Send]) -> str:
    rows = []
    for send in sends[:RECENT_SENDS]:
        sent, result = send.sent, send.result or {}
        usage = result.get("usage")
        rows.append(
            f"<tr><td>{escape(in_display_zone(send.at))}</td><td>{escape(str(sent.get('capability', '')))}</td>"
            f"<td>{escape(str(sent.get('provider', '')))} {escape(str(sent.get('model', '')))}</td><td>{escape(str(sent.get('job_key') or ''))}</td>"
            f"<td>{escape(str(sent.get('estimate_usd') or 'not known'))}</td><td>{escape(str(result.get('cost_usd') or ''))}</td>"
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
        if matched is None or not 1 <= int(matched[2]) <= 12:
            return refused("Name a month as YYYY-MM.")
        year, month = int(matched[1]), int(matched[2])
    since, until = instant(_month_start(year, month)), instant(_month_start(*_next(year, month)))

    def read(snap: Snapshot) -> tuple[list[Send], Callable[[Send], list[str]]]:
        sends = sends_between(snap, since, until)
        return sends, _by_whom(snap, sends)

    sends, labels = await admin.core.db.read(read)
    total = _summed(sends, lambda send: ["all"]).get("all", _Sum())
    models = _summed(sends, lambda send: [f"{send.sent.get('provider', '')} {send.sent.get('model', '')}"])
    whom = _summed(sends, labels)
    sessions = sorted(label for label in whom if label not in (QUESTIONS, PURGED, OTHER))
    before, after = _previous(year, month), _next(year, month)
    return page(f"Costs {year:04d}-{month:02d}", (
        f'<p><a href="/costs?month={before[0]:04d}-{before[1]:02d}">Earlier month</a> · '
        f'<a href="/costs?month={after[0]:04d}-{after[1]:02d}">Later month</a></p>'
        f"<p>Total: {total.usd} USD in {total.sends} send{'s' if total.sends != 1 else ''}</p>"
        + _table("By model", models)
        + _table("By session, question and purged input", whom, [*sessions, QUESTIONS, PURGED, OTHER])
        + UNITS_NOTE + (_recent(sends) if sends else "<p>No sends this month.</p>")
    ))
