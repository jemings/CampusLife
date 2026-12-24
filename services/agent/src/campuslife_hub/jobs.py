"""ProcessingJobs (D1, D4, E12): the only place processing state is kept.

A job is found by its job_key, the hash of what decides its result: its type, inputs,
params and the pipeline that runs it. Enqueueing the same again returns the job already
there, in whatever state it is; only `retry` puts a failed or blocked job back. A job's
state changes only as TRANSITIONS allows, checked in the UPDATE itself.
"""

from __future__ import annotations

import enum
import hashlib
import json
import re
import uuid
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from datetime import UTC, datetime

from campuslife_contracts import canonical_json

from . import answers, store
from .clock import instant
from .db import Snapshot, Tx
from .store import Entity, EntityRef


class JobState(enum.StrEnum):
    PENDING = "pending"
    RUNNING = "running"
    RETRY_WAIT = "retry_wait"
    SUCCEEDED = "succeeded"
    FAILED = "failed"
    BLOCKED = "blocked"
    CANCELLED = "cancelled"


class OutcomeCode(enum.StrEnum):
    UNSUPPORTED = "unsupported"
    PASSWORD_REQUIRED = "password_required"
    CORRUPT = "corrupt"
    NEEDS_CONVERSION = "needs_conversion"
    PARTIAL = "partial"
    POLICY_BLOCKED = "policy_blocked"
    BUDGET_BLOCKED = "budget_blocked"
    UNSAFE_INPUT = "unsafe_input"
    CONFIRMATION_REQUIRED = "confirmation_required"
    """A cloud send waits for the user to confirm it (#8 decision 9): asked before each send, or the price is unknown."""
    NOT_SET_UP = "not_set_up"
    """No provider to send to: no route for the capability, no adapter for its provider, or no usable key (#8)."""


MAX_ATTEMPTS = 5
"""Attempts a job gets before it fails: errors, and Hub restarts while it ran, count alike."""

STOPPED_BY_RESTART = "the Hub stopped while the job ran"
RELEASED = "released:"
"""The job_key prefix of a finished job whose input Blob went (migration 0010): history that no longer runs."""

AWAITING_APPROVAL = frozenset({OutcomeCode.CONFIRMATION_REQUIRED, OutcomeCode.BUDGET_BLOCKED})
"""The outcomes of a job blocked until the user approves its send (#8 decision 9) or skips it (#189 decision 3)."""

TRANSITIONS: Mapping[JobState, frozenset[JobState]] = {
    JobState.RUNNING: frozenset({JobState.PENDING, JobState.RETRY_WAIT}),
    JobState.RETRY_WAIT: frozenset({JobState.RUNNING}),
    JobState.SUCCEEDED: frozenset({JobState.RUNNING, JobState.PENDING, JobState.RETRY_WAIT}),
    JobState.FAILED: frozenset({JobState.RUNNING}),
    JobState.BLOCKED: frozenset({JobState.RUNNING}),
    JobState.CANCELLED: frozenset({JobState.PENDING, JobState.RETRY_WAIT, JobState.RUNNING, JobState.BLOCKED}),
    JobState.PENDING: frozenset({JobState.FAILED, JobState.BLOCKED}),
}
"""Each state a job can be moved to, with the states it can be moved there from (E12), some only as GUARDED says."""

GUARDED: Mapping[tuple[JobState, JobState], frozenset[OutcomeCode]] = {
    (JobState.BLOCKED, JobState.CANCELLED): AWAITING_APPROVAL,
}
"""The moves of TRANSITIONS, (from, to), open only to a job blocked with one of these outcomes and not released
(waits): a blocked job is cancelled only when the user skips the send it awaits approval for (#189 decision 3), or when a later
job takes its place (supersede)."""

UNFINISHED = frozenset({JobState.PENDING, JobState.RETRY_WAIT, JobState.RUNNING})
"""The states a job has yet to finish from: the ones `cancel` ends."""

SKIPPED = "the user skipped this send instead of approving it"
"""The error of a job ended by `skip`."""

SUPERSEDED = "a later request took its place, so this one sends nothing"
"""The error of a job ended by `supersede`."""

OUTDATED = "what it was to read was read again since, so this one sends nothing"
"""The error of a job ended by `supersede` for its text, whether or not another has taken its place (#263)."""

KEPT = "cancelled after its result was recorded: the result is kept, nothing more is planned from it, and any job queued along with it still runs"
"""The error of a job ended by `keep`, which succeeded all the same."""


