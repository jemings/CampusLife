"""Questions in the local UI (#11 decision 8): the admin listener only, asked through the Hub's ProviderGateway.

- GET /ask: the question form, with the words to search for, the search filters and a nonce drawn for it; q, words and
  the filters may come filled in. No form holds a request key: the Hub makes it (qa.request_key) from a MAC, under a
  secret of this process (AdminAuth.form_mac), of the nonce, the question, the words and the filter, so a key is one
  question's, and an approval of it covers that question only.
- POST /ask: the answer (qa.ask), its citations with where each block is, and how many blocks the policy left out.
  A send the user is asked about first, or one past the budget, shows a confirmation page with what approving it
  approves, Estimate.approve_usd: the key's sends so far and this one, and a way back that approves nothing. A provider
  that is not set up, or a policy that stops the send, is said and ends there. A provider that gave no answer shows a
  form that asks again under the key; material gone in the middle (a purge) asks to ask again. An answer that was cut,
  or holds no text, was answered: asking again is a new question, a link to the form filled with this one, whose send
  is confirmed and budgeted as any first one (#228 decision 13).
- POST /ask/approve: asks the gateway again under the key, and approves only when it is withheld for the kind the form
  names with the very approve_usd the form shows (None only as None); then asks under the same key. Anything else is a
  new confirmation page, or what asking gives; nothing is approved for a question the Hub did not withhold.
- POST /ask/note: the answer saved as a note, one create through the Mutation applier, named from a seed the answer
  page drew so a second send writes nothing. The page signs the title, the body, the refs and the inputs with another form_mac,
  and only what it signed is saved. An answer that cites no block the Hub checked offers no save.

Every POST is a form of these pages, under the session and the Origin check of the admin listener (admin_auth). The
question, the answer and the blocks came from a user, a model or a file: each is escaped where it is written.
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from dataclasses import dataclass
from html import escape
from typing import TYPE_CHECKING
from urllib.parse import urlencode

from campuslife_contracts import validate
from fastapi import APIRouter, Request
from fastapi.responses import Response

from . import answers, evidence, qa
from .admin_page import page
from .db import Snapshot
from .item_admin import refused_lines, violation_line
from .item_form import hidden, new_id, normalized
from .providers import ProviderFailed
from .providers.approvals import ApprovalKind, approve
from .send_approval import APPROVED_BY, estimate_table, form_amount
from .providers.gateway import DenyReason
from .evidence import locator_text
from .review_admin import UUID, applied_or_refused, refused
from .search.analyzer import QueryTooLong
from .search.scope import Filter
from .search_admin import FILTERS, Unparsed, choices, files_of, filter_fields, parse_filter

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()



def _admin(request: Request) -> Admin:
    return request.app.state.admin


QUESTION = "campuslife-qa-question"
"""The purpose of the MAC a request key is made of."""
NOTE = "campuslife-qa-note"
"""The purpose of the MAC a note form is signed with."""
SET_UP = (
    "<p>Set the provider for generate among the Hub's provider settings; one outside this computer also needs its key, "
    "stored with <code>campuslife-hub provider-key set &lt;provider&gt;</code>.</p>"
)


@dataclass(frozen=True)
class _Asking:
    """A question as its form sends it, parsed, and the request key the Hub makes of it."""

    nonce: str
    question: str
    words: str
    chosen: Filter
    filters: Mapping[str, str]
    """The filter fields as sent, to carry to the next form."""
    key: str


def _asking(admin: Admin, values: Mapping) -> _Asking | Response:
    """The question a form sends, or the page that refuses it."""
    nonce = str(values.get("nonce") or "")
    if not UUID.fullmatch(nonce):
        return refused("Ask from the ask page: the form names a nonce it drew.")
    question = normalized(str(values.get("q") or "")).strip()
    if not question:
        return refused("Type a question.")
    words = normalized(str(values.get("words") or "")).strip()
    try:
        chosen = parse_filter(values)
    except Unparsed as error:
        return refused(str(error))
    key = qa.request_key(admin.auth.form_mac(QUESTION, nonce, question, words, qa.filter_text(chosen)))
    filters = {name: str(values.get(name)) for name in FILTERS if values.get(name)}
    return _Asking(nonce, question, words, chosen, filters, key)


def _carried(asking: _Asking) -> str:
    """The question, its words and its filters as hidden fields, for a form that asks it again."""
    sent = {"nonce": asking.nonce, "q": asking.question, **({"words": asking.words} if asking.words else {}), **asking.filters}
    return "".join(hidden(name, value) for name, value in sent.items())


def _filled(asking: _Asking) -> str:
    """The address of the ask page holding the question, its words and its filters. Escaped."""
    return escape("/ask?" + urlencode({"q": asking.question, **({"words": asking.words} if asking.words else {}), **asking.filters}))


def _back(asking: _Asking) -> str:
    """The ask page holding the question again: the way out of a confirmation, approving nothing (D8)."""
    return f'<p><a href="{_filled(asking)}">Cancel</a> <small>nothing is sent or approved</small></p>'


def _anew(asking: _Asking) -> str:
    """The way to ask an answered question once more, as a new one."""
    return f'<p><a href="{_filled(asking)}">Ask again</a> <small>opens the question filled in; asking it is a new send, which costs again</small></p>'


def excluded_html(excluded: int) -> str:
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
        f'{unset}<form method="post" action="/ask">{hidden("nonce", new_id())}'
        f'<p><label>Question <input type="text" name="q" value="{escape(params.get("q") or "")}" size="60" autofocus></label> <button>Ask</button></p>'
        f'<p><label>Search for <input type="search" name="words" value="{escape(params.get("words") or "")}" size="30"></label> '
        "<small>the words the blocks hold, every one of them, as on the Search page; empty, the question's words</small></p>"
        f"<p>{fields}</p></form>"
        "<p><small>The answer is written from the text of your files a search for the question finds, and only from the "
        "blocks whose cloud_policy lets them go to the provider set for generate: cloud_allowed to one outside this "
        "computer, local_only too to one inside it, blocked to none. The answer is not kept unless you save it as a Note.</small></p>"
    ))


def citations_html(snap: Snapshot, answer: qa.Answer) -> str:
    rows = []
    for cited in answer.cited:
        places = [(f"{files_of(snap, locator['blob'])} <small>{escape(locator_text(dict(locator)))}</small>" if "blob" in locator
                   else escape(locator_text(dict(locator)))) + evidence.player(evidence.place(snap, locator)) for locator in cited.locators]
        cut = f' <small class="fact">{cited.warning}</small>' if cited.warning else ""
        rows.append(f'<li id="cite-{cited.number}">{"; ".join(places) or "a block with no place"}{cut}</li>')
    return f'<ol class="citations">{"".join(rows)}</ol>' if rows else ""


def _note_form(admin: Admin, question: str, answer: qa.Answer, seed: str) -> str:
    """The save form of an answer, its title, body, refs and inputs signed so /ask/note takes only these."""
    body, refs = normalized(qa.note_body(answer)), normalized(json.dumps(qa.note_refs(answer), ensure_ascii=False))
    inputs = json.dumps(answer.input_artifacts)
    signature = admin.auth.form_mac(NOTE, question, body, refs, inputs)
    return (
        f'<form method="post" action="/ask/note">{hidden("seed", seed)}{hidden("title", question)}{hidden("body", body)}'
        f'{hidden("refs", refs)}{hidden("inputs", inputs)}{hidden("signature", signature)}<button>Note로 저장</button></form>'
    )


def answer_html(admin: Admin, title: str, answer: qa.Answer, cited: str, *, of: str = "question", seed: str | None = None) -> str:
    """The answer with its citations (cited, from citations_html), what was taken out and left out of it, and its save
    form under the note's title: of names the request in the words, and seed the note (one drawn here by default)."""
    written = "".join(escape(text) + (f'<sup><a href="#cite-{number}">{number}</a></sup>' if number is not None else "") for text, number in answer.pieces)
    dropped = (
        f'<p class="warning">Took out {answer.dropped} citation mark{"s" if answer.dropped != 1 else ""} the Hub could not check '
        f"against the blocks this {of} sent.</p>" if answer.dropped else ""
    )
    cut = f'<p class="warning">{qa.CUT[answer.cut]}</p>' if answer.cut is not None else ""
    if answer.cited:
        save = cut + _note_form(admin, title, answer, seed or new_id())
    else:
        save = '<p class="warning">Hub가 확인한 근거가 없습니다: the answer cites none of the blocks sent, so it is not saved as a Note.</p>'
    return f'{cut}<p class="answer">{written}</p>{dropped}{cited}{excluded_html(answer.excluded)}{save}'


