"""A Hub that stops around a provider call (#8 decisions 11 and 12): the send stays in the audit log, a job whose
Artifact is recorded buys nothing again, and a call answered but not recorded is made once more, logged twice."""

import subprocess
import sys
from pathlib import Path

from fake_provider import FAKE, KEY, SUMMARY, Clock, FakeProvider, imported, set_up, summarize

from campuslife_hub import audit, jobs
from campuslife_hub.audit import AuditEvent
from campuslife_hub.core import open_core
from campuslife_hub.job_runner import JobContext, JobRegistry, JobRunner
from campuslife_hub.jobs import JobSpec, JobState
from campuslife_hub.providers.gateway import ProviderGateway
from campuslife_hub.providers.keys import KeyStore

CRASH = 71
TESTS = Path(__file__).parent

CRASHING_HUB = f"""
import asyncio, os, sys
from pathlib import Path
sys.path.insert(0, {str(TESTS)!r})
from fake_provider import FakeProvider, SUMMARY, summarize
from campuslife_hub import jobs
from campuslife_hub.core import open_core
from campuslife_hub.job_runner import JobContext, JobRegistry, JobRunner
from campuslife_hub.providers.gateway import ProviderGateway
from campuslife_hub.providers.keys import KeyStore

def crash(*args, **kwargs):
    os._exit({CRASH})

async def crash_now():
    crash()

async def main(root, where):
    fake = FakeProvider(on_call=crash_now if where == "during_the_call" else None)
    registry = JobRegistry()
    handler = (lambda job, context: summarize(job, context, before_record=crash)) if where == "before_the_record" else summarize
    registry.handle("summarize", SUMMARY, handler)
    if where == "before_finish":
        jobs.finish = crash
    async with open_core(Path(root), create=False, sync_roots=[]) as core:
        gateway = ProviderGateway(core.db, providers={{"fake": fake}}, keys=KeyStore(core.layout.provider_keys))
        await JobRunner(JobContext(core.db, core.blobs, registry, core.layout.work, gateway=gateway)).run_due()

asyncio.run(main(sys.argv[1], sys.argv[2]))
"""


async def hub_with_a_queued_job(root, tmp_path):
    """A Hub whose one job due is a summary of a cloud_allowed handout: the import's own ingest job has run."""
    async with open_core(root, create=True, sync_roots=[]) as core:
        KeyStore(core.layout.provider_keys).store(FAKE, KEY)
        await core.db.write(set_up)
        handout = (await imported(core, tmp_path, b"handout", "cloud_allowed")).removeprefix("blob:")
        assert await JobRunner(JobContext(core.db, core.blobs, JobRegistry())).run_due() == 1
        await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("summarize", f"blob:{handout}", (handout,)), SUMMARY))


def crash_the_hub(root, where):
    crashed = subprocess.run([sys.executable, "-c", CRASHING_HUB, str(root), where], capture_output=True, timeout=120)
    assert crashed.returncode == CRASH, crashed.stderr.decode(errors="replace")


async def run_again(root):
    """The Hub started again: the job left running waits, and runs once more. What the provider got, the job, the audit."""
    fake = FakeProvider()
    registry = JobRegistry()
    registry.handle("summarize", SUMMARY, summarize)
    async with open_core(root, create=False, sync_roots=[]) as core:
        gateway = ProviderGateway(core.db, providers={FAKE: fake}, keys=KeyStore(core.layout.provider_keys), clock=Clock())
        assert await JobRunner(JobContext(core.db, core.blobs, registry, core.layout.work, gateway=gateway)).run_due() == 1
        [job] = [each for each in await core.db.read(lambda snap: jobs.latest(snap, 10)) if each.job_type == "summarize"]
        events = [entry.event for entry in await core.db.read(audit.entries) if entry.event in (AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT)]
        made = await core.db.read(lambda snap: snap.execute("SELECT count(*) FROM artifacts").fetchone()[0])
    return fake, job, events, made


async def test_a_hub_that_stops_while_the_provider_works_keeps_the_send_and_no_result(tmp_path):
    root = tmp_path / "hub"
    await hub_with_a_queued_job(root, tmp_path)

    crash_the_hub(root, "during_the_call")

    async with open_core(root, create=False, sync_roots=[]) as core:
        events = [entry.event for entry in await core.db.read(audit.entries) if entry.event in (AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT)]
    assert events == [AuditEvent.PROVIDER_SEND]


async def test_a_job_whose_artifact_was_recorded_before_the_hub_stopped_buys_nothing_again(tmp_path):
    """Decision 12: the retry finds the job_key's Artifact and calls no provider."""
    root = tmp_path / "hub"
    await hub_with_a_queued_job(root, tmp_path)

    crash_the_hub(root, "before_finish")
    fake, job, events, made = await run_again(root)

    assert fake.calls == []
    assert (job.state, job.attempts, made) == (JobState.SUCCEEDED, 2, 1)
    assert events == [AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT]


async def test_a_call_answered_but_not_recorded_before_the_hub_stopped_is_made_once_more_and_logged_twice(tmp_path):
    """Decision 12: there is no ledger of answers, so the one call between the answer and the record repeats."""
    root = tmp_path / "hub"
    await hub_with_a_queued_job(root, tmp_path)

    crash_the_hub(root, "before_the_record")
    fake, job, events, made = await run_again(root)

    assert len(fake.calls) == 1
    assert (job.state, made) == (JobState.SUCCEEDED, 1)
    assert events == [AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT, AuditEvent.PROVIDER_SEND, AuditEvent.PROVIDER_RESULT]
