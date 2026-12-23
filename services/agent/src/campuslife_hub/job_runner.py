"""The job runner (D16, E12, E14): runs due ProcessingJobs one at a time on the Hub's event loop.

A handler is registered per job type with the Pipeline that goes into its job_key and the
time it may take. It returns how the job finished. An exception, a result that cannot be
recorded, or running past its time means "try again later", up to MAX_ATTEMPTS.
Planners are registered by name; the capture.ingest handler, registered in every
JobRegistry, asks them what to run for each committed Capture, and the runner, when it starts, asks each planner's
catch_up for what the Hub's files lack under readers it gained since it last started. A job queued under a pipeline its
type no longer has is retired when it comes up (S18): it fails without running and the same work
is queued under the current pipeline.

A handler runs on the event loop and is stopped by cancelling it, so its blocking work (a parser,
a converter, a model) goes to isolate.run, which ends its program when cancelled. A thread it
starts with asyncio.to_thread cannot be stopped: it runs on after the handler is cancelled, and a
stopping Hub exits without waiting for it.
"""

from __future__ import annotations

import asyncio
import logging
import shutil
from collections.abc import Awaitable, Callable, Iterable
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from pathlib import Path

from . import artifacts, jobs
from .blobs import BlobStore
from .db import Database, Tx
from .ingest import INGEST, INGEST_PIPELINE, CaptureView, FileStatusOf, enqueue_held, run_ingest
from .jobs import MAX_ATTEMPTS, Failed, Finished, Job, JobSpec, JobState, Pipeline
from .providers.gateway import ProviderGateway

log = logging.getLogger(__name__)

RETRY_DELAYS = (timedelta(seconds=30), timedelta(minutes=2), timedelta(minutes=10), timedelta(hours=1))
"""The wait after each failed attempt; the last one repeats."""

HANDLER_TIMEOUT = timedelta(minutes=30)
"""How long a handler may run when its job type sets no time of its own."""

STOP_GRACE = timedelta(seconds=5)
"""How long a cancelled handler is given to end; one that does not is left running in the background, and its job
is not claimed again until it ends."""

ERROR_MAX_CHARS = 2000

PIPELINE_RETIRED = "pipeline retired"

RECORDED_BEFORE_CANCEL = "cancelled after its result was recorded, which stands; it runs again to say how it ended"

type Handler = Callable[[Job, JobContext], Awaitable[Finished]]
type Planner = Callable[[CaptureView, JobContext], Awaitable[Iterable[JobSpec]]]
type CatchUp = Callable[[JobContext], Awaitable[int]]
"""Queues what a planner's jobs lack for the files the Hub holds, and says how many jobs it queued."""
type EndHook = Callable[[Tx, Job, JobContext], None]
"""Runs in the transaction that ends a job of its type (succeeded, failed or blocked), and sees the job ended; for a job
a restart failed, in a transaction of the next runner's start, which the failure left them owed to."""

ENDED = frozenset({JobState.SUCCEEDED, JobState.FAILED, JobState.BLOCKED})

OVER = frozenset({JobState.SUCCEEDED, JobState.FAILED, JobState.CANCELLED})
"""The states a job does not run again from unless the user retries it: its work directory goes (S15). A blocked job
and one waiting to retry keep theirs, to go on from what their handler kept."""


@dataclass(frozen=True)
class ToolStatus:
    """Whether the program a converter needs was found when the Hub started, and what to say of it (#59 decision 2)."""

    ready: bool
    said: str


class UnknownJobType(LookupError):
    pass


