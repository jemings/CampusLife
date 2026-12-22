"""What a rendition says it renders, so that handwriting on one is joined to its document again after a restore (#17
decisions 14 and 15, D42).

A restored Hub that lacks a document renders it again once an app brings it back, and a converter's output is not the same
bytes twice. The app also brings back the PDF it wrote on, for its layer.save, but no Artifact: the feed is one way. So
every rendition the Hub makes holds a PDF comment naming its document, and a PDF only handwriting names that holds one is
recorded as that document's rendition again. The clients' rule then opens it, as it has ink (HARNESS "material vector").

A PDF takes its document's policy with it, and anyone can write a comment. So the line binds the document to the SHA-256 of
the PDF's own bytes without the line, under a key of the hub_id: every backup of this Hub has that id, and a line copied
into another file, or made elsewhere, is no line. Whoever can reach the sync listener can read the hub_id (D42).

plan_rejoins looks after a batch that brought a layer or a Capture and with every maintenance, and enqueues a job per PDF.
A PDF is left alone until its document has an Attachment, and once an Artifact holds it. A rendition from before the line,
or one without the startxref it goes before, names nothing; neither does one whose document was a different file.
"""

from __future__ import annotations

import asyncio
import hashlib
import hmac
import json
import os
import re
from collections.abc import Iterable
from pathlib import Path
from typing import TYPE_CHECKING, BinaryIO

from . import artifacts, handwriting, jobs
from .blobs import BlobStore, has_blob
from .db import Database, Snapshot, Tx
from .identity import read_identity
from .jobs import Finished, Job, JobSpec, Pipeline, Succeeded

if TYPE_CHECKING:
    from .job_runner import JobContext, JobRegistry

REJOIN = "rendition.rejoin"
PIPELINE = Pipeline("rendition.rejoin-1")
_KEY_FOR = b"campuslife rendition-of line 1"
_LINE = re.compile(rb"%CampusLife-rendition-of:([0-9a-f]{64}) ([0-9a-f]{64}) [0-9a-f]{64}\n")
_LINE_BYTES = len(b"%CampusLife-rendition-of:") + 3 * 64 + 2 + 1
_STARTXREF = b"startxref"
_TAIL_BYTES = 1024
"""Where a PDF reader looks for the last startxref."""
_CHUNK_BYTES = 1 << 20


def _line(original: str, rest: str, hub_id: str) -> bytes:
    """The line of a rendition of original whose bytes without it have the SHA-256 rest."""
    key = hmac.digest(hub_id.encode("ascii"), _KEY_FOR, "sha256")
    mac = hmac.digest(key, bytes.fromhex(original) + bytes.fromhex(rest), "sha256").hex()
    return f"%CampusLife-rendition-of:{original} {rest} {mac}\n".encode("ascii")


def _place(pdf: BinaryIO) -> int | None:
    """The offset of the last startxref. A comment there moves no object and no cross-reference table, and the file still
    ends with %%EOF; None when the PDF has none."""
    tail_at = max(0, os.fstat(pdf.fileno()).st_size - _TAIL_BYTES)
    pdf.seek(tail_at)
    found = pdf.read().rfind(_STARTXREF)
    return None if found < 0 else tail_at + found


def _sha256_without(pdf: BinaryIO, start: int, end: int) -> str:
    digest = hashlib.sha256()
    pdf.seek(0)
    left = start
    while left and (chunk := pdf.read(min(left, _CHUNK_BYTES))):
        digest.update(chunk)
        left -= len(chunk)
    pdf.seek(end)
    while chunk := pdf.read(_CHUNK_BYTES):
        digest.update(chunk)
    return digest.hexdigest()


def add_line(path: Path, original: str, hub_id: str) -> None:
    """Write into the PDF, which has no line yet, that it is this Hub's rendition of original."""
    with path.open("r+b") as pdf:
        at = _place(pdf)
        if at is None:
            return
        line = _line(original, _sha256_without(pdf, at, at), hub_id)
        pdf.seek(at)
        end = pdf.read()
        pdf.seek(at)
        pdf.write(line + end)


def _claimed(path: Path, hub_id: str) -> str | None:
    """The document a line of this Hub in the PDF names; None when there is no such line or the file cannot be read now,
    which the next look tries again. The PDF's own bytes are not looked at: _is_whole does that."""
    try:
        with path.open("rb") as pdf:
            at = _place(pdf)
            if at is None or at < _LINE_BYTES:
                return None
            pdf.seek(at - _LINE_BYTES)
            line = pdf.read(_LINE_BYTES)
    except OSError:
        return None
    said = _LINE.fullmatch(line)
    if said is None:
        return None
    original, rest = (each.decode("ascii") for each in said.groups())
    return original if hmac.compare_digest(line, _line(original, rest, hub_id)) else None


def _is_whole(path: Path) -> bool:
    """Whether the bytes around a line _claimed took are those it was written for."""
    try:
        with path.open("rb") as pdf:
            at = _place(pdf)
            pdf.seek(at - _LINE_BYTES)
            rest = _LINE.fullmatch(pdf.read(_LINE_BYTES))[2]
            return _sha256_without(pdf, at - _LINE_BYTES, at) == rest.decode("ascii")
    except OSError:
        return False


def _documents_among(runner: Tx | Snapshot, blobs: Iterable[str]) -> set[str]:
    rows = runner.execute("SELECT DISTINCT blob_sha256 FROM attachments WHERE blob_sha256 IN (SELECT value FROM json_each(?))", (json.dumps(list(blobs)),))
    return {sha256 for (sha256,) in rows}


async def plan_rejoins(db: Database, blobs: BlobStore) -> int:
    """A job for every PDF only handwriting names whose document the Hub has; how many there are."""
    left, identity = await db.read(lambda snap: (handwriting.unkept_pdfs(snap), read_identity(snap)))
    if not left:
        return 0
    claimed = await asyncio.to_thread(lambda: {pdf: original for pdf in left if (original := _claimed(blobs.path_of(pdf), identity.hub_id))})
    if not claimed:
        return 0
    held = await db.read(lambda snap: _documents_among(snap, claimed.values()))
    whole = await asyncio.to_thread(
        lambda: {pdf: original for pdf, original in sorted(claimed.items()) if original in held and _is_whole(blobs.path_of(pdf))}
    )
    if not whole:
        return 0

    def plan(tx: Tx) -> int:
        documents, unkept = _documents_among(tx, whole.values()), handwriting.unkept_pdfs(tx)
        ready = [(pdf, original) for pdf, original in whole.items() if pdf in unkept and original in documents]
        for pdf, original in ready:
            jobs.enqueue(tx, JobSpec(REJOIN, f"blob:{original}", (original,), {"rendition": pdf}), PIPELINE)
        return len(ready)

    return await db.write(plan)


async def _rejoin(job: Job, context: JobContext) -> Finished:
    def record(tx: Tx) -> None:
        if has_blob(tx, job.params["rendition"]):
            artifacts.record(tx, job, "rendition", job.params["rendition"], behind=True)

    await context.db.write(record)
    return Succeeded()


def register(registry: JobRegistry) -> None:
    registry.handle(REJOIN, PIPELINE, _rejoin)
