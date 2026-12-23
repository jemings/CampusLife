import re
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal

import pytest

from campuslife_hub import jobs, store
from campuslife_hub.clock import instant
from campuslife_hub.jobs import Blocked, Failed, JobSpec, JobState, NotRetryable, OutcomeCode, Pipeline, Succeeded
from campuslife_hub.store import Entity, EntityRef

PDF = "a" * 64
SLIDES = "b" * 64
EXTRACT = Pipeline("extract-1")
NOW = datetime(2026, 3, 2, 0, 30, tzinfo=UTC)


def extraction(**changes):
    return JobSpec(**{"job_type": "extract.text", "subject_ref": "attachment:7c9e6679-7425-40de-944b-e07fc1f90ae7", "inputs": (PDF,), "params": {}, **changes})


async def enqueue(db, spec=None, pipeline=EXTRACT, now=NOW):
    return await db.write(lambda tx: jobs.enqueue(tx, spec or extraction(), pipeline, now=now))


async def job(db, job_id):
    return await db.read(lambda snap: jobs.get(snap, job_id))


async def count(db):
    return await db.read(lambda snap: snap.execute("SELECT count(*) FROM processing_jobs").fetchone()[0])


async def claim(db, now=NOW, job_types=("extract.text",)):
    return await db.write(lambda tx: jobs.claim(tx, job_types, now=now))


async def test_an_enqueued_job_is_pending_and_due_now_with_no_attempts(db):
    queued = await enqueue(db)

    assert queued == await job(db, queued.id)
    assert (queued.job_type, queued.subject_ref, queued.inputs, queued.params, queued.pipeline) == (
        "extract.text", "attachment:7c9e6679-7425-40de-944b-e07fc1f90ae7", (PDF,), {}, EXTRACT,
    )
    assert (queued.state, queued.attempts, queued.outcome_code, queued.error) == (JobState.PENDING, 0, None, None)
    assert queued.next_attempt_at == instant(NOW)
    assert re.fullmatch("[0-9a-f]{64}", queued.job_key)


async def test_the_same_spec_under_the_same_pipeline_is_one_job(db):
    first = await enqueue(db)

    again = await enqueue(db, now=NOW + timedelta(hours=1))

    assert again == first
    assert await count(db) == 1


@pytest.mark.parametrize(
    ("spec", "pipeline"),
    [
        (extraction(job_type="extract.ocr"), EXTRACT),
        (extraction(inputs=(PDF, SLIDES)), EXTRACT),
        (extraction(params={"language": "ko"}), EXTRACT),
        (extraction(), Pipeline("extract-2")),
        (extraction(), Pipeline("extract-1", provider="local")),
        (extraction(), Pipeline("extract-1", model="whisper-small")),
        (extraction(), Pipeline("extract-1", prompt_version="p1")),
    ],
    ids=["job_type", "inputs", "params", "pipeline_version", "provider", "model", "prompt_version"],
)
async def test_each_part_of_the_job_key_makes_another_job(db, spec, pipeline):
    first = await enqueue(db)

    other = await enqueue(db, spec, pipeline)

    assert other.job_key != first.job_key
    assert await count(db) == 2


async def test_the_subject_and_the_order_and_repeats_of_inputs_are_not_part_of_the_job_key(db):
    first = await enqueue(db, extraction(inputs=(PDF, SLIDES)))

    again = await enqueue(db, extraction(inputs=(SLIDES, PDF, SLIDES), subject_ref="attachment:6ba7b810-9dad-41d1-80b4-00c04fd430c8"))

    assert again == first


