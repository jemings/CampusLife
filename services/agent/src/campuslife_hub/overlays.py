"""The overlay of handwriting (#17 decision 3, D42): one PDF Artifact for each strokes Blob, which every client draws over the
page. HARNESS "overlay" says what a client may count on; extract/overlay.py draws it, in a child.

Its subject and only input are the strokes, so it cannot go stale: another revision is another Blob and another job. plan
looks for drawn layers with ink whose strokes no overlay job of this pipeline read, after a batch that changed a layer or
brought a Capture, at every maintenance and when the runner starts. That covers a resend after a restore or a purge, and
the layers there are when the Hub gains or changes its renderer. An earlier revision gets no job of its own. Maintenance
and the start also ask again for an overlay whose file is gone (replace_lost), while that of its strokes is there: the same
strokes give the same bytes, so the file comes back under every Artifact that names it.

A purge of the strokes takes the overlay as it takes all that was made of a Blob, and releases the job, so the same strokes
saved again are drawn again. Its policy is that of the strokes, and so of the PDFs they are on (policy).
"""

from __future__ import annotations

import uuid
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING

from . import artifacts, jobs
from .blobs import BlobStore
from .db import Database, Snapshot, Tx
from .extract import overlay
from .extract.framework import run_on_blob, written_pdf
from .jobs import UNFINISHED, Finished, Job, JobSpec, JobState, Pipeline

if TYPE_CHECKING:
    from .job_runner import JobContext, JobRegistry

OVERLAY = "overlay"
"""The job's type and the Artifact's."""
PIPELINE = Pipeline(f"overlay-{overlay.VERSION}+L{overlay.LIMITS.hash8()}")
_FILE = "overlay.pdf"
_SLACK = timedelta(seconds=60)
"""What storing the PDF may take after its child's time."""


_AGAIN = "again"
"""The param of a job that draws strokes an ended job was for: a nonce, so that it is another job."""
_INKED = ("SELECT DISTINCT json_extract(data, '$.strokes_blob') AS strokes FROM annotation_layers"
          " WHERE json_extract(data, '$.has_ink') AND json_extract(data, '$.adopted_by') IS NULL")


def _undrawn(runner: Tx | Snapshot) -> list[str]:
    rows = runner.execute(
        f"SELECT strokes FROM ({_INKED}) WHERE NOT EXISTS (SELECT 1 FROM processing_jobs WHERE subject_ref = 'blob:' || strokes AND job_type = ? AND pipeline_version = ?"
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
            jobs.enqueue(tx, _spec(strokes), PIPELINE)
        return len(undrawn)

    return await db.write(enqueue)


def _spec(strokes: str, **params: str) -> JobSpec:
    return JobSpec(OVERLAY, f"blob:{strokes}", (strokes,), params)


def draw_again(tx: Tx, blobs: BlobStore, strokes: str) -> bool:
    """Have the strokes drawn once more, whatever became of the last job for them, one that waits to be tried again at
    once. False while one waits its turn or runs, when the strokes' own file is gone, which leaves nothing to draw, and when
    there is no job: plan makes the first, and a purge took those of the strokes it took."""
    last, now = _last_job(tx, strokes), datetime.now(UTC)
    if last is None or not blobs.path_of(strokes).is_file():
        return False
    if last.state in UNFINISHED:
        return jobs.try_now(tx, last.id, now=now)
    if last.state in jobs.TRANSITIONS[JobState.PENDING]:
        jobs.retry(tx, last.id, now=now)
    else:
        jobs.enqueue(tx, _spec(strokes, **{_AGAIN: str(uuid.uuid4())}), PIPELINE)
    return True


async def replace_lost(db: Database, blobs: BlobStore) -> int:
    """A job for each drawn layer's overlay whose file is gone, when the last one drew it; how many. One that failed or was
    cancelled since waits for the user."""
    drawn = await db.read(lambda snap: snap.execute(
        "SELECT substr(json_extract(data, '$.subject_ref'), 6) AS drawn, content_blob FROM artifacts"
        f" WHERE artifact_type = ? AND drawn IN ({_INKED})", (OVERLAY,)
    ).fetchall())
    gone = await blobs.without_file({pdf for _, pdf in drawn})
    if not gone:
        return 0

    def ask(tx: Tx) -> int:
        lost = [strokes for strokes, overlay in of_strokes(tx, {strokes for strokes, pdf in drawn if pdf in gone}).items()
                if overlay.pdf in gone and overlay.job is not None and overlay.job.state is JobState.SUCCEEDED]
        return sum(draw_again(tx, blobs, strokes) for strokes in lost)

    return await db.write(ask)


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
    """The current overlay's Blob; its file may be gone."""
    job: Job | None
    """The last job that was to draw them."""


def _last_job(runner: Tx | Snapshot, strokes: str) -> Job | None:
    tried = [job for job in jobs.of_subject(runner, f"blob:{strokes}") if job.job_type == OVERLAY and not jobs.is_released(job)]
    return tried[-1] if tried else None


def of_strokes(runner: Tx | Snapshot, strokes: Iterable[str]) -> dict[str, Overlay]:
    subjects = {each: f"blob:{each}" for each in strokes}
    drawn = artifacts.current_of(runner, subjects.values(), OVERLAY)
    return {each: Overlay(drawn[subject]["content_blob"] if subject in drawn else None, _last_job(runner, each)) for each, subject in subjects.items()}


async def _at_start(context: JobContext) -> int:
    return await plan(context.db) + await replace_lost(context.db, context.blobs)


def register(registry: JobRegistry) -> None:
    registry.handle(OVERLAY, PIPELINE, _draw, timeout=timedelta(seconds=overlay.LIMITS.timeout_s) + _SLACK)
    registry.at_start(OVERLAY, _at_start)
