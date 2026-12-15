"""What went out to a provider outside the Hub, by Blob (#8 decisions 30 and 31, D8): each external send records,
as it is written, the Blobs its inputs reached through the trace that judged it; N is read from that record, so it
never shrinks when what the send read is purged. Synthetic files, the fake provider."""

import pytest
from fake_provider import FAKE, PROMPT, SUMMARY, FakeProvider, imported, set_up
from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, lecture_hub, new_id
from test_provider_gateway import Planned, gateway_on

from campuslife_hub import artifacts, jobs, purge
from campuslife_hub.jobs import JobSpec
from campuslife_hub.providers import Capability, Prompt, ProviderFailed, Route
from campuslife_hub.providers.gateway import Answered
from campuslife_hub.providers.sent import of_blobs


async def sent_to(core, *refs):
    """N of each Blob ref, as of_blobs reads it; a Blob nothing was sent of is left out."""
    shas = [ref.removeprefix("blob:") for ref in refs]
    return await core.db.read(lambda snap: of_blobs(snap, shas))


def counts(found):
    return {sha: each.count for sha, each in found.items()}


async def test_a_send_records_the_blobs_its_blob_and_artifact_inputs_reach(tmp_path):
    """Decision 30: a blob: input is its Blob; an artifact: input reaches the Blobs it was made of (input_hashes)."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        slides = await imported(core, tmp_path, b"slides", "cloud_allowed")
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        made = await imported(core, tmp_path, b"summary text", "cloud_allowed")
        inputs = (slides.removeprefix("blob:"), handout.removeprefix("blob:"))
        job = await core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("summarize", slides, inputs), SUMMARY))
        summary = await core.db.write(lambda tx: artifacts.record(tx, job, "summary", made.removeprefix("blob:")))

        first = await gateway.call(Capability.GENERATE, [slides], PROMPT)
        second = await gateway.call(Capability.GENERATE, [f"artifact:{summary['id']}"], PROMPT)
        found = await sent_to(core, slides, handout, made)

    assert isinstance(first, Answered) and isinstance(second, Answered)
    assert counts(found) == {slides.removeprefix("blob:"): 2, handout.removeprefix("blob:"): 1}
    assert found[slides.removeprefix("blob:")].providers == (FAKE,)
    assert found[slides.removeprefix("blob:")].last_at >= found[handout.removeprefix("blob:")].last_at


async def test_purging_a_photo_leaves_the_n_of_its_sessions_segments_as_it_was(tmp_path):
    """Decision 30, the grilling probe made a test: counted by tracing provider_send.inputs when read, a segment's N fell
    from 4 to 3 once only the photo was purged, since the AI note an Ask sent goes with the photo. Recorded at the
    send, it stays."""
    async with lecture_hub(tmp_path) as hub:
        course = await hub.course()
        session = await hub.session(course)
        recording = await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        segments = [each["blob_sha256"] for each in recording["attachments"] if each["role"] == "audio_segment"]
        [photo] = [each["blob_sha256"] for each in recording["attachments"] if each["role"] == "photo"]
        [note] = await hub.artifacts("lecture_note")
        asked = await hub.gateway.generate([f"artifact:{note['id']}"], Prompt("answer", "q", 100), job_key=f"qa:{new_id()}")
        before = counts(await sent_to(hub.core, *segments, photo))

        await purge.purge_blob(hub.core.db, hub.core.blobs, photo, hooks=hub.core.purge_hooks)
        after = counts(await sent_to(hub.core, *segments, photo))

    assert isinstance(asked, Answered)
    assert set(before) == {*segments, photo} and all(n >= 2 for n in before.values())
    assert after == before


async def test_a_send_to_a_provider_on_this_computer_is_not_counted(tmp_path):
    """Decision 31: what cannot be taken back is what left the computer; a local provider's send stays home."""
    local = FakeProvider(name="local-fake", local=True)
    async with gateway_on(tmp_path, local) as (core, gateway, _):
        await core.db.write(lambda tx: set_up(tx, route=Route("local-fake", "small"), prices={}, allow=False, monthly_usd=None))
        kept_home = await imported(core, tmp_path, b"recording", "local_only")

        answered = await gateway.call(Capability.GENERATE, [kept_home], PROMPT)
        found = await sent_to(core, kept_home)

    assert isinstance(answered, Answered)
    assert found == {}


async def test_a_send_that_failed_is_counted_as_sent(tmp_path):
    """Decision 31, the closed side: a send that failed or never answered may have gone out all the same."""
    async with gateway_on(tmp_path, FakeProvider(fail=ProviderFailed("fake answered 500"))) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")

        with pytest.raises(ProviderFailed):
            await gateway.call(Capability.GENERATE, [handout], PROMPT)
        found = await sent_to(core, handout)

    assert counts(found) == {handout.removeprefix("blob:"): 1}


async def test_a_denied_call_records_no_send(tmp_path):
    """Only a send the gateway let go is counted; one it judged and refused never left."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        kept = await imported(core, tmp_path, b"recording", "local_only")

        denied = await gateway.call(Capability.GENERATE, [kept], PROMPT)
        found = await sent_to(core, kept)

    assert not isinstance(denied, Answered)
    assert found == {}


async def test_a_send_changes_nothing_the_devices_sync(tmp_path):
    """Decision 29: N is the Hub's own and only its pages show it; a send touches no synced row, so the changes feed
    stays as it was."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        last_rev = await core.db.read(lambda snap: snap.execute("SELECT max(rev) FROM sync_index").fetchone()[0])

        await gateway.call(Capability.GENERATE, [handout], PROMPT)
        after = await core.db.read(lambda snap: snap.execute("SELECT max(rev) FROM sync_index").fetchone()[0])
        found = await sent_to(core, handout)

    assert counts(found) == {handout.removeprefix("blob:"): 1}
    assert after == last_rev


async def test_reading_n_of_no_blob_reads_nothing(tmp_path):
    async with gateway_on(tmp_path) as (core, _, _):
        assert await core.db.read(lambda snap: of_blobs(snap, [])) == {}



async def test_n_is_read_through_indexes_not_by_scanning_the_audit_log(tmp_path):
    """The Captures page reads N of up to 200 Captures' files on every load, while the audit log only grows."""
    async with gateway_on(tmp_path) as (core, gateway, _):
        await core.db.write(set_up)
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        await gateway.call(Capability.GENERATE, [handout], PROMPT)

        def plans(snap):
            planned = Planned(snap)
            return of_blobs(planned, [handout.removeprefix("blob:"), "f" * 64]), planned.plans

        found, plans = await core.db.read(plans)

    assert counts(found) == {handout.removeprefix("blob:"): 1}
    steps = [step for plan in plans for step in plan]
    assert steps and not [step for step in steps if step.startswith("SCAN")], steps
