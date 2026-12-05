"""Questions in the local UI (#11 decision 8): the admin listener only, asked through the Hub's ProviderGateway.

- GET /ask: the question form, with the words to search for, the search filters and a request key qa:<uuid> drawn for
  it; q, words and the filters may come filled in.
- POST /ask: the answer (qa.ask), its citations with where each block is, and how many blocks the policy left out.
  A send the user is asked about first, or one past the budget, shows a confirmation page with what approving it
  approves, Estimate.approve_usd: the key's sends so far and this one. A provider that is not set up, or a policy that
  stops the send, is said and ends there. A provider that gave no answer shows a form that asks again under the key.
- POST /ask/approve: approves the key for that amount (providers.approvals) and asks again under the same key.
- POST /ask/note: the answer saved as a note, one create through the Mutation applier, named from a seed the answer
  page drew so a second send writes nothing.

Every POST is a form of these pages, under the session and the Origin check of the admin listener (admin_auth). The
question, the answer and the blocks came from a user, a model or a file: each is escaped where it is written.
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from decimal import Decimal, InvalidOperation
from html import escape
from typing import TYPE_CHECKING

from campuslife_contracts import validate
from fastapi import APIRouter, Request
from fastapi.responses import Response

from . import qa
from .admin_page import page
from .db import Snapshot
from .item_admin import refused_lines, violation_line
from .item_form import hidden, new_id
from .providers import ProviderFailed
from .providers.approvals import ApprovalKind, approve
from .providers.gateway import DenyReason
from .review_admin import UUID, applied_or_refused, locator_text, refused
from .search.analyzer import QueryTooLong
from .search.scope import Filter
from .search_admin import FILTERS, Unparsed, choices, files_of, filter_fields, parse_filter

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

APPROVED_BY = {DenyReason.CONFIRMATION_REQUIRED: ApprovalKind.CONFIRMATION, DenyReason.BUDGET_BLOCKED: ApprovalKind.BUDGET}
"""The denials a confirmation page approves, and the approval each takes."""
ESTIMATE_ROWS = (
    ("provider", "Provider"), ("model", "Model"), ("bytes", "Bytes sent"), ("cost_usd", "This send, USD"),
    ("job_spent_usd", "This question so far, USD"), ("month_spent_usd", "This month, USD"), ("monthly_budget_usd", "Monthly budget, USD"),
    ("job_cap_usd", "Cap of one question, USD"),
)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _carried(question: str, values: Mapping) -> str:
    """The question and its filters as hidden fields, for a form that asks it again."""
    return hidden("q", question) + "".join(hidden(name, str(values.get(name))) for name in ("words", *FILTERS) if values.get(name))


def _excluded(excluded: int) -> str:
    return f'<p class="warning">{excluded}개 제외: their cloud_policy does not let them go to this provider.</p>' if excluded else ""


def _asked(question: str) -> str:
    return f"<p><strong>Q.</strong> {escape(question)}</p>"


@router.get("/ask")
async def ask_page(request: Request) -> Response:
    admin = _admin(request)
    params = request.query_params
    fields = filter_fields(params, await admin.core.db.read(choices))
    unset = "" if admin.gateway is not None else '<p class="warning">This Hub runs without a provider gateway; nothing can be asked.</p>'
    return page("Ask", (
        f'{unset}<form method="post" action="/ask">{hidden("key", qa.new_key())}'
        f'<p><label>Question <input type="text" name="q" value="{escape(params.get("q") or "")}" size="60" autofocus></label> <button>Ask</button></p>'
        f'<p><label>Search for <input type="search" name="words" value="{escape(params.get("words") or "")}" size="30"></label> '
        "<small>the words the blocks hold, every one of them, as on the Search page; empty, the question's words</small></p>"
        f"<p>{fields}</p></form>"
        "<p><small>The answer is written from the text of your files a search for the question finds, and only from the "
        "blocks whose cloud_policy lets them go to the provider set for generate: cloud_allowed to one outside this "
        "computer, local_only too to one inside it, blocked to none. The answer is not kept unless you save it as a Note.</small></p>"
    ))


def _citations(snap: Snapshot, answer: qa.Answer) -> str:
    rows = []
    for cited in answer.cited:
        places = [f"{files_of(snap, locator['blob'])} <small>{escape(locator_text(dict(locator)))}</small>" if "blob" in locator
                  else escape(locator_text(dict(locator))) for locator in cited.locators]
        rows.append(f'<li id="cite-{cited.number}">{"; ".join(places) or "a block with no place"}</li>')
    return f'<ol class="citations">{"".join(rows)}</ol>' if rows else ""


def _answer_page(question: str, answer: qa.Answer, citations_html: str) -> Response:
    written = "".join(escape(text) + (f'<sup><a href="#cite-{number}">{number}</a></sup>' if number is not None else "") for text, number in answer.pieces)
    dropped = (
        f'<p class="warning">Took out {answer.dropped} citation{"s" if answer.dropped != 1 else ""} of blocks this question did not send.</p>'
        if answer.dropped else ""
    )
    save = (
        f'<form method="post" action="/ask/note">{hidden("seed", new_id())}{hidden("title", question)}'
        f'{hidden("body", qa.note_body(answer))}{hidden("refs", json.dumps(qa.note_refs(answer), ensure_ascii=False))}'
        "<button>Note로 저장</button></form>"
    )
    return page("Answer", f'{_asked(question)}<p class="answer">{written}</p>{dropped}{citations_html}{_excluded(answer.excluded)}{save}')


def _confirmation(question: str, values: Mapping, key: str, withheld: qa.Withheld) -> Response:
    denied = withheld.denied
    shown = denied.estimate.to_json()
    rows = "".join(f"<tr><th>{label}</th><td>{escape(str(shown[name]) if shown[name] is not None else 'not set')}</td></tr>" for name, label in ESTIMATE_ROWS)
    amount = shown["approve_usd"]
    asked_for = f"Approve {escape(amount)} USD for this question" if amount is not None else "Approve a send whose price is not known"
    why = "the monthly budget or the cap of one question" if denied.reason is DenyReason.BUDGET_BLOCKED else "sends to this provider are confirmed first"
    return page("Approve the send", (
        f"{_asked(question)}<p>{escape(denied.detail)}: {why}.</p>"
        f"<table>{rows}<tr><th>Blocks sent</th><td>{len(denied.estimate.inputs)} file{'s' if len(denied.estimate.inputs) != 1 else ''}</td></tr></table>"
        f"{_excluded(withheld.excluded)}"
        f'<form method="post" action="/ask/approve">{hidden("key", key)}{hidden("approval", APPROVED_BY[denied.reason].value)}'
        f'{hidden("approve_usd", amount or "")}{_carried(question, values)}<button>{asked_for}</button></form>'
    ))


async def _answered(admin: Admin, key: str, question: str, chosen: Filter, values: Mapping) -> Response:
    try:
        made = await qa.ask(admin.core, admin.gateway, question, chosen, key, words=str(values.get("words") or "").strip() or None)
    except QueryTooLong as error:
        return refused(str(error))
    except ProviderFailed as error:
        again = f'<form method="post" action="/ask">{hidden("key", key)}{_carried(question, values)}<button>Ask again</button></form>'
        return page("Not answered", f"{_asked(question)}<p>The provider gave no answer: {escape(str(error))}</p>{again}", status=502)
    match made:
        case qa.NotFound(excluded=excluded):
            return page("Answer", f"{_asked(question)}<p>{qa.NOT_FOUND}</p>{_excluded(excluded)}")
        case qa.Withheld(denied=denied) if denied.reason in APPROVED_BY:
            return _confirmation(question, values, key, made)
        case qa.Withheld(denied=denied, excluded=excluded):
            return page("Not asked", f"{_asked(question)}<p>Nothing was sent: {escape(denied.detail)}.</p>{_excluded(excluded)}")
    citations_html = await admin.core.db.read(lambda snap: _citations(snap, made))
    return _answer_page(question, made, citations_html)


def _question(values: Mapping) -> tuple[str, str, Filter] | Response:
    """The key, the question and the filter a form sends, or the page that refuses it."""
    key = str(values.get("key") or "")
    if not qa.KEY.fullmatch(key):
        return refused("Ask from the ask page: the form names a request key it drew.")
    question = str(values.get("q") or "").strip()
    if not question:
        return refused("Type a question.")
    try:
        return key, question, parse_filter(values)
    except Unparsed as error:
        return refused(str(error))


def _no_gateway() -> Response:
    return page("Not asked", '<p class="warning">This Hub runs without a provider gateway; nothing can be asked.</p>', status=503)


@router.post("/ask")
async def ask_sent(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    parsed = _question(form)
    if isinstance(parsed, Response):
        return parsed
    if admin.gateway is None:
        return _no_gateway()
    key, question, chosen = parsed
    return await _answered(admin, key, question, chosen, form)


def _amount(text: str) -> Decimal | None:
    """What the confirmation page drew to approve: an amount of at least 0 USD, or empty for a price not known."""
    if not text:
        return None
    try:
        amount = Decimal(text)
    except InvalidOperation:
        raise ValueError("not an amount") from None
    if not amount.is_finite() or amount < 0:
        raise ValueError("not an amount")
    return amount


@router.post("/ask/approve")
async def approve_sent(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    parsed = _question(form)
    if isinstance(parsed, Response):
        return parsed
    key, question, chosen = parsed
    try:
        kind = ApprovalKind(str(form.get("approval") or ""))
        amount = _amount(str(form.get("approve_usd") or ""))
    except ValueError:
        return refused("Approve from the confirmation page: it names the approval and its amount.")
    if admin.gateway is None:
        return _no_gateway()
    await admin.core.db.write(lambda tx: approve(tx, key, kind, amount, at=admin.clock()))
    return await _answered(admin, key, question, chosen, form)


@router.post("/ask/note")
async def note_sent(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    seed, title = str(form.get("seed") or ""), str(form.get("title") or "")
    if not UUID.fullmatch(seed) or not title.strip():
        return refused("Save from the answer page: the form names the note it makes.")
    try:
        refs = json.loads(str(form.get("refs") or ""))
    except ValueError:
        refs = None
    if not isinstance(refs, list):
        return refused("Save from the answer page: the form holds the refs of the answer.")
    create = qa.note_create(seed, title, str(form.get("body") or ""), refs)
    violations = validate("mutation/mutation", create)
    if violations:
        return refused_lines([violation_line(violation) for violation in violations])
    return await applied_or_refused(admin, [create], f"/items/{create['id']}")
