"""The local UI's page frame, shared by the admin routes and the routes added beside them (#19's devices)."""

from __future__ import annotations

from contextvars import ContextVar
from html import escape

from fastapi.responses import HTMLResponse

OPEN_CONFLICTS: ContextVar[int] = ContextVar("open_conflicts", default=0)
"""How many ConflictRecords are open, read for the signed-in request being answered; the nav shows it (#18)."""
WAITING_APPROVALS: ContextVar[int] = ContextVar("waiting_approvals", default=0)
"""How many jobs wait for a provider send to be approved, read the same way (#8 decision 27)."""


def page(title: str, body: str, *, status: int = 200, signed_in: bool = True, lang: str = "en") -> HTMLResponse:
    """A local UI page: body is HTML the caller has escaped; title is escaped here."""
    count = OPEN_CONFLICTS.get()
    conflicts = f'<a href="/conflicts">Conflicts ({count})</a>' if count else '<a href="/conflicts">Conflicts</a>'
    waiting = WAITING_APPROVALS.get()
    approvals = f'<a href="/approvals">Approvals ({waiting})</a>' if waiting else '<a href="/approvals">Approvals</a>'
    nav = (
        f'<nav><a href="/">Captures</a><a href="/handwriting">Handwriting</a><a href="/inbox">Inbox</a><a href="/lectures">Lectures</a><a href="/cards">Cards</a><a href="/planner">Planner</a>{conflicts}<a href="/items/new">New Item</a><a href="/search">Search</a><a href="/ask">Ask</a><a href="/summary">Summary</a><a href="/import">Import</a><a href="/jobs">Jobs</a>{approvals}<a href="/costs">Costs</a><a href="/providers">Providers</a><a href="/backup">Backup</a><a href="/devices">Devices</a><a href="/phone" lang="ko">휴대폰 연결</a>'
        '<form method="post" action="/logout"><button>Log out</button></form></nav>'
        if signed_in
        else ""
    )
    return HTMLResponse(
        f'<!doctype html><html lang="{lang}"><head><meta charset="utf-8">'
        '<meta name="viewport" content="width=device-width, initial-scale=1">'
        f'<title>{escape(title)} · CampusLife Hub</title><link rel="stylesheet" href="/static/admin.css"></head>'
        f"<body>{nav}<main><h1>{escape(title)}</h1>{body}</main></body></html>",
        status_code=status,
    )