@dataclass(frozen=True)
class Pipeline:
    """What runs a job type, and so part of job_key (D4): another version or model makes other jobs."""

    version: str
    provider: str | None = None
    model: str | None = None
    prompt_version: str | None = None


@dataclass(frozen=True)
class JobSpec:
    job_type: str
    subject_ref: str
    inputs: tuple[str, ...] = ()
    """SHA-256 of each input: Blobs, and Artifacts by their content Blob. A set: their order and repeats make no
    other job, so an order that matters goes in params."""
    params: Mapping[str, object] = field(default_factory=dict)


@dataclass(frozen=True)
class Job:
    id: str
    job_key: str
    job_type: str
    subject_ref: str
    inputs: tuple[str, ...]
    params: dict
    pipeline: Pipeline
    state: JobState
    outcome_code: OutcomeCode | None
    attempts: int
    next_attempt_at: str | None
    error: str | None
    created_at: str
    updated_at: str
    estimate: dict | None = None
    """What a job blocked by a provider denial waits to have approved: its Estimate.to_json (#8 decision 20)."""


@dataclass(frozen=True)
class Succeeded:
    outcome_code: OutcomeCode | None = None
    """partial when only part of the input could be processed."""


@dataclass(frozen=True)
class Failed:
    error: str
    outcome_code: OutcomeCode | None = None


@dataclass(frozen=True)
class Blocked:
    """Waits for the user or a setting to change, then for `retry`."""

    outcome_code: OutcomeCode
    error: str
    estimate: Mapping[str, object] | None = None
    """The Estimate.to_json of the provider send the job was denied, for the user to approve; kept until the job is
    retried or finishes otherwise."""


type Finished = Succeeded | Failed | Blocked


class NoSuchJob(LookupError):
    pass


class NotRetryable(Exception):
    pass


SHA256 = re.compile("[0-9a-f]{64}")


def job_key(spec: JobSpec, pipeline: Pipeline) -> str:
    """D4. The inputs are a set: their order does not change the key. The subject is not part of it."""
    parts = {
        "job_type": spec.job_type,
        "inputs": sorted(set(spec.inputs)),
        "params": dict(spec.params),
        "pipeline_version": pipeline.version,
        "provider": pipeline.provider,
        "model": pipeline.model,
        "prompt_version": pipeline.prompt_version,
    }
    return hashlib.sha256(canonical_json(parts)).hexdigest()


@dataclass(frozen=True)
class _Stored:
    """The columns a spec fills in its job's row."""

    job_key: str
    job_type: str
    subject_ref: str
    inputs: str
    params: str


def _bound(text: str) -> str:
    """sqlite3 binds a str as UTF-8, so a str holding a lone surrogate cannot be stored."""
    text.encode("utf-8")
    return text


def _stored(spec: JobSpec, pipeline: Pipeline) -> _Stored:
    """spec as enqueue stores it; TypeError or ValueError when it cannot be stored."""
    for name in ("job_type", "subject_ref"):
        value = getattr(spec, name)
        if not isinstance(value, str) or not value:
            raise TypeError(f"a job's {name} is a non-empty str, not {value!r}")
    for sha256 in spec.inputs:
        if not isinstance(sha256, str) or not SHA256.fullmatch(sha256):
            raise ValueError(f"a job's inputs are SHA-256 hex digests, not {sha256!r}")
    return _Stored(
        job_key(spec, pipeline),
        _bound(spec.job_type),
        _bound(spec.subject_ref),
        json.dumps(list(spec.inputs)),
        _bound(json.dumps(dict(spec.params), ensure_ascii=False)),
    )


def check(spec: JobSpec, pipeline: Pipeline) -> str:
    """spec's job_key under pipeline; TypeError or ValueError when spec cannot be stored as a job."""
    return _stored(spec, pipeline).job_key


COLUMNS = (
    "id, job_key, job_type, subject_ref, inputs, params, pipeline_version, provider, model, prompt_version,"
    " state, outcome_code, attempts, next_attempt_at, error, created_at, updated_at, estimate"
)


def _job(row: tuple) -> Job:
    (identifier, key, job_type, subject_ref, inputs, params, version, provider, model, prompt_version,
     state, outcome_code, attempts, next_attempt_at, error, created_at, updated_at, estimate) = row
    return Job(
        identifier, key, job_type, subject_ref, tuple(json.loads(inputs)), json.loads(params),
        Pipeline(version, provider, model, prompt_version), JobState(state), None if outcome_code is None else OutcomeCode(outcome_code),
        attempts, next_attempt_at, error, created_at, updated_at, None if estimate is None else json.loads(estimate),
    )


