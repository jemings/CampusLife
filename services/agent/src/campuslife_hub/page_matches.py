"""When a carry of handwriting to a new edition is suggested (#17 decision 17, D42): the one place that proposes carry_ink and
takes it back. HARNESS "제안을 내는 때" is the rule.

converge compares what the rows say now with the Suggestions there are, so the same ones are left in whatever order the ink,
the supersedes, a rendition, a purge or a restore came. It runs after every Mutation that changed something, at the end of a
job that may change what a document opens, after a purge, with every maintenance and when the runner starts.

Whether two PDFs have the same pages is read once, in a child (extract/page_sizes.py), since a Blob does not change.
_judged is the one place that says so: the page_match Artifact is there for two that match, and a job that ended well without
one found that they do not. No provider is called.
"""

from __future__ import annotations

import hashlib
import json
import logging
from collections import defaultdict
from collections.abc import Iterable, Mapping
from dataclasses import dataclass
from datetime import timedelta
from typing import TYPE_CHECKING

from campuslife_contracts import canonical_json

from . import artifacts, handwriting, jobs, suggestions
from .db import Database, Snapshot, Tx
from .extract import page_sizes
from .extract.framework import IDENTIFY, run_on_blob
from .handwriting import Carry
from .jobs import Finished, Job, JobSpec, JobState, Pipeline
from .renditions import REJOIN

if TYPE_CHECKING:
    from .extract.framework import Files
    from .job_runner import JobContext, JobRegistry

log = logging.getLogger(__name__)

COMPARE_PAGES = "compare.pages"
PAGE_MATCH = "page_match"
PIPELINE = Pipeline(f"{COMPARE_PAGES}-{page_sizes.VERSION}+L{page_sizes.LIMITS.hash8()}")
CARRY_INK = "carry_ink"
_SLACK = timedelta(seconds=60)
"""What storing the Artifact may take after its child's time."""


def _straight(supersedes: Iterable[tuple[str, str]], also: Iterable[tuple[str, str]]) -> list[tuple[str, str]]:
    """Of the (older, newer) documents in supersedes, those with no edition between them and none of them before itself, also
    telling of more that come before another."""
    supersedes = set(supersedes)
    later: Mapping[str, set[str]] = defaultdict(set)
    for older, newer in supersedes | set(also):
        later[older].add(newer)

    def leads(start: str, end: str, around: str | None = None) -> bool:
        seen, left = {around}, [start]
        while left:
            if (at := left.pop()) == end:
                return True
            if at not in seen:
                seen.add(at)
                left += later[at]
        return False

    return sorted(
        (older, newer) for older, newer in supersedes
        if not leads(newer, older) and not any(leads(between, newer, around=older) for between in later[older] - {newer})
    )


def _wanted(runner: Tx | Snapshot) -> set[Carry]:
    """The carries that would be suggested if their PDFs match: from the PDF a document opens, when it has ink, to the one the
    next edition of the document opens."""
    supersedes = runner.execute(
        "SELECT DISTINCT to_blob, from_blob FROM relations WHERE from_blob IS NOT NULL AND to_blob IS NOT NULL AND json_extract(data, '$.type') = 'supersedes'"
    ).fetchall()
    if not supersedes:
        return set()
    carried = runner.execute("SELECT source, target FROM carried_ink").fetchall()
    of = handwriting.documents_of(runner, {pdf for each in carried for pdf in each})
    straight = _straight(supersedes, ((older, newer) for source, target in carried for older in of[source] for newer in of[target]))
    held = [json.loads(data) for (data,) in runner.execute(
        "SELECT data FROM attachments WHERE blob_sha256 IN (SELECT value FROM json_each(?))", (json.dumps(sorted({each for pair in straight for each in pair})),)
    )]
    opened, opens = handwriting.opened(runner, held), defaultdict(set)
    for attachment in held:
        if attachment["id"] in opened:
            opens[attachment["blob_sha256"]].add(opened[attachment["id"]])
    found = {Carry(source, target) for older, newer in straight for source in opens[older] for target in opens[newer] if source != target}
    inked = handwriting.inked(runner, {each.source for each in found})
    return {each for each in found if each.source in inked}


def _spec(asked: Carry) -> JobSpec:
    """The params say which is the older: a job's inputs have no order in its job_key."""
    return JobSpec(COMPARE_PAGES, f"blob:{asked.target}", (asked.target, asked.source), {"older": asked.source})


