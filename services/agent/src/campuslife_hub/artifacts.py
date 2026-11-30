"""Artifacts (D9, E14): what a job made, its content in a Blob, never changed once recorded.

A job's handler records its Artifacts before it returns. A Hub that stops after that and
before the job is finished runs the job again; `record` then gives back what the first run
recorded, so a job leaves one Artifact of each type whatever it made the second time.
A rerun under another pipeline is another job, and makes a new Artifact.
"""

from __future__ import annotations

import json
import uuid
from collections.abc import Iterable
from datetime import datetime

from campuslife_contracts import validate

from . import store
from .blobs import has_blob
from .clock import instant, now_instant
from .db import Snapshot, Tx
from .jobs import Job, JobState
from .store import Entity, EntityRef

WEB_SNAPSHOT = "web_snapshot"
"""The page the Hub fetched for a link Capture (#63): its subject is the Capture, it reads no Blob, and the file
pipeline reads its content like a file."""


class InvalidArtifact(ValueError):
    """The Artifact would break the contract or name content the Hub does not hold."""


class BreaksContract(InvalidArtifact):
    """The Artifact's members break the contract: recording the same again fails the same way."""


def made_by(runner: Tx | Snapshot, job_key: str, artifact_type: str) -> dict | None:
    row = runner.execute("SELECT data FROM artifacts WHERE job_key = ? AND artifact_type = ?", (job_key, artifact_type)).fetchone()
    return None if row is None else json.loads(row[0])


def current(runner: Tx | Snapshot, subject_ref: str, artifact_type: str) -> dict | None:
    """The Artifact of artifact_type about subject_ref that stands for the subject: of those not purged, the one
    recorded last. Search indexes it and #8 cites it (#11 decision 5); another reading of the same Blob is not current."""
    return current_of(runner, [subject_ref], artifact_type).get(subject_ref)


def current_of(runner: Tx | Snapshot, subject_refs: Iterable[str], artifact_type: str) -> dict[str, dict]:
    """`current` for many subjects in one pass over the Artifacts, by subject; a subject with none is left out. An
    Artifact's row is inserted once and only ever rewritten in place (a touch), so its rowid orders the recording."""
    rows = runner.execute(
        "SELECT data FROM artifacts"
        " WHERE artifact_type = ? AND json_extract(data, '$.subject_ref') IN (SELECT value FROM json_each(?))"
        " ORDER BY rowid",
        (artifact_type, json.dumps(list(subject_refs))),
    )
    return {artifact["subject_ref"]: artifact for artifact in (json.loads(data) for (data,) in rows)}


def record(tx: Tx, job: Job, artifact_type: str, content_blob: str, *, fetched: dict | None = None, now: datetime | None = None) -> dict:
    """The job's Artifact of artifact_type: the one recorded before, or a new one holding content_blob, with fetched
    for a web_snapshot (its final_url and media_type).

    A cancelled job records nothing: a purge cancels the jobs on what it removes, and one still running then must
    not bring back what the purge took."""
    earlier = made_by(tx, job.job_key, artifact_type)
    if earlier is not None:
        return earlier
    if tx.execute("SELECT 1 FROM processing_jobs WHERE id = ? AND state = ?", (job.id, JobState.CANCELLED.value)).fetchone():
        raise InvalidArtifact(f"job {job.id} was cancelled; what it made is not recorded")
    pipeline = job.pipeline
    models = {"provider": pipeline.provider, "model": pipeline.model, "prompt_version": pipeline.prompt_version}
    artifact = {
        "id": str(uuid.uuid4()),
        "artifact_type": artifact_type,
        "subject_ref": job.subject_ref,
        "job_key": job.job_key,
        **{name: value for name, value in models.items() if value is not None},
        "pipeline_version": pipeline.version,
        "input_hashes": list(dict.fromkeys(job.inputs)),
        "content_blob": content_blob,
        "created_at": now_instant() if now is None else instant(now),
        **({"fetched": fetched} if fetched is not None else {}),
    }
    violations = validate("artifact/artifact", artifact)
    if violations:
        raise BreaksContract(f"the Artifact breaks the contract: {violations}")
    if not has_blob(tx, content_blob):
        raise InvalidArtifact(f"the Hub holds no Blob {content_blob}")
    store.write(tx, EntityRef(Entity.ARTIFACT, artifact["id"]), artifact)
    return artifact
