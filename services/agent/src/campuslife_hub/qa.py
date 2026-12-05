"""Questions answered from the searched blocks (#11 decision 8): a search picks the evidence, the gateway asks.

- The evidence is blocks of the current extraction of a Blob, as a search finds them: for the words the user gave
  for it, else for the question, as the search page reads them (every word is found), and kept by the filter to a
  course, a term, a tag, a kind or dates. A question as typed often holds a word no block holds, as a particle on a
  Korean noun, so the words to search for are a field of their own. An Item's text and a file name are found by search but are
  not evidence: they hold no cloud_policy and no Locator.
- Each block's Artifact is traced to its policy (policy.effective_policy) and a block whose policy the provider set
  for generate does not take (ProviderGateway.takes) is left out and counted: an external provider takes
  cloud_allowed, one inside the Hub local_only too, and blocked goes to none. The gateway judges the call again.
- With no block left, nothing is asked and the answer is NOT_FOUND: no provider call and no provider_send.
- The prompt names each block by its alias (citations.allowed), and what the answer cites is checked against those
  blocks only (citations.resolve). A mark the prompt did not name, or of another shape, is taken out of the answer and
  counted; the rest of the answer stays.
- The call is outside the job runner, under a request key of its own, qa:<uuid>, which its approvals and spending are
  counted under: a question asked again under the same key after an approval goes on. The Hub makes the key
  (request_key) from a MAC of a nonce the ask page drew, the question, the words and the filter, so a key is one
  question's and an approval of it covers no other.
- What a block or the question holds that looks like an alias mark is turned into a fullwidth bracket before it goes
  into the prompt, so the only marks the model sees are the ones the Hub wrote. A footnote mark [^...] the model writes
  is taken out of the answer and counted with the refused marks: a Note's [^n] says ref n holds its evidence, and only
  the citations the Hub checked write one.
- With no route or no adapter for generate nothing is searched (NotSetUp): the policy count would otherwise hide why.
  An Artifact or its body gone between the search and the call (a purge) is MaterialChanged.
- The answer is not stored. Saving it as a Note makes a create of a note whose body marks each cited block [^n] and
  whose fields.refs holds that block's Locators (#8 decision 5); the caller sends it to the Mutation applier.
"""

from __future__ import annotations

import asyncio
import json
import re
import uuid
from collections.abc import Mapping, Sequence
from dataclasses import dataclass

from . import artifacts, citations, policy
from .agenda import DateRange
from .core import Core
from .db import Snapshot
from .item_form import derived, normalized
from .providers import Capability, Prompt
from .providers.gateway import AlreadyMade, Denied, ProviderGateway
from .search.index import INDEXED_ARTIFACT_TYPES, Hit, Query
from .search.scope import Filter
from .store import Entity

