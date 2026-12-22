"""The overlay of handwriting (#17 decision 3, D42): one PDF Artifact for each strokes Blob, which every client draws over the
page. HARNESS "overlay" says what a client may count on; extract/overlay.py draws it, in a child.

Its subject and only input are the strokes, so it cannot go stale: another revision is another Blob and another job. plan
looks for drawn layers with ink whose strokes no overlay job of this pipeline read, after a batch that changed a layer or
brought a Capture, at every maintenance and when the runner starts. That covers a resend after a restore or a purge, and
the layers there are when the Hub gains or changes its renderer. An earlier revision gets no job of its own.

A purge of the strokes takes the overlay as it takes all that was made of a Blob, and releases the job, so the same strokes
saved again are drawn again. Its policy is that of the strokes, and so of the PDFs they are on (policy).
"""

from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass
from datetime import timedelta
from typing import TYPE_CHECKING

from . import artifacts, jobs
from .db import Database, Snapshot, Tx
from .extract import overlay
from .extract.framework import run_on_blob, written_pdf
from .jobs import Finished, Job, JobSpec, Pipeline

if TYPE_CHECKING:
    from .ingest import CaptureView
    from .job_runner import JobContext, JobRegistry

OVERLAY = "overlay"
"""The job's type, its planner's name and the Artifact's type."""
PIPELINE = Pipeline(f"overlay-{overlay.VERSION}+L{overlay.LIMITS.hash8()}")
_FILE = "overlay.pdf"
_SLACK = timedelta(seconds=60)
"""What storing the PDF may take after its child's time."""


def _undrawn(runner: Tx | Snapshot) -> list[str]:
    rows = runner.execute(
        "SELECT DISTINCT strokes FROM (SELECT json_extract(data, '$.strokes_blob') AS strokes FROM annotation_layers"
        " WHERE json_extract(data, '$.has_ink') AND json_extract(data, '$.adopted_by') IS NULL)"
        " WHERE NOT EXISTS (SELECT 1 FROM processing_jobs WHERE subject_ref = 'blob:' || strokes AND job_type = ? AND pipeline_version = ?"
        " AND NOT job_key GLOB ?) ORDER BY strokes",
        (OVERLAY, PIPELINE.version, jobs.RELEASED + "*"),
    )
    return [strokes for (strokes,) in rows]


async def plan(db: Database) -> int:
    """A job for the strokes of every drawn layer with ink that has none; how many."""
    if not await db.read(_undrawn):
        return 0

    def enqueue(tx: Tx) -> int:
        undrawn = _undrawn(tx)
        for strokes in undrawn:
            jobs.enqueue(tx, JobSpec(OVERLAY, f"blob:{strokes}", (strokes,)), PIPELINE)
        return len(undrawn)

    return await db.write(enqueue)


async def _draw(job: Job, context: JobContext) -> Finished:
    out = context.work_dir(job) / _FILE

    def made(strokes: str, result: dict):
        return written_pdf(out, overlay.LIMITS), lambda tx, content: artifacts.record(tx, job, OVERLAY, content)

    request = {"op": "render", "entry": "campuslife_hub.extract.overlay:render", "params": {}, "out": str(out), "tool": []}
    return await run_on_blob(job, context, request, made, overlay.LIMITS)


@dataclass(frozen=True)
class Overlay:
    """How far the drawing of some strokes is."""

    pdf: str | None
    """The current overlay's Blob."""
    job: Job | None
    """The last job that was to draw them, when there is no overlay."""


def of_strokes(runner: Tx | Snapshot, strokes: Iterable[str]) -> dict[str, Overlay]:
    subjects = {each: f"blob:{each}" for each in strokes}
    drawn = artifacts.current_of(runner, subjects.values(), OVERLAY)
    found = {}
    for each, subject in subjects.items():
        if subject in drawn:
            found[each] = Overlay(drawn[subject]["content_blob"], None)
        else:
            tried = [job for job in jobs.of_subject(runner, subject) if job.job_type == OVERLAY and not jobs.is_released(job)]
            found[each] = Overlay(None, tried[-1] if tried else None)
    return found


async def _no_capture(view: CaptureView, context: JobContext) -> list[JobSpec]:
    return []


def register(registry: JobRegistry) -> None:
    registry.handle(OVERLAY, PIPELINE, _draw, timeout=timedelta(seconds=overlay.LIMITS.timeout_s) + _SLACK)
    registry.plan(OVERLAY, _no_capture, catch_up=lambda context: plan(context.db))
