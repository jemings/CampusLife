"""Flashcards on the admin listener (#66 decisions 4 and 8); the session page of a note makes them (lecture_admin).

- GET /cards[?course=<id>]: the cards due today in DISPLAY_ZONE, those often got wrong by their lapses, and the exams
  to come, each with the review of its course's cards.
- GET /cards/review[?course=<id>][&all=1][&after=<card id>]: a card at a time, its answer behind 답 보기 with the four
  ratings. With all, every card, due or not, as before an exam. Without run it draws one and answers with its address.
- POST /cards/{id}/recall: one recall at the Hub's clock, then the next card.

A run is one pass through a review. The recall of a card in it and its Mutation are named from the run and the card, so
the card counts once in a run however often its form is sent or its page is drawn again.
"""

from __future__ import annotations

import json
from collections import Counter
from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import date
from html import escape
from typing import TYPE_CHECKING
from urllib.parse import urlencode

from fastapi import APIRouter, Request
from fastapi.responses import RedirectResponse, Response

from . import agenda, cards, evidence, store
from .admin_page import page
from .cards import Card
from .clock import DISPLAY_ZONE, instant
from .db import Snapshot
from .item_form import derived, hidden, new_id
from .review_admin import UUID, answer, apply_as_hub, outcome_of, refs_of, refused
from .search_admin import choices
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .admin import Admin

router = APIRouter()

ROWS = 200
"""Of each list, the most the page shows."""
WHERE_MADE = 'The page of a <a href="/lectures">lecture session</a> with an AI note makes them: <strong>Make cards</strong>.'


def _admin(request: Request) -> Admin:
    return request.app.state.admin


def _today(admin: Admin) -> date:
    return admin.clock().astimezone(DISPLAY_ZONE).date()


@dataclass(frozen=True)
class _Review:
    """What a review goes through."""

    run: str
    course: str
    every: bool

    def at(self, after: str = "") -> str:
        asked = {"run": self.run, "course": self.course, "all": "1" if self.every else "", "after": after}
        said = urlencode({name: value for name, value in asked.items() if value})
        return f"/cards/review{'?' if said else ''}{said}"

    def recall_id(self, card_id: str) -> str:
        return derived(self.run, f"recall/{card_id}", 0)

    def mutation_id(self, card_id: str) -> str:
        return derived(self.run, f"recall-mutation/{card_id}", 0)


def _review(params: Mapping[str, object]) -> _Review | None:
    """The review a query or a form names, its run empty when it names none; None when it cannot be read."""
    run, course = str(params.get("run") or ""), str(params.get("course") or "")
    if any(each and not UUID.fullmatch(each) for each in (run, course)):
        return None
    return _Review(run, course, params.get("all") == "1")


def _title(snap: Snapshot, item_id: str | None) -> str:
    item = store.get(snap, EntityRef(Entity.ITEM, item_id)) if item_id else None
    return item["title"] if item else ""


def _table(rows: Sequence[str], headings: Sequence[str]) -> str:
    more = f"<p><small>{len(rows) - ROWS} more.</small></p>" if len(rows) > ROWS else ""
    return f"<table><tr>{''.join(f'<th>{heading}</th>' for heading in headings)}</tr>{''.join(rows[:ROWS])}</table>{more}"


def _row(snap: Snapshot, card: Card, said: str) -> str:
    return (f'<tr><td><a href="/items/{escape(card.item["id"])}">{escape(card.item["title"])}</a></td>'
            f"<td>{escape(_title(snap, card.course))}</td><td>{escape(said)}</td></tr>")


def _next(card: Card) -> str:
    return "new" if card.schedule is None else card.schedule.next_on or "never"