class JobRegistry:
    def __init__(self) -> None:
        self._timeouts: dict[str, timedelta] = {}
        self._handlers: dict[str, tuple[Pipeline, Handler]] = {}
        self._planners: dict[str, Planner] = {}
        self._statuses: dict[str, FileStatusOf] = {}
        self._capture_statuses: dict[str, FileStatusOf] = {}
        self._catch_ups: dict[str, CatchUp] = {}
        self._tools: dict[str, ToolStatus] = {}
        self._end_hooks: dict[str, list[EndHook]] = {}
        self._cancel_hooks: dict[str, list[EndHook]] = {}
        self.handle(INGEST, INGEST_PIPELINE, run_ingest)

    def handle(self, job_type: str, pipeline: Pipeline, handler: Handler, *, timeout: timedelta = HANDLER_TIMEOUT) -> None:
        if job_type in self._handlers:
            raise ValueError(f"{job_type} already has a handler")
        self._handlers[job_type] = (pipeline, handler)
        self._timeouts[job_type] = timeout

    @property
    def job_types(self) -> frozenset[str]:
        return frozenset(self._handlers)

    def _entry(self, job_type: str) -> tuple[Pipeline, Handler]:
        try:
            return self._handlers[job_type]
        except KeyError:
            raise UnknownJobType(f"no handler for job type {job_type}") from None

    def pipeline(self, job_type: str) -> Pipeline:
        return self._entry(job_type)[0]

    def handler(self, job_type: str) -> Handler:
        return self._entry(job_type)[1]

    def timeout(self, job_type: str) -> timedelta:
        self._entry(job_type)
        return self._timeouts[job_type]

    def plan(
        self, name: str, planner: Planner, *, status: FileStatusOf | None = None, catch_up: CatchUp | None = None,
        capture_status: FileStatusOf | None = None,
    ) -> None:
        """status, when given, tells the local UI where each Attachment the planner plans for stands, and
        capture_status where a Capture's own processing stands (its link's fetch); catch_up, when given, runs when the
        runner starts."""
        if name in self._planners:
            raise ValueError(f"a planner named {name} is already registered")
        self._planners[name] = planner
        if status is not None:
            self._statuses[name] = status
        if catch_up is not None:
            self.at_start(name, catch_up)
        if capture_status is not None:
            self._capture_statuses[name] = capture_status

    def at_start(self, name: str, catch_up: CatchUp) -> None:
        """Run catch_up when the runner starts: for jobs no Capture brings."""
        if name in self._catch_ups:
            raise ValueError(f"{name} already catches up")
        self._catch_ups[name] = catch_up

    @property
    def planners(self) -> tuple[tuple[str, Planner], ...]:
        """In the order they were registered."""
        return tuple(self._planners.items())

    @property
    def statuses(self) -> tuple[tuple[str, FileStatusOf], ...]:
        """The planners that report a FileStatus, in the order they were registered."""
        return tuple(self._statuses.items())

    @property
    def capture_statuses(self) -> tuple[tuple[str, FileStatusOf], ...]:
        """The planners that report a FileStatus of a Capture by its id, in the order they were registered."""
        return tuple(self._capture_statuses.items())

    @property
    def catch_ups(self) -> tuple[tuple[str, CatchUp], ...]:
        """What catches up when the runner starts, in the order it was registered."""
        return tuple(self._catch_ups.items())

    def on_end(self, job_type: str, hook: EndHook) -> None:
        """Run hook when a job of job_type ends, in the transaction that ends it: what plans on a job's end (a lecture
        session's note, #8 decision 3) commits with that end or, raising, is undone alone. A job a restart failed
        ended where no hook ran (an opening, which may serve no runner, or a runner's recovery), and so did a job
        awaiting approval a purge released (#189); that end marks its hooks owed in the same transaction, and the next
        runner's start or pass runs them once (jobs.owing_end_hooks)."""
        self._end_hooks.setdefault(job_type, []).append(hook)

    def end_hooks(self, job_type: str) -> tuple[EndHook, ...]:
        """In the order they were given."""
        return tuple(self._end_hooks.get(job_type, ()))

    def on_cancel(self, job_type: str, hook: EndHook) -> None:
        """Run hook when a Cancel (JobRunner.cancel) ends a job of job_type, in the transaction that ends it, as on_end's
        hooks run, which do not run then."""
        self._cancel_hooks.setdefault(job_type, []).append(hook)

    def cancel_hooks(self, job_type: str) -> tuple[EndHook, ...]:
        """In the order they were given."""
        return tuple(self._cancel_hooks.get(job_type, ()))

    def tool(self, name: str, status: ToolStatus) -> None:
        """Record what the composition root found of a converter's program: the converter is registered only when
        it is ready, and status and the local UI say which, and why not."""
        if name in self._tools:
            raise ValueError(f"the tool {name} is already recorded")
        self._tools[name] = status

    @property
    def tools(self) -> dict[str, ToolStatus]:
        return dict(self._tools)

    def enqueue(self, tx: Tx, spec: JobSpec, *, now: datetime | None = None) -> Job:
        """jobs.enqueue under the Pipeline registered for spec's job type."""
        return jobs.enqueue(tx, spec, self.pipeline(spec.job_type), now=now)


