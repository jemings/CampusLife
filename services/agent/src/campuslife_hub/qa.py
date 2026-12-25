"""Questions answered from the searched blocks (#11 decision 8): a search picks the evidence, the gateway asks.

- The evidence is blocks of the current extraction of a Blob, as a search finds them: for the words the user gave
  for it, else for the question, as the search page reads them (every word is found), and kept by the filter to a
  course, a term, a tag, a kind or dates. A question as typed often holds a word no block holds, as a particle on a
  Korean noun, so the words to search for are a field of their own. An Item's text and a file name are found by search but are
  not evidence: they hold no cloud_policy and no Locator.
- Each block's Artifact is traced to its policy (policy.effective_policy) and a block whose policy the provider set
  for generate does not take (ProviderGateway.takes) is left out and counted: an external provider takes
  cloud_allowed, one inside the Hub local_only too, and blocked goes to none. The gateway judges the call again.
- A block read of handwriting cites every page its strokes are drawn on now (handwriting.refs_now).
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
- An answer the provider did not finish (Reply.cut) says so (CUT), on the page and in the Note; one without any text is
  NoText, with why. Neither is asked again by itself: asking again is a new question, under a key of its own (#228
  decision 13). A block whose own text was cut, as a page a model read may be (answers.cut_blocks), is said to be in
  the prompt and beside its citation.
- With no route or no adapter for generate nothing is searched (NotSetUp): the policy count would otherwise hide why.
  An Artifact or its body gone between the search and the call (a purge) is MaterialChanged.
- The answer is not stored. Saving it as a Note makes a create of a note whose body marks each cited block [^n] and
  whose fields.refs holds that block's Locators (#8 decision 5), and whose fields.input_artifacts names every Artifact
  the answer was written from, cited or not, so a purge of any finds the Note (#226); the caller sends it to the Mutation applier.
"""

from __future__ import annotations

import asyncio
import json
import re
import uuid
from collections.abc import Mapping, Sequence
from dataclasses import dataclass, replace

from . import answers, artifacts, citations, handwriting, policy
from .agenda import DateRange
from .core import Core
from .db import Snapshot
from .item_form import derived, normalized
from .providers import Capability, Cut, Prompt, Route
from .providers.gateway import AlreadyMade, Denied, ProviderGateway
from .search.index import INDEXED_ARTIFACT_TYPES, Hit, Query
from .search.scope import Filter
from .store import Entity

