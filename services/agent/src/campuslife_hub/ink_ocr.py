"""Handwriting read by a model (#17 decision 16): the strokes of a layer, once, and only when the user presses for it.

What was read is an ocr Artifact about the strokes, so the search and questions find it wherever they are drawn
(handwriting.drawn_at). reading says what a press would send, for the Handwriting page to show, and press queues exactly that,
or nothing when it is no longer what was shown. Nothing else queues a job here.

- A picture goes for each strokes Blob drawn now that no Artifact and no waiting job is for, and that its policy lets go: one
  send each. Those a job sent before, without a text to show for it, are an offer of their own (AGAIN), as they cost again.
- The press approves each job up to what it showed for it, and an approval lets one send go (ProviderGateway, asked). So a
  failure or a restart never sends the same again by itself: the job fails, or waits on the Approvals page. A restore deletes
  the approvals (forget_approvals), as the Hub that was backed up may have used them since, and the pages say so (approval_gone).
- The child draws the strokes alone, in black, without marker ink (extract/ink_picture.py). A picture with nothing on it is
  not sent, and the result is recorded with no text, so that it is not offered again. An answer that holds no text was paid
  for: the job fails and says so, and the strokes are offered under AGAIN.
- Right before it goes, the job looks once more whether a page shows the strokes and nobody read them meanwhile; else it ends
  without sending. The policy, the budget and the approval are the gateway's to judge there. What was paid for is kept even when the
  strokes were erased meanwhile: the search leaves it out until they are drawn again.
"""

from __future__ import annotations

import asyncio
import enum
import hashlib
import json
import shutil
import sqlite3
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import datetime, timedelta
from decimal import Decimal
from pathlib import Path
from typing import TYPE_CHECKING

from campuslife_contracts import canonical_json

from . import answers, artifacts, handwriting, jobs, lectures, policy
from .db import Snapshot, Tx
from .extract import ink_picture, overlay
from .extract.protocol import Op
from .extract.running import Answer, run_child
from .handwriting import Page, Place
from .jobs import UNFINISHED, Failed, Finished, Job, JobSpec, JobState, OutcomeCode, Pipeline
from .lectures import OCR_TEXT
from .providers import Capability, Image, ProviderFailed, Route
from .providers import settings as provider_settings
from .providers.approvals import ApprovalKind, approval, approve
from .providers.gateway import AlreadyMade, Denied, Estimate, ProviderGateway
from .providers.spending import sent_under, spent
from .send_approval import APPROVED_BY

if TYPE_CHECKING:
    from .job_runner import JobContext, JobRegistry

INK_OCR = "ocr.ink"
PIPELINE = Pipeline(f"ocr.ink-1+D{ink_picture.VERSION}.{overlay.VERSION}+L{overlay.LIMITS.hash8()}", prompt_version="ocr.ink-1")
MAX_OUTPUT_TOKENS = lectures.OCR_MAX_OUTPUT_TOKENS
"""Not measured (측정하지 않은 값): as for a page of print, which holds more than one page of handwriting."""
PROMPT = (
    "This is the handwriting of one page, drawn in black without the page it was written on. Write out all of its text as "
    "it is, in reading order and in the language it is written in, with each formula in its text. Leave out underlines, "
    "circles and drawings that hold no text, and what cannot be read. Write nothing else."
)
_AFTER = "after"
"""The param of a job for strokes an ended job was for: that job's id, so that it is another job, and one press's only one."""
_ENTRY = "campuslife_hub.extract.ink_picture:render"
NOT_DRAWN = "no page shows this handwriting any more, so nothing was sent"
"""The error of a job ended because its strokes were erased, written on or chosen against before its turn."""
_SLACK = timedelta(minutes=5)
"""What the send and the record may take after the child's time. Not measured (측정하지 않은 값)."""


def _picture_of(data: bytes) -> Image:
    return Image(data, "image/png", PROMPT, MAX_OUTPUT_TOKENS)


class Which(enum.StrEnum):
    UNREAD = "unread"
    """Never sent."""
    AGAIN = "again"
    """Sent before, and there is no text of it."""