def _now(now: datetime | None) -> str:
    return instant(datetime.now(UTC) if now is None else now)


def get(runner: Tx | Snapshot, job_id: str) -> Job:
    row = runner.execute(f"SELECT {COLUMNS} FROM processing_jobs WHERE id = ?", (job_id,)).fetchone()
    if row is None:
        raise NoSuchJob(job_id)
    return _job(row)


def of_subject(runner: Tx | Snapshot, subject_ref: str) -> list[Job]:
    rows = runner.execute(f"SELECT {COLUMNS} FROM processing_jobs WHERE subject_ref = ? ORDER BY rowid", (subject_ref,)).fetchall()
    return [_job(row) for row in rows]


def summary(runner: Tx | Snapshot, subject_refs: Iterable[str]) -> dict | None:
    """processing_summary (E20, #8 decision 13): the jobs about subject_refs that still stand, released ones left out,
    counted by state, and the blocked ones by outcome_code; None when there are none."""
    rows = runner.execute(
        "SELECT state, outcome_code, count(*) FROM processing_jobs WHERE subject_ref IN (SELECT value FROM json_each(?))"
        " AND NOT job_key GLOB ? GROUP BY state, outcome_code",
        (json.dumps(list(dict.fromkeys(subject_refs))), RELEASED + "*"),
    ).fetchall()
    counted: dict[str, int] = {}
    reasons: dict[str, int] = {}
    for state, code, count in rows:
        counted[state] = counted.get(state, 0) + count
        if state == JobState.BLOCKED.value:
            reasons[code] = reasons.get(code, 0) + count
    if not counted:
        return None
    return {**counted, "blocked_reasons": reasons} if reasons else counted


def latest(runner: Tx | Snapshot, limit: int, *, quiet: Iterable[str] = ()) -> list[Job]:
    """The limit jobs enqueued last, the last first; of the types in quiet only those the user may retry."""
    retried = [state.value for state in TRANSITIONS[JobState.PENDING]]
    rows = runner.execute(
        f"SELECT {COLUMNS} FROM processing_jobs WHERE job_type NOT IN (SELECT value FROM json_each(?))"
        f" OR state IN ({_placeholders(retried)}) AND NOT job_key GLOB ? ORDER BY rowid DESC LIMIT ?",
        (json.dumps(list(quiet)), *retried, RELEASED + "*", limit),
    )
    return [_job(row) for row in rows]


def counts(runner: Tx | Snapshot) -> dict[JobState, int]:
    """How many jobs are in each state."""
    found = dict(runner.execute("SELECT state, count(*) FROM processing_jobs GROUP BY state").fetchall())
    return {state: found.get(state.value, 0) for state in JobState}


def enqueue(tx: Tx, spec: JobSpec, pipeline: Pipeline, *, now: datetime | None = None) -> Job:
    """The job for spec under pipeline: a new pending one, or the one with its job_key as it stands."""
    stored = _stored(spec, pipeline)
    at = _now(now)
    inserted = tx.execute(
        f"INSERT INTO processing_jobs ({COLUMNS}) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, NULL, 0, ?, NULL, ?, ?, NULL)"
        " ON CONFLICT (job_key) DO NOTHING",
        (
            str(uuid.uuid4()), stored.job_key, stored.job_type, stored.subject_ref, stored.inputs, stored.params,
            pipeline.version, pipeline.provider, pipeline.model, pipeline.prompt_version, JobState.PENDING.value, at, at, at,
        ),
    ).rowcount == 1
    if inserted:
        _touch_subject(tx, stored.subject_ref)
    (identifier,) = tx.execute("SELECT id FROM processing_jobs WHERE job_key = ?", (stored.job_key,)).fetchone()
    return get(tx, identifier)


def _touch_subject(tx: Tx, subject_ref: str) -> None:
    """A job's state shows on its subject (processing_summary, E20), so the feed sends the subject out again; a Blob is
    no feed row, so a job on one sends again every Attachment holding it and their Captures (#8 decision 13)."""
    kind, _, sha256 = subject_ref.partition(":")
    if kind == "blob":
        held = tx.execute("SELECT id, capture_id FROM attachments WHERE blob_sha256 = ? ORDER BY id", (sha256,)).fetchall()
        for attachment_id, _ in held:
            store.touch(tx, EntityRef(Entity.ATTACHMENT, attachment_id))
        for capture_id in dict.fromkeys(capture_id for _, capture_id in held):
            store.touch(tx, EntityRef(Entity.CAPTURE, capture_id))
        return
    ref = EntityRef.parse(subject_ref)
    if ref is not None:
        store.touch(tx, ref)