ALIAS_LIKE = re.compile(r"\[(?=\s*B\s*:)")
"""The opening of what citations.marks would read as a mark."""
FULLWIDTH_BRACKET = "\uff3b"
FOOTNOTE = re.compile(r"\[\^[^\]\[]*\]")
"""A footnote mark as a Note's body writes one, [^key]."""
KEY = re.compile(r"qa:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
SEARCHED = 50
"""The most hits a question reads to find its blocks."""
EVIDENCE = 8
"""The most blocks a prompt holds."""
BLOCK_CHARS = 4000
"""The most of one block's text a prompt holds; a longer one is cut there."""
MAX_OUTPUT_TOKENS = 1024
NOT_FOUND = "자료에서 찾지 못함"
INSTRUCTIONS = (
    "Answer the question from the blocks below and from nothing else, in the language of the question. "
    "After each statement, write the mark of each block it rests on exactly as the block is given, one mark to a "
    "bracket, such as [B:1]; write no other mark. When the blocks do not answer the question, say so."
)


def request_key(mac: str) -> str:
    """The request key of a question, made of a hex MAC of what names it: a UUIDv4 in form, so KEY takes it."""
    return f"qa:{uuid.UUID(bytes=bytes.fromhex(mac)[:16], version=4)}"


def filter_text(filter: Filter) -> str:
    """The filter as one text, equal for equal filters, for the request key."""
    dates = filter.dates or DateRange()
    named = {"course": filter.course, "term": filter.term, "tag": filter.tag, "kind": filter.kind,
             "from": dates.first and dates.first.isoformat(), "to": dates.last and dates.last.isoformat()}
    return json.dumps(named, sort_keys=True)


class MaterialChanged(Exception):
    """What the question was to be answered from changed between the search and the call, as a purge does."""


@dataclass(frozen=True)
class Evidence:
    artifact_id: str
    block: Mapping


@dataclass(frozen=True)
class Cited:
    number: int
    """The order it was first cited in, from 1: its mark in the answer and its key in a Note."""
    alias: str
    locators: tuple[Mapping, ...]


@dataclass(frozen=True)
class Answer:
    pieces: tuple[tuple[str, int | None], ...]
    """The answer's text, each piece followed by the number of the block it cites, or by nothing."""
    cited: tuple[Cited, ...]
    dropped: int
    """Marks taken out: not the alias of a block this prompt held."""
    excluded: int


@dataclass(frozen=True)
class NotFound:
    excluded: int


@dataclass(frozen=True)
class NotSetUp:
    """No provider to ask: the gateway's reason."""

    detail: str


@dataclass(frozen=True)
class Withheld:
    """The gateway did not send: the denial says why and what approving it would approve."""

    denied: Denied
    excluded: int


def _current(snap: Snapshot, subjects: Sequence[str]) -> dict[str, tuple[dict, str | None]]:
    """The current Artifact of each subject the index read blocks from, and its policy (None: it traces to none)."""
    found: dict[str, dict] = {}
    for artifact_type in reversed(INDEXED_ARTIFACT_TYPES):
        found |= artifacts.current_of(snap, subjects, artifact_type)
    traced = {}
    for subject, artifact in found.items():
        try:
            traced[subject] = (artifact, policy.effective_policy(snap, [f"{Entity.ARTIFACT}:{artifact['id']}"]))
        except ValueError:
            traced[subject] = (artifact, None)
    return traced


def _blocks(core: Core, chosen: list[tuple[dict, str]]) -> list[Evidence]:
    """Each chosen block as the Artifact's body holds it now; one the body no longer holds is left out."""
    bodies: dict[str, dict[str, Mapping]] = {}
    evidence = []
    for artifact, block_id in chosen:
        if artifact["id"] not in bodies:
            try:
                body = json.loads(core.blobs.path_of(artifact["content_blob"]).read_bytes())
            except FileNotFoundError:
                raise MaterialChanged(f"the body of Artifact {artifact['id']} is gone") from None
            bodies[artifact["id"]] = {block["id"]: block for block in body["blocks"]}
        block = bodies[artifact["id"]].get(block_id)
        if block is not None and block.get("text"):
            evidence.append(Evidence(artifact["id"], block))
    return evidence


async def gather(core: Core, hits: Sequence[Hit], takes: frozenset[str]) -> tuple[list[Evidence], int]:
    """The blocks among hits that may go, best first and at most EVIDENCE, and how many the policy left out."""
    blocks = [hit for hit in hits if hit.part == "block" and hit.block_id is not None]
    traced = await core.db.read(lambda snap: _current(snap, list(dict.fromkeys(hit.source for hit in blocks))))
    chosen, excluded = [], 0
    for hit in blocks:
        if hit.source not in traced:
            continue
        artifact, effective = traced[hit.source]
        if effective not in takes:
            excluded += 1
        elif len(chosen) < EVIDENCE:
            chosen.append((artifact, hit.block_id))
    return await asyncio.to_thread(_blocks, core, chosen), excluded


def unmarked(text: str) -> str:
    """text with nothing a model would read as an alias mark."""
    return ALIAS_LIKE.sub(FULLWIDTH_BRACKET, text)


def prompt_of(question: str, evidence: Sequence[Evidence], held: citations.Allowed) -> Prompt:
    def text(block: Mapping) -> str:
        return unmarked(block["text"] if len(block["text"]) <= BLOCK_CHARS else block["text"][:BLOCK_CHARS] + "…")

    blocks = "\n\n".join(f"{held.mark(each.artifact_id, each.block['id'])} {text(each.block)}" for each in evidence)
    return Prompt(INSTRUCTIONS, f"Question: {unmarked(question)}\n\nBlocks:\n\n{blocks}", MAX_OUTPUT_TOKENS)


def answer_of(text: str, held: citations.Allowed, excluded: int) -> Answer:
    """The answer with each mark resolved against the blocks held, and each that does not resolve taken out, as is
    each footnote mark the model wrote; a "[^" left over is spaced apart so no Note reads it as one."""
    text, dropped = FOOTNOTE.subn("", text)
    text = text.replace("[^", "[ ^")
    pieces: list[tuple[str, int | None]] = []
    numbers: dict[str, Cited] = {}
    start, kept = 0, ""
    for mark in citations.MARK.finditer(text):
        kept += text[start:mark.start()]
        start = mark.end()
        alias = mark.group(1)
        try:
            locators = citations.resolve([alias], held)
        except citations.CitationRefused:
            dropped += 1
            continue
        if alias not in numbers:
            numbers[alias] = Cited(len(numbers) + 1, alias, tuple(locators))
        pieces.append((kept, numbers[alias].number))
        kept = ""
    kept += text[start:]
    if kept or not pieces:
        pieces.append((kept, None))
    return Answer(tuple(pieces), tuple(numbers.values()), dropped, excluded)


async def ask(
    core: Core, gateway: ProviderGateway, question: str, filter: Filter, key: str, *, words: str | None = None,
) -> Answer | NotFound | NotSetUp | Withheld:
    """The answer to question from the blocks a search for words (by default the question) finds; raises QueryTooLong,
    MaterialChanged, and ProviderFailed when the provider gave no answer."""
    if not KEY.fullmatch(key):
        raise ValueError("a question is asked under a key qa:<uuid>")
    unset = await gateway.unset(Capability.GENERATE)
    if unset is not None:
        return NotSetUp(unset)
    query = Query.parse(words or question, filter=filter, limit=SEARCHED)
    if query.plan is None:
        return NotFound(0)
    found = await core.search.query(core.db, query)
    evidence, excluded = await gather(core, found.hits, await gateway.takes(Capability.GENERATE))
    if not evidence:
        return NotFound(excluded)
    held = citations.allowed((each.artifact_id, each.block) for each in evidence)
    inputs = list(dict.fromkeys(f"{Entity.ARTIFACT}:{each.artifact_id}" for each in evidence))
    try:
        made = await gateway.generate(inputs, prompt_of(question, evidence, held), job_key=key)
    except ValueError as error:
        raise MaterialChanged(str(error)) from None
    if isinstance(made, Denied):
        return Withheld(made, excluded)
    if isinstance(made, AlreadyMade):
        raise RuntimeError(f"{key} names a job that made Artifacts; a question makes none")
    return answer_of(made.reply.text, held, excluded)


def note_body(answer: Answer) -> str:
    """The answer as a Note's body: each cited block marked [^n] where its ref has Locators to point to."""
    pointed = {cited.number for cited in answer.cited if cited.locators}
    return "".join(text + (f"[^{number}]" if number in pointed else "") for text, number in answer.pieces)


def note_refs(answer: Answer) -> list[dict]:
    """fields.refs of the Note (#8 decision 5): the key of each mark and the Locators of the block it cites."""
    return [{"key": str(cited.number), "locators": [dict(locator) for locator in cited.locators]} for cited in answer.cited if cited.locators]


def note_create(seed: str, title: str, body: str, refs: list) -> dict:
    """The create of a note named from seed, so the form sent again is a duplicate."""
    data: dict = {"kind": "note", "title": normalized(title).strip(), "fields": {"refs": refs} if refs else {}}
    if body:
        data["body"] = normalized(body)
    return {"mutation_id": derived(seed, "mutation", 0), "op": "create", "entity": "item", "id": derived(seed, "item", 0), "data": data}
