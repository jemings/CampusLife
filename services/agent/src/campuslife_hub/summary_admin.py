"""The summary of a period in the local UI (#66 decision 9): the admin listener only.

- GET /summary: the form, a course and two dates. With those filled in, the confirmation page: the notes that would go,
  how many the policy holds back, how many lectures have no note, what the cap leaves out, the provider, the cost, and
  a form with the request key. A GET sends and records nothing.
- POST /summary: the send that page confirms, whatever the settings say about asking first. It goes only when the Hub
  would draw the very same page now (the key, the amount and the approval asked for); otherwise the page is drawn anew.
  What the gateway asks approval for is approved for that key first, as Ask does. When the policy turns the send
  down, as when the names in it may not go any more, the page is drawn anew without what it holds back (#228
  decision 6).
- A key is sent once. Two sends of one form at a time share one task (Admin.summarizing) and both show its answer. A
  later one finds the send in the audit log and says what came of it. Trying again is a new page with a new key.
- The answer, its citations and its save form are Ask's (qa_admin.answer_html, POST /ask/note). The Note is named from
  the key, so however many pages show the answer, it is saved once.

What the notes, the user and the model wrote is escaped where it is written.
"""

from __future__ import annotations

import asyncio
import unicodedata
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from datetime import timedelta
from decimal import Decimal
from html import escape
from typing import TYPE_CHECKING
from urllib.parse import urlencode

from fastapi import APIRouter, Request
from fastapi.responses import Response

from . import qa, qa_admin, summaries
from .admin_page import page
from .clock import DISPLAY_ZONE
from .item_form import hidden, in_display_zone, normalized
from .providers import ProviderFailed
from .providers.approvals import ApprovalKind, approve
from .providers.gateway import DenyReason
from .providers.spending import Send
from .review_admin import refused
from .search_admin import Unparsed, choices, parse_filter
from .send_approval import APPROVED_BY, estimate_table, form_amount
from .summaries import Going, Period, Plan

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()
FIRST_DAYS = timedelta(days=6)
"""How far back from today the empty form's period starts."""
PURGE_NOTE = (
    "<p><small>When a recording or file it rests on is purged later, the Note stays and the purge page does not list "
    "it: delete it yourself if it has to go too.</small></p>"
)


def _admin(request: Request) -> Admin:
    return request.app.state.admin


@dataclass(frozen=True)
class _Confirmed:
    """What the confirmation page's form sends."""

    period: Period
    key: str
    amount: Decimal | None
    approval: ApprovalKind | None


@dataclass(frozen=True)
class _Changed:
    """The Hub would draw another confirmation page now."""

    planned: Plan


@dataclass(frozen=True)
class _SentBefore:
    send: Send


@dataclass(frozen=True)
class _Answered:
    planned: Plan
    answer: qa.Answer


@dataclass(frozen=True)
class _Withheld:
    planned: Plan
    withheld: qa.Withheld


@dataclass(frozen=True)
class _Failed:
    said: str


type _Outcome = _Answered | _Withheld | _Changed | _SentBefore | _Failed | summaries.Nothing | qa.NotSetUp


def _period(values: Mapping) -> Period:
    chosen = parse_filter({name: str(values.get(name) or "") for name in ("course", "from", "to")})
    if chosen.course is None or chosen.dates is None or chosen.dates.first is None or chosen.dates.last is None:
        raise Unparsed("Choose a course, a first day and a last day.")
    return Period(chosen.course, chosen.dates)


def _fields(period: Period) -> dict[str, str]:
    return {"course": period.course_id, "from": period.dates.first.isoformat(), "to": period.dates.last.isoformat()}


def _look_again(period: Period, said: str = "Look again") -> str:
    return f'<p><a href="/summary?{escape(urlencode(_fields(period)))}">{escape(said)}</a> <small>shows what would go and its cost; nothing is sent yet</small></p>'


def _of(course: str, period: Period) -> str:
    return f"<p><strong>{escape(course)}</strong>, {period.dates.first} to {period.dates.last} <small>both days included, Asia/Seoul</small></p>"


