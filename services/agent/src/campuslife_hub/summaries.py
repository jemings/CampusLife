"""The summary of a course over a period (#66 decision 9, D41): written from its lectures' AI notes when asked for, as
Ask answers a question (qa), and kept only as the Note the user saves.

- The lectures are the course's sessions out of the trash whose date is one of the period's, both ends included. A
  session's date is a local date already, so no instant is converted.
- Each one's current lecture_note is an input when its policy is one the provider set for generate takes; one held back
  is counted, and nothing else of it is told. A session with no note, or an empty one, is counted. A note being written again goes as it
  is.
- The prompt lists the notes' blocks, the earliest lecture first, up to SUMMARY_PROMPT_CHARS; what is past that is
  counted note by note (Going). A block with no Locator, as a heading is, goes without a mark: what a summary cites is
  a place in a source, and what it was written from is in the saved Note apart from that (qa).
- The names of the course and of its lectures are of no file, so no note's policy covers them: they go only to a
  provider the course's default policy allows (ProviderGateway.names_go), and otherwise a note goes under its date
  alone. When they go the course and those lectures are inputs too, so the gateway judges them with the notes as the
  summary goes, a lecture by the course it is in then (#228).
- plan() sends nothing. Its request key, summary:<uuid>, is made of what would be sent, to whom and how much is
  left out, so a page that tells of any of it otherwise has another key, and of how often the same was sent before. Every key is sent once: sent_under() reads that from
  the audit log's provider_send, which is written before the network is touched, so it holds after a restart too.
"""

from __future__ import annotations

import asyncio
import hashlib
import re
from collections import Counter
from collections.abc import Mapping, Sequence
from dataclasses import dataclass

from campuslife_contracts import canonical_json

from . import answers, artifacts, citations, lectures, policy, qa, store
from .agenda import DateRange
from .core import Core
from .db import Snapshot
from .listing import LectureSessionSummary, lecture_sessions_on
from .providers import Capability, Prompt, Route
from .providers import settings as provider_settings
from .providers.gateway import Denied, DenyReason, Estimate, ProviderGateway
from .providers.spending import Send, sent_under
from .store import Entity, EntityRef

