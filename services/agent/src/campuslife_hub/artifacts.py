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
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING

from campuslife_contracts import current_artifact, validate

from . import store
from .blobs import has_blob
from .clock import instant
from .db import Snapshot, Tx
from .jobs import Job, JobState
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .providers import Route

WEB_SNAPSHOT = "web_snapshot"
"""The page the Hub fetched for a link Capture (#63): its subject is the Capture, it reads no Blob, and the file
pipeline reads its content like a file."""


class InvalidArtifact(ValueError):
    """The Artifact would break the contract or name content the Hub does not hold."""


class BreaksContract(InvalidArtifact):
    """The Artifact's members break the contract: recording the same again fails the same way."""


def recorded(runner: Tx | Snapshot, job_key: str) -> bool:
    """Whether the job has an Artifact of any type."""
    return runner.execute("SELECT 1 FROM artifacts WHERE job_key = ? LIMIT 1", (job_key,)).fetchone() is not None


def made_by(runner: Tx | Snapshot, job_key: str, artifact_type: str) -> dict | None:
    row = runner.execute("SELECT data FROM artifacts WHERE job_key = ? AND artifact_type = ?", (job_key, artifact_type)).fetchone()
    return None if row is None else json.loads(row[0])


def current(runner: Tx | Snapshot, subject_ref: str, artifact_type: str) -> dict | None:
    """The Artifact of artifact_type about subject_ref that stands for the subject: of those not purged, the one whose
    (created_at, id) is greatest, the contract's rule (#8 decision 4). Search indexes it and #8 cites it (#11 decision
    5); another reading of the same Blob is not current. A purged Artifact's row is gone with its tombstone."""
    return current_of(runner, [subject_ref], artifact_type).get(subject_ref)


def current_of(runner: Tx | Snapshot, subject_refs: Iterable[str], artifact_type: str) -> dict[str, dict]:
    """`current` for many subjects in one pass over the Artifacts, by subject; a subject with none is left out."""
    rows = runner.execute(
        "SELECT data FROM artifacts WHERE artifact_type = ? AND json_extract(data, '$.subject_ref') IN (SELECT value FROM json_each(?))",
        (artifact_type, json.dumps(list(subject_refs))),
    )
    by_subject: dict[str, list[dict]] = {}
    for artifact in (json.loads(data) for (data,) in rows):
        by_subject.setdefault(artifact["subject_ref"], []).append(artifact)
    return {subject: current_artifact(made, subject, artifact_type) for subject, made in by_subject.items()}


def _parsed(created_at: str) -> datetime:
    return datetime.strptime(created_at, "%Y-%m-%dT%H:%M:%S.%fZ").replace(tzinfo=UTC)


def _created_at(runner: Tx | Snapshot, subject_ref: str, artifact_type: str, now: datetime) -> str:
    """now, or 1 ms after the latest created_at of the same subject and type when the clock reads earlier (#8 decision
    4): recording order and the current rule then agree whatever the clock did."""
    (latest,) = runner.execute(
        "SELECT max(json_extract(data, '$.created_at')) FROM artifacts WHERE artifact_type = ? AND json_extract(data, '$.subject_ref') = ?",
        (artifact_type, subject_ref),
    ).fetchone()
    if latest is None:
        return instant(now)
    return instant(max(now, _parsed(latest) + timedelta(milliseconds=1)))


def _created_at_behind(runner: Tx | Snapshot, subject_ref: str, artifact_type: str, now: datetime) -> str:
    """1 ms before the earliest created_at of the same subject and type, or now when there is none: the Artifact is then
    never the current one while there is another (#17 decision 15, D36)."""
    (earliest,) = runner.execute(
        "SELECT min(json_extract(data, '$.created_at')) FROM artifacts WHERE artifact_type = ? AND json_extract(data, '$.subject_ref') = ?",
        (artifact_type, subject_ref),
    ).fetchone()
    return instant(now if earliest is None else _parsed(earliest) - timedelta(milliseconds=1))


def record(
    tx: Tx, job: Job, artifact_type: str, content_blob: str, *, fetched: dict | None = None, route: Route | None = None,
    now: datetime | None = None, behind: bool = False,
) -> dict:
    """The job's Artifact of artifact_type: the one recorded before, or a new one holding content_blob, with fetched
    for a web_snapshot (its final_url and media_type). route, when given, is the provider and model that made it, in
    place of the pipeline's: a job whose model is the one set when it runs records the one the gateway sent to. behind
    is for an Artifact recorded again, older than those there are.

    A cancelled job records nothing: a purge cancels the jobs on what it removes, and one still running then must
    not bring back what the purge took."""
    earlier = made_by(tx, job.job_key, artifact_type)
    if earlier is not None:
        return earlier
    if tx.execute("SELECT 1 FROM processing_jobs WHERE id = ? AND state = ?", (job.id, JobState.CANCELLED.value)).fetchone():
        raise InvalidArtifact(f"job {job.id} was cancelled; what it made is not recorded")
    pipeline = job.pipeline
    models = {
        "provider": pipeline.provider if route is None else route.provider,
        "model": pipeline.model if route is None else route.model,
        "prompt_version": pipeline.prompt_version,
    }
    artifact = {
        "id": str(uuid.uuid4()),
        "artifact_type": artifact_type,
        "subject_ref": job.subject_ref,
        "job_key": job.job_key,
        **{name: value for name, value in models.items() if value is not None},
        "pipeline_version": pipeline.version,
        "input_hashes": list(dict.fromkeys(job.inputs)),
        "content_blob": content_blob,
        "created_at": (_created_at_behind if behind else _created_at)(tx, job.subject_ref, artifact_type, datetime.now(UTC) if now is None else now),
        **({"fetched": fetched} if fetched is not None else {}),
    }
    violations = validate("artifact/artifact", artifact)
    if violations:
        raise BreaksContract(f"the Artifact breaks the contract: {violations}")
    if not has_blob(tx, content_blob):
        raise InvalidArtifact(f"the Hub holds no Blob {content_blob}")
    store.write(tx, EntityRef(Entity.ARTIFACT, artifact["id"]), artifact)
    return artifact