@dataclass(frozen=True)
class _Send:
    strokes: str
    last: Job | None
    """The last job that was to read them."""
    approves: Decimal | None
    """What the press approves for its job; None: the price is not known."""
    passes_cap: bool


@dataclass(frozen=True)
class Offer:
    """What one press would send."""

    which: Which
    route: Route
    pages: int
    sends: tuple[_Send, ...]
    total: Estimate
    """Of all the pictures. An estimate, and no bound on what is billed (providers)."""
    maybe_sent: bool
    """Whether a restore took the approval of any of the jobs (approval_gone)."""

    @property
    def passes_budget(self) -> bool:
        return self.total.passes_month or any(each.passes_cap for each in self.sends)

    @property
    def stamp(self) -> str:
        """Another whenever the page would show another sum, provider, number of pictures or approval, or other strokes go.
        The sum shown is that of the approvals less what was spent before, so they stand for it."""
        sends = [[each.strokes, None if each.last is None else each.last.id, None if each.approves is None else str(each.approves)] for each in self.sends]
        shown = [self.which.value, self.route.provider, self.route.model, self.pages, self.passes_budget]
        return hashlib.sha256(canonical_json([shown, sends])).hexdigest()


@dataclass(frozen=True)
class NotRead:
    """Strokes the last job for them read nothing of, and what it said."""

    page: Page
    job: Job


@dataclass(frozen=True)
class Reading:
    """What there is to say of the handwriting that is drawn and not read."""

    offers: dict[Which, Offer]
    waiting: int
    """Pages a job waits or runs for."""
    held: int
    """Pages the policy keeps from the provider."""
    held_carried: bool
    """Whether ink was carried onto a PDF among them, so that the policy of another edition holds there too."""
    off_list: tuple[str, int] | None
    """The provider set, when it is not on the allow-list, and the pages whose policy would let them go to it."""
    refused: str | None
    """Why nothing can be sent at all: no provider or key. None too on a Hub that runs without a gateway."""
    failed: tuple[NotRead, ...]


def _pages(places: Iterable[Place]) -> int:
    return len({place.page for place in places})


def _jobs_of(runner: Tx | Snapshot, strokes: str) -> list[Job]:
    return [job for job in jobs.of_subject(runner, f"blob:{strokes}") if job.job_type == INK_OCR and not jobs.is_released(job)]


def _read(runner: Tx | Snapshot, strokes: Iterable[str]) -> set[str]:
    rows = runner.execute(
        "SELECT substr(json_extract(data, '$.subject_ref'), 6) AS read FROM artifacts WHERE artifact_type = ? AND read IN (SELECT value FROM json_each(?))",
        (OCR_TEXT, json.dumps(list(strokes))),
    )
    return {each for (each,) in rows}


def _retries(job: Job, route: Route) -> bool:
    """Whether the job itself is asked for again, rather than another put in its place."""
    return job.state in jobs.TRANSITIONS[JobState.PENDING] and job.pipeline == PIPELINE and lectures._route_of(job) == route


def forget_approvals(restored: sqlite3.Connection) -> None:
    """Delete what a snapshot about to be restored holds of approvals to send handwriting."""
    restored.execute("DELETE FROM provider_approvals WHERE job_key IN (SELECT job_key FROM processing_jobs WHERE job_type = ?)", (INK_OCR,))


def approval_gone(runner: Tx | Snapshot, job: Job) -> bool:
    """Whether a restore took the approval of a job that sends out of this computer: the press that queues one approves it."""
    return approval(runner, job.job_key, ApprovalKind.CONFIRMATION) is None


def _spec(strokes: str, last: Job | None, route: Route) -> JobSpec:
    after = {} if last is None else {_AFTER: last.id}
    return JobSpec(INK_OCR, f"blob:{strokes}", (strokes,), {"route": lectures._route({Capability.SEE: route}, Capability.SEE)} | after)


def _was_local(gateway: ProviderGateway, job: Job) -> bool:
    route = lectures._route_of(job)
    return route is not None and gateway.adapter_local(route.provider) is True