@pytest.mark.parametrize(
    "spec",
    [
        extraction(params={"due": date(2026, 3, 2)}),
        extraction(params={"scale": float("nan")}),
        extraction(params={"pages": (1, 2)}),
        extraction(subject_ref=None),
        extraction(subject_ref=""),
        extraction(inputs=("slides.pdf",)),
        extraction(inputs=(7,)),
        extraction(inputs=("a" * 63,)),
        extraction(inputs=("A" * 64,)),
        extraction(subject_ref="attachment:x\ud800"),
        extraction(params={"n": 10**5000}),
        extraction(params={"scale": Decimal("1.5")}),
        extraction(job_type=7),
    ],
    ids=[
        "date param", "nan param", "tuple param", "no subject", "empty subject", "input not a sha256", "input not a str",
        "input of 63 digits", "input in capitals", "subject not UTF-8", "param past what JSON text holds", "Decimal param",
        "job type not a str",
    ],
)
async def test_a_spec_that_cannot_be_stored_is_refused_and_nothing_is_queued(db, spec):
    with pytest.raises((TypeError, ValueError)):
        jobs.check(spec, EXTRACT)
    with pytest.raises((TypeError, ValueError)):
        await enqueue(db, spec)

    assert await count(db) == 0


def test_a_spec_that_can_be_stored_checks_to_its_job_key():
    assert jobs.check(extraction(params={"language": "ko"}), EXTRACT) == jobs.job_key(extraction(params={"language": "ko"}), EXTRACT)


async def test_a_claimed_job_is_running_with_one_more_attempt(db):
    queued = await enqueue(db)

    claimed = await claim(db)

    assert claimed == await job(db, queued.id)
    assert (claimed.state, claimed.attempts, claimed.next_attempt_at) == (JobState.RUNNING, 1, None)
    assert await claim(db) is None


async def test_only_due_jobs_of_the_given_types_are_claimed_oldest_first(db):
    later = await enqueue(db, extraction(params={"n": 2}), now=NOW + timedelta(seconds=1))
    earlier = await enqueue(db, extraction(params={"n": 1}))
    await enqueue(db, extraction(job_type="summary"))

    assert await claim(db, now=NOW - timedelta(seconds=1)) is None
    assert [(await claim(db, now=NOW + timedelta(seconds=1))).id for _ in range(2)] == [earlier.id, later.id]
    assert await claim(db, now=NOW + timedelta(days=1)) is None


async def test_the_ids_skipped_are_neither_claimed_nor_due(db):
    held = await enqueue(db, now=NOW - timedelta(minutes=1))
    other = await enqueue(db, extraction(params={"page": 2}))

    assert await db.read(lambda snap: jobs.next_due(snap, ["extract.text"], skipping=[held.id])) == instant(NOW)
    assert (await db.write(lambda tx: jobs.claim(tx, ["extract.text"], now=NOW, skipping=[held.id]))).id == other.id
    assert await db.write(lambda tx: jobs.claim(tx, ["extract.text"], now=NOW, skipping=[held.id])) is None
    assert await db.read(lambda snap: jobs.next_due(snap, ["extract.text"], skipping=[held.id])) is None
    assert (await claim(db)).id == held.id


@pytest.mark.parametrize(
    ("result", "state", "code", "error"),
    [
        (Succeeded(), JobState.SUCCEEDED, None, None),
        (Succeeded(OutcomeCode.PARTIAL), JobState.SUCCEEDED, OutcomeCode.PARTIAL, None),
        (Failed("not a PDF", OutcomeCode.CORRUPT), JobState.FAILED, OutcomeCode.CORRUPT, "not a PDF"),
        (Blocked(OutcomeCode.PASSWORD_REQUIRED, "encrypted"), JobState.BLOCKED, OutcomeCode.PASSWORD_REQUIRED, "encrypted"),
        (Blocked(OutcomeCode.CONFIRMATION_REQUIRED, "ask first"), JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED, "ask first"),
    ],
)
async def test_a_finished_job_keeps_its_state_outcome_and_error(db, result, state, code, error):
    queued = await enqueue(db)
    await claim(db)

    await db.write(lambda tx: jobs.finish(tx, queued.id, result))

    finished = await job(db, queued.id)
    assert (finished.state, finished.outcome_code, finished.error, finished.attempts, finished.next_attempt_at) == (state, code, error, 1, None)