def _change(
    tx: Tx, job_id: str, state: JobState, now: datetime | None, *, sources: Iterable[JobState] | None = None,
    guarded: Mapping[tuple[JobState, JobState], frozenset[OutcomeCode]] = GUARDED, **columns: object,
) -> bool:
    """Every change of a job's state passes here; whether TRANSITIONS, with guarded, let the job move from where it is,
    and from one of sources when they are named."""
    allowed = TRANSITIONS[state] if sources is None else TRANSITIONS[state] & set(sources)
    free = sorted(source.value for source in allowed if (source, state) not in guarded)
    where, where_values = [f"state IN ({_placeholders(free)})"], list(free)
    for source in sorted(source for source in allowed if (source, state) in guarded):
        codes = sorted(code.value for code in guarded[source, state])
        where.append(f"(state = ? AND outcome_code IN ({_placeholders(codes)}) AND NOT job_key GLOB ?)")
        where_values += [source.value, *codes, RELEASED + "*"]
    assignments = "".join(f", {name} = ?" for name in columns)
    values = [value.value if isinstance(value, enum.Enum) else value for value in columns.values()]
    changed = tx.execute(
        f"UPDATE processing_jobs SET state = ?{assignments}, updated_at = ? WHERE id = ? AND ({' OR '.join(where)})"
        " RETURNING subject_ref",
        (state.value, *values, _now(now), job_id, *where_values),
    ).fetchall()
    for (subject_ref,) in changed:
        _touch_subject(tx, subject_ref)
    return bool(changed)


def _placeholders(values: Sequence[object]) -> str:
    return ", ".join("?" for _ in values)


def claim(tx: Tx, job_types: Iterable[str], *, now: datetime, skipping: Iterable[str] = ()) -> Job | None:
    """The waiting job of one of job_types, other than the ids in skipping, that has been due longest, now running
    and one attempt further."""
    types, skipped = sorted(set(job_types)), sorted(set(skipping))
    row = tx.execute(
        f"SELECT id FROM processing_jobs WHERE next_attempt_at <= ? AND job_type IN ({_placeholders(types)})"
        f" AND id NOT IN ({_placeholders(skipped)}) ORDER BY next_attempt_at, rowid LIMIT 1",
        (instant(now), *types, *skipped),
    ).fetchone()
    if row is None:
        return None
    job = get(tx, row[0])
    _change(tx, job.id, JobState.RUNNING, now, attempts=job.attempts + 1, next_attempt_at=None)
    return get(tx, job.id)


def next_due(runner: Tx | Snapshot, job_types: Iterable[str], *, skipping: Iterable[str] = ()) -> str | None:
    """When the soonest waiting job of one of job_types, other than the ids in skipping, is due."""
    types, skipped = sorted(set(job_types)), sorted(set(skipping))
    (due,) = runner.execute(
        f"SELECT min(next_attempt_at) FROM processing_jobs WHERE job_type IN ({_placeholders(types)}) AND id NOT IN ({_placeholders(skipped)})",
        (*types, *skipped),
    ).fetchone()
    return due


def _recorded(result: object) -> tuple[JobState, OutcomeCode | None, str | None, str | None]:
    estimate = None
    match result:
        case Succeeded(code) if code is None or code in OutcomeCode:
            state, error = JobState.SUCCEEDED, None
        case Failed(str() as error, code) if code is None or code in OutcomeCode:
            state = JobState.FAILED
        case Blocked(code, str() as error, shown) if code in OutcomeCode and (shown is None or isinstance(shown, Mapping)):
            state = JobState.BLOCKED
            estimate = None if shown is None else json.dumps(dict(shown), ensure_ascii=False, sort_keys=True)
        case _:
            raise ValueError(f"{result!r} is not how a job finishes")
    return state, None if code is None else OutcomeCode(code), None if error is None else answers.storable(error), estimate


def finish(tx: Tx, job_id: str, result: Finished, *, now: datetime | None = None) -> Job:
    """A running job ends as result says; a job no longer running stays as it is. ValueError for a result
    outside Succeeded, Failed and Blocked with their outcome codes and error strings."""
    state, code, error, estimate = _recorded(result)
    _change(tx, job_id, state, now, sources={JobState.RUNNING}, outcome_code=code, error=error, next_attempt_at=None, estimate=estimate)
    return get(tx, job_id)