def _confirmation(asking: _Asking, withheld: qa.Withheld) -> Response:
    denied = withheld.denied
    shown = denied.estimate.to_json()
    amount = shown["approve_usd"]
    asked_for = f"Approve {escape(amount)} USD for this question" if amount is not None else "Approve a send whose price is not known"
    why = "the monthly budget or the cap of one question" if denied.reason is DenyReason.BUDGET_BLOCKED else "sends to this provider are confirmed first"
    return page("Approve the send", (
        f"{_asked(asking.question)}<p>{escape(denied.detail)}: {why}.</p>"
        + estimate_table(shown, "question", f"<tr><th>Blocks sent</th><td>{len(denied.estimate.inputs)} file{'s' if len(denied.estimate.inputs) != 1 else ''}</td></tr>")
        + f"{excluded_html(withheld.excluded)}"
        f'<form method="post" action="/ask/approve">{hidden("approval", APPROVED_BY[denied.reason].value)}'
        f'{hidden("approve_usd", amount or "")}{_carried(asking)}<button>{asked_for}</button></form>{_back(asking)}'
    ))


def _again(asking: _Asking) -> str:
    return f'<form method="post" action="/ask">{_carried(asking)}<button>Ask again</button></form>'


async def _ask(admin: Admin, asking: _Asking) -> qa.Answer | qa.NoText | qa.NotFound | qa.NotSetUp | qa.Withheld | Response:
    """What asking the question gives, or the page for a question that could not be asked."""
    try:
        return await qa.ask(admin.core, admin.gateway, asking.question, asking.chosen, asking.key, words=asking.words or None)
    except QueryTooLong as error:
        return refused(str(error))
    except ProviderFailed as error:
        return page("Not answered", f"{_asked(asking.question)}<p>The provider gave no answer: {escape(str(error))}</p>{_again(asking)}", status=502)
    except qa.MaterialChanged:
        return page("Not asked", f"{_asked(asking.question)}<p>자료가 바뀌었습니다. 다시 물어 주세요: a file the question was to be "
                    f"answered from changed while it was asked, and nothing was sent.</p>{_again(asking)}", status=409)