async def test_a_deferred_job_waits_until_its_time_and_is_then_claimed_again(db):
    queued = await enqueue(db)
    await claim(db)
    at = NOW + timedelta(minutes=2)

    await db.write(lambda tx: jobs.defer(tx, queued.id, "provider busy", at=at))

    waiting = await job(db, queued.id)
    assert (waiting.state, waiting.error, waiting.next_attempt_at) == (JobState.RETRY_WAIT, "provider busy", instant(at))
    assert await claim(db, now=at - timedelta(milliseconds=1)) is None
    assert (await claim(db, now=at)).attempts == 2


@pytest.mark.parametrize("result", [Failed("broken", OutcomeCode.CORRUPT), Blocked(OutcomeCode.POLICY_BLOCKED, "blocked")])
async def test_retry_puts_a_failed_or_blocked_job_back_as_new(db, result):
    queued = await enqueue(db)
    await claim(db)
    await db.write(lambda tx: jobs.finish(tx, queued.id, result))
    later = NOW + timedelta(hours=1)

    retried = await db.write(lambda tx: jobs.retry(tx, queued.id, now=later))

    assert retried == await job(db, queued.id)
    assert (retried.id, retried.state, retried.attempts, retried.outcome_code, retried.error) == (queued.id, JobState.PENDING, 0, None, None)
    assert retried.next_attempt_at == instant(later)
    assert await count(db) == 1


async def in_state(db, state):
    """A job brought to state through the queue's own steps."""
    queued = await enqueue(db)
    if state is not JobState.PENDING:
        await claim(db)
    match state:
        case JobState.RETRY_WAIT:
            await db.write(lambda tx: jobs.defer(tx, queued.id, "busy", at=NOW))
        case JobState.SUCCEEDED:
            await db.write(lambda tx: jobs.finish(tx, queued.id, Succeeded()))
        case JobState.CANCELLED:
            await db.write(lambda tx: jobs.cancel(tx, queued.id))
    return await job(db, queued.id)


async def test_a_job_with_no_provider_set_up_waits_blocked_and_runs_again_once_retried(db):
    """#8: not_set_up is a reason of its own, a route, an adapter or a key missing, so the local UI offers to set one
    up and not decision 10's cloud permission; once there, the Jobs page's Retry runs the job again."""
    queued = await enqueue(db)
    await claim(db)
    await db.write(lambda tx: jobs.finish(tx, queued.id, Blocked(OutcomeCode("not_set_up"), "no key is stored for openai")))
    blocked = await job(db, queued.id)

    retried = await db.write(lambda tx: jobs.retry(tx, queued.id, now=NOW + timedelta(hours=1)))

    assert (blocked.state, blocked.outcome_code, blocked.error) == (JobState.BLOCKED, "not_set_up", "no key is stored for openai")
    assert (retried.state, retried.outcome_code) == (JobState.PENDING, None)


@pytest.mark.parametrize("state", [JobState.PENDING, JobState.RUNNING, JobState.RETRY_WAIT, JobState.SUCCEEDED, JobState.CANCELLED])
async def test_retry_refuses_a_job_that_did_not_fail_or_block(db, state):
    before = await in_state(db, state)
    assert before.state is state

    with pytest.raises(NotRetryable):
        await db.write(lambda tx: jobs.retry(tx, before.id, now=NOW))

    assert await job(db, before.id) == before


@pytest.mark.parametrize("state", [JobState.PENDING, JobState.RETRY_WAIT, JobState.RUNNING])
async def test_a_job_not_yet_finished_is_cancelled_and_never_claimed(db, state):
    queued = await in_state(db, state)

    cancelled = await db.write(lambda tx: jobs.cancel(tx, queued.id))

    assert (cancelled.state, cancelled.next_attempt_at) == (JobState.CANCELLED, None)
    assert await claim(db, now=NOW + timedelta(days=1)) is None


