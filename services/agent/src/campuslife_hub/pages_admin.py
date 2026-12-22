"""The pages of a scanned PDF a model gave no text for (answers.PAGES_UNREAD), in the local UI: the admin listener only.

Wherever a page shows the file or its page reading (Captures, the lecture session, Jobs) it names those pages and why,
and has the form that reads them again, alone (#228 decision 10):

- POST /blobs/{sha256}/read-pages: lectures.read_again. Its send is confirmed and budgeted as any job's.
"""

from __future__ import annotations

import re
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


def unread_html(admin: Admin, unread: lectures.Unread | None) -> str:
    """The pages not read and the way to read them again, or nothing. Escaped."""
    if unread is None:
        return ""
    said = f'<p class="warning">못 읽은 쪽 {len(unread.pages)}개: {_named(unread)}. The rest of the file is read.</p>'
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
        "made again once more of it is read, as after a Reprocess, and costs too.</small></form>"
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
    admin.runner.wake()
    return RedirectResponse("/jobs", status_code=303)