def _due(snap: Snapshot, deck: Sequence[Card], today: date, course: str) -> str:
    due = sorted((card for card in deck if card.due(today)), key=lambda card: (card.schedule is None, _next(card), card.item["id"]))
    if not deck:
        return f"<p>No cards{' of this course' if course else ''} yet. {WHERE_MADE}</p>"
    if not due:
        ahead = min((card.schedule.next_on for card in deck if card.schedule and card.schedule.next_on), default=None)
        held = "1 card" if len(deck) == 1 else f"{len(deck)} cards"
        coming = f"the next one is due on {ahead}" if ahead else "none has a day to come"
        return f'<p>No card is due. You have {held}; {coming}.</p><p><a href="{escape(_Review("", course, True).at())}">Review all {len(deck)}</a>, due or not.</p>'
    return (f'<p><a href="{escape(_Review("", course, False).at())}">Start the review</a></p>'
            + _table([_row(snap, card, _next(card)) for card in due], ("Card", "Course", "Due")))


def _wrong(snap: Snapshot, deck: Sequence[Card]) -> str:
    wrong = sorted((card for card in deck if card.schedule and card.schedule.lapses), key=lambda card: (-card.schedule.lapses, card.item["title"]))
    if not wrong:
        return "<p>No card was got wrong yet.</p>"
    return _table([_row(snap, card, str(card.schedule.lapses)) for card in wrong], ("Card", "Course", "Times wrong"))


def _live_exams(snap: Snapshot) -> list[dict]:
    return [json.loads(data) for (data,) in snap.execute(
        "SELECT data FROM items WHERE json_extract(data, '$.kind') = 'exam' AND json_extract(data, '$.deleted_at') IS NULL")]


def _exams(snap: Snapshot, deck: Sequence[Card], today: date, course: str) -> str:
    """The exams of today or later, or without a date, the first first."""
    counted, listed = Counter(card.course for card in deck), []
    for exam in _live_exams(snap):
        of, days = exam["fields"].get("course_id"), agenda.days_of(exam)
        if (course and of != course) or (days and all(each.last is not None and each.last < today for each in days)):
            continue
        day = min((each.first for each in days if each.first is not None), default=None)
        listed.append((day is None, day or today, exam, of))
    rows = []
    for undated, day, exam, of in sorted(listed, key=lambda each: (each[0], each[1], each[2]["id"])):
        review = f'<a href="{escape(_Review("", of, True).at())}">Review all {counted[of]}</a>' if counted[of] else "No cards yet"
        rows.append(f'<tr><td>{"" if undated else day.isoformat()}</td><td>{escape(exam["title"])}</td><td>{escape(_title(snap, of))}</td><td>{review}</td></tr>')
    return _table(rows, ("Date", "Exam", "Course", "Cards")) if rows else "<p>No exam is coming.</p>"


def _overview(snap: Snapshot, today: date, course: str) -> str:
    deck = [card for card in cards.deck(snap) if not course or card.course == course]
    options = "".join(f'<option value="{escape(value)}"{" selected" if value == course else ""}>{escape(title)}</option>'
                      for value, title in choices(snap)["course"])
    whole = (f'<p><a href="{escape(_Review("", course, True).at())}">Review all {len(deck)} cards of this course</a>, due or not.</p>'
             if course and deck else "")
    return (
        '<form method="get" action="/cards"><label>Course <select name="course"><option value="">any</option>'
        f"{options}</select></label> <button>Show</button></form>"
        f'<h2>Due today</h2><section id="due">{_due(snap, deck, today, course)}</section>'
        f'<h2>Often got wrong</h2><section id="wrong">{_wrong(snap, deck)}</section>'
        f'<h2>Before an exam</h2>{whole}<section id="exams">{_exams(snap, deck, today, course)}</section>'
    )


@router.get("/cards")
async def cards_page(request: Request) -> Response:
    admin, asked = _admin(request), _review(request.query_params)
    if asked is None:
        return refused("A course is named by its id.")
    return page("Cards", await admin.core.db.read(lambda snap: _overview(snap, _today(admin), asked.course)))


def _front(card: dict) -> str:
    mcq = card["fields"].get("mcq")
    listed = f"<ol>{''.join(f'<li>{escape(choice)}</li>' for choice in mcq['choices'])}</ol>" if mcq else ""
    return f'<p class="answer"><strong>{escape(card["title"])}</strong></p>{listed}'


