"""Flashcards: what a note's block makes a card of, which blocks have one, and which cards are due (#66 decisions 1, 4
and 5; #236 decision 2). data_of and made_of are the reference of the contract's cards vectors (HARNESS).

A card's schedule is stored nowhere: it is computed from the card's recalls, by the contract's schedule, wherever it is
asked for (D41).
"""

from __future__ import annotations

import json
from collections import defaultdict
from collections.abc import Callable, Iterable, Iterator, Mapping
from dataclasses import dataclass
from datetime import date

from campuslife_contracts import Schedule, schedule

from . import citations, created, purge, store
from .db import Snapshot
from .item_form import normalized
from .store import Entity, EntityRef

KIND = "flashcard"
RATINGS = ("again", "hard", "good", "easy")


def _text(written: object) -> str:
    return normalized(citations.unfootnoted(written)[0]).strip() if isinstance(written, str) else ""


def _mcq(payload: object) -> dict | None:
    if not isinstance(payload, Mapping) or not isinstance(payload.get("choices"), list):
        return None
    choices, answer = [_text(choice) for choice in payload["choices"]], payload.get("answer")
    if len(choices) < 2 or not all(choices) or isinstance(answer, bool) or not isinstance(answer, int) or not 0 <= answer < len(choices):
        return None
    return {"choices": choices, "answer": answer}


def data_of(block: Mapping, artifact_id: str, course_id: str | None) -> dict | None:
    """The data of the create of a card from a block of the note artifact_id, or None for a block that makes none. A
    question's card has its evidence and no answer: the note gives none, and none is made up (decision 5)."""
    kind, front = block.get("block_type"), _text(block.get("text"))
    mcq = _mcq(block.get("payload")) if kind == "quiz" else None
    if not front or not (kind == "question" or mcq):
        return None
    fields: dict = {"forked_from_artifact": artifact_id, "forked_from_block": block["id"]}
    if course_id:
        fields["course_id"] = course_id
    if block.get("refs"):
        fields["refs"] = [{"key": "1", "locators": [dict(ref) for ref in block["refs"]]}]
    if mcq:
        fields["mcq"] = mcq
    explanation = _text(block["payload"].get("explanation")) if mcq else ""
    return {"kind": KIND, "title": front, "fields": fields, **({"body": explanation} if explanation else {})}


def _question(data: Mapping) -> str:
    """What makes two cards of one note the same: the question, with its choices and answer."""
    mcq = data["fields"].get("mcq")
    return json.dumps([data["title"], mcq and [mcq["choices"], mcq["answer"]]], ensure_ascii=False)


def first_of_each(offered: Mapping[int, dict]) -> set[int]:
    """The first block of each question of offered (data_of by ordinal), which a note may hold more than once."""
    firsts: dict[str, int] = {}
    for ordinal, data in offered.items():
        firsts.setdefault(_question(data), ordinal)
    return set(firsts.values())


def made_of[Key](cards: Iterable[dict], artifact_id: str, offered: Mapping[Key, dict],
                 made_as: Callable[[dict], dict | None] = lambda card: None) -> dict[Key, dict]:
    """The first of cards out of the trash made of the same question of the note artifact_id, for each block of offered
    (its data_of) that has one.

    A card that names its block was made of that block's question, whatever it was edited into since. One that names none,
    as those made before cards did, was made as the data made_as finds, or else is judged by the question it holds now."""
    blocks = {data["fields"]["forked_from_block"]: data for data in offered.values()}
    made: dict[str, dict] = {}
    for card in cards:
        fields = card["fields"]
        if card["kind"] != KIND or "deleted_at" in card or fields.get("forked_from_artifact") != artifact_id:
            continue
        named = fields.get("forked_from_block")
        source = (made_as(card) or card) if named is None else blocks.get(named)
        if source is not None:
            made.setdefault(_question(source), card)
    found = {key: made.get(_question(data)) for key, data in offered.items()}
    return {key: card for key, card in found.items() if card is not None}


def _content_before_blocks(data: dict, course_id: str | None) -> str:
    """The content_sha256 of the create of data's card, in course_id, as it was before a card named its block."""
    fields = {name: value for name, value in data["fields"].items() if name not in ("course_id", "forked_from_block")}
    return created.content_sha256({**data, "fields": fields | ({"course_id": course_id} if course_id else {})})


def _courses(snap: Snapshot, card: dict, offered: Mapping[int, dict]) -> Iterator[str | None]:
    """The courses a card of the note can have been created with, the likeliest first."""
    yield from (data["fields"].get("course_id") for data in offered.values())
    yield card["fields"].get("course_id")
    yield None
    yield from (course for (course,) in snap.execute("SELECT id FROM items WHERE json_extract(data, '$.kind') = 'course'"))


def already_made(snap: Snapshot, artifact_id: str, offered: Mapping[int, dict]) -> dict[int, dict]:
    """made_of over the cards of the note artifact_id, for each block of offered (data_of by ordinal).

    What a card that names no block was made of is told by the content it was created with, which no later edit changes.
    The session's course is part of that content and may have changed since, so each course is tried. A card no block of
    offered explains, as one another client made, is judged by the question it holds now. That also takes a card whose own
    course the user changed after its first course left the trash for good."""
    contents: dict[str | None, dict[str, dict]] = {}

    def made_as(card: dict) -> dict | None:
        first = created.first_content(snap, EntityRef(Entity.ITEM, card["id"]))
        for course in dict.fromkeys(_courses(snap, card, offered)):
            if course not in contents:
                contents[course] = {_content_before_blocks(data, course): data for data in offered.values()}
            if first in contents[course]:
                return contents[course][first]
        return None

    return made_of(purge.forks_of(snap, [artifact_id]), artifact_id, offered, made_as)


@dataclass(frozen=True)
class Card:
    item: dict
    schedule: Schedule | None

    @property
    def course(self) -> str | None:
        return self.item["fields"].get("course_id")

    def due(self, today: date) -> bool:
        """A card never recalled is due at once; one whose next day no calendar holds never is."""
        return self.schedule is None or (self.schedule.next_on is not None and self.schedule.next_on <= today.isoformat())


LIVE_CARDS = f"SELECT data FROM items WHERE json_extract(data, '$.kind') = '{KIND}' AND json_extract(data, '$.deleted_at') IS NULL"


def deck(snap: Snapshot) -> list[Card]:
    """Every card out of the trash with its schedule."""
    recalls = defaultdict(list)
    for (data,) in snap.execute("SELECT data FROM recalls"):
        recall = json.loads(data)
        recalls[recall["item_id"]].append(recall)
    return [Card(item, schedule(recalls[item["id"]])) for (data,) in snap.execute(f"{LIVE_CARDS} ORDER BY id") for item in [json.loads(data)]]


def next_card(snap: Snapshot, *, course: str | None, after: str, today: date | None) -> Card | None:
    """The first card of a review past the card id after, of course when one is given, and due on today when that is
    given. A review goes in the order of the ids, which no rating or edit moves."""
    found = snap.execute(f"{LIVE_CARDS} AND id > ? AND (? IS NULL OR json_extract(data, '$.fields.course_id') = ?) ORDER BY id", (after, course, course))
    for (data,) in found:
        item = json.loads(data)
        recalls = [json.loads(recall) for (recall,) in snap.execute("SELECT data FROM recalls WHERE item_id = ?", (item["id"],))]
        card = Card(item, schedule(recalls))
        if today is None or card.due(today):
            return card
    return None


def recall(snap: Snapshot, recall_id: str) -> dict | None:
    return store.get(snap, EntityRef(Entity.RECALL, recall_id))