def _without_note(count: int) -> str:
    said = "1 lecture of the period has no AI note and is" if count == 1 else f"{count} lectures of the period have no AI note and are"
    return f'<p class="warning">{said} left out.</p>' if count else ""


def _left_out(planned: Plan) -> str:
    total = sum(each.blocks for each in planned.going)
    return (
        f'<p class="warning">{planned.left_out} of the {total} blocks of these notes do not fit in one summary and are left out, the latest '
        "lectures first. A shorter period holds them.</p>" if planned.left_out else ""
    )


def _resting_on_cut(planned: Plan) -> str:
    count = planned.resting_on_cut
    return (f'<p class="warning">잘린 입력으로 쓴 노트 {count}개: a photo or a page the note{"s rest" if count > 1 else " rests"} on was not read to its end, '
            "and the note's page says so.</p>" if count else "")


def _rows(notes: Iterable[Going]) -> str:
    rows = []
    for each in notes:
        said = []
        if 0 < each.sent < each.blocks:
            said.append(f"{each.sent} of its {each.blocks} blocks {'go' if each.sent > 1 else 'goes'}")
        if each.rewriting and each.sent:
            said.append("being written again; the note it has now goes")
        rows.append(f'<li>{escape(each.session.date)} <a href="/lectures/{escape(each.session.id)}">{escape(each.session.title)}</a>'
                    + (f" <small>{escape('; '.join(said))}</small>" if said else "") + "</li>")
    return "".join(rows)


def _names_stay(planned: Plan) -> str:
    why = (
        f"an open conflict asks for {escape(planned.names_conflict)} as the course's default cloud_policy (settle it on the "
        '<a href="/conflicts">Conflicts page</a>), which' if planned.names_conflict is not None else "the course's default cloud_policy"
    )
    return (f'<p class="warning">과목과 강의 이름은 보내지 않습니다: {why} does not let them go to this provider. The notes go under their '
            "dates alone. 노트의 글에 적힌 이름은 그대로 갑니다.</p>")


def _going(planned: Plan) -> str:
    stay = [each for each in planned.going if not each.sent]
    apart = f'<h2>AI notes of which nothing goes</h2><ul id="stay">{_rows(stay)}</ul>' if stay else ""
    names = "" if planned.names else _names_stay(planned)
    return (f'<h2>The AI notes that go</h2><ul id="notes">{_rows(each for each in planned.going if each.sent)}</ul>'
            "<p><small>Of a quiz only its question goes: 선택지와 답, 해설은 보내지 않습니다.</small></p>" + names + apart)


def _came_of(send: Send) -> str:
    at = in_display_zone(send.at)
    if send.result is None:
        return f"sent {at}; it is not known whether it was answered: it may be on its way still, or the Hub stopped before the answer came"
    return f"sent {at}; the provider gave no answer" if "failed" in send.result else f"sent {at} and answered"


def _before(planned: Plan) -> str:
    if not planned.before:
        return ""
    rows = "".join(f"<li>{escape(_came_of(send))}</li>" for send in planned.before)
    return f'<div class="warning"><p>The very same was sent before. Sending it again asks the provider anew and costs again.</p><ul>{rows}</ul></div>'


