"""The Inbox's suggestion producer (#8 decisions 11 and 12): what a model reads off an unclassified Capture's file or
link, proposed as Suggestions and never as Items (D9, D10).

A Capture in the Inbox (inbox.unclassified) has each Blob the file pipeline reads of it classified by a job of its own
(classify.inbox), subject the Blob: a file's, or a link's snapshot content (web_snapshot), so 클라우드 전송 허용 on the
Captures page retries one its policy held back (capture_policy.held_back) as it does any job on a file. The job is
planned whatever the policy, so one the policy holds back waits BLOCKED and says why (the precedent of #8 decision 10);
it is planned once the Blob is read: when the Capture is ingested, for bytes read before, and when a reading of the Blob
ends (an end hook) otherwise. A Blob nothing readable was read off (an image, an audio file, a file no extractor reads)
is not classified. The pages of a PDF read without a text layer are read first (lectures.ocr_spec, #8 decision 6).

The job's params name the extraction and the page reading it reads by Artifact id, so reading the Blob again makes a
new job and the same reading is never sent twice (D4). A job looks again when it runs, as an allow on a session's page
or the Captures page lets every job it held back go: it fails, saying why and sending nothing, once no Capture holding
its Blob is unclassified or what it reads is no longer the Blob's current reading. The prompt holds their text blocks, each marked with an alias,
up to CLASSIFY_PROMPT_CHARS; the model cites aliases, and the Hub turns each it held into the block's own Locators (D13),
a snapshot's doc_path refs as they are (decision 12). Each event, announcement and opportunity it names is proposed as
that kind, and a deadline as a task: an unclassified Capture names no course, which an assignment needs. The Hub's
rules of one identity (suggestions.propose: a dismissed fingerprint not opened again, pairs of other dates, a patch of
an accepted Item) apply as they do to a lecture's note; this module only proposes.
"""

from __future__ import annotations

import asyncio
import functools
import json
import logging
from collections.abc import Mapping
from pathlib import Path
from typing import TYPE_CHECKING

from . import answers, artifacts, citations, inbox, jobs, lectures, store, suggestions
from .artifacts import WEB_SNAPSHOT
from .db import Snapshot, Tx
from .extract.framework import IDENTIFY, Source, attachment_source, snapshot_source
from .ingest import CaptureView
from .jobs import Failed, Finished, Job, JobSpec, JobState, Pipeline, Succeeded
from .lectures import EXTRACTION, OCR, OCR_PIPELINE, SETTLED, UNREAD_BLOCK_TYPES
from .providers import Capability, Prompt
from .providers import settings as provider_settings
from .providers.gateway import AlreadyMade, Denied
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .blobs import BlobStore
    from .extract.framework import Files
    from .job_runner import JobContext, JobRegistry

log = logging.getLogger(__name__)

CLASSIFY = "classify.inbox"
CLASSIFICATION = "classification"
PLANNER = "inbox"
PIPELINE = Pipeline("classify.inbox-1", prompt_version="classify.inbox-1")
CLASSIFY_PROMPT_CHARS = 60_000
"""Not measured (측정하지 않은 값): the most characters of blocks a classification's prompt lists, in reading order;
what is past it is counted as inputs_truncated. [사내] #138 item 12 measures what real notices need and cost."""
CLASSIFY_MAX_OUTPUT_TOKENS = 2048
"""Not measured (측정하지 않은 값): the suggestions of one notice; [사내] #138 item 12 measures it."""
KINDS = {"event": "starts_at", "announcement": "due_at", "opportunity": "due_at", "deadline": "due_at"}
"""What the model names, and the column its date goes in: when an event takes place, and the date a notice, an
opportunity or a deadline sets."""
PROPOSED_AS = {"deadline": "task"}
"""A deadline of no known course is a task (#8 decision 11): an assignment needs its course."""
TASK_FIELDS = {"progress": "inbox"}
INSTRUCTIONS = (
    "Read the blocks below, the text of a file or a web page the user saved, and return in suggestions what it "
    "states and nothing else: each event (something that takes place, such as a seminar, a festival, a special lecture "
    "or a club meeting), announcement (a notice from the school, a department, a council or a club), opportunity (a "
    "scholarship, contest, internship, job or lab recruitment to apply for) and deadline (something to hand in or do by "
    "a date). Each block is given after its mark, such as [B:1]. For each, give its title in the language of the text; "
    "its date (YYYY-MM-DD) and time (HH:MM, Korea time) when they are stated, null otherwise: the day an event takes "
    "place, or the date a notice, an opportunity or a deadline sets; and in cites the aliases of the blocks it rests "
    "on, such as B:1, one alias to an item. Return no suggestion when the text states none. Write no mark in text."
)
SCHEMA = {
    "type": "object",
    "additionalProperties": False,
    "required": ["suggestions"],
    "properties": {
        "suggestions": {"type": "array", "items": {
            "type": "object",
            "additionalProperties": False,
            "required": ["kind", "title", "date", "time", "cites"],
            "properties": {
                "kind": {"type": "string", "enum": list(KINDS)},
                "title": {"type": "string"},
                "date": {"type": ["string", "null"]},
                "time": {"type": ["string", "null"]},
                "cites": {"type": "array", "items": {"type": "string"}},
            },
        }},
    },
}


