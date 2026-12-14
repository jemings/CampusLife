"""Provider send approvals in the local UI (#8 decisions 9, 20 and 27): the admin listener only.

- GET /approvals: the jobs blocked waiting for the user to confirm a cloud send (confirmation_required) or to let it
  pass the budget (budget_blocked), the latest first, each with the Estimate it was denied with and what approving it
  approves, Estimate.approve_usd: the job's sends so far and this one. A job blocked before the Hub kept estimates
  shows none and is retried from the Jobs page to be asked again.
- POST /approvals/{job_id}: in one transaction, approves only when the job is still blocked, for the kind the form
  names, with the very approve_usd the form shows (None only as None), then retries the job and wakes the runner.
  Anything else records nothing and shows what waits now.

These are approvals of provider sends, kept in the Hub's own provider_approvals table; a device waiting to be paired
is approved on the Devices page.
"""

from __future__ import annotations

from decimal import Decimal
from html import escape
from typing import TYPE_CHECKING

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response
from starlette.types import ASGIApp, Receive, Scope, Send

from . import jobs
from .admin_auth import AUTH_SCOPE_KEY
from .admin_page import WAITING_APPROVALS, page
from .db import Snapshot, Tx
from .item_form import hidden
from .jobs import Job, JobState, OutcomeCode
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
"""The outcomes a job waits for an approval under, and the approval each takes."""
_WAITING = (
    f"FROM processing_jobs WHERE state = '{JobState.BLOCKED.value}'"
    f" AND outcome_code IN ({', '.join(repr(code.value) for code in KIND_OF)})"
)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def waiting_count(runner: Tx | Snapshot) -> int:
    (count,) = runner.execute(f"SELECT count(*) {_WAITING}").fetchone()
    return count


def _waiting(snap: Snapshot) -> list[Job]:
    return [jobs.get(snap, job_id) for (job_id,) in snap.execute(f"SELECT id {_WAITING} ORDER BY rowid DESC LIMIT ?", (APPROVAL_ROWS,))]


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


def _approval(admin: Admin, job: Job) -> str:
    kind = KIND_OF[job.outcome_code]
    why = "it would pass the monthly budget or the cap of one job" if kind is ApprovalKind.BUDGET else "sends to this provider are confirmed first"
    head = (f"<h2>{escape(job.job_type)}</h2><p><small>{escape(job.subject_ref)}</small></p>"
            f"<p>{escape(admin.redactor.redact(job.error or '')[:ERROR_CHARS])}: {why}.</p>")
    shown = job.estimate
    if shown is None:
        return (f"<section>{head}<p>The Hub did not keep what this send costs: retry the job on the "
                '<a href="/jobs">Jobs page</a> to be asked again with it.</p></section>')
    approve_usd = shown.get("approve_usd")
    asked_for = f"Approve {escape(str(approve_usd))} USD for this job" if approve_usd is not None else "Approve a send whose price is not known"
    return (
        f"<section>{head}{estimate_table(shown, 'job')}"
        f'<form method="post" action="/approvals/{escape(job.id)}">{hidden("approval", kind.value)}{hidden("approve_usd", approve_usd or "")}'
        f"<button>{asked_for}</button></form></section>"
    )


def _page(admin: Admin, waiting: list[Job], *, warning: str = "", status: int = 200) -> Response:
    listed = "".join(_approval(admin, job) for job in waiting) or "<p>No send waits for your approval.</p>"
    note = ("<p><small>Approving lets the job's sends go up to the amount shown, its sends so far included; a send past it "
            "asks again. The job runs again once approved.</small></p>")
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
        if job.state is not JobState.BLOCKED or KIND_OF.get(job.outcome_code) is not kind or shown is None:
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


def _approve_usd(shown: dict) -> Decimal | None:
    named = shown.get("approve_usd")
    return None if named is None else amount(str(named))