def defer(tx: Tx, job_id: str, error: str, *, at: datetime, now: datetime | None = None) -> Job:
    """A running job waits until `at`, keeping its attempts; a job no longer running stays as it is."""
    _change(tx, job_id, JobState.RETRY_WAIT, now, error=answers.storable(error), next_attempt_at=instant(at))
    return get(tx, job_id)


def is_released(job: Job) -> bool:
    return job.job_key.startswith(RELEASED)


def waits(job: Job, outcome_codes: Iterable[OutcomeCode]) -> bool:
    """Whether the job is blocked with one of outcome_codes and a retry can still run it: a released job is history
    and waits for nothing (blocked_for reads the same rule)."""
    return job.state is JobState.BLOCKED and job.outcome_code in set(outcome_codes) and not is_released(job)


def awaiting_approval(job: Job) -> bool:
    """Whether the job waits for the user to approve its send or skip it (AWAITING_APPROVAL): blocked for a
    confirmation or the budget, and not released."""
    return waits(job, AWAITING_APPROVAL)


def _blocked_for(outcome_codes: Iterable[OutcomeCode]) -> tuple[str, tuple]:
    codes = sorted(OutcomeCode(code).value for code in outcome_codes)
    return (f"FROM processing_jobs WHERE state = ? AND outcome_code IN ({_placeholders(codes)}) AND NOT job_key GLOB ?",
            (JobState.BLOCKED.value, *codes, RELEASED + "*"))


def blocked_for(runner: Tx | Snapshot, outcome_codes: Iterable[OutcomeCode], *, limit: int = -1) -> list[str]:
    """The ids of the jobs that wait (waits) with one of outcome_codes, the latest first, at most limit of them."""
    where, values = _blocked_for(outcome_codes)
    return [job_id for (job_id,) in runner.execute(f"SELECT id {where} ORDER BY rowid DESC LIMIT ?", (*values, limit))]


def count_blocked_for(runner: Tx | Snapshot, outcome_codes: Iterable[OutcomeCode]) -> int:
    where, values = _blocked_for(outcome_codes)
    (count,) = runner.execute(f"SELECT count(*) {where}", values).fetchone()
    return count


def retry(tx: Tx, job_id: str, *, now: datetime) -> Job:
    """The same row, pending again as if new (E12): only a failed or blocked job, and not one whose Blob went."""
    job = get(tx, job_id)
    if is_released(job):
        raise NotRetryable(f"job {job_id} read a Blob the Hub no longer holds; the same bytes stored again are processed anew")
    if not _change(tx, job_id, JobState.PENDING, now, attempts=0, outcome_code=None, error=None, next_attempt_at=instant(now), estimate=None):
        raise NotRetryable(f"job {job_id} is {job.state}; only a failed or blocked job is retried")
    return get(tx, job_id)


def try_now(tx: Tx, job_id: str, *, now: datetime) -> bool:
    """A job that waits to be tried again is due now, its attempts kept; False, and nothing done, for any other."""
    due = tx.execute("UPDATE processing_jobs SET next_attempt_at = ? WHERE id = ? AND state = ?", (instant(now), job_id, JobState.RETRY_WAIT.value))
    return due.rowcount == 1


def owing_end_hooks(runner: Tx | Snapshot) -> list[str]:
    """The jobs whose end hooks no runner has run yet, oldest first: those a restart failed, and those a purge released
    before their end (owe_end_hooks)."""
    return [job_id for (job_id,) in runner.execute("SELECT id FROM processing_jobs WHERE end_hooks_owed = 1 ORDER BY rowid")]


WAS_ABOUT = "was_about"
"""The param of a job a purge released before its end: the lecture sessions that what went with it was about, whose links
went too, so that its end hooks plan those (#273). A job an earlier build released has none."""


def owe_end_hooks(tx: Tx, job_id: str, *, was_about: Sequence[str] | None = None) -> None:
    """The job ended where no runner runs its end hooks: the next runner's pass runs them once (owing_end_hooks), and
    finds was_about in its params (WAS_ABOUT)."""
    tx.execute("UPDATE processing_jobs SET end_hooks_owed = 1 WHERE id = ?", (job_id,))
    if was_about is not None:
        tx.execute(f"UPDATE processing_jobs SET params = json_set(params, '$.{WAS_ABOUT}', json(?)) WHERE id = ?", (json.dumps(list(was_about)), job_id))