KEY = re.compile(r"qa:[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
SEARCHED = 50
"""The most hits a question reads to find its blocks."""
EVIDENCE = 8
"""The most blocks a prompt holds."""
BLOCK_CHARS = 4000
"""The most of one block's text a prompt holds; a longer one is cut there."""
MAX_OUTPUT_TOKENS = 1024
CUT = {
    Cut.OUTPUT_LIMIT: "잘린 답입니다: 출력 상한에 닿아 끝까지 쓰이지 않았습니다.",
    Cut.CONTENT_FILTER: "잘린 답입니다: provider의 내용 필터가 중간에 멈췄습니다.",
    Cut.REFUSED: "잘린 답입니다: provider가 답하기를 거절했습니다.",
    Cut.UNFINISHED: "잘린 답입니다: provider가 끝까지 쓰지 않았습니다.",
}
"""What the page and a Note say of an answer that is not whole."""
NO_TEXT = {
    Cut.OUTPUT_LIMIT: "글이 없는 답입니다: 글이 나오기 전에 출력 상한에 닿았습니다.",
    Cut.CONTENT_FILTER: "글이 없는 답입니다: provider의 내용 필터가 막았습니다.",
    Cut.REFUSED: "글이 없는 답입니다: provider가 답하기를 거절했습니다.",
    Cut.UNFINISHED: "글이 없는 답입니다: provider가 끝까지 쓰지 않았습니다.",
    None: "글이 없는 답입니다: provider가 빈 답을 보냈습니다.",
}
"""What the page says of an answer that holds no text."""
NOT_FOUND = "자료에서 찾지 못함"
CITING = (
    "After each statement, write the mark of each block it rests on exactly as the block is given, one mark to a "
    "bracket, such as [B:1]; write no other mark. "
)
"""How a prompt whose answer answer_of reads asks for citations."""
INSTRUCTIONS = (
    "Answer the question from the blocks below and from nothing else, in the language of the question. "
    f"{CITING}When the blocks do not answer the question, say so."
)


def request_key(digest: str, of: str = "qa") -> str:
    """The request key of a question, or of another request outside the job runner, made of a hex digest of what names
    it: a UUIDv4 in form."""
    return f"{of}:{uuid.UUID(bytes=bytes.fromhex(digest)[:16], version=4)}"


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
    cut: bool = False
    """Its text ends early: the model that read it did not finish."""
    warning: str | None = None
    """What a citation of it says when it, or what the note it is in was written from, was cut (answers.said_of)."""


@dataclass(frozen=True)
class Cited:
    number: int
    """The order it was first cited in, from 1: its mark in the answer and its key in a Note."""
    alias: str
    locators: tuple[Mapping, ...]
    warning: str | None = None
    """Evidence.warning of the block."""


@dataclass(frozen=True)
class NoText:
    """The provider answered, and the answer holds no text: it was sent and paid for."""

    cut: Cut | None
    excluded: int


@dataclass(frozen=True)
class Answer:
    pieces: tuple[tuple[str, int | None], ...]
    """The answer's text, each piece followed by the number of the block it cites, or by nothing."""
    cited: tuple[Cited, ...]
    dropped: int
    """Marks taken out: not the alias of a block this prompt held."""
    excluded: int
    cut: Cut | None
    """Why the text ends before the model was done with it; None: it is whole."""
    input_artifacts: tuple[str, ...]
    """The ids of the Artifacts sent for it, cited or not."""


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


def policy_of(snap: Snapshot, artifact: Mapping) -> str | None:
    """The Artifact's effective policy, or None when it traces to none: no provider takes it, the closed side."""
    try:
        return policy.effective_policy(snap, [f"{Entity.ARTIFACT}:{artifact['id']}"])
    except ValueError:
        return None


def _current(snap: Snapshot, subjects: Sequence[str]) -> dict[tuple[str, str], tuple[dict, str | None]]:
    """The current Artifact of each subject of each type the index reads blocks from, by (subject, type), and its
    policy (None: it traces to none). A subject may have more than one: a scanned PDF's extraction and its page reading."""
    traced = {}
    for artifact_type in INDEXED_ARTIFACT_TYPES:
        for subject, artifact in artifacts.current_of(snap, subjects, artifact_type).items():
            traced[subject, artifact_type] = (artifact, policy_of(snap, artifact))
    return traced


def body_of(core: Core, artifact: Mapping) -> dict:
    """The Artifact's body as the Hub holds it now; MaterialChanged when a purge took it."""
    try:
        return json.loads(core.blobs.path_of(artifact["content_blob"]).read_bytes())
    except FileNotFoundError:
        raise MaterialChanged(f"the body of Artifact {artifact['id']} is gone") from None


def _blocks(core: Core, chosen: list[tuple[dict, str]]) -> list[Evidence]:
    """Each chosen block as the Artifact's body holds it now; one the body no longer holds is left out."""
    bodies: dict[str, tuple[dict[str, Mapping], dict]] = {}
    evidence = []
    for artifact, block_id in chosen:
        if artifact["id"] not in bodies:
            body = body_of(core, artifact)
            bodies[artifact["id"]] = {block["id"]: block for block in body["blocks"]}, body
        blocks, body = bodies[artifact["id"]]
        block = blocks.get(block_id)
        if block is not None and block.get("text"):
            evidence.append(Evidence(artifact["id"], block, block_id in answers.cut_blocks(body), answers.said_of(body, block_id)))
    return evidence


async def gather(core: Core, hits: Sequence[Hit], takes: frozenset[str]) -> tuple[list[Evidence], int]:
    """The blocks among hits that may go, best first and at most EVIDENCE, and how many the policy left out."""
    blocks = [hit for hit in hits if hit.part == "block" and hit.block_id is not None]
    traced = await core.db.read(lambda snap: _current(snap, list(dict.fromkeys(hit.source for hit in blocks))))
    chosen, excluded = [], 0
    for hit in blocks:
        if (hit.source, hit.artifact_type) not in traced:
            continue
        artifact, effective = traced[hit.source, hit.artifact_type]
        if effective not in takes:
            excluded += 1
        elif len(chosen) < EVIDENCE:
            chosen.append((artifact, hit.block_id))
    evidence = await asyncio.to_thread(_blocks, core, chosen)
    return await core.db.read(lambda snap: [replace(each, block={**each.block, "refs": handwriting.refs_now(snap, each.block.get("refs", ()))}) for each in evidence]), excluded


def prompt_of(question: str, evidence: Sequence[Evidence], held: citations.Allowed) -> Prompt:
    def text(each: Evidence) -> str:
        whole = each.block["text"]
        return citations.unmarked(whole if len(whole) <= BLOCK_CHARS else whole[:BLOCK_CHARS] + "…") + (answers.CUT_IN_PROMPT if each.cut else "")

    blocks = "\n\n".join(f"{held.mark(each.artifact_id, each.block['id'])} {text(each)}" for each in evidence)
    return Prompt(INSTRUCTIONS, f"Question: {citations.unmarked(question)}\n\nBlocks:\n\n{blocks}", MAX_OUTPUT_TOKENS)


def answer_of(text: str, held: citations.Allowed, excluded: int, cut: Cut | None, input_artifacts: Sequence[str]) -> Answer:
    """The answer with each mark resolved against the blocks held, and each that does not resolve taken out, as is
    each footnote mark the model wrote; a "[^" left over is spaced apart so no Note reads it as one."""
    text, dropped = citations.unfootnoted(text)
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
    return Answer(tuple(pieces), tuple(numbers.values()), dropped, excluded, cut, tuple(input_artifacts))


async def answered(
    gateway: ProviderGateway, inputs: Sequence[str], prompt: Prompt, held: citations.Allowed, excluded: int, key: str, *,
    route: Route | None = None,
) -> Answer | NoText | Withheld:
    """What the gateway gives for prompt, made of the blocks held, under a request key of its own; raises MaterialChanged,
    and ProviderFailed when the provider gave no answer."""
    try:
        made = await gateway.generate(inputs, prompt, job_key=key, route=route)
    except ValueError as error:
        raise MaterialChanged(str(error)) from None
    if isinstance(made, Denied):
        return Withheld(made, excluded)
    if isinstance(made, AlreadyMade):
        raise RuntimeError(f"{key} names a job that made Artifacts; a request outside the job runner makes none")
    text = answers.storable(made.reply.text)
    artifact = f"{Entity.ARTIFACT}:"
    sent = [each.removeprefix(artifact) for each in inputs if each.startswith(artifact)]
    return answer_of(text, held, excluded, made.reply.cut, sent) if text.strip() else NoText(made.reply.cut, excluded)


async def ask(
    core: Core, gateway: ProviderGateway, question: str, filter: Filter, key: str, *, words: str | None = None,
) -> Answer | NoText | NotFound | NotSetUp | Withheld:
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
    made = await answered(gateway, inputs, prompt_of(question, evidence, held), held, excluded, key)
    if not isinstance(made, Answer):
        return made
    warnings = {held.alias(each.artifact_id, each.block["id"]): each.warning for each in evidence}
    return replace(made, cited=tuple(replace(cited, warning=warnings.get(cited.alias)) for cited in made.cited))


def note_body(answer: Answer) -> str:
    """The answer as a Note's body: each cited block marked [^n] where its ref has Locators to point to, and before it
    that it was cut, when it was."""
    pointed = {cited.number for cited in answer.cited if cited.locators}
    text = "".join(text + (f"[^{number}]" if number in pointed else "") for text, number in answer.pieces)
    return text if answer.cut is None else f"{CUT[answer.cut]}\n\n{text}"


def note_refs(answer: Answer) -> list[dict]:
    """fields.refs of the Note (#8 decision 5): the key of each mark and the Locators of the block it cites."""
    return [{"key": str(cited.number), "locators": [dict(locator) for locator in cited.locators]} for cited in answer.cited if cited.locators]


def note_create(seed: str, title: str, body: str, refs: list, *, forked_from: str | None = None, input_artifacts: Sequence[str] = ()) -> dict:
    """The create of a note named from seed, so the form sent again is a duplicate; forked_from is the Artifact it is a
    fork of (D9), input_artifacts those a saved answer was written from (#226)."""
    fields = {**({"forked_from_artifact": forked_from} if forked_from else {}), **({"input_artifacts": list(input_artifacts)} if input_artifacts else {}), **({"refs": refs} if refs else {})}
    data: dict = {"kind": "note", "title": normalized(title).strip(), "fields": fields}
    if body:
        data["body"] = normalized(body)
    return {"mutation_id": derived(seed, "mutation", 0), "op": "create", "entity": "item", "id": derived(seed, "item", 0), "data": data}
