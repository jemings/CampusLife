import asyncio
import logging
import sqlite3
import threading
import time
from datetime import UTC, datetime, timedelta

import pytest

from blob_files import once_stored
from campuslife_hub import artifacts, jobs, results
from campuslife_hub.clock import instant
from campuslife_hub.job_runner import HANDLER_TIMEOUT, RETRY_DELAYS, STOP_GRACE, JobContext, JobRegistry, JobRunner, UnknownJobType
from campuslife_hub.jobs import MAX_ATTEMPTS, Blocked, Failed, JobSpec, JobState, OutcomeCode, Pipeline, Succeeded
from test_capture_commit import blob_store
from waiting import until

__all__ = ["blob_store"]

NOW = datetime(2026, 3, 2, 0, 30, tzinfo=UTC)
EXTRACT = Pipeline("extract-1")


class Clock:
    def __init__(self):
        self.now = NOW

    def __call__(self):
        return self.now


def spec(n=1, job_type="extract.text"):
    return JobSpec(job_type, f"attachment:{n}", ("a" * 64,), {"n": n})


@pytest.fixture
def clock():
    return Clock()


@pytest.fixture
def registry():
    return JobRegistry()


@pytest.fixture
def runner(db, blob_store, registry, clock):
    return JobRunner(JobContext(db, blob_store, registry), clock=clock)


def handles(registry, run, job_type="extract.text", pipeline=EXTRACT, **options):
    registry.handle(job_type, pipeline, run, **options)
    return run


async def enqueue(db, registry, *specs):
    return await db.write(lambda tx: [registry.enqueue(tx, each, now=NOW) for each in specs])


async def job(db, queued):
    return await db.read(lambda snap: jobs.get(snap, queued.id))


def returning(result, seen=None):
    async def run(job, context):
        if seen is not None:
            seen.append((job, context))
        return result

    return run


def raising(error):
    async def run(job, context):
        raise error

    return run


async def test_a_registered_job_type_is_enqueued_under_its_pipeline(db, registry):
    handles(registry, returning(Succeeded()), pipeline=Pipeline("extract-3", model="m"))

    [queued] = await enqueue(db, registry, spec())

    assert queued.pipeline == Pipeline("extract-3", model="m")


async def test_a_job_type_is_registered_once_and_an_unknown_one_cannot_be_enqueued(db, registry):
    handles(registry, returning(Succeeded()))

    with pytest.raises(ValueError):
        handles(registry, returning(Failed("other")))
    with pytest.raises(UnknownJobType):
        await enqueue(db, registry, spec(job_type="summary"))


async def test_a_job_that_succeeds_is_succeeded_after_one_attempt(db, registry, runner):
    seen = []
    handles(registry, returning(Succeeded(), seen))
    [queued] = await enqueue(db, registry, spec())

    assert await runner.run_due() == 1

    done = await job(db, queued)
    assert (done.state, done.attempts, done.outcome_code, done.error) == (JobState.SUCCEEDED, 1, None, None)
    [(given, context)] = seen
    assert (given.id, given.state, given.params) == (queued.id, JobState.RUNNING, {"n": 1})
    assert context is runner.context


@pytest.mark.parametrize(
    ("result", "state"),
    [
        (Succeeded(OutcomeCode.PARTIAL), JobState.SUCCEEDED),
        (Failed("not a PDF", OutcomeCode.CORRUPT), JobState.FAILED),
        (Blocked(OutcomeCode.POLICY_BLOCKED, "the policy blocks cloud"), JobState.BLOCKED),
    ],
)
async def test_a_handlers_result_decides_the_state_outcome_and_error(db, registry, runner, result, state):
    handles(registry, returning(result))
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()

    done = await job(db, queued)
    assert (done.state, done.outcome_code, done.error) == (state, result.outcome_code, getattr(result, "error", None))


async def test_a_job_that_raises_waits_and_then_runs_again(db, registry, runner, clock):
    outcomes = [RuntimeError("provider busy"), Succeeded()]

    async def run(job, context):
        outcome = outcomes.pop(0)
        if isinstance(outcome, Exception):
            raise outcome
        return outcome

    handles(registry, run)
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()
    waiting = await job(db, queued)
    assert (waiting.state, waiting.attempts, waiting.error) == (JobState.RETRY_WAIT, 1, "RuntimeError: provider busy")
    assert waiting.next_attempt_at == instant(NOW + RETRY_DELAYS[0])

    clock.now = NOW + RETRY_DELAYS[0] - timedelta(milliseconds=1)
    assert await runner.run_due() == 0
    clock.now = NOW + RETRY_DELAYS[0]
    assert await runner.run_due() == 1
    done = await job(db, queued)
    assert (done.state, done.attempts, done.error) == (JobState.SUCCEEDED, 2, None)


async def test_each_failed_attempt_waits_longer_and_the_last_one_fails_the_job(db, registry, runner, clock):
    handles(registry, raising(OSError("disk")))
    [queued] = await enqueue(db, registry, spec())
    waits = []

    for _ in range(MAX_ATTEMPTS):
        assert await runner.run_due() == 1
        current = await job(db, queued)
        if current.state is JobState.RETRY_WAIT:
            waits.append(datetime.fromisoformat(current.next_attempt_at) - clock.now)
            clock.now = datetime.fromisoformat(current.next_attempt_at)

    assert waits == list(RETRY_DELAYS[: MAX_ATTEMPTS - 1])
    failed = await job(db, queued)
    assert (failed.state, failed.attempts, failed.outcome_code, failed.error) == (JobState.FAILED, MAX_ATTEMPTS, None, "OSError: disk")