def _back(snap: Snapshot, card: dict, quotes: Mapping[str, list[evidence.Quote]]) -> str:
    mcq, body = card["fields"].get("mcq"), card.get("body")
    said = [f"<p>{mcq['answer'] + 1}. {escape(mcq['choices'][mcq['answer']])}</p>"] if mcq else []
    if body:
        said.append(f'<p class="answer">{escape(body)}</p>')
    if not said:
        said.append("<p><small>This card has no written answer; check yours against what it rests on.</small></p>")
    return "".join(said) + evidence.html(snap, _locators(card), quotes)


def _locators(card: dict) -> list[dict]:
    return [locator for ref in refs_of(card) for locator in ref["locators"]]


def _card_page(snap: Snapshot, review: _Review, card: Card, quotes: Mapping[str, list[evidence.Quote]]) -> str:
    card_id = card.item["id"]
    course = _title(snap, card.course)
    parts = [f"<p><small>{escape(course)}</small></p>" if course else "", _front(card.item)]
    given = cards.recall(snap, review.recall_id(card_id))
    if given is not None:
        parts.append(f"<details><summary>답 보기</summary>{_back(snap, card.item, quotes)}</details>"
                     f"<p>You rated it {given['rating'].capitalize()} in this review.</p>"
                     f'<p><a href="{escape(review.at(card_id))}">Next card</a> · '
                     f'<a href="{escape(_Review("", review.course, review.every).at())}">Start a new review</a></p>')
        return "".join(parts)
    buttons = " ".join(f'<button name="rating" value="{rating}">{rating.capitalize()}</button>' for rating in cards.RATINGS)
    parts.append(
        f"<details><summary>답 보기</summary>{_back(snap, card.item, quotes)}"
        f'<form method="post" action="/cards/{escape(card_id)}/recall">{hidden("run", review.run)}{hidden("course", review.course)}'
        f'{hidden("all", "1" if review.every else "")}<p>{buttons}</p></form></details><p><a href="{escape(review.at(card_id))}">Skip</a></p>'
    )
    if review.every:
        parts.append("<p><small>Every card, due or not. A pass before its day does not put off when a card is next due.</small></p>")
    return "".join(parts)


@router.get("/cards/review")
async def review_page(request: Request) -> Response:
    admin, review = _admin(request), _review(request.query_params)
    after = request.query_params.get("after") or ""
    if review is None or (after and not UUID.fullmatch(after)):
        return refused("Start a review from the Cards page.")
    if not review.run:
        return RedirectResponse(_Review(new_id(), review.course, review.every).at(after), status_code=303)
    today = None if review.every else _today(admin)
    card = await admin.core.db.read(lambda snap: cards.next_card(snap, course=review.course or None, after=after, today=today))
    if card is None:
        return page("Review", '<p>No more cards in this review.</p><p><a href="/cards">Back to the cards</a></p>')
    quotes = await evidence.quotes(admin.core, _locators(card.item))
    return page("Review", await admin.core.db.read(lambda snap: _card_page(snap, review, card, quotes)))


@router.post("/cards/{card_id}/recall")
async def recall_form(request: Request, card_id: str) -> Response:
    admin, form = _admin(request), await request.form()
    review, rating = _review(form), form.get("rating")
    if review is None or not review.run or rating not in cards.RATINGS or not UUID.fullmatch(card_id):
        return refused("Rate a card on its review page, which draws the form.")
    data = {"item_id": card_id, "rating": rating, "at": instant(admin.clock())}
    [result] = await apply_as_hub(admin, [
        {"mutation_id": review.mutation_id(card_id), "op": "create", "entity": "recall", "id": review.recall_id(card_id), "data": data}])
    onward = f'<p><a href="{escape(review.at(card_id))}">Next card</a></p>'
    outcome = outcome_of(result)
    if outcome["result"] != "applied":
        why = "the Hub no longer holds this card" if outcome.get("reason") == "link_target_missing" else answer(result)
        return page("Not counted", f"<p>Nothing was written: {escape(why)}.</p>{onward}", status=409)
    given = await admin.core.db.read(lambda snap: cards.recall(snap, review.recall_id(card_id)))
    if given is not None and given["rating"] != rating:
        return page("Counted once", f"<p>You rated this card {given['rating'].capitalize()} in this review already, and that stays.</p>{onward}", status=409)
    return RedirectResponse(review.at(card_id), status_code=303)