@functools.lru_cache(maxsize=1024)
def _readable(path: Path) -> bool:
    """Whether an extraction body holds a block of text a classification reads. A body is a Blob and never changes."""
    return any(_read_off(block) for block in json.loads(path.read_bytes())["blocks"])


def _read_off(block: Mapping) -> bool:
    return bool(block.get("text")) and block.get("block_type") not in UNREAD_BLOCK_TYPES


def _holders(runner: Tx | Snapshot, sha256: str) -> list[tuple[str, Source]]:
    """Each Capture holding the Blob as a file the pipeline reads, or as its current snapshot, with that Source."""
    held = []
    for (data,) in runner.execute("SELECT data FROM attachments WHERE blob_sha256 = ? ORDER BY rowid", (sha256,)):
        attachment = json.loads(data)
        source = attachment_source(attachment)
        if source is not None:
            held.append((attachment["capture_id"], source))
    for (data,) in runner.execute("SELECT data FROM artifacts WHERE content_blob = ? AND artifact_type = ? ORDER BY rowid", (sha256, WEB_SNAPSHOT)):
        snapshot = json.loads(data)
        current = artifacts.current(runner, snapshot["subject_ref"], WEB_SNAPSHOT)
        if current is not None and current["id"] == snapshot["id"]:
            held.append((snapshot["subject_ref"].removeprefix("capture:"), snapshot_source(snapshot)))
    return held


def plan_source(runner: Tx | Snapshot, files: Files, blobs: BlobStore, source: Source) -> list[JobSpec]:
    """What classifying the Source's Blob needs now: nothing while it is being read or when nothing readable was read
    off it; the page reading of its scanned pages first (lectures.ocr_spec), and once that has ended, succeeded or
    failed, the classification of its current extraction and of the pages read (lectures.text_reading). A page reading
    held back (BLOCKED) has not ended, whatever holds it back: a retry runs it, and its end plans the classification
    then, once (#185 review); one the user skipped (cancelled) has, and one that reads pages again (READS_AGAIN) holds
    nothing back, since the pages read before it are there to classify (#233 decision 4). This is stricter than a lecture note, which waits only for a page
    reading awaiting approval (jobs.awaiting_approval) and reads a file's text without the pages its policy holds back:
    the file is all a classification reads, and the user let none of it go half way (#189 decision 5)."""
    subject = f"blob:{source.sha256}"
    found = files.source_status(runner, source)
    if found.detected_mime is None or any(job.state not in SETTLED for job in found.jobs):
        return []
    made = artifacts.current(runner, subject, EXTRACTION)
    if made is None:
        return []
    pages = None
    reading = lectures.ocr_spec(runner, blobs, source.sha256)
    if reading is not None:
        job = lectures._latest(runner, OCR, subject) or lectures._keyed(runner, jobs.job_key(reading, OCR_PIPELINE))
        if job is None:
            return [reading]
        if job.state not in SETTLED or (job.state is JobState.BLOCKED and not jobs.is_released(job) and lectures.READS_AGAIN not in job.params):
            return []
        pages = lectures.text_reading(runner, blobs, subject)
    if pages is None and not _readable(blobs.path_of(made["content_blob"])):
        return []
    routes = provider_settings.read(runner).routes
    params = {"extraction": made["id"], **({"ocr": pages["id"]} if pages is not None else {}), "route": lectures._route(routes, Capability.GENERATE)}
    return [JobSpec(CLASSIFY, subject, (source.sha256,), params)]