async def test_a_long_error_is_cut_to_its_end(db, registry, runner):
    handles(registry, raising(RuntimeError("x" * 5000 + "the end")))
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()

    error = (await job(db, queued)).error
    assert len(error) <= 2000 and error.endswith("the end")


@pytest.mark.parametrize("handler", [returning(None), lambda job, context: Succeeded()], ids=["no result", "not a coroutine"])
async def test_a_handler_that_gives_no_result_counts_as_an_error(db, registry, runner, handler):
    handles(registry, handler)
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()

    assert (await job(db, queued)).state is JobState.RETRY_WAIT


def test_the_retry_schedule_and_the_time_limits_are_as_decided():
    assert RETRY_DELAYS == (timedelta(seconds=30), timedelta(minutes=2), timedelta(minutes=10), timedelta(hours=1))
    assert MAX_ATTEMPTS == 5
    assert (HANDLER_TIMEOUT, STOP_GRACE) == (timedelta(minutes=30), timedelta(seconds=5))


def test_a_handler_runs_for_its_job_types_time_or_the_default(registry):
    handles(registry, returning(Succeeded()), timeout=timedelta(hours=2))
    handles(registry, returning(Succeeded()), job_type="extract.ocr")

    assert (registry.timeout("extract.text"), registry.timeout("extract.ocr")) == (timedelta(hours=2), HANDLER_TIMEOUT)
    with pytest.raises(UnknownJobType):
        registry.timeout("summary")


async def test_a_handler_that_ends_cancelled_by_itself_counts_as_an_error(db, registry, runner):
    handles(registry, raising(asyncio.CancelledError()))
    [queued] = await enqueue(db, registry, spec())

    assert await runner.run_due() == 1

    waiting = await job(db, queued)
    assert (waiting.state, waiting.error) == (JobState.RETRY_WAIT, "RuntimeError: the handler ended cancelled")


async def test_a_handler_past_its_time_is_stopped_and_its_job_waits_to_run_again(db, registry, runner):
    stopped = []

    async def run(job, context):
        if job.params["n"] == 2:
            return Succeeded()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            stopped.append(job.id)
            raise

    handles(registry, run, timeout=timedelta(seconds=0.2))
    first, second = await enqueue(db, registry, spec(1), spec(2))
    started = time.monotonic()

    assert await runner.run_due() == 2

    assert time.monotonic() - started < 5
    waiting = await job(db, first)
    assert (waiting.state, waiting.error, stopped) == (JobState.RETRY_WAIT, "TimeoutError: the handler ran past 0:00:00.200000", [first.id])
    assert (await job(db, second)).state is JobState.SUCCEEDED


def stubborn():
    """A handler that swallows every cancellation until released, with the ids of the jobs it started."""
    started, released = [], asyncio.Event()

    async def run(job, context):
        started.append(job.id)
        while not released.is_set():
            try:
                await asyncio.sleep(0.02)
            except asyncio.CancelledError:
                pass
        return Succeeded()

    return run, started, released


async def test_a_handler_that_ignores_cancellation_holds_up_neither_other_jobs_nor_stop(db, blob_store, registry):
    run, started, released = stubborn()
    handles(registry, run, job_type="extract.stuck", timeout=timedelta(seconds=0.2))
    handles(registry, returning(Succeeded()))
    handles(registry, run, job_type="extract.slow")
    runner = JobRunner(JobContext(db, blob_store, registry), stop_grace=timedelta(seconds=0.2))
    stuck, other, slow = await enqueue(db, registry, spec(1, "extract.stuck"), spec(2), spec(3, "extract.slow"))
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))
    try:
        async def slow_started():
            return slow.id in started

        await until(slow_started)
        assert (await job(db, other)).state is JobState.SUCCEEDED
        timed_out = await job(db, stuck)
        assert (timed_out.state, timed_out.error) == (JobState.RETRY_WAIT, "TimeoutError: the handler ran past 0:00:00.200000")

        stopping = time.monotonic()
        stop.set()
        await asyncio.wait_for(serving, 5)

        assert time.monotonic() - stopping < 2
        assert (await job(db, slow)).state is JobState.RUNNING
    finally:
        released.set()


async def test_a_job_whose_handler_is_left_running_is_not_claimed_again_until_that_handler_ends(db, blob_store, registry):
    run, started, released = stubborn()
    handles(registry, run, timeout=timedelta(seconds=0.1))
    runner = JobRunner(JobContext(db, blob_store, registry), retry_delays=(timedelta(0),), stop_grace=timedelta(seconds=0.1))
    looks, run_due = [], runner.run_due

    async def counted():
        looks.append(time.monotonic())
        return await run_due()

    runner.run_due = counted
    [held] = await enqueue(db, registry, spec())
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))
    try:
        async def due_again():
            return (await job(db, held)).state is JobState.RETRY_WAIT

        await until(due_again)
        await asyncio.sleep(0.5)

        assert started == [held.id]
        assert len(looks) == 1

        released.set()

        async def succeeded():
            return (await job(db, held)).state is JobState.SUCCEEDED

        await until(succeeded, within_s=5)
        assert started == [held.id, held.id]
        assert (await job(db, held)).attempts == 2
    finally:
        released.set()
        stop.set()
        await asyncio.wait_for(serving, 5)