@pytest.mark.parametrize("state", [JobState.PENDING, JobState.RETRY_WAIT, JobState.SUCCEEDED, JobState.CANCELLED])
@pytest.mark.parametrize(
    "change",
    [
        lambda tx, job_id: jobs.finish(tx, job_id, Succeeded()),
        lambda tx, job_id: jobs.finish(tx, job_id, Failed("broken")),
        lambda tx, job_id: jobs.finish(tx, job_id, Blocked(OutcomeCode.POLICY_BLOCKED, "blocked")),
        lambda tx, job_id: jobs.defer(tx, job_id, "busy", at=NOW + timedelta(hours=1)),
    ],
    ids=["succeed", "fail", "block", "defer"],
)
async def test_only_a_running_job_finishes_or_waits_again(db, state, change):
    before = await in_state(db, state)

    assert await db.write(lambda tx: change(tx, before.id)) == before
    assert await job(db, before.id) == before


@pytest.mark.parametrize(
    "result",
    [Succeeded("partly"), Failed(None), Failed("broken", "broken"), Blocked(None, "blocked"), Blocked(OutcomeCode.POLICY_BLOCKED, 3), "done", None],
    ids=["unknown outcome", "no error", "unknown failure outcome", "blocked without outcome", "error not a str", "a str", "nothing"],
)
async def test_a_result_outside_the_contract_is_refused_and_the_job_stays_running(db, result):
    running = await in_state(db, JobState.RUNNING)

    with pytest.raises(ValueError, match="is not how a job finishes"):
        await db.write(lambda tx: jobs.finish(tx, running.id, result))

    assert await job(db, running.id) == running


async def test_an_outcome_given_as_its_value_is_recorded_as_that_outcome(db):
    running = await in_state(db, JobState.RUNNING)

    finished = await db.write(lambda tx: jobs.finish(tx, running.id, Failed("not a PDF", "corrupt")))

    assert (finished.state, finished.outcome_code) == (JobState.FAILED, OutcomeCode.CORRUPT)


async def test_cancelling_a_finished_job_changes_nothing(db):
    queued = await enqueue(db)
    await claim(db)
    await db.write(lambda tx: jobs.finish(tx, queued.id, Succeeded()))
    before = await job(db, queued.id)

    assert await db.write(lambda tx: jobs.cancel(tx, queued.id)) == before


@pytest.mark.parametrize("partly", [True, False])
@pytest.mark.parametrize("again", [True, False])
async def test_a_job_cancelled_after_its_result_was_recorded_keeps_whether_that_is_partial(db, partly, again):
    """Its end could not be written and it waits to run again, or it runs."""
    queued = await enqueue(db)
    await claim(db)
    if partly:
        await db.write(lambda tx: jobs.partly_made(tx, queued.id))
    if again:
        await db.write(lambda tx: jobs.defer(tx, queued.id, "disk I/O error", at=NOW))

    ended = await db.write(lambda tx: jobs.keep(tx, queued.id))

    assert (ended.state, ended.outcome_code, ended.error) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL if partly else None, jobs.KEPT)
    assert jobs.was_cancelled(ended)


@pytest.mark.parametrize("result, code", [(Succeeded(), None), (Succeeded(OutcomeCode.PARTIAL), OutcomeCode.PARTIAL), (Failed("broken"), None)])
async def test_the_end_a_handler_gives_says_itself_whether_the_result_is_partial(db, result, code):
    queued = await enqueue(db)
    await claim(db)
    await db.write(lambda tx: jobs.partly_made(tx, queued.id))

    assert (await db.write(lambda tx: jobs.finish(tx, queued.id, result))).outcome_code is code


async def test_a_cancelled_job_stays_cancelled_when_its_spec_is_enqueued_again(db):
    queued = await enqueue(db)
    await db.write(lambda tx: jobs.cancel(tx, queued.id))

    again = await enqueue(db)

    assert (again.id, again.state) == (queued.id, JobState.CANCELLED)


async def blocked_with(db, code):
    queued = await enqueue(db)
    await claim(db)
    return await db.write(lambda tx: jobs.finish(tx, queued.id, Blocked(code, "held", {"approve_usd": "0.01"})))


RELEASED = "released"
"""A job blocked for a confirmation whose input Blob then went: history that waits for nothing (migration 0010)."""