def end_hooks_run(tx: Tx, job_id: str) -> None:
    """The job owes its end hooks no longer: written in the transaction that ran them."""
    tx.execute("UPDATE processing_jobs SET end_hooks_owed = 0 WHERE id = ?", (job_id,))


def cancel(tx: Tx, job_id: str, *, now: datetime | None = None) -> Job:
    """A job not yet finished ends cancelled; a finished one, one awaiting approval among them, stays as it is. The
    handler of a running one is then stopped by its runner (JobRunner.cancel)."""
    _change(tx, job_id, JobState.CANCELLED, now, sources=UNFINISHED, next_attempt_at=None)
    return get(tx, job_id)


def partly_made(tx: Tx, job_id: str) -> None:
    """The running job's result, being recorded in this transaction, is partial: its outcome_code says so from now on, for
    a Cancel that ends the job before its handler can (keep). An end the handler gives writes its own (finish)."""
    tx.execute("UPDATE processing_jobs SET outcome_code = ? WHERE id = ? AND state = ?", (OutcomeCode.PARTIAL.value, job_id, JobState.RUNNING.value))


def keep(tx: Tx, job_id: str, *, now: datetime | None = None) -> Job:
    """A job not yet finished whose result is recorded ends succeeded when it is cancelled, its error KEPT (#245): the
    result stands, which is what every reader of a succeeded job looks for, and partial where it was recorded as such
    (partly_made). Its end hooks do not run, and it owes none."""
    if _change(tx, job_id, JobState.SUCCEEDED, now, sources=UNFINISHED, error=KEPT, next_attempt_at=None, estimate=None):
        end_hooks_run(tx, job_id)
    return get(tx, job_id)


def was_cancelled(job: Job) -> bool:
    """Whether a Cancel ended the job, its result recorded (keep) or not (cancel); one skipped or superseded is too."""
    return job.state is JobState.CANCELLED or job.state is JobState.SUCCEEDED and job.error == KEPT


def skip(tx: Tx, job_id: str, *, now: datetime | None = None) -> Job:
    """A job awaiting approval (awaiting_approval) ends cancelled without sending, its error SKIPPED and its Estimate
    gone; any other job stays as it is (#189 decision 3). Its runner runs the end hooks (JobRunner.skip)."""
    _change(tx, job_id, JobState.CANCELLED, now, sources={JobState.BLOCKED}, error=SKIPPED, next_attempt_at=None, estimate=None)
    return get(tx, job_id)


def supersede(tx: Tx, job_id: str, *, why: str = SUPERSEDED, itself: bool = False, now: datetime | None = None) -> Job:
    """A job that waits, to run, to be tried again or blocked for any reason, ends cancelled without sending because a
    later one took its place, its error SUPERSEDED (#233), or OUTDATED (why); a finished or released one stays as it is,
    and so does a running one unless its own handler asks (itself), before it sends. No end hooks run: what would be
    planned at its end is planned by who asks."""
    if not is_released(get(tx, job_id)):
        sources = {JobState.PENDING, JobState.RETRY_WAIT, JobState.BLOCKED} | ({JobState.RUNNING} if itself else set())
        _change(tx, job_id, JobState.CANCELLED, now, sources=sources, guarded={}, error=why, next_attempt_at=None, estimate=None)
    return get(tx, job_id)


def is_superseded(job: Job) -> bool:
    return job.state is JobState.CANCELLED and job.error in (SUPERSEDED, OUTDATED)


@dataclass(frozen=True)
class Recovered:
    """The jobs one recover_after_restart found running, by id: those that wait again and those that failed."""

    waiting: tuple[str, ...] = ()
    failed: tuple[str, ...] = ()


def recover_after_restart(tx: Tx, *, now: datetime) -> Recovered:
    """Jobs a stopped Hub left running wait again, due now, or fail once they used MAX_ATTEMPTS (E12). One that fails
    owes its end hooks, which no runner ran here, to the next runner's start (owing_end_hooks)."""
    waiting, failed = [], []
    for (job_id,) in tx.execute("SELECT id FROM processing_jobs WHERE state = ? ORDER BY rowid", (JobState.RUNNING.value,)).fetchall():
        if get(tx, job_id).attempts >= MAX_ATTEMPTS:
            finish(tx, job_id, Failed(STOPPED_BY_RESTART), now=now)
            owe_end_hooks(tx, job_id)
            failed.append(job_id)
        else:
            defer(tx, job_id, STOPPED_BY_RESTART, at=now, now=now)
            waiting.append(job_id)
    return Recovered(tuple(waiting), tuple(failed))