async def test_at_the_end_handlers_left_running_are_cancelled_again_and_those_that_still_run_are_named(db, blob_store, registry):
    run, started, released = stubborn()
    second_cancel_ended = []

    async def ends_on_the_second_cancel(job, context):
        cancels = 0
        while True:
            try:
                await asyncio.sleep(60)
            except asyncio.CancelledError:
                cancels += 1
                if cancels == 2:
                    second_cancel_ended.append(job.id)
                    raise

    handles(registry, run, job_type="extract.stuck", timeout=timedelta(seconds=0.1))
    handles(registry, ends_on_the_second_cancel, timeout=timedelta(seconds=0.1))
    runner = JobRunner(JobContext(db, blob_store, registry), stop_grace=timedelta(seconds=0.2))
    stuck, yielding = await enqueue(db, registry, spec(1, "extract.stuck"), spec(2))
    try:
        assert await runner.run_due() == 2
        ending = time.monotonic()

        still_running = await runner.end_left_running()

        assert time.monotonic() - ending < 2
        assert (still_running, second_cancel_ended) == ([stuck.id], [yielding.id])
        assert await runner.end_left_running() == [stuck.id]
    finally:
        released.set()


async def test_cancelling_a_handler_that_ignores_it_still_ends_its_job_cancelled_in_bounded_time(db, blob_store, registry):
    run, started, released = stubborn()
    handles(registry, run)
    runner = JobRunner(JobContext(db, blob_store, registry), stop_grace=timedelta(seconds=0.2))
    [held] = await enqueue(db, registry, spec())
    running = asyncio.create_task(runner.run_due())
    try:
        async def held_started():
            return started == [held.id]

        await until(held_started)
        cancelling = time.monotonic()

        cancelled = await asyncio.wait_for(runner.cancel(held.id), 5)

        assert time.monotonic() - cancelling < 2
        assert cancelled.state is JobState.CANCELLED
        assert await asyncio.wait_for(running, 5) == 1
    finally:
        released.set()


async def test_a_runner_stopped_while_a_cancel_waits_for_the_handler_stops_and_the_cancel_still_lands(db, registry, runner):
    started, cancel_reached_handler = asyncio.Event(), asyncio.Event()

    async def run(job, context):
        started.set()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            cancel_reached_handler.set()
            await asyncio.sleep(0.3)
            raise

    handles(registry, run)
    [queued] = await enqueue(db, registry, spec())
    running = asyncio.create_task(runner.run_due())
    await asyncio.wait_for(started.wait(), 10)
    cancelling = asyncio.create_task(runner.cancel(queued.id))
    await asyncio.wait_for(cancel_reached_handler.wait(), 10)

    running.cancel()

    with pytest.raises(asyncio.CancelledError):
        await asyncio.wait_for(running, 5)
    assert (await asyncio.wait_for(cancelling, 5)).state is JobState.CANCELLED


async def test_a_job_cancelled_between_its_claim_and_its_start_never_starts(db, registry, runner, monkeypatch, caplog):
    seen = []
    handles(registry, returning(Succeeded(), seen))
    [queued] = await enqueue(db, registry, spec())
    write, gate, cancelling = db.write, threading.Event(), []

    async def cancel_after_the_claim(fn):
        """Once the claim commits, and before the runner learns of it, a cancel arrives and waits its turn to write."""
        result = await write(fn)
        if not cancelling and isinstance(result, jobs.Job) and result.state is JobState.RUNNING:
            cancelling.append(asyncio.ensure_future(write(lambda tx: gate.wait(10))))
            cancelling.append(asyncio.create_task(runner.cancel(result.id)))
            for _ in range(3):
                await asyncio.sleep(0)
            asyncio.get_running_loop().call_later(0.3, gate.set)
        return result

    monkeypatch.setattr(db, "write", cancel_after_the_claim)

    with caplog.at_level(logging.WARNING):
        ran = await asyncio.wait_for(runner.run_one(), 10)

    assert seen == []
    assert ran.state is JobState.CANCELLED
    assert caplog.records == []
    assert (await asyncio.wait_for(cancelling[1], 10)).state is JobState.CANCELLED