def _reads(params: Mapping) -> list[str]:
    """The Artifacts a classification of these params reads."""
    return [params["extraction"], *([params["ocr"]] if "ocr" in params else [])]


def _stale(runner: Tx | Snapshot, blobs: BlobStore, job: Job) -> str | None:
    """Why the classification job should not send anything now, or None: no Capture holding its Blob is unclassified
    any more (filed while the job waited, then let go by a session's or the Captures page's allow), or what it reads is
    no longer the Blob's current reading (a reprocess, or the page reading, made another)."""
    sha256 = job.subject_ref.removeprefix("blob:")
    if not any(inbox.unclassified(runner, capture_id) for capture_id, _ in _holders(runner, sha256)):
        return f"no Capture holding blob {sha256} is unclassified any more: it was filed, so the Inbox does not classify it"
    made = artifacts.current(runner, job.subject_ref, EXTRACTION)
    pages = lectures.text_reading(runner, blobs, job.subject_ref)
    current = (None if made is None else made["id"], None if pages is None else pages["id"])
    if (job.params["extraction"], job.params.get("ocr")) != current:
        return f"the classification reads {job.params['extraction']}, {job.params.get('ocr')}, not the current reading {current}"
    return None


def _proposal(written: object, held: citations.Allowed) -> tuple[dict | None, list[dict], int]:
    """A create_item the model suggested, its evidence and how many of its citations were refused; None for one that
    names no known kind or no title."""
    if not isinstance(written, Mapping):
        return None, [], 0
    evidence, refused = lectures._cited(written.get("cites"), held)
    title = lectures._text(written.get("title"))
    named = written.get("kind")
    if named not in KINDS or not title:
        return None, evidence, refused
    kind = PROPOSED_AS.get(named, named)
    proposed = {"kind": kind, "title": title, "fields": dict(TASK_FIELDS) if kind == "task" else {}}
    when = lectures._when(written.get("date"), written.get("time"))
    if when is not None:
        proposed[KINDS[named]], proposed["all_day"] = when
    return proposed, evidence, refused