async def _shown(admin: Admin, asking: _Asking, made: qa.Answer | qa.NoText | qa.NotFound | qa.NotSetUp | qa.Withheld | Response) -> Response:
    question = asking.question
    match made:
        case Response():
            return made
        case qa.NotSetUp(detail=detail):
            return page("Not asked", f"{_asked(question)}<p>Nothing was asked: {escape(detail)}.</p>{SET_UP}")
        case qa.NotFound(excluded=excluded):
            return page("Answer", f"{_asked(question)}<p>{qa.NOT_FOUND}</p>{excluded_html(excluded)}")
        case qa.NoText(cut=cut, excluded=excluded):
            return page("Not answered", f'{_asked(question)}<p class="warning">{qa.NO_TEXT[cut]}</p>{excluded_html(excluded)}{_anew(asking)}', status=502)
        case qa.Withheld(denied=denied) if denied.reason in APPROVED_BY:
            return _confirmation(asking, made)
        case qa.Withheld(denied=denied, excluded=excluded):
            return page("Not asked", f"{_asked(question)}<p>Nothing was sent: {escape(denied.detail)}.</p>{excluded_html(excluded)}")
    cited = await admin.core.db.read(lambda snap: citations_html(snap, made))
    again = _anew(asking) if made.cut is not None else ""
    return page("Answer", _asked(question) + answer_html(admin, question, made, cited) + again)


def no_gateway() -> Response:
    return page("Not asked", '<p class="warning">This Hub runs without a provider gateway; nothing can be asked.</p>', status=503)


@router.post("/ask")
async def ask_sent(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    asking = _asking(admin, form)
    if isinstance(asking, Response):
        return asking
    if admin.gateway is None:
        return no_gateway()
    return await _shown(admin, asking, await _ask(admin, asking))


@router.post("/ask/approve")
async def approve_sent(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    asking = _asking(admin, form)
    if isinstance(asking, Response):
        return asking
    try:
        kind = ApprovalKind(str(form.get("approval") or ""))
        amount = form_amount(str(form.get("approve_usd") or ""))
    except ValueError:
        return refused("Approve from the confirmation page: it names the approval and its amount.")
    if admin.gateway is None:
        return no_gateway()
    made = await _ask(admin, asking)
    if not (isinstance(made, qa.Withheld) and made.denied.reason in APPROVED_BY):
        return await _shown(admin, asking, made)
    if APPROVED_BY[made.denied.reason] is not kind or made.denied.estimate.approve_usd != amount:
        return _confirmation(asking, made)
    await admin.core.db.write(lambda tx: approve(tx, asking.key, kind, amount, at=admin.clock()))
    return await _shown(admin, asking, await _ask(admin, asking))


@router.post("/ask/note")
async def note_sent(request: Request) -> Response:
    admin = _admin(request)
    form = await request.form()
    seed = str(form.get("seed") or "")
    title, body, refs, inputs = (normalized(str(form.get(name) or "")) for name in ("title", "body", "refs", "inputs"))
    if not UUID.fullmatch(seed) or not admin.auth.form_mac_matches(str(form.get("signature") or ""), NOTE, title, body, refs, inputs):
        return refused("Save from the answer page: only the answer it shows, as it shows it, is saved.")
    create = qa.note_create(seed, title, body, json.loads(refs), input_artifacts=json.loads(inputs))
    violations = validate("mutation/mutation", create)
    if violations:
        return refused_lines([violation_line(violation) for violation in violations])
    return await applied_or_refused(admin, [create], f"/items/{create['id']}")