@pytest.mark.parametrize("bad", ["unknown outcome", "not a result", "record fails"])
async def test_a_result_that_cannot_be_recorded_retries_its_job_and_the_runner_carries_on(db, blob_store, registry, monkeypatch, bad):
    results = {"unknown outcome": Succeeded("partly"), "not a result": "done", "record fails": Succeeded()}
    errors = {
        "unknown outcome": "ValueError: Succeeded(outcome_code='partly') is not how a job finishes",
        "not a result": "ValueError: 'done' is not how a job finishes",
        "record fails": "OperationalError: disk I/O error",
    }

    async def run(job, context):
        return results[bad] if job.params["n"] == 1 else Succeeded()

    handles(registry, run)
    first, second = await enqueue(db, registry, spec(1), spec(2))
    finish = jobs.finish

    def failing_for_the_first(tx, job_id, result, **options):
        if bad == "record fails" and job_id == first.id:
            raise sqlite3.OperationalError("disk I/O error")
        return finish(tx, job_id, result, **options)

    monkeypatch.setattr(jobs, "finish", failing_for_the_first)
    runner = JobRunner(JobContext(db, blob_store, registry))
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))

    async def second_succeeded():
        return (await job(db, second)).state is JobState.SUCCEEDED

    await until(second_succeeded)

    waiting = await job(db, first)
    assert (waiting.state, waiting.attempts, waiting.error) == (JobState.RETRY_WAIT, 1, errors[bad])
    assert not serving.done()
    stop.set()
    await asyncio.wait_for(serving, 5)


async def test_a_runner_that_cannot_record_a_failure_stops_with_the_error_rather_than_hide_it(db, registry, runner, monkeypatch):
    handles(registry, raising(RuntimeError("provider busy")))
    await enqueue(db, registry, spec())

    def refusing(*_args, **_kwargs):
        raise sqlite3.OperationalError("disk I/O error")

    monkeypatch.setattr(jobs, "defer", refusing)

    with pytest.raises(sqlite3.OperationalError):
        await asyncio.wait_for(runner.run_forever(asyncio.Event(), idle_s=30), 5)


async def looks_for_due_jobs(runner, *, act=lambda: None, over_s=0.3):
    """How often run_forever looks for due jobs over over_s, given nothing to run, after act, which comes once the
    first look is over."""
    calls, first_look_over = [], asyncio.Event()
    run_due = runner.run_due

    async def counted():
        calls.append(time.monotonic())
        try:
            return await run_due()
        finally:
            first_look_over.set()

    runner.run_due = counted
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))
    await asyncio.wait_for(first_look_over.wait(), 10)
    act()
    await asyncio.sleep(over_s)
    stop.set()
    await asyncio.wait_for(serving, 5)
    return len(calls)


@pytest.mark.parametrize("ending", ["stopped", "cancelled"])
async def test_a_job_an_ended_run_left_running_runs_again_when_the_runner_runs_again(db, registry, runner, ending):
    calls, started = [], asyncio.Event()

    async def run(job, context):
        calls.append(job.id)
        if len(calls) == 1:
            started.set()
            await asyncio.sleep(60)
        return Succeeded()

    handles(registry, run)
    [queued] = await enqueue(db, registry, spec())
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))
    await asyncio.wait_for(started.wait(), 10)
    if ending == "stopped":
        stop.set()
        await asyncio.wait_for(serving, 5)
    else:
        serving.cancel()
        with pytest.raises(asyncio.CancelledError):
            await asyncio.wait_for(serving, 5)
    assert (await job(db, queued)).state is JobState.RUNNING

    again = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(again, idle_s=30))

    async def succeeded():
        return (await job(db, queued)).state is JobState.SUCCEEDED

    await until(succeeded)
    again.set()
    await asyncio.wait_for(serving, 5)
    assert ((await job(db, queued)).attempts, calls) == (2, [queued.id, queued.id])


async def test_a_job_no_handler_here_runs_does_not_keep_the_runner_looking(db, registry, runner):
    other = JobRegistry()
    other.handle("summary", Pipeline("summary-1"), returning(Succeeded()))
    await enqueue(db, other, spec(job_type="summary"))

    assert await looks_for_due_jobs(runner) == 1


async def test_one_wake_makes_the_runner_look_once_more(db, runner):
    assert await looks_for_due_jobs(runner, act=runner.wake) == 2


async def test_a_wake_that_comes_while_the_runner_looks_makes_it_look_again(db, runner):
    looks, run_due = [], runner.run_due

    async def woken_while_looking():
        looks.append(time.monotonic())
        ran = await run_due()
        if len(looks) == 1:
            runner.wake()
        return ran

    runner.run_due = woken_while_looking
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))

    async def looked_twice():
        return len(looks) >= 2

    await until(looked_twice)
    stop.set()
    await asyncio.wait_for(serving, 5)

    assert len(looks) == 2


async def test_a_failed_job_retried_by_the_user_runs_again(db, registry, runner):
    results = [Failed("encrypted", OutcomeCode.PASSWORD_REQUIRED), Succeeded()]
    handles(registry, lambda job, context: returning(results.pop(0))(job, context))
    [queued] = await enqueue(db, registry, spec())
    await runner.run_due()

    await db.write(lambda tx: jobs.retry(tx, queued.id, now=NOW))
    await runner.run_due()

    assert (await job(db, queued)).state is JobState.SUCCEEDED


async def test_jobs_of_a_type_without_a_handler_wait_untouched(db, registry, runner):
    handles(registry, returning(Succeeded()))
    other = JobRegistry()
    other.handle("summary", Pipeline("summary-1"), returning(Succeeded()))
    [waiting] = await enqueue(db, other, spec(job_type="summary"))
    [ran] = await enqueue(db, registry, spec())

    assert await runner.run_due() == 1

    assert (await job(db, waiting)).state is JobState.PENDING
    assert (await job(db, ran)).state is JobState.SUCCEEDED


