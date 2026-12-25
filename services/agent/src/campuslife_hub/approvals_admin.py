"""Provider send approvals in the local UI (#8 decisions 9, 20 and 27): the admin listener only.

- GET /approvals: the jobs blocked waiting for the user to confirm a cloud send (confirmation_required) or to let it
  pass the budget (budget_blocked), the latest first, each with the Estimate it was denied with and what approving it
  approves, Estimate.approve_usd: the job's sends so far and this one. A job blocked before the Hub kept estimates
  shows none and is retried from the Jobs page to be asked again. A job whose input was purged waits for nothing
  (jobs.waits) and is not listed or counted.
- POST /approvals/{job_id}: in one transaction, approves only when the job is still blocked, for the kind the form
  names, with the very approve_usd the form shows (None only as None), then retries the job and wakes the runner.
  Anything else records nothing and shows what waits now.
- POST /approvals/{job_id}/skip: declines the send instead (#189 decision 3). Only while the job still waits for the
  approval kind the form names, the job ends cancelled without sending (JobRunner.skip, jobs.skip) and its end hooks
  run, so what waited for it goes on without it; anything else skips nothing and shows what waits now. A skipped
  input is sent later by reprocessing its Capture, a skipped note by regenerating it, each asking again; the unread
  pages of a PDF by the button beside the file (pages_admin), which the job's own section says (#233 decision 6), and
  handwriting by the button on the Handwriting page.

These are approvals of provider sends, kept in the Hub's own provider_approvals table; a device waiting to be paired
is approved on the Devices page.
"""

from __future__ import annotations

from dataclasses import dataclass
from decimal import Decimal
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response
from starlette.types import ASGIApp, Receive, Scope, Send

from . import handwriting_admin, ink_ocr, jobs, lectures
from .admin_auth import AUTH_SCOPE_KEY
from .admin_page import WAITING_APPROVALS, page
from .db import Snapshot, Tx
from .item_form import hidden
from .jobs import Job, OutcomeCode
from .providers.approvals import ApprovalKind, approve
from .providers.settings import amount
from .review_admin import UUID, refused
from .send_approval import estimate_table, form_amount

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

APPROVAL_ROWS = 200
ERROR_CHARS = 300
KIND_OF = {OutcomeCode.CONFIRMATION_REQUIRED: ApprovalKind.CONFIRMATION, OutcomeCode.BUDGET_BLOCKED: ApprovalKind.BUDGET}
"""The approval each outcome of jobs.AWAITING_APPROVAL takes. Whether a job waits for one is jobs.awaiting_approval's
to say, and jobs.AWAITING_APPROVAL's for the queries."""


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def waiting_count(runner: Tx | Snapshot) -> int:
    return jobs.count_blocked_for(runner, jobs.AWAITING_APPROVAL)


@dataclass(frozen=True)
class _Waiting:
    jobs: list[Job]
    pages: dict[str, str]
    """Where the handwriting is that they would send (handwriting_admin.pages_of)."""
    maybe_sent: set[str]
    """The jobs whose handwriting may have gone before a restore (ink_ocr.approval_gone), by id."""


def _waiting(snap: Snapshot) -> _Waiting:
    waiting = [jobs.get(snap, job_id) for job_id in jobs.blocked_for(snap, jobs.AWAITING_APPROVAL, limit=APPROVAL_ROWS)]
    ink = [job for job in waiting if job.job_type == ink_ocr.INK_OCR]
    return _Waiting(waiting, handwriting_admin.pages_of(snap, [strokes for job in ink for strokes in job.inputs]), {job.id for job in ink if ink_ocr.approval_gone(snap, job)})


