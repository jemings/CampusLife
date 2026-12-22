"""What a rendition says it renders, so that handwriting on one is joined to its document again after a restore (#17
decision 14, D42).

A restored Hub that lacks a document renders it again once an app brings it back, and a converter's output is not the same
bytes twice. The app also brings back the PDF it wrote on, for its layer.save, but no Artifact: the feed is one way. So
every rendition the Hub makes ends with a PDF comment naming its document, and a PDF only handwriting names that ends so is
recorded as that document's rendition again. The clients' rule then opens it, as it has ink (HARNESS "material vector").

plan_rejoins looks after a batch that brought a layer or a Capture and with every maintenance, and enqueues a job per PDF.
A PDF is left alone until its document has an Attachment, and once an Artifact holds it. A rendition from before this
comment names nothing; neither does one whose document was a different file.
"""

from __future__ import annotations

import asyncio
import os
import re
from pathlib import Path
from typing import TYPE_CHECKING

from . import artifacts, handwriting, jobs
from .blobs import BlobStore, has_blob
from .db import Database, Tx
from .jobs import Finished, Job, JobSpec, Pipeline, Succeeded

if TYPE_CHECKING:
    from .job_runner import JobContext, JobRegistry

REJOIN = "rendition.rejoin"
PIPELINE = Pipeline("rendition.rejoin-1")
_MARK = re.compile(rb"\n%CampusLife-rendition-of:([0-9a-f]{64})\n\Z")
_MARK_BYTES = 128
"""More than the comment is long."""


def mark(original: str) -> bytes:
    """What the Hub writes after a rendition's last line: a reader of the PDF passes over it."""
    return f"\n%CampusLife-rendition-of:{original}\n".encode("ascii")


def _original_of(path: Path) -> str | None:
    """The document the PDF says it renders; None when it says none or cannot be read now, which the next look tries again."""
    try:
        with path.open("rb") as handle:
            handle.seek(max(0, os.fstat(handle.fileno()).st_size - _MARK_BYTES))
            found = _MARK.search(handle.read())
    except OSError:
        return None
    return found[1].decode("ascii") if found else None


async def plan_rejoins(db: Database, blobs: BlobStore) -> int:
    """A job for every PDF only handwriting names whose document the Hub has; how many there are."""
    left = await db.read(handwriting.unkept_pdfs)
    if not left:
        return 0
    said = await asyncio.to_thread(lambda: {pdf: _original_of(blobs.path_of(pdf)) for pdf in left})

    def plan(tx: Tx) -> int:
        planned = 0
        for pdf in sorted(handwriting.unkept_pdfs(tx)):
            original = said.get(pdf)
            if original is None or tx.execute("SELECT 1 FROM attachments WHERE blob_sha256 = ?", (original,)).fetchone() is None:
                continue
            jobs.enqueue(tx, JobSpec(REJOIN, f"blob:{original}", (original,), {"rendition": pdf}), PIPELINE)
            planned += 1
        return planned

    return await db.write(plan) if any(said.values()) else 0


async def _rejoin(job: Job, context: JobContext) -> Finished:
    def record(tx: Tx) -> None:
        if has_blob(tx, job.params["rendition"]):
            artifacts.record(tx, job, "rendition", job.params["rendition"])

    await context.db.write(record)
    return Succeeded()


def register(registry: JobRegistry) -> None:
    registry.handle(REJOIN, PIPELINE, _rejoin)