async def test_due_jobs_run_one_at_a_time(db, registry, runner):
    running, overlaps = set(), []

    async def run(job, context):
        overlaps.append(bool(running))
        running.add(job.id)
        await asyncio.sleep(0.01)
        running.discard(job.id)
        return Succeeded()

    handles(registry, run)
    await enqueue(db, registry, spec(1), spec(2), spec(3))

    assert await runner.run_due() == 3
    assert overlaps == [False, False, False]


async def test_a_waiting_job_cancelled_through_the_runner_never_runs(db, registry, runner):
    seen = []
    handles(registry, returning(Succeeded(), seen))
    [queued] = await enqueue(db, registry, spec())

    cancelled = await runner.cancel(queued.id)

    assert cancelled.state is JobState.CANCELLED
    assert await runner.run_due() == 0
    assert seen == []


async def test_a_running_job_cancelled_through_the_runner_is_stopped_and_the_next_job_runs(db, registry, runner):
    started, stopped = asyncio.Event(), []

    async def run(job, context):
        if job.params["n"] == 2:
            return Succeeded()
        started.set()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            await asyncio.sleep(0.2)
            stopped.append(job.id)
            raise
        return Succeeded()

    handles(registry, run)
    first, second = await enqueue(db, registry, spec(1), spec(2))
    running = asyncio.create_task(runner.run_due())
    await asyncio.wait_for(started.wait(), 10)

    cancelled = await asyncio.wait_for(runner.cancel(first.id), 10)

    assert (cancelled.state, stopped) == (JobState.CANCELLED, [first.id])
    assert await asyncio.wait_for(running, 10) == 2
    assert (await job(db, second)).state is JobState.SUCCEEDED


async def test_a_cancel_stops_the_handler_before_a_write_ahead_of_its_own_is_done(db, registry, runner):
    """A handler left to run until the cancel is written would send what the user has just said no to."""
    started, stopped, written = asyncio.Event(), asyncio.Event(), threading.Event()

    async def run(job, context):
        started.set()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            stopped.set()
            raise

    handles(registry, run)
    [queued] = await enqueue(db, registry, spec())
    running = asyncio.create_task(runner.run_due())
    await asyncio.wait_for(started.wait(), 10)
    ahead = asyncio.create_task(db.write(lambda tx: written.wait(10)))
    cancelling = asyncio.create_task(runner.cancel(queued.id))
    try:
        await asyncio.wait_for(stopped.wait(), 5)
    finally:
        written.set()

    assert await ahead and (await asyncio.wait_for(cancelling, 10)).state is JobState.CANCELLED
    await asyncio.wait_for(running, 10)


async def records_once(job, context):
    if not await context.db.read(lambda snap: artifacts.recorded(snap, job.job_key)):
        await results.keep(context, b"a synthetic result", lambda tx, made: artifacts.record(tx, job, "extraction", made))
    return Succeeded()


async def reading(db, blob_store, registry):
    read = (await blob_store.put_bytes(b"a synthetic text")).sha256
    [queued] = await enqueue(db, registry, JobSpec("extract.text", f"blob:{read}", (read,)))
    return queued


def kept(ended):
    return (ended.state, ended.outcome_code, ended.error, ended.next_attempt_at) == (JobState.SUCCEEDED, None, jobs.KEPT, None)


async def test_a_job_cancelled_as_its_result_is_recorded_keeps_it_and_runs_no_end_hook(db, blob_store, registry, runner, monkeypatch):
    """The record waits behind another write as Cancel is pressed, and is there before the cancel is written."""
    seen = []
    handles(registry, records_once)
    registry.on_end("extract.text", queues_another(seen))
    queued = await reading(db, blob_store, registry)
    written, cancelling, stop = threading.Event(), [], asyncio.Event()

    async def cancelled_meanwhile(stored):
        cancelling.append(asyncio.create_task(db.write(lambda tx: written.wait(10))))
        cancelling.append(asyncio.create_task(runner.cancel(queued.id)))
        asyncio.get_running_loop().call_later(0.3, written.set)

    once_stored(monkeypatch, blob_store, cancelled_meanwhile)
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=0.01))
    try:
        async def over():
            return (await job(db, queued)).state in (JobState.SUCCEEDED, JobState.CANCELLED)

        await until(over)
        await asyncio.sleep(0.1)
    finally:
        stop.set()
        await asyncio.wait_for(serving, 10)

    left, ended = await asyncio.wait_for(cancelling[1], 10), await job(db, queued)
    assert kept(left) and ended == left and ended.attempts == 1 and seen == []
    assert await db.read(lambda snap: artifacts.recorded(snap, ended.job_key))