SUMMARY = "summary"
KEY = re.compile(r"summary:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
SUMMARY_PROMPT_CHARS = 120_000
"""Not measured (측정하지 않은 값): the most characters of blocks a summary's prompt lists, set as a note's
NOTE_PROMPT_CHARS is; [사내] #138 measures it against real cost."""
SUMMARY_MAX_OUTPUT_TOKENS = 4096
"""Not measured (측정하지 않은 값), as SUMMARY_PROMPT_CHARS."""
INSTRUCTIONS = (
    "Write a summary of a course over a period from the blocks of its lecture notes below and from nothing else, in the "
    "language of the notes. Each block is given with the date of its lecture, and its title when that may go, after its "
    f"mark when it has one; a block without a mark is not cited. Bring together what several lectures say of one subject. {qa.CITING}"
)


@dataclass(frozen=True)
class Period:
    course_id: str
    dates: DateRange


@dataclass(frozen=True)
class Going:
    """A lecture whose note may go, and how many of the note's blocks do."""

    session: LectureSessionSummary
    rewriting: bool
    """Its note is being written again; the one it has now is the one meant here."""
    blocks: int
    sent: int


@dataclass(frozen=True)
class Nothing:
    """No block of a note may go or fits."""

    course: str
    excluded: int
    without_note: int
    too_long: bool


@dataclass(frozen=True)
class Plan:
    """What a summary would send, to whom and at what cost, judged by the gateway and not sent."""

    course: str
    names: bool
    """Whether the names of the course and its lectures go."""
    names_conflict: str | None
    """The default an open conflict over the course asks for, when that alone keeps the names from this provider."""
    going: tuple[Going, ...]
    excluded: int
    without_note: int
    prompt: Prompt
    held: citations.Allowed
    inputs: tuple[str, ...]
    route: Route
    key: str
    before: tuple[Send, ...]
    """The sends of the very same, the first first."""
    estimate: Estimate
    denied: Denied | None
    resting_on_cut: int = 0
    """The notes that go whose own inputs were cut (answers.INPUTS_CUT)."""

    @property
    def left_out(self) -> int:
        return sum(each.blocks - each.sent for each in self.going)


@dataclass(frozen=True)
class _Found:
    course: str
    names: bool
    names_conflict: str | None
    notes: tuple[tuple[LectureSessionSummary, dict, bool], ...]
    excluded: int
    without_note: int
    route: Route


class NoCourse(Exception):
    pass


def _found(snap: Snapshot, gateway: ProviderGateway, period: Period) -> _Found | None:
    """The notes of the period that may go, or None when no provider is set for generate."""
    course = store.get(snap, EntityRef(Entity.ITEM, period.course_id))
    if course is None or course["kind"] != "course" or "deleted_at" in course:
        raise NoCourse
    route = provider_settings.read(snap).routes.get(Capability.GENERATE)
    if route is None:
        return None
    takes = gateway.takes_in(snap, Capability.GENERATE)
    notes, excluded, without_note = [], 0, 0
    for session in lecture_sessions_on(snap, period.course_id, period.dates):
        note = artifacts.current(snap, f"{Entity.ITEM}:{session.id}", lectures.LECTURE_NOTE)
        if note is None:
            without_note += 1
        elif qa.policy_of(snap, note) not in takes:
            excluded += 1
        else:
            notes.append((session, note, lectures.note_writing(snap, session.id, takes)))
    course_ref = f"{Entity.ITEM}:{period.course_id}"
    names, default = gateway.names_go(snap, [course_ref], route), policy.course_default(snap, [course_ref])
    names_conflict = default.policy if not names and default.by_conflict and gateway.route_takes(snap, default.stored, route) else None
    return _Found(course["title"], names, names_conflict, tuple(notes), excluded, without_note, route)


def _blocks(core: Core, found: _Found) -> tuple[list[tuple[str, Mapping, str]], set[str]]:
    """The notes' blocks that hold text, in the order of their lectures, each with the line a prompt lists it in, and
    the notes that say an input of theirs was cut."""
    listed, resting_on_cut = [], set()
    for session, note, _ in found.notes:
        name = f" {session.title[:lectures.LABEL_NAME_CHARS]}" if found.names else ""
        label = citations.unmarked(f"({session.date}{name}) ")
        body = qa.body_of(core, note)
        if answers.warned(body, answers.INPUTS_CUT):
            resting_on_cut.add(note["id"])
        listed += [(note["id"], block, label + citations.unmarked(block["text"])) for block in body["blocks"] if block.get("text")]
    return listed, resting_on_cut


def _key(named: Mapping[str, object], time: int) -> str:
    return qa.request_key(hashlib.sha256(canonical_json({**named, "time": time})).hexdigest(), SUMMARY)


def _unsent(snap: Snapshot, named: Mapping[str, object]) -> tuple[str, tuple[Send, ...]]:
    """The first key of what is named nothing went under, and the sends under those before it."""
    before: list[Send] = []
    while (earlier := sent_under(snap, key := _key(named, len(before)))) is not None:
        before.append(earlier)
    return key, tuple(before)


async def plan(core: Core, gateway: ProviderGateway, period: Period) -> Plan | Nothing | qa.NotSetUp:
    """What summarizing the period would send; raises NoCourse, and qa.MaterialChanged when a note or a lecture goes
    meanwhile. What the policy let go at the look and turned down at the judgment is looked at once more, so the plan
    goes on without it."""
    planned = await _planned(core, gateway, period)
    if isinstance(planned, Plan) and planned.denied is not None and planned.denied.reason is DenyReason.POLICY_BLOCKED:
        return await _planned(core, gateway, period)
    return planned


async def _planned(core: Core, gateway: ProviderGateway, period: Period) -> Plan | Nothing | qa.NotSetUp:
    found = await core.db.read(lambda snap: _found(snap, gateway, period))
    unset = await gateway.unset(Capability.GENERATE)
    if found is None or unset is not None:
        return qa.NotSetUp(unset or f"no provider is set for {Capability.GENERATE}")
    blocks, resting_on_cut = await asyncio.to_thread(_blocks, core, found)
    of_note = Counter(artifact_id for artifact_id, _, _ in blocks)
    without_note = found.without_note + sum(1 for _, note, _ in found.notes if note["id"] not in of_note)
    listed, _ = lectures.bounded(blocks, SUMMARY_PROMPT_CHARS)
    if not listed:
        return Nothing(found.course, found.excluded, without_note, too_long=bool(blocks))
    held = citations.allowed((artifact_id, block) for artifact_id, block, _ in listed if block.get("refs"))
    lines = "\n\n".join(f"{held.mark(artifact_id, block['id'])} {text}" if block.get("refs") else text for artifact_id, block, text in listed)
    course = f"Course: {citations.unmarked(found.course)}\n" if found.names else ""
    heading = f"{course}Period: {period.dates.first} to {period.dates.last}"
    prompt = Prompt(INSTRUCTIONS, f"{heading}\n\nBlocks:\n\n{lines}", SUMMARY_MAX_OUTPUT_TOKENS)
    sent = Counter(artifact_id for artifact_id, _, _ in listed)
    read = tuple(f"{Entity.ARTIFACT}:{artifact_id}" for artifact_id in sent)
    names = (period.course_id, *(session.id for session, note, _ in found.notes if note["id"] in sent)) if found.names else ()
    inputs = (*read, *(f"{Entity.ITEM}:{item_id}" for item_id in names))
    named = {
        "provider": found.route.provider, "model": found.route.model, "inputs": list(read), "instructions": prompt.instructions, "text": prompt.text,
        "max_output_tokens": prompt.max_output_tokens, "left_out": [found.excluded, without_note, len(blocks) - len(listed)],
    }
    key, before = await core.db.read(lambda snap: _unsent(snap, named))
    try:
        judged = await gateway.judge(Capability.GENERATE, inputs, [prompt], job_key=key, route=found.route)
    except ValueError as error:
        raise qa.MaterialChanged(str(error)) from None
    denied = judged if isinstance(judged, Denied) else None
    return Plan(
        found.course, found.names, found.names_conflict, tuple(Going(session, rewriting, of_note[note["id"]], sent[note["id"]]) for session, note, rewriting in found.notes if note["id"] in of_note),
        found.excluded, without_note, prompt, held, inputs, found.route, key, before, denied.estimate if denied else judged, denied,
        len(resting_on_cut & sent.keys()),
    )


async def send(gateway: ProviderGateway, planned: Plan) -> qa.Answer | qa.NoText | qa.Withheld:
    """The summary the provider writes; raises what qa.answered does."""
    return await qa.answered(gateway, planned.inputs, planned.prompt, planned.held, planned.excluded, planned.key, route=planned.route)