@dataclass(frozen=True)
class JobContext:
    db: Database
    blobs: BlobStore
    registry: JobRegistry
    work_root: Path | None = None
    """Where a handler makes its job's directory (Layout.work); a handler that needs one fails without it."""
    gateway: ProviderGateway | None = None
    """The one way to an AI provider (D8, #8 decision 8); a handler that needs one fails without it."""

    def work_dir(self, job: Job) -> Path:
        if self.work_root is None:
            raise RuntimeError(f"job {job.id} needs a work directory and the runner has none")
        return self.work_root / job.id


@dataclass
class _Running:
    cancel_requested: asyncio.Future = field(default_factory=lambda: asyncio.get_running_loop().create_future())
    settled: asyncio.Event = field(default_factory=asyncio.Event)


_NOT_STARTED = object()


async def _called(handler: Handler, job: Job, context: JobContext, clock: Callable[[], datetime]) -> object:
    """Awaited inside the job's task, so a handler that is not a coroutine fails the job rather than the runner.

    A job cancelled since its claim does not start. Its state is read in a write, which comes after any cancel
    written before this task was registered as running.
    """
    if (await context.db.write(lambda tx: jobs.get(tx, job.id))).state is not JobState.RUNNING:
        return _NOT_STARTED
    if job.pipeline != context.registry.pipeline(job.job_type):
        return await context.db.write(lambda tx: _retire(tx, context.registry, job, clock()))
    return await handler(job, context)


def _retire(tx: Tx, registry: JobRegistry, job: Job, now: datetime) -> Failed:
    """S18: a job queued under a pipeline its type no longer has does not run; the same work is queued under the
    current one, when the Hub still holds its subject and inputs."""
    enqueue_held(tx, registry, [("retired", JobSpec(job.job_type, job.subject_ref, job.inputs, job.params))], now=now)
    return Failed(f"{PIPELINE_RETIRED}: {job.pipeline.version}, now {registry.pipeline(job.job_type).version}")


def _result_of(task: asyncio.Task) -> object:
    if task.cancelled():
        raise RuntimeError("the handler ended cancelled")
    return task.result()


def _error_text(error: BaseException) -> str:
    return f"{type(error).__name__}: {error}"[-ERROR_MAX_CHARS:]