async def test_a_job_cancelled_after_its_result_was_recorded_is_stopped_and_keeps_it(db, blob_store, registry, runner):
    """Pressed again as its handler stops, too."""
    recorded, stopping, stopped, seen = asyncio.Event(), asyncio.Event(), [], []

    async def run(job, context):
        await context.db.write(lambda tx: artifacts.record(tx, job, "extraction", job.inputs[0]))
        recorded.set()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            stopping.set()
            await asyncio.sleep(0.1)
            stopped.append(job.id)
            raise

    handles(registry, run)
    registry.on_end("extract.text", queues_another(seen))
    queued = await reading(db, blob_store, registry)
    running = asyncio.create_task(runner.run_due())
    await asyncio.wait_for(recorded.wait(), 10)
    first = asyncio.create_task(runner.cancel(queued.id))
    await asyncio.wait_for(stopping.wait(), 10)
    again = await asyncio.wait_for(runner.cancel(queued.id), 10)
    left = await asyncio.wait_for(first, 10)
    await asyncio.wait_for(running, 10)

    assert kept(left) and again == left == await job(db, queued) and stopped == [queued.id] and seen == []


@pytest.mark.parametrize("waits", ["to be tried again", "since a retry"])
async def test_a_job_that_waits_with_its_result_recorded_is_cancelled_with_it_kept(db, blob_store, registry, runner, clock, waits):
    """The Hub stopped, or its handler broke, between the record and the end. An end hook it owed since a restart failed
    it is owed no longer."""
    seen, ran = [], []

    async def run(job, context):
        ran.append(job.attempts)
        await records_once(job, context)
        if waits == "since a retry":
            return Failed("broken")
        raise RuntimeError("broken")

    handles(registry, run)
    queued = await reading(db, blob_store, registry)
    await runner.run_due()
    registry.on_end("extract.text", queues_another(seen))
    if waits == "since a retry":
        await db.write(lambda tx: jobs.owe_end_hooks(tx, queued.id))
        await db.write(lambda tx: jobs.retry(tx, queued.id, now=clock()))

    left = await runner.cancel(queued.id)
    clock.now += timedelta(hours=1)
    owed = await db.read(jobs.owing_end_hooks)
    await runner.run_due()

    assert kept(left) and await job(db, queued) == left and ran == [1] and seen == [] and owed == []


@pytest.mark.parametrize("recorded", [True, False])
async def test_a_finished_job_that_owes_its_end_hooks_owes_them_after_a_cancel(db, blob_store, registry, runner, recorded):
    """A Cancel leaves it as it is, its result recorded or not: what waited for it goes on."""
    seen = []

    async def run(job, context):
        if recorded:
            await records_once(job, context)
        return Failed("broken")

    handles(registry, run)
    queued = await reading(db, blob_store, registry)
    await runner.run_due()
    registry.on_end("extract.text", queues_another(seen))
    await db.write(lambda tx: jobs.owe_end_hooks(tx, queued.id))

    left = await runner.cancel(queued.id)
    await runner.run_due()

    assert left.state is JobState.FAILED and len(seen) == 1


async def test_a_runner_stopped_mid_job_stops_the_handler_and_leaves_the_job_running_for_recovery(db, registry, runner):
    started, stopped = asyncio.Event(), []

    async def run(job, context):
        started.set()
        try:
            await asyncio.sleep(60)
        except asyncio.CancelledError:
            stopped.append(job.id)
            raise

    handles(registry, run)
    [queued] = await enqueue(db, registry, spec())
    running = asyncio.create_task(runner.run_due())
    await asyncio.wait_for(started.wait(), 10)

    running.cancel()
    with pytest.raises(asyncio.CancelledError):
        await running

    assert stopped == [queued.id]
    assert (await job(db, queued)).state is JobState.RUNNING


async def test_running_until_stopped_picks_up_jobs_as_they_come_and_as_they_fall_due(db, blob_store):
    registry = JobRegistry()
    attempts = []

    async def run(job, context):
        attempts.append(job.id)
        if len(attempts) == 1:
            raise RuntimeError("once")
        return Succeeded()

    handles(registry, run)
    runner = JobRunner(JobContext(db, blob_store, registry), retry_delays=(timedelta(milliseconds=200),))
    stop = asyncio.Event()
    serving = asyncio.create_task(runner.run_forever(stop, idle_s=30))
    await asyncio.sleep(0.05)

    [queued] = await db.write(lambda tx: [registry.enqueue(tx, spec())])
    runner.wake()

    async def succeeded():
        while (await job(db, queued)).state is not JobState.SUCCEEDED:
            await asyncio.sleep(0.02)

    await asyncio.wait_for(succeeded(), 10)
    assert attempts == [queued.id, queued.id]
    stop.set()
    await asyncio.wait_for(serving, 10)


async def test_a_job_queued_under_a_retired_pipeline_does_not_run_and_its_work_is_queued_under_the_current_one(db, blob_store, registry, runner, tmp_path):
    seen = []
    handles(registry, returning(Succeeded(), seen), pipeline=Pipeline("extract-2"))
    source = tmp_path / "notes.txt"
    source.write_bytes(b"notes")
    sha256 = (await blob_store.put_file(source)).sha256
    work = JobSpec("extract.text", f"blob:{sha256}", (sha256,), {"syntax": "plain"})
    old = await db.write(lambda tx: jobs.enqueue(tx, work, EXTRACT, now=NOW))

    await runner.run_due()

    retired = await job(db, old)
    assert (retired.state, retired.outcome_code, retired.error) == (JobState.FAILED, None, "pipeline retired: extract-1, now extract-2")
    [current] = [each for each in await db.read(lambda snap: jobs.of_subject(snap, f"blob:{sha256}")) if each.id != old.id]
    assert (current.pipeline, current.inputs, current.params, current.state) == (Pipeline("extract-2"), (sha256,), {"syntax": "plain"}, JobState.SUCCEEDED)
    assert [ran.id for ran, _ in seen] == [current.id]