def counting(app: ASGIApp, admin: Admin) -> ASGIApp:
    """The admin app with WAITING_APPROVALS set for each signed-in page request, so every page's nav can show it."""

    async def counted(scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http" or scope.get(AUTH_SCOPE_KEY) != "session" or scope["path"].startswith("/static/"):
            await app(scope, receive, send)
            return
        token = WAITING_APPROVALS.set(await admin.core.db.read(waiting_count))
        try:
            await app(scope, receive, send)
        finally:
            WAITING_APPROVALS.reset(token)

    return counted


def _skip(job: Job, kind: ApprovalKind) -> str:
    return f'<form method="post" action="/approvals/{escape(job.id)}/skip">{hidden("approval", kind.value)}<button>Skip</button></form>'


def _reads_again(job: Job) -> str:
    """What a job that reads a PDF's unread pages again sends, and what does it after a Skip."""
    if lectures.READS_AGAIN not in job.params:
        return ""
    return (f"<p><small>Reads only the pages not read before: {escape(', '.join(map(str, job.params['pages'])))}. After a Skip, "
            "못 읽은 쪽만 다시 읽기 beside the file sends them again; a Reprocess does not: it sends every page of a lecture's file, and none of an Inbox file's.</small></p>")


def _approval(admin: Admin, job: Job, waiting: _Waiting) -> str:
    kind = KIND_OF[job.outcome_code]
    if kind is ApprovalKind.BUDGET:
        why = "it would pass the monthly budget or the cap of one job"
    elif job.job_type == ink_ocr.INK_OCR:
        why = "each send of handwriting is asked for"
    else:
        why = "sends to this provider are confirmed first"
    where = waiting.pages.get(job.subject_ref.removeprefix("blob:"))
    sent = '<p class="warning">이 필기는 복원 전에 이미 보냈을 수 있습니다. 보냈다면 비용이 또 듭니다.</p>' if job.id in waiting.maybe_sent else ""
    head = (f"<h2>{escape(job.job_type)}</h2><p><small>{escape(job.subject_ref)}</small></p>{f'<p>필기한 쪽: {where}</p>' if where else ''}"
            f"<p>{escape(admin.redactor.redact(job.error or '')[:ERROR_CHARS])}: {why}.</p>{sent}{_reads_again(job)}")
    shown = job.estimate
    if shown is None:
        return (f"<section>{head}<p>The Hub did not keep what this send costs: retry the job on the "
                f'<a href="/jobs">Jobs page</a> to be asked again with it.</p>{_skip(job, kind)}</section>')
    approve_usd = shown.get("approve_usd")
    asked_for = f"Approve {escape(str(approve_usd))} USD for this job" if approve_usd is not None else "Approve a send whose price is not known"
    return (
        f"<section>{head}{estimate_table(shown, 'job')}"
        f'<form method="post" action="/approvals/{escape(job.id)}">{hidden("approval", kind.value)}{hidden("approve_usd", approve_usd or "")}'
        f"<button>{asked_for}</button></form>{_skip(job, kind)}</section>"
    )


def _page(admin: Admin, waiting: _Waiting, *, warning: str = "", status: int = 200) -> Response:
    listed = "".join(_approval(admin, job, waiting) for job in waiting.jobs) or "<p>No send waits for your approval.</p>"
    note = ("<p><small>Approving lets the job's sends go up to the amount shown, its sends so far included; a send past it "
            "asks again. The job runs again once approved.</small></p>"
            "<p><small>Skip sends nothing and ends the job: a lecture note or a classification waiting for it goes on "
            'without it. To send a skipped recording, photo or file of a lecture later, reprocess its Capture on the <a href="/">Captures '
            "page</a>; to send a skipped note, regenerate it on its session's page. Either asks again. 건너뛴 필기는 "
            '<a href="/handwriting">Handwriting</a>에서 다시 읽을 수 있습니다.</small></p>')
    return page("Approvals", f"{warning}{listed}{note}", status=status)


@router.get("/approvals")
async def approvals_page(request: Request) -> Response:
    admin = _admin(request)
    return _page(admin, await admin.core.db.read(_waiting))


@router.post("/approvals/{job_id}")
async def approval_sent(request: Request, job_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    try:
        kind = ApprovalKind(str(form.get("approval") or ""))
        approve_usd = form_amount(str(form.get("approve_usd") or ""))
    except ValueError:
        return refused("Approve from the Approvals page: it names the approval and its amount.")
    if not UUID.fullmatch(job_id):
        return page("Not found", "<p>No such job.</p>", status=404)
    now = admin.clock()

    def decided(tx: Tx) -> bool | None:
        try:
            job = jobs.get(tx, job_id)
        except jobs.NoSuchJob:
            return None
        shown: dict | None = job.estimate
        if not jobs.awaiting_approval(job) or KIND_OF[job.outcome_code] is not kind or shown is None:
            return False
        if _approve_usd(shown) != approve_usd:
            return False
        approve(tx, job.job_key, kind, approve_usd, at=now)
        jobs.retry(tx, job.id, now=now)
        return True

    done = await admin.core.db.write(decided)
    if done is None:
        return page("Not found", "<p>No such job.</p>", status=404)
    if not done:
        warning = ('<p class="warning">Nothing was approved: the job no longer waits for what the page showed, or what it '
                   "would cost changed. Here is what waits now.</p>")
        return _page(admin, await admin.core.db.read(_waiting), warning=warning, status=409)
    admin.runner.wake()
    return RedirectResponse("/approvals", status_code=303)


@router.post("/approvals/{job_id}/skip")
async def skip_sent(request: Request, job_id: str) -> Response:
    admin = _admin(request)
    form = await request.form()
    try:
        kind = ApprovalKind(str(form.get("approval") or ""))
    except ValueError:
        return refused("Skip from the Approvals page: it names the approval the job waits for.")
    if not UUID.fullmatch(job_id):
        return page("Not found", "<p>No such job.</p>", status=404)
    try:
        skipped = await admin.runner.skip(job_id, lambda job: KIND_OF.get(job.outcome_code) is kind)
    except jobs.NoSuchJob:
        return page("Not found", "<p>No such job.</p>", status=404)
    if skipped is None:
        warning = ('<p class="warning">Nothing was skipped: the job no longer waits for what the page showed. '
                   "Here is what waits now.</p>")
        return _page(admin, await admin.core.db.read(_waiting), warning=warning, status=409)
    admin.runner.wake()
    return RedirectResponse("/approvals", status_code=303)


def _approve_usd(shown: dict) -> Decimal | None:
    named = shown.get("approve_usd")
    return None if named is None else amount(str(named))