@dataclass(frozen=True)
class _Judged:
    match: dict | None
    """The page_match Artifact of two PDFs that have the same pages."""
    asked: bool
    differ: bool


def _judged(runner: Tx | Snapshot, asked: Carry) -> _Judged:
    key = jobs.job_key(_spec(asked), PIPELINE)
    match = artifacts.made_by(runner, key, PAGE_MATCH)
    job = runner.execute("SELECT state FROM processing_jobs WHERE job_key = ?", (key,)).fetchone()
    return _Judged(match, job is not None, match is None and job == (JobState.SUCCEEDED.value,))


@dataclass(frozen=True)
class _Due:
    """What is left to do for the Suggestions to be those the rows ask for."""

    unread: list[Carry]
    matched: list[tuple[Carry, dict]]
    over: list[dict]

    def __bool__(self) -> bool:
        return bool(self.unread or self.matched or self.over)


def _due(runner: Tx | Snapshot) -> _Due:
    wanted = {each: _judged(runner, each) for each in _wanted(runner)}
    there = [json.loads(data) for (data,) in runner.execute(
        "SELECT data FROM suggestions WHERE json_extract(data, '$.action') = ? AND state IN ('open', 'accepted', 'dismissed')", (CARRY_INK,)
    )]
    known = {Carry(each["proposed"]["from"], each["proposed"]["to"]) for each in there}

    def stands(suggestion: dict) -> bool:
        judged = wanted.get(Carry(suggestion["proposed"]["from"], suggestion["proposed"]["to"]))
        return judged is not None and not judged.differ

    ordered = sorted(wanted, key=lambda each: (each.source, each.target))
    return _Due(
        [each for each in ordered if not wanted[each].asked],
        [(each, wanted[each].match) for each in ordered if wanted[each].match is not None and each not in known],
        [each for each in there if each["state"] == "open" and not stands(each)],
    )


def _documents(asked: Carry) -> list[dict]:
    return [{"v": 1, "kind": "document", "blob": pdf} for pdf in (asked.source, asked.target)]


def converge(tx: Tx) -> int:
    """Take back what no longer holds, propose what does, and queue a job for each two PDFs not compared yet; how many jobs."""
    due = _due(tx)
    for suggestion in due.over:
        suggestions.withdraw(tx, suggestion)
    for asked, match in due.matched:
        suggestions.propose(tx, match["id"], CARRY_INK, {"from": asked.source, "to": asked.target}, _documents(asked))
    for asked in due.unread:
        jobs.enqueue(tx, _spec(asked), PIPELINE)
    return len(due.unread)


async def plan(db: Database) -> int:
    """converge, in a write only when there is something to do. It follows a write whose answer stands whatever becomes of it, so
    a failure is logged, and the next Mutation or maintenance looks again."""
    try:
        return await db.write(converge) if await db.read(lambda snap: bool(_due(snap))) else 0
    except Exception:
        log.exception("looking for handwriting to carry failed")
        return 0


async def _compare(job: Job, context: JobContext) -> Finished:
    asked = Carry(source=job.params["older"], target=job.inputs[0])

    def made(target: str, result: dict):
        if not result["match"]:
            return None
        pages = result["page_count"]
        said = f"Both PDFs have {pages} page{'s' if pages != 1 else ''}, and every page is shown at the same size. What the pages say was not compared."
        body = {"v": 1, "blocks": [{
            "id": hashlib.sha256(canonical_json([job.job_key, 0])).hexdigest(), "block_type": PAGE_MATCH, "text": said, "payload": {"pages": pages},
            "refs": _documents(asked),
        }]}

        return canonical_json(body), lambda tx, content: artifacts.record(tx, job, PAGE_MATCH, content)

    request = {"op": "pages", "entry": "campuslife_hub.extract.page_sizes:compare", "out": str(context.work_dir(job) / "none"),
               "params": {"other": str(context.blobs.path_of(asked.source))}}
    return await run_on_blob(job, context, request, made, page_sizes.LIMITS)


def register(registry: JobRegistry, files: Files) -> None:
    registry.handle(COMPARE_PAGES, PIPELINE, _compare, timeout=timedelta(seconds=page_sizes.LIMITS.timeout_s) + _SLACK)
    registry.at_start(COMPARE_PAGES, lambda context: plan(context.db))
    for job_type in (IDENTIFY, REJOIN, COMPARE_PAGES, *(each.job_type for each in files.extractors.values() if each.kind == "render")):
        registry.on_end(job_type, lambda tx, job, context: converge(tx))