async def test_a_retired_job_whose_subject_is_gone_is_not_queued_again(db, registry, runner):
    seen = []
    handles(registry, returning(Succeeded(), seen), pipeline=Pipeline("extract-2"))
    old = await db.write(lambda tx: jobs.enqueue(tx, spec(), EXTRACT, now=NOW))

    await runner.run_due()

    assert (await job(db, old)).state is JobState.FAILED
    assert await db.read(lambda snap: jobs.of_subject(snap, "attachment:1")) == [await job(db, old)]
    assert seen == []


def queues_another(seen, *, then=None):
    """An end hook that records what it saw and queues job 2 in the transaction it is given, then raises then."""
    def hook(tx, ended, context):
        seen.append((ended.id, ended.state, jobs.get(tx, ended.id).state, context))
        jobs.enqueue(tx, spec(2, "follow.up"), EXTRACT, now=NOW)
        if then is not None:
            raise then
    return hook


@pytest.mark.parametrize(
    ("result", "state"),
    [(Succeeded(), JobState.SUCCEEDED), (Failed("not a PDF", OutcomeCode.CORRUPT), JobState.FAILED),
     (Blocked(OutcomeCode.NOT_SET_UP, "no key"), JobState.BLOCKED)],
)
async def test_a_job_types_end_hooks_run_in_the_transaction_that_ends_its_job(db, registry, runner, result, state):
    """#8 decision 3: what plans on the end of a job sees it ended, and what it queues commits with that end."""
    seen = []
    handles(registry, returning(result))
    registry.on_end("extract.text", queues_another(seen))
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()

    assert seen == [(queued.id, state, state, runner.context)]
    assert (await job(db, queued)).state is state
    assert [each.job_type for each in await db.read(lambda snap: jobs.latest(snap, 5))] == ["follow.up", "extract.text"]


async def test_an_end_hook_that_raises_is_undone_and_the_job_ends_as_its_handler_said(db, registry, runner, caplog):
    seen = []
    handles(registry, returning(Succeeded()))
    registry.on_end("extract.text", queues_another(seen, then=RuntimeError("planning broke")))
    [queued] = await enqueue(db, registry, spec())

    with caplog.at_level(logging.ERROR):
        await runner.run_due()

    assert len(seen) == 1
    assert (await job(db, queued)).state is JobState.SUCCEEDED
    assert [each.job_type for each in await db.read(lambda snap: jobs.latest(snap, 5))] == ["extract.text"]
    assert "planning broke" in caplog.text


async def test_a_job_that_waits_to_run_again_has_not_ended_and_one_whose_attempts_ran_out_has(db, registry, runner, clock):
    seen = []
    handles(registry, raising(OSError("disk")))
    registry.on_end("extract.text", queues_another(seen))
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()
    assert seen == []
    for _ in range(MAX_ATTEMPTS - 1):
        clock.now = datetime.fromisoformat((await job(db, queued)).next_attempt_at)
        await runner.run_due()

    assert [(state, stored) for _, state, stored, _ in seen] == [(JobState.FAILED, JobState.FAILED)]


async def test_a_job_cancelled_while_it_ran_has_no_end_hook_run(db, registry, runner):
    seen = []

    async def cancelled_meanwhile(job, context):
        await context.db.write(lambda tx: jobs.cancel(tx, job.id))
        return Succeeded()

    handles(registry, cancelled_meanwhile)
    registry.on_end("extract.text", queues_another(seen))
    [queued] = await enqueue(db, registry, spec())

    await runner.run_due()

    assert (await job(db, queued)).state is JobState.CANCELLED
    assert seen == []


def test_end_hooks_are_kept_per_job_type_in_the_order_they_were_given(registry):
    first, second = (lambda tx, job, context: None), (lambda tx, job, context: None)
    registry.on_end("extract.text", first)
    registry.on_end("extract.text", second)

    assert registry.end_hooks("extract.text") == (first, second)
    assert registry.end_hooks("render.pdf") == ()


def keeping(then):
    """A handler that keeps a file in its job's work directory, as one keeps what it made between attempts, then ends
    as then says or raises it."""
    async def run(job, context):
        work = context.work_dir(job)
        work.mkdir(parents=True, exist_ok=True)
        (work / "kept").write_text("heard", encoding="utf-8")
        if isinstance(then, Exception):
            raise then
        return then

    return run


@pytest.fixture
def working(db, blob_store, registry, clock, tmp_path):
    return JobRunner(JobContext(db, blob_store, registry, tmp_path / "work"), clock=clock)


@pytest.mark.parametrize(
    ("then", "state", "kept"),
    [(Succeeded(), JobState.SUCCEEDED, False), (Failed("not a PDF", OutcomeCode.CORRUPT), JobState.FAILED, False),
     (Blocked(OutcomeCode.NOT_SET_UP, "no key"), JobState.BLOCKED, True), (OSError("disk"), JobState.RETRY_WAIT, True)],
)
async def test_a_jobs_work_directory_stays_while_the_job_waits_and_goes_when_it_ends(db, registry, working, tmp_path, then, state, kept):
    """S15: what a handler keeps between attempts is there while its job waits to run again, blocked or after an error,
    and goes with the job's end."""
    handles(registry, keeping(then))
    [queued] = await enqueue(db, registry, spec())

    await working.run_due()

    assert (await job(db, queued)).state is state
    assert (tmp_path / "work" / queued.id).exists() is kept