def _offer(runner: Tx | Snapshot, gateway: ProviderGateway, which: Which, route: Route, found: list[tuple[str, Job | None]], drawn: dict[str, list[Place]]) -> Offer | str:
    inputs, one = [f"blob:{strokes}" for strokes, _ in found], _picture_of(b"")
    judged = gateway.judge_in(runner, Capability.SEE, inputs, [one] * len(found), route=route)
    if isinstance(judged, Denied) and judged.reason not in APPROVED_BY:
        return judged.detail
    total = judged.estimate if isinstance(judged, Denied) else judged
    cost = None if total.cost_usd is None else total.cost_usd / len(found)
    sends = []
    for strokes, last in found:
        before = spent(runner, job_key=last.job_key if last is not None and _retries(last, route) else jobs.job_key(_spec(strokes, last, route), PIPELINE))
        approves = None if cost is None else before + cost
        sends.append(_Send(strokes, last, approves, bool(cost) and total.job_cap_usd is not None and approves > total.job_cap_usd))
    maybe_sent = any(last is not None and not _was_local(gateway, last) and approval_gone(runner, last) for _, last in found)
    return Offer(which, route, _pages(place for strokes, _ in found for place in drawn[strokes]), tuple(sends), total, maybe_sent)


def reading(runner: Tx | Snapshot, gateway: ProviderGateway | None) -> Reading:
    """What could be read now, read in the caller's transaction."""
    drawn = handwriting.drawn_at(runner)
    read = _read(runner, drawn)
    unread = {strokes: _jobs_of(runner, strokes) for strokes in drawn if strokes not in read}
    waiting = {strokes for strokes, tried in unread.items() if any(job.state in UNFINISHED for job in tried)}
    failed = tuple(NotRead(drawn[strokes][0].page, tried[-1]) for strokes, tried in unread.items()
                   if tried and strokes not in waiting and tried[-1].error and not jobs.was_cancelled(tried[-1]))
    route = provider_settings.read(runner).routes.get(Capability.SEE)
    left = [strokes for strokes in unread if strokes not in waiting]
    waiting_pages = _pages(place for strokes in waiting for place in drawn[strokes])
    if gateway is None or route is None:
        return Reading({}, waiting_pages, 0, False, None, f"no provider is set for {Capability.SEE}" if left and gateway is not None else None, failed)
    groups: dict[Which, list[tuple[str, Job | None]]] = {Which.UNREAD: [], Which.AGAIN: []}
    held, off_list = [], []
    for strokes in left:
        refusal = gateway.route_refusal(runner, policy.effective_policy(runner, [f"blob:{strokes}"]), route)
        if refusal is not None:
            (off_list if refusal.off_list else held).append(strokes)
            continue
        tried = unread[strokes]
        which = Which.AGAIN if any(sent_under(runner, job.job_key) is not None for job in tried) else Which.UNREAD
        groups[which].append((strokes, tried[-1] if tried else None))
    made = {which: _offer(runner, gateway, which, route, found, drawn) for which, found in groups.items() if found}
    refused = next((each for each in made.values() if isinstance(each, str)), None)
    return Reading({which: each for which, each in made.items() if isinstance(each, Offer)}, waiting_pages,
                   _pages(place for strokes in held for place in drawn[strokes]),
                   bool(handwriting.carried_onto(runner, {place.page.target_blob_sha256 for strokes in held for place in drawn[strokes]})),
                   (route.provider, _pages(place for strokes in off_list for place in drawn[strokes])) if off_list else None, refused, failed)


def press(tx: Tx, gateway: ProviderGateway, registry: JobRegistry, which: Which, stamp: str, *, now: datetime) -> bool:
    """Queue what the page with stamp showed and approve it, if a press would still send the very same; else nothing."""
    offer = reading(tx, gateway).offers.get(which)
    if offer is None or offer.stamp != stamp:
        return False
    for each in offer.sends:
        last = each.last
        if last is not None and _retries(last, offer.route):
            job = jobs.retry(tx, last.id, now=now)
        else:
            if last is not None:
                jobs.supersede(tx, last.id, now=now)
            job = registry.enqueue(tx, _spec(each.strokes, last, offer.route), now=now)
        if offer.total.local:
            continue
        approve(tx, job.job_key, ApprovalKind.CONFIRMATION, each.approves, at=now)
        if offer.passes_budget and each.approves is not None:
            approve(tx, job.job_key, ApprovalKind.BUDGET, each.approves, at=now)
    return True