async def released_with(db, code):
    blocked = await blocked_with(db, code)
    await db.write(lambda tx: tx.execute("INSERT INTO blobs (sha256, size, stored_at) VALUES (?, 1, 't0')", (PDF,)))
    await db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (PDF,)))
    released = await job(db, blocked.id)
    assert jobs.is_released(released) and released.state is JobState.BLOCKED
    return released


SKIP_TABLE = [
    (JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED, True),
    (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED, True),
    (RELEASED, OutcomeCode.CONFIRMATION_REQUIRED, False),
    (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED, False),
    (JobState.BLOCKED, OutcomeCode.NOT_SET_UP, False),
    (JobState.BLOCKED, OutcomeCode.NEEDS_CONVERSION, False),
    (JobState.PENDING, None, False),
    (JobState.RUNNING, None, False),
    (JobState.RETRY_WAIT, None, False),
    (JobState.SUCCEEDED, None, False),
    (JobState.FAILED, None, False),
    (JobState.CANCELLED, None, False),
]


async def placed(db, state, code):
    if state is JobState.FAILED:
        running = await in_state(db, JobState.RUNNING)
        return await db.write(lambda tx: jobs.finish(tx, running.id, Failed("broken", OutcomeCode.CORRUPT)))
    if state is JobState.BLOCKED:
        return await blocked_with(db, code)
    if state == RELEASED:
        return await released_with(db, code)
    return await in_state(db, state)


@pytest.mark.parametrize("state, code, awaiting", SKIP_TABLE, ids=[f"{state}-{code}" for state, code, _ in SKIP_TABLE])
async def test_only_a_job_blocked_awaiting_an_approval_is_skipped_into_cancelled(db, state, code, awaiting):
    """#189 decision 3: a send held for the user's approval can be declined; a job held back by its policy, a setting
    or a conversion, one whose input went (released), and one not blocked at all, stays as it is."""
    before = await placed(db, state, code)
    if state != RELEASED:
        assert (before.state, before.outcome_code if state is JobState.BLOCKED else None) == (state, code)

    skipped = await db.write(lambda tx: jobs.skip(tx, before.id, now=NOW + timedelta(hours=1)))

    assert jobs.awaiting_approval(before) is awaiting
    if awaiting:
        assert (skipped.state, skipped.next_attempt_at, skipped.estimate, skipped.error) == (JobState.CANCELLED, None, None, jobs.SKIPPED)
        assert await claim(db, now=NOW + timedelta(days=1)) is None
        with pytest.raises(NotRetryable):
            await db.write(lambda tx: jobs.retry(tx, before.id, now=NOW))
    else:
        assert skipped == before == await job(db, before.id)


@pytest.mark.parametrize("state, code", [row[:2] for row in SKIP_TABLE], ids=[f"{state}-{code}" for state, code, _ in SKIP_TABLE])
async def test_a_job_that_waits_ends_when_a_later_one_takes_its_place(db, state, code):
    """#233: whatever it waits for; a running, finished or released job stays as it is."""
    before = await placed(db, state, code)

    ended = await db.write(lambda tx: jobs.supersede(tx, before.id, now=NOW + timedelta(hours=1)))

    if state in (JobState.BLOCKED, JobState.PENDING, JobState.RETRY_WAIT):
        assert (ended.state, ended.error, ended.next_attempt_at, ended.estimate) == (JobState.CANCELLED, jobs.SUPERSEDED, None, None)
        assert jobs.is_superseded(ended) and await claim(db, now=NOW + timedelta(days=1)) is None
        assert await db.read(jobs.owing_end_hooks) == []
        with pytest.raises(NotRetryable):
            await db.write(lambda tx: jobs.retry(tx, before.id, now=NOW))
    else:
        assert ended == before == await job(db, before.id) and not jobs.is_superseded(ended)


async def test_cancelling_a_job_awaiting_an_approval_changes_nothing(db):
    """Only a skip ends a job awaiting approval: the Jobs page's Cancel is for a job not yet finished."""
    before = await blocked_with(db, OutcomeCode.CONFIRMATION_REQUIRED)

    assert await db.write(lambda tx: jobs.cancel(tx, before.id)) == before