async def test_a_job_whose_attempts_ran_out_leaves_no_work_directory(db, registry, working, clock, tmp_path):
    handles(registry, keeping(OSError("disk")))
    [queued] = await enqueue(db, registry, spec())

    await working.run_due()
    for _ in range(MAX_ATTEMPTS - 1):
        clock.now = datetime.fromisoformat((await job(db, queued)).next_attempt_at)
        await working.run_due()

    assert (await job(db, queued)).state is JobState.FAILED
    assert not (tmp_path / "work" / queued.id).exists()


async def test_a_job_cancelled_while_it_waits_leaves_no_work_directory(db, registry, working, tmp_path):
    handles(registry, keeping(OSError("disk")))
    [queued] = await enqueue(db, registry, spec())
    await working.run_due()

    cancelled = await working.cancel(queued.id)

    assert cancelled.state is JobState.CANCELLED
    assert not (tmp_path / "work" / queued.id).exists()


async def test_a_job_cancelled_while_it_runs_leaves_no_work_directory(db, registry, working, tmp_path):
    kept = asyncio.Event()

    async def running(job, context):
        await keeping(Succeeded())(job, context)
        kept.set()
        await asyncio.Event().wait()

    handles(registry, running)
    [queued] = await enqueue(db, registry, spec())
    ran = asyncio.create_task(working.run_one())
    await kept.wait()

    cancelled = await working.cancel(queued.id)
    await ran

    assert cancelled.state is JobState.CANCELLED
    assert not (tmp_path / "work" / queued.id).exists()


def seeing(seen):
    def hook(tx, ended, context):
        seen.append((ended.id, ended.state, ended.error))

    return hook


async def left_running(db, registry, attempts):
    """A job a stopped runner left running, with attempts used."""
    [queued] = await enqueue(db, registry, spec())
    await db.write(lambda tx: jobs.claim(tx, registry.job_types, now=NOW, skipping=[]))
    await db.write(lambda tx: tx.execute("UPDATE processing_jobs SET attempts = ? WHERE id = ?", (attempts, queued.id)))
    return queued


async def start(runner):
    """run_forever up to where it first runs due jobs, where it is stopped."""
    stop = asyncio.Event()

    async def stopped():
        stop.set()
        return 0

    runner.run_due = stopped
    try:
        await asyncio.wait_for(runner.run_forever(stop, idle_s=30), 5)
    finally:
        del runner.run_due


async def test_a_job_a_restart_failed_has_its_end_hooks_run_when_the_runner_starts(db, registry, working, tmp_path):
    """#8 decision 3: a job left running past its last attempt fails when the runner starts again (E12), and what plans
    on a job's end runs then, as on any other end; its work directory goes with it."""
    seen = []
    handles(registry, returning(Succeeded()))
    registry.on_end("extract.text", seeing(seen))
    queued = await left_running(db, registry, MAX_ATTEMPTS)
    (tmp_path / "work" / queued.id).mkdir(parents=True)

    await start(working)

    assert seen == [(queued.id, JobState.FAILED, jobs.STOPPED_BY_RESTART)]
    assert not (tmp_path / "work" / queued.id).exists()


async def test_a_later_start_runs_no_end_hook_of_a_job_an_earlier_start_failed(db, registry, working):
    seen = []
    handles(registry, returning(Succeeded()))
    registry.on_end("extract.text", seeing(seen))
    queued = await left_running(db, registry, MAX_ATTEMPTS)

    await start(working)
    await start(working)

    assert seen == [(queued.id, JobState.FAILED, jobs.STOPPED_BY_RESTART)]


async def test_a_job_a_restart_left_waiting_has_no_end_hook_run_and_keeps_its_work_directory(db, registry, working, tmp_path):
    seen = []
    handles(registry, returning(Succeeded()))
    registry.on_end("extract.text", seeing(seen))
    queued = await left_running(db, registry, 1)
    (tmp_path / "work" / queued.id).mkdir(parents=True)

    await start(working)

    assert (await job(db, queued)).state is JobState.RETRY_WAIT
    assert seen == []
    assert (tmp_path / "work" / queued.id).exists()


async def test_a_job_retried_before_the_runner_starts_has_no_restart_end_hook_run(db, registry, working):
    """An opening failed the job and the user retried it before a runner started: it has not ended, so its end hooks do
    not run then; they run when it ends again."""
    seen = []
    handles(registry, returning(Succeeded()))
    registry.on_end("extract.text", seeing(seen))
    queued = await left_running(db, registry, MAX_ATTEMPTS)
    await db.write(lambda tx: jobs.recover_after_restart(tx, now=NOW))
    await db.write(lambda tx: jobs.retry(tx, queued.id, now=NOW))

    await start(working)

    assert (await job(db, queued)).state is JobState.PENDING
    assert seen == []