def _confirmation(period: Period, planned: Plan, *, denied: qa.Denied | None, changed: bool = False) -> Response:
    if denied is not None and denied.reason not in APPROVED_BY:
        return page("Not sent", f"{_of(planned.course, period)}<p>Nothing was sent: {escape(denied.detail)}.</p>"
                    f"{qa_admin.excluded_html(planned.excluded)}{qa_admin.SET_UP if denied.reason is DenyReason.NOT_SET_UP else ''}{_look_again(period)}")
    shown = (denied.estimate if denied is not None else planned.estimate).to_json()
    amount, approval = shown["approve_usd"], APPROVED_BY[denied.reason].value if denied is not None else ""
    why = "<p>It would pass the monthly budget or the cap of one summary; sending it approves that.</p>" if approval == ApprovalKind.BUDGET.value else ""
    cost = f"for up to {escape(amount)} USD" if amount is not None else "at a price that is not known"
    where = "on this computer" if shown["local"] else "outside this computer"
    return page("Summarize a period", (
        ('<p class="warning">What would go has changed since the page you sent from was drawn. Nothing was sent; look at it again.</p>' if changed else "")
        + f"{_of(planned.course, period)}{qa_admin.excluded_html(planned.excluded)}{_without_note(planned.without_note)}"
        f"{_going(planned)}{_left_out(planned)}{_resting_on_cut(planned)}{_before(planned)}"
        f"<h2>To whom and at what cost</h2>{estimate_table(shown, 'summary', f'<tr><th>Where</th><td>{where}</td></tr>')}{why}"
        f'<form method="post" action="/summary">{"".join(hidden(name, value) for name, value in _fields(period).items())}'
        f'{hidden("key", planned.key)}{hidden("approval", approval)}{hidden("approve_usd", amount or "")}'
        f"<button>Send {cost}</button></form>"
        '<p><a href="/summary">Cancel</a> <small>nothing is sent or approved</small></p>'
    ))


def _nothing(period: Period, nothing: summaries.Nothing) -> Response:
    if nothing.too_long:
        why = "<p>Nothing to summarize: not even the first block of the notes fits in one summary.</p>"
    elif nothing.excluded or nothing.without_note:
        why = "<p>Nothing to summarize: no AI note of the period can go.</p>"
    else:
        why = "<p>Nothing to summarize: no lecture of the course is on these days.</p>"
    return page("Summarize a period", f"{_of(nothing.course, period)}{why}{qa_admin.excluded_html(nothing.excluded)}{_without_note(nothing.without_note)}"
                '<p><a href="/summary">Another period</a></p>')


def _title(planned: Plan, period: Period) -> str:
    """The Note's title: the course's in one line, as POST /ask/note reads the form it is signed in."""
    course = "".join(" " if unicodedata.category(char) == "Cc" else char for char in normalized(planned.course))
    return f"{' '.join(course.split())} {period.dates.first} – {period.dates.last} 요약"


async def _shown(admin: Admin, period: Period, outcome: _Outcome) -> Response:
    match outcome:
        case summaries.Nothing():
            return _nothing(period, outcome)
        case qa.NotSetUp(detail=detail):
            return page("Not sent", f"<p>Nothing was sent: {escape(detail)}.</p>{qa_admin.SET_UP}")
        case _Changed(planned=planned):
            return _confirmation(period, planned, denied=planned.denied, changed=True)
        case _Withheld(planned=planned, withheld=withheld):
            return _confirmation(period, planned, denied=withheld.denied)
        case _SentBefore(send=send):
            return page("Already sent", f"<p>This was already sent, and it is not sent again: {escape(_came_of(send))}.</p>"
                        "<p>An answer is kept only as the Note you save of it, from the page that showed it.</p>" + _look_again(period), status=409)
        case _Failed(said=said):
            return page("No summary", f"<p>The provider gave no answer: {escape(said)}</p>{_look_again(period, 'Try again')}", status=502)
    planned, answer = outcome.planned, outcome.answer
    cited = await admin.core.db.read(lambda snap: qa_admin.citations_html(snap, answer))
    seed = planned.key.partition(":")[2]
    return page("Summary", _of(planned.course, period) + _without_note(planned.without_note) + _left_out(planned) + _resting_on_cut(planned)
                + qa_admin.answer_html(admin, _title(planned, period), answer, cited, of="summary", seed=seed, saving=PURGE_NOTE)
                + _look_again(period, "Summarize again"))