class JobRunner:
    def __init__(
        self,
        context: JobContext,
        *,
        clock: Callable[[], datetime] = lambda: datetime.now(UTC),
        retry_delays: tuple[timedelta, ...] = RETRY_DELAYS,
        stop_grace: timedelta = STOP_GRACE,
    ) -> None:
        self.context = context
        self._clock = clock
        self._retry_delays = retry_delays
        self._stop_grace = stop_grace
        self._running: dict[str, _Running] = {}
        self._left_running: dict[str, asyncio.Task] = {}
        self._wake = asyncio.Event()

    async def _end(self, job: Job, task: asyncio.Task) -> None:
        """Cancel the handler and give it stop_grace to end."""
        task.cancel()
        try:
            await asyncio.wait({task}, timeout=self._stop_grace.total_seconds())
        finally:
            if not task.done():
                log.warning("the %s handler of job %s did not stop and is left running", job.job_type, job.id)
                self._left_running[job.id] = task
                task.add_done_callback(lambda _: self._left_ended(job.id))

    def _left_ended(self, job_id: str) -> None:
        del self._left_running[job_id]
        self.wake()

    async def end_left_running(self) -> list[str]:
        """Cancel the handlers left running once more and give them stop_grace; the ids of the jobs whose handlers
        still run, which the Hub, about to exit, leaves behind."""
        left = dict(self._left_running)
        for task in left.values():
            task.cancel()
        if left:
            await asyncio.wait(left.values(), timeout=self._stop_grace.total_seconds())
        return sorted(job_id for job_id, task in left.items() if not task.done())

    async def _try_again_later(self, job: Job, error: Exception) -> None:
        now = self._clock()
        log.warning("job %s (%s) attempt %d raised %s", job.id, job.job_type, job.attempts, type(error).__name__)
        if job.attempts >= MAX_ATTEMPTS:
            await self._record(lambda tx: self._finish(tx, job.id, Failed(_error_text(error)), now))
        else:
            delay = self._retry_delays[min(job.attempts, len(self._retry_delays)) - 1]
            await self._record(lambda tx: jobs.defer(tx, job.id, _error_text(error), at=now + delay, now=now))

    async def _record(self, write: Callable[[Tx], Job]) -> Job:
        """Every write of what became of a job the runner ran or cancels passes here: once it commits, a job that is
        over loses its work directory (S15), however it ended."""
        job = await self.context.db.write(write)
        if job.state in OVER and self.context.work_root is not None:
            await asyncio.to_thread(shutil.rmtree, self.context.work_dir(job), ignore_errors=True)
        return job

    def _finish(self, tx: Tx, job_id: str, result: Finished, now: datetime) -> Job:
        """jobs.finish, then, when that ended a running job, its type's end hooks, each undone alone if it raises."""
        running = jobs.get(tx, job_id).state is JobState.RUNNING
        ended = jobs.finish(tx, job_id, result, now=now)
        if running and ended.state in ENDED:
            self._end_hooks(tx, ended)
        return ended

    def _ended_owed(self, tx: Tx, job_id: str) -> Job:
        """The end hooks the job owes, run while it is still as it ended (a restart's failure, a retry since having
        not ended; a purge's release of a job awaiting approval, #189), and owed no longer."""
        ended = jobs.get(tx, job_id)
        if ended.state is JobState.FAILED or jobs.is_released(ended):
            self._end_hooks(tx, ended)
        jobs.end_hooks_run(tx, job_id)
        return ended

    def _end_hooks(self, tx: Tx, ended: Job) -> None:
        self._run(tx, ended, self.context.registry.end_hooks(ended.job_type))

    def _run(self, tx: Tx, ended: Job, hooks: Iterable[EndHook]) -> None:
        for hook in hooks:
            tx.execute("SAVEPOINT job_ended")
            try:
                hook(tx, ended, self.context)
            except Exception:
                tx.execute("ROLLBACK TO job_ended")
                log.exception("an end hook of job %s (%s) raised; what it did is undone", ended.id, ended.job_type)
            finally:
                tx.execute("RELEASE job_ended")

    async def _settle(self, job: Job, task: asyncio.Task, running: _Running) -> None:
        """Wait for the handler, its time or a cancel, and record what is left to record."""
        timeout = self.context.registry.timeout(job.job_type)
        try:
            await asyncio.wait({task, running.cancel_requested}, timeout=timeout.total_seconds(), return_when=asyncio.FIRST_COMPLETED)
        except asyncio.CancelledError:
            await self._end(job, task)
            raise
        if running.cancel_requested.done():
            await self._end(job, task)
            return
        if not task.done():
            await self._end(job, task)
            await self._try_again_later(job, TimeoutError(f"the handler ran past {timeout}"))
            return
        try:
            result = _result_of(task)
            if result is _NOT_STARTED:
                return
            await self._record(lambda tx: self._finish(tx, job.id, result, self._clock()))
        except Exception as error:
            await self._try_again_later(job, error)

    async def run_one(self) -> Job | None:
        """Claim the job due longest and run it to its end; None when nothing is due."""
        registry, db, held = self.context.registry, self.context.db, frozenset(self._left_running)
        job = await db.write(lambda tx: jobs.claim(tx, registry.job_types, now=self._clock(), skipping=held))
        if job is None:
            return None
        task = asyncio.create_task(_called(registry.handler(job.job_type), job, self.context, self._clock))
        running = self._running[job.id] = _Running()
        try:
            await self._settle(job, task, running)
        finally:
            del self._running[job.id]
            running.settled.set()
        return await db.read(lambda snap: jobs.get(snap, job.id))

    async def run_due(self) -> int:
        """Run the end hooks owed since the last pass (a purge's, jobs.owing_end_hooks), then due jobs one after another
        until none is due; how many jobs ran."""
        for job_id in await self.context.db.read(jobs.owing_end_hooks):
            await self._record(lambda tx, job_id=job_id: self._ended_owed(tx, job_id))
        ran = 0
        while await self.run_one() is not None:
            ran += 1
        return ran

    async def cancel(self, job_id: str) -> Job:
        """Have the job's handler stopped if it runs here, before any wait for the database, so that it sends nothing more,
        and end the job cancelled, running its type's cancel hooks: whatever the handler does until it stops, within
        stop_grace, artifacts.record refuses what it made. A finished job is left as it is. One that has its result
        recorded, in whatever state it is, is not cancelled: its handler, stopped here, runs again at once, finds the result
        and says how the job ends, as after a restart."""
        running = self._running.get(job_id)
        if running is not None and not running.cancel_requested.done():
            running.cancel_requested.set_result(None)

        def ended(tx: Tx) -> None:
            now, job = self._clock(), jobs.get(tx, job_id)
            if artifacts.recorded(tx, job.job_key):
                jobs.defer(tx, job_id, RECORDED_BEFORE_CANCEL, at=now, now=now)
            elif (cancelled := jobs.cancel(tx, job_id, now=now)).state is not job.state:
                self._run(tx, cancelled, self.context.registry.cancel_hooks(job.job_type))

        await self.context.db.write(ended)
        if running is not None:
            await running.settled.wait()
        self.wake()
        return await self._record(lambda tx: jobs.get(tx, job_id))

    async def skip(self, job_id: str, skipping: Callable[[Job], bool] = lambda job: True) -> Job | None:
        """End the job cancelled without sending (jobs.skip, which moves only a job awaiting approval) when skipping,
        given the job as it stands in the same transaction, says to, then run its type's end hooks there: what waited
        for it goes on without it (#189 decision 3). The job skipped, or None when it is left as it is."""
        ended: list[Job] = []

        def skipped(tx: Tx) -> Job:
            job = jobs.get(tx, job_id)
            if job.state is not JobState.BLOCKED or not skipping(job):
                return job
            job = jobs.skip(tx, job_id, now=self._clock())
            if job.state is JobState.CANCELLED:
                self._end_hooks(tx, job)
                ended.append(job)
            return job

        await self._record(skipped)
        return ended[0] if ended else None

    async def catch_up(self) -> int:
        """Run each planner's catch_up; the number of jobs they queued."""
        queued = 0
        for name, catch_up in self.context.registry.catch_ups:
            count = await catch_up(self.context)
            if count:
                log.info("planner %s queued %d jobs for readers the Hub gained", name, count)
            queued += count
        return queued

    def wake(self) -> None:
        """Look for due jobs now rather than at the next idle check."""
        self._wake.set()

    async def run_forever(self, stop: asyncio.Event, *, idle_s: float = 5.0) -> None:
        """Run jobs as they come and fall due until stop is set. A job running then is stopped, within stop_grace,
        and left running; the next run_forever, or the Hub opening again, recovers it (E12). The end hooks a recovery's
        failures left owed, this one's or an earlier opening's, run as the runner starts, before it catches up and
        serves."""
        now = self._clock()
        recovered = await self.context.db.write(lambda tx: jobs.recover_after_restart(tx, now=now))
        if recovered.waiting or recovered.failed:
            log.warning("of the jobs running when the runner last stopped, %d wait again and %d failed", len(recovered.waiting), len(recovered.failed))
        for job_id in await self.context.db.read(jobs.owing_end_hooks):
            await self._record(lambda tx, job_id=job_id: self._ended_owed(tx, job_id))
        try:
            await self.catch_up()
        except Exception:
            log.exception("planning the readers the Hub gained failed; jobs run on, and the next start tries again")
        serving = asyncio.create_task(self._serve(idle_s))
        stopping = asyncio.create_task(stop.wait())
        try:
            await asyncio.wait({serving, stopping}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for task in (serving, stopping):
                task.cancel()
            await asyncio.wait({serving, stopping})
        if not serving.cancelled():
            serving.result()

    async def _serve(self, idle_s: float) -> None:
        registry, db = self.context.registry, self.context.db
        while True:
            self._wake.clear()
            await self.run_due()
            held = frozenset(self._left_running)
            due = await db.read(lambda snap: jobs.next_due(snap, registry.job_types, skipping=held))
            wait = idle_s if due is None else (datetime.fromisoformat(due) - self._clock()).total_seconds()
            try:
                async with asyncio.timeout(min(max(wait, 0.0), idle_s)):
                    await self._wake.wait()
            except TimeoutError:
                pass
