"""The scanned pages of a PDF no model gave text for (answers.PAGES_UNREAD), in the local UI: the admin listener only.

Wherever a page shows the file or its page reading (Captures, the lecture session, Jobs) it names those pages and why,
and has the form that reads them again, alone (#228 decision 10). The pages past the most one reading takes, which were
never sent, are named apart (#233 decision 1); no form sends them:

- POST /blobs/{sha256}/read-pages: lectures.read_again. Its send is confirmed and budgeted as any job's.
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import answers, jobs, lectures
from .admin_page import page
from .item_form import hidden
from .jobs import SHA256, JobState

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

ERROR_CHARS = 300


def _named(unread: lectures.Unread) -> str:
    """The pages by why each was not read. Escaped."""
    by_reason: dict[str, list[int]] = {}
    for number, cut in unread.pages.items():
        by_reason.setdefault(answers.why_cut(cut, lectures.OCR_MAX_OUTPUT_TOKENS), []).append(number)
    return "; ".join(f"{', '.join(map(str, numbers))} ({escape(why)})" for why, numbers in by_reason.items())


def _spans(numbers: Sequence[int]) -> str:
    """3–5, 9 for 3, 4, 5 and 9."""
    spans: list[list[int]] = []
    for number in numbers:
        if spans and number == spans[-1][1] + 1:
            spans[-1][1] = number
        else:
            spans.append([number, number])
    return ", ".join(str(first) if first == last else f"{first}–{last}" for first, last in spans)


def unread_html(admin: Admin, unread: lectures.Unread | None) -> str:
    """The pages not read and the way to read them again, and those never sent, or nothing. Escaped."""
    if unread is None:
        return ""
    said = ""
    if unread.never_sent:
        said = (f'<p class="warning">보내지 않은 쪽 {len(unread.never_sent)}개: {_spans(unread.never_sent)}. '
                f"One reading takes the first {lectures.OCR_MAX_PAGES} scanned pages of a file; these are in no note, classification or search.</p>")
    if not unread.pages:
        return said
    said = f'<p class="warning">못 읽은 쪽 {len(unread.pages)}개: {_named(unread)}.{"" if unread.never_sent else " The rest of the file is read."}</p>' + said
    latest = unread.latest
    if unread.under_way:
        return said + ('<p>Their reading waits for your approval on the <a href="/approvals">Approvals page</a>.</p>' if jobs.awaiting_approval(latest)
                       else "<p>They are being read again.</p>")
    if admin.gateway is None:
        return said
    if latest is not None and latest.state in (JobState.FAILED, JobState.BLOCKED):
        said += f"<p><small>The last try {escape(latest.state)}: {escape(admin.redactor.redact(latest.error or '')[:ERROR_CHARS])}</small></p>"
    sha256 = unread.artifact["subject_ref"].removeprefix("blob:")
    return said + (
        f'<form method="post" action="/blobs/{escape(sha256)}/read-pages">{hidden("stamp", unread.stamp)}<button>못 읽은 쪽만 다시 읽기</button> '
        "<small>sends only these pages, which costs again; the pages read before are kept. A note or classification made of the file is "
        "made again, by the model set then, only when this adds text, and costs too.</small></form>"
    )


@router.post("/blobs/{sha256}/read-pages")
async def read_pages_again(request: Request, sha256: str) -> Response:
    admin: Admin = request.app.state.admin
    stamp = str((await request.form()).get("stamp") or "")
    if not re.fullmatch(SHA256, sha256):
        return page("Not found", "<p>No such file.</p>", status=404)
    if admin.gateway is None:
        return page("Not read again", '<p class="warning">This Hub runs without a provider gateway; no page can be read.</p>', status=503)
    registry = admin.runner.context.registry
    job = await admin.core.db.write(lambda tx: lectures.read_again(tx, registry, admin.core.blobs, sha256, stamp, now=admin.clock()))
    if job is None:
        return page("Not read again", "<p>Nothing is sent: the file was read since the page was drawn, or has no page left to read. "
                    'The <a href="/">Captures page</a> shows it as it is now.</p>', status=409)
    await lectures.take_over(admin.runner.context, job)
    admin.runner.wake()
    return RedirectResponse("/jobs", status_code=303)