async def test_an_unknown_job_id_is_no_such_job(db):
    with pytest.raises(jobs.NoSuchJob):
        await db.write(lambda tx: jobs.cancel(tx, "00000000-0000-4000-8000-000000000000"))


async def test_jobs_are_listed_by_subject_in_the_order_they_were_enqueued(db):
    subject = "capture:0f8fad5b-d9cb-469f-a165-70867728950e"
    first = await enqueue(db, extraction(subject_ref=subject))
    await enqueue(db, extraction(params={"other": True}))
    second = await enqueue(db, extraction(job_type="extract.ocr", subject_ref=subject))

    assert [queued.id for queued in await db.read(lambda snap: jobs.of_subject(snap, subject))] == [first.id, second.id]


async def test_jobs_a_stopped_hub_left_running_wait_again_or_fail_once_out_of_attempts(db):
    fresh, spent, waiting, done = [await enqueue(db, extraction(params={"n": n})) for n in range(4)]
    assert (await claim(db)).id == fresh.id
    for finished, state, attempts in ((spent, "running", jobs.MAX_ATTEMPTS), (done, "succeeded", 1)):
        await db.write(lambda tx: tx.execute(
            "UPDATE processing_jobs SET state = ?, attempts = ?, next_attempt_at = NULL WHERE id = ?", (state, attempts, finished.id)
        ))
    untouched = [await job(db, each.id) for each in (waiting, done)]
    restarted = NOW + timedelta(hours=1)

    assert await db.write(lambda tx: jobs.recover_after_restart(tx, now=restarted)) == jobs.Recovered(waiting=(fresh.id,), failed=(spent.id,))

    again, out = await job(db, fresh.id), await job(db, spent.id)
    assert (again.state, again.attempts, again.next_attempt_at, again.error) == (JobState.RETRY_WAIT, 1, instant(restarted), jobs.STOPPED_BY_RESTART)
    assert (out.state, out.attempts, out.next_attempt_at, out.error) == (JobState.FAILED, jobs.MAX_ATTEMPTS, None, jobs.STOPPED_BY_RESTART)
    assert [await job(db, each.id) for each in (waiting, done)] == untouched


CAPTURE = {"id": "6ba7b810-9dad-41d1-80b4-00c04fd430c8", "device_id": "16fd2706-8baf-433b-82eb-8c7fada847da",
           "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "manual"}}


async def feed_revs(db):
    return dict(await db.read(lambda snap: snap.execute("SELECT entity || ':' || id, rev FROM sync_index").fetchall()))


async def test_a_job_that_is_queued_or_changes_state_sends_its_subject_out_again(db):
    subject = f"capture:{CAPTURE['id']}"
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.CAPTURE, CAPTURE["id"]), CAPTURE))
    spec = extraction(subject_ref=subject)
    revs = [await feed_revs(db)]

    queued = await enqueue(db, spec)
    revs.append(await feed_revs(db))
    await enqueue(db, spec)
    revs.append(await feed_revs(db))
    await claim(db)
    revs.append(await feed_revs(db))
    await db.write(lambda tx: jobs.finish(tx, queued.id, Succeeded(), now=NOW))
    revs.append(await feed_revs(db))
    await db.write(lambda tx: jobs.finish(tx, queued.id, Failed("late"), now=NOW))
    await db.write(lambda tx: jobs.cancel(tx, queued.id, now=NOW))
    revs.append(await feed_revs(db))

    subject_revs = [each[subject] for each in revs]
    assert subject_revs[0] < subject_revs[1] == subject_revs[2] < subject_revs[3] < subject_revs[4] == subject_revs[5]
    assert await db.read(lambda snap: store.get(snap, EntityRef(Entity.CAPTURE, CAPTURE["id"]))) == CAPTURE


async def test_a_job_whose_subject_the_feed_does_not_hold_changes_no_feed_row(db):
    queued = await enqueue(db, extraction(subject_ref=f"blob:{PDF}"))
    await claim(db)
    await db.write(lambda tx: jobs.finish(tx, queued.id, Succeeded(), now=NOW))
    await enqueue(db)

    assert await feed_revs(db) == {}
