"""Web snapshots (#63): the page a link Capture names, fetched once through the address gate and kept as an Artifact.

capture.ingest's planner plans fetch.web_snapshot for a Capture with a url, subject capture:<id> and no inputs, its
capture id a param (job_key holds no subject). It converges: a Capture that holds a web snapshot is not fetched
again, and a reprocess then reads the snapshot again through the file pipeline only; nor is one whose snapshot a
purge removed (D2, U2), and a purge cancels the fetches still to run for it. Nothing fetches again by itself. The
handler asks the same before it fetches and again in the transaction that would record, so a fetch planned while
another of the same Capture waited or ran ends without fetching or recording a second snapshot.

The handler reads the url from the Capture, fetches it in the Hub process (the extractor child has no network) into
work/<job id>/, and stores the body as a Blob, the content of a web_snapshot Artifact with what it was fetched as
(fetched: final_url and media_type). The fetch's own outcome is webfetch's; one the runner should try again raises.
The file pipeline then plans the Blob as a Source, so its text is extracted as a file's is.

This is no provider call (D8): it goes through no gateway and writes no audit row; the job row and the Artifact are
its record. `serve --no-web-snapshots` registers none of it, and nothing is fetched.
"""

from __future__ import annotations

import shutil
from collections.abc import Callable
from datetime import timedelta
from typing import TYPE_CHECKING

from . import artifacts, jobs, results, store, webfetch
from .artifacts import WEB_SNAPSHOT
from .db import Snapshot, Tx
from .extract.framework import Files, snapshot_source
from .ingest import REPROCESS, CaptureView, FileStatus
from .jobs import Failed, Finished, Job, JobSpec, OutcomeCode, Pipeline, Succeeded
from .purge import snapshot_purged
from .store import Entity, EntityRef
from .webfetch import FETCH_LIMITS, Fetched, FetchLimits, Gate

if TYPE_CHECKING:
    from .job_runner import JobContext, JobRegistry

FETCH = "fetch.web_snapshot"
VERSION = 1
PLANNER = "web_snapshots"
BODY = "body"
"""The file in the job's work directory the page is streamed into."""
HANDLER_SLACK = timedelta(seconds=60)
"""For storing the body and recording the Artifact, past the fetch's total_s."""
PURGED = "its web snapshot was purged; the page is not fetched again"


class Unreachable(Exception):
    """The page could not be fetched this time; the runner tries again."""


def fetch_spec(capture_id: str, reprocess: str | None = None) -> JobSpec:
    return JobSpec(FETCH, f"capture:{capture_id}", (), {"capture_id": capture_id, **({REPROCESS: reprocess} if reprocess is not None else {})})


class WebSnapshots:
    """The fetch handler and its planner; files plans the snapshots it records."""

    def __init__(self, files: Files, limits: FetchLimits = FETCH_LIMITS, gate: Callable[[], Gate] = Gate) -> None:
        self.files = files
        self.limits = limits
        self.gate = gate
        self.pipeline = Pipeline(f"web_snapshot-{VERSION}+L{limits.hash8()}")

    def register(self, registry: JobRegistry) -> None:
        registry.handle(FETCH, self.pipeline, self.fetch, timeout=timedelta(seconds=self.limits.total_s) + HANDLER_SLACK)
        registry.plan(PLANNER, self.planner, capture_status=self.status)

    @staticmethod
    def settled(runner: Tx | Snapshot, capture_id: str) -> bool:
        """Whether the Capture needs no fetch: it holds a web snapshot, or lost one to a purge."""
        return artifacts.current(runner, f"capture:{capture_id}", WEB_SNAPSHOT) is not None or snapshot_purged(runner, capture_id)

    def plan(self, runner: Tx | Snapshot, capture: dict, reprocess: str | None) -> list[JobSpec]:
        """A fetch for a Capture with a url that needs one."""
        return [] if "url" not in capture or self.settled(runner, capture["id"]) else [fetch_spec(capture["id"], reprocess)]

    async def planner(self, view: CaptureView, context: JobContext) -> list[JobSpec]:
        return await context.db.read(lambda snap: self.plan(snap, view.capture, view.reprocess))

    async def fetch(self, job: Job, context: JobContext) -> Finished:
        capture_id = job.params["capture_id"]
        capture = await context.db.read(lambda snap: store.get(snap, EntityRef(Entity.CAPTURE, capture_id)))
        if capture is None or "url" not in capture:
            return Failed(f"capture {capture_id} is not in the Hub or has no url")
        if await context.db.read(lambda snap: self.settled(snap, capture_id)):
            return Succeeded()
        work = context.work_dir(job)
        shutil.rmtree(work, ignore_errors=True)
        work.mkdir(parents=True)
        try:
            got = await webfetch.fetch(capture["url"], self.limits, work / BODY, gate=self.gate())
            if not isinstance(got, Fetched):
                if got.transient:
                    raise Unreachable(got.reason)
                return Failed(got.reason, got.outcome)
            try:
                await results.keep(context, got.path, lambda tx, content: self._record(tx, context.registry, job, content, got))
            except artifacts.BreaksContract as error:
                return Failed(str(error), OutcomeCode.UNSUPPORTED)
            return Succeeded()
        finally:
            shutil.rmtree(work, ignore_errors=True)

    def _record(self, tx: Tx, registry: JobRegistry, job: Job, content: str, got: Fetched) -> None:
        """Nothing for a Capture settled meanwhile."""
        if self.settled(tx, job.params["capture_id"]):
            return
        artifacts.record(tx, job, WEB_SNAPSHOT, content, fetched={"final_url": got.final_url, "media_type": got.media_type})
        self.files.plan_blob(tx, registry, content, job.params.get(REPROCESS))

    def status(self, snap: Snapshot, capture_id: str) -> FileStatus | None:
        """Where a link Capture's page stands: its latest fetch and, once fetched, its snapshot as the file pipeline
        reads it; None for a Capture without a url."""
        capture = store.get(snap, EntityRef(Entity.CAPTURE, capture_id))
        if capture is None or "url" not in capture:
            return None
        fetches = tuple(job for job in jobs.of_subject(snap, f"capture:{capture_id}") if job.job_type == FETCH)[-1:]
        snapshot = artifacts.current(snap, f"capture:{capture_id}", WEB_SNAPSHOT)
        if snapshot is None:
            return FileStatus(None, (PURGED,) if snapshot_purged(snap, capture_id) else (), fetches)
        read = self.files.source_status(snap, snapshot_source(snapshot))
        return FileStatus(read.detected_mime, read.facts, fetches + read.jobs)