def _still_unread(tx: Tx, job: Job) -> list[Place] | None:
    """Where the job's strokes are drawn; None, the job ended without sending, when they are not any more or were read
    meanwhile."""
    [strokes] = job.inputs
    places = handwriting.drawn_at(tx, [strokes]).get(strokes)
    if places and not _read(tx, [strokes]):
        return places
    jobs.supersede(tx, job.id, why=jobs.OUTDATED if places else NOT_DRAWN, itself=True)
    return None


async def _picture(job: Job, context: JobContext, source: Path) -> bytes | Finished | None:
    """The PNG the child drew, None when there is nothing on it to read, or how the job ends."""
    work = context.work_dir(job)
    drawing = work / lectures.DRAWING
    shutil.rmtree(drawing, ignore_errors=True)
    try:
        request = {"op": Op.PAGES, "entry": _ENTRY, "path": str(source), "params": {}, "out": str(drawing / lectures.DRAWN)}
        drawn = await run_child(job, request, overlay.LIMITS, drawing)
        if not isinstance(drawn, Answer):
            return drawn
        match drawn.result.get("pages"):
            case []:
                return None
            case [1]:
                return await asyncio.to_thread(lectures._page_image, work, 1)
            case other:
                return Failed(f"the child drew pages {other}, not one")
    finally:
        shutil.rmtree(drawing, ignore_errors=True)


async def _read_ink(job: Job, context: JobContext) -> Finished:
    if (before := await lectures._recorded_before(context, job, OCR_TEXT)) is not None:
        return before
    gateway, [strokes] = lectures._gateway(context), job.inputs
    source = lectures._held(context, strokes)
    if source.stat().st_size > overlay.LIMITS.input_max_bytes:
        return Failed(f"the strokes hold more than {overlay.LIMITS.input_max_bytes} bytes", OutcomeCode.UNSAFE_INPUT)
    picture = await _picture(job, context, source)
    if not isinstance(picture, bytes | None):
        return picture
    places = await context.db.write(lambda tx: _still_unread(tx, job))
    if places is None:
        return Failed(NOT_DRAWN)
    text, cut, route = "", None, None
    if picture is not None:
        try:
            answered = await gateway.see([job.subject_ref], _picture_of(picture), job_key=job.job_key, route=lectures._route_of(job), asked=True)
        except ProviderFailed as error:  # tried again only when the user asks: it may have been billed
            return Failed(str(error))
        if isinstance(answered, Denied):
            return answered.blocked()
        if isinstance(answered, AlreadyMade):
            return await lectures._recorded_before(context, job, OCR_TEXT) or Failed("another Artifact stands under the job's key")
        text, cut, route = lectures._text(answered.reply.text), answered.reply.cut, answered.route
        if not text:
            why = "the model answered" if cut is None else answers.why_cut(cut, MAX_OUTPUT_TOKENS)
            return Failed(f"{why} without any text")
    blocks = [{"id": lectures.block_id(job.job_key, 0), "block_type": "paragraph", "text": text, "refs": [place.locator for place in places]}] if text else []
    body = lectures._marked({"v": 1, "blocks": blocks}, answers.cut_warnings([blocks[0]["id"]] if cut is not None else []))
    made = await lectures._recorded(context, job, OCR_TEXT, body, "artifact/body", route=route)
    return lectures._ended(job, body) if isinstance(made, jobs.Succeeded) else made


def register(registry: JobRegistry) -> None:
    registry.handle(INK_OCR, PIPELINE, _read_ink, timeout=timedelta(seconds=overlay.LIMITS.timeout_s) + _SLACK)