async def _send(admin: Admin, confirmed: _Confirmed) -> _Outcome:
    """Send what was confirmed, if it was not sent already and the Hub would still ask the same."""
    earlier = await admin.core.db.read(lambda snap: summaries.sent_under(snap, confirmed.key))
    if earlier is not None:
        return _SentBefore(earlier)
    planned = await summaries.plan(admin.core, admin.gateway, confirmed.period)
    if not isinstance(planned, Plan):
        return planned
    denied = planned.denied
    if denied is not None and denied.reason not in APPROVED_BY:
        return _Withheld(planned, qa.Withheld(denied, planned.excluded))
    needed = None if denied is None else APPROVED_BY[denied.reason]
    if (planned.key, planned.estimate.approve_usd, needed) != (confirmed.key, confirmed.amount, confirmed.approval):
        return _Changed(planned)
    if needed is not None:
        await admin.core.db.write(lambda tx: approve(tx, planned.key, needed, confirmed.amount, at=admin.clock()))
    try:
        made = await summaries.send(admin.gateway, planned)
    except ProviderFailed as error:
        return _Failed(str(error))
    if isinstance(made, qa.Withheld):
        if made.denied.reason is DenyReason.POLICY_BLOCKED:
            anew = await summaries.plan(admin.core, admin.gateway, confirmed.period)
            return _Changed(anew) if isinstance(anew, Plan) else anew
        return _Withheld(planned, made)
    if isinstance(made, qa.NoText):
        return _Failed(qa.NO_TEXT[made.cut])
    if not "".join(text for text, _ in made.pieces).strip():
        return _Failed(qa.NO_TEXT[made.cut])
    return _Answered(planned, made)


def _gone(period: Period) -> Response:
    return page("Not sent", "<p>자료가 바뀌었습니다: a note or a lecture of the period is gone since, and nothing was sent.</p>" + _look_again(period), status=409)


@router.get("/summary")
async def summary_page(request: Request) -> Response:
    admin, params = _admin(request), request.query_params
    if any(name in params for name in ("course", "from", "to")):
        try:
            period = _period(params)
        except Unparsed as error:
            return refused(str(error))
        if admin.gateway is None:
            return qa_admin.no_gateway()
        try:
            planned = await summaries.plan(admin.core, admin.gateway, period)
        except summaries.NoCourse:
            return refused("That course is not there, or is in the trash.")
        except qa.MaterialChanged:
            return _gone(period)
        return _confirmation(period, planned, denied=planned.denied) if isinstance(planned, Plan) else await _shown(admin, period, planned)
    today = admin.clock().astimezone(DISPLAY_ZONE).date()
    courses = (await admin.core.db.read(choices))["course"]
    listed = "".join(f'<option value="{escape(course_id)}">{escape(title)}</option>' for course_id, title in courses)
    unset = "" if admin.gateway is not None else '<p class="warning">This Hub runs without a provider gateway; nothing can be summarized.</p>'
    return page("Summarize a period", (
        f'{unset}<form method="get" action="/summary"><p><label>Course <select name="course" required>{listed}</select></label> '
        f'<label>From <input type="date" name="from" value="{today - FIRST_DAYS}" required></label> '
        f'<label>To <input type="date" name="to" value="{today}" required></label> <button>Look</button></p></form>'
        "<p><small>The summary is written from the AI notes of the course's lectures on these days, both included. The next "
        "page shows which notes go, to whom and at what cost; nothing is sent before you confirm it there. The summary is "
        "not kept unless you save it as a Note.</small></p>"
    ))


@router.post("/summary")
async def summary_sent(request: Request) -> Response:
    admin, form = _admin(request), await request.form()
    try:
        period = _period(form)
        amount = form_amount(str(form.get("approve_usd") or ""))
        approval = ApprovalKind(str(form["approval"])) if form.get("approval") else None
    except ValueError:
        return refused("Send from the confirmation page: it names the period, the approval and its amount.")
    key = str(form.get("key") or "")
    if not summaries.KEY.fullmatch(key):
        return refused("Send from the confirmation page: it names the request.")
    if admin.gateway is None:
        return qa_admin.no_gateway()
    task = admin.summarizing.get(key)
    if task is None:
        task = asyncio.create_task(_send(admin, _Confirmed(period, key, amount, approval)))
        admin.summarizing[key] = task
        task.add_done_callback(lambda _: admin.summarizing.pop(key, None))
    try:
        outcome = await asyncio.shield(task)
    except summaries.NoCourse:
        return refused("That course is not there, or is in the trash.")
    except qa.MaterialChanged:
        return _gone(period)
    return await _shown(admin, period, outcome)