class Classify:
    """The classification handler, its planner and its end hooks; files is the pipeline that reads the Blobs."""

    def __init__(self, files: Files) -> None:
        self.files = files

    def register(self, registry: JobRegistry) -> None:
        registry.handle(CLASSIFY, PIPELINE, self.classify)
        registry.plan(PLANNER, self.plan)
        for job_type in (IDENTIFY, *self.files.extractors, OCR):
            registry.on_end(job_type, self.ended)

    async def plan(self, view: CaptureView, context: JobContext) -> list[JobSpec]:
        """The classifications an unclassified Capture's Blobs read before need; nothing on a Hub without a gateway."""
        if context.gateway is None:
            return []

        def planned(snap: Snapshot) -> list[JobSpec]:
            if not inbox.unclassified(snap, view.capture["id"]):
                return []
            snapshot = artifacts.current(snap, f"capture:{view.capture['id']}", WEB_SNAPSHOT)
            sources = [source for source in map(attachment_source, view.attachments) if source is not None]
            sources += [snapshot_source(snapshot)] if snapshot is not None else []
            return [spec for source in sources for spec in plan_source(snap, self.files, context.blobs, source)]

        return await context.db.read(planned)

    def ended(self, tx: Tx, job: Job, context: JobContext) -> None:
        """A reading of a Blob ended, its identify, an extractor or its page reading, a restart's failure among those:
        plan its classification when a Capture holding it is unclassified."""
        if context.gateway is None:
            return
        sha256 = job.subject_ref.removeprefix("blob:")
        source = next((source for capture_id, source in _holders(tx, sha256) if inbox.unclassified(tx, capture_id)), None)
        if source is None:
            return
        for spec in plan_source(tx, self.files, context.blobs, source):
            if spec.job_type != CLASSIFY or lectures.follows(tx, context.blobs, job, spec, _reads):
                context.registry.enqueue(tx, spec)

    async def classify(self, job: Job, context: JobContext) -> Finished:
        if await context.db.read(lambda snap: artifacts.made_by(snap, job.job_key, CLASSIFICATION)) is not None:
            return Succeeded()
        gateway = lectures._gateway(context)
        named = _reads(job.params)

        def reading(snap: Snapshot) -> str | list[dict]:
            stale = _stale(snap, context.blobs, job)
            return stale if stale is not None else [store.get(snap, EntityRef(Entity.ARTIFACT, artifact_id)) for artifact_id in named]

        read = await context.db.read(reading)
        if isinstance(read, str):
            return Failed(read)

        def read_blocks() -> tuple[list[tuple[str, dict, str]], set[tuple[str, str]], int]:
            held, cut, unread = [], set(), 0
            for artifact in read:
                body = json.loads(context.blobs.path_of(artifact["content_blob"]).read_bytes())
                cut |= {(artifact["id"], each) for each in answers.cut_blocks(body)}
                unread += answers.warned(body, answers.PAGES_UNREAD)
                held += [(artifact["id"], block, lectures.shown(block, (artifact["id"], block["id"]) in cut)) for block in body["blocks"] if _read_off(block)]
            return held, cut, unread

        blocks, cut, unread = await asyncio.to_thread(read_blocks)
        if not blocks:
            return Failed("nothing read off the file holds any text to classify")

        blocks, truncated = lectures.bounded(blocks, CLASSIFY_PROMPT_CHARS)
        if not blocks:
            return Failed(f"not even the first block fits the bound of a classification's prompt ({CLASSIFY_PROMPT_CHARS} characters), so nothing is sent")
        held = citations.allowed((artifact_id, block) for artifact_id, block, _ in blocks)
        listed = "\n\n".join(f"{held.mark(artifact_id, block['id'])} {text}" for artifact_id, block, text in blocks)
        prompt = Prompt(INSTRUCTIONS, f"Blocks:\n\n{listed}", CLASSIFY_MAX_OUTPUT_TOKENS, SCHEMA)
        answered = await gateway.generate([f"artifact:{artifact_id}" for artifact_id in named], prompt, job_key=job.job_key, route=lectures._route_of(job))
        if isinstance(answered, Denied):
            return answered.blocked()
        if isinstance(answered, AlreadyMade):
            return Succeeded()
        if answered.reply.cut is not None:
            return Failed(f"{answers.why_cut(answered.reply.cut, CLASSIFY_MAX_OUTPUT_TOKENS)}; a cut classification is not kept")
        try:
            written = json.loads(answered.reply.text, strict=False)
        except ValueError:
            return Failed("the model's classification is not JSON")
        if not isinstance(written, Mapping) or not isinstance(written.get("suggestions"), list):
            return Failed("the model's classification is not the shape asked for")
        proposals, refused_citations = [], 0
        for each in written["suggestions"]:
            proposed, evidence, refused = _proposal(each, held)
            refused_citations += refused
            if proposed is not None:
                proposals.append((proposed, evidence))
        inputs_cut = unread + sum((artifact_id, block["id"]) in cut for artifact_id, block, _ in blocks)
        counted = [("citations_refused", refused_citations), ("inputs_truncated", truncated), (answers.INPUTS_CUT, inputs_cut)]
        warnings = [{"code": code, "payload": {"count": count}} for code, count in counted if count]
        body = {"v": 1, "blocks": [], **({"warnings": warnings} if warnings else {})}

        def propose(tx: Tx, artifact: dict) -> None:
            for proposed, evidence in proposals:
                try:
                    suggestions.propose(tx, artifact["id"], "create_item", proposed, evidence)
                except suggestions.InvalidSuggestion as error:
                    log.warning("the classification of job %s proposed what cannot be a Suggestion: %s", job.id, error)

        return await lectures._recorded(context, job, CLASSIFICATION, body, "artifact/body", route=answered.route, then=propose)
