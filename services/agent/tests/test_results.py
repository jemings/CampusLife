"""What a job made is stored and recorded in one way, and what is not recorded leaves no file (#245, U2): not when a purge
or a Cancel comes between the two, nor when the Hub dies there; what something else holds, or an app waits for, stays."""

import asyncio
import json
import logging
import os
import shutil
from dataclasses import replace
from datetime import UTC, datetime, timedelta

import pytest
from blob_files import lose_file, once_stored
from extract_harness import hub_with
from fake_provider import imported
from handwriting_bench import new_id, save
from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, lecture_hub
from test_blobs import WindowsError_
from test_capture_commit import apply, blob_store, commit, device
from test_overlays import PDF, writing
from test_web_snapshots import NOTICE, URL, fetching, sha, text_page
from web_server import web_server

from campuslife_hub import artifacts, jobs, overlays, purge, results, web_snapshots
from campuslife_hub.blobs import StoredBlob
from campuslife_hub.core import open_core
from campuslife_hub.jobs import JobState
from campuslife_hub.lectures import NOTE, SEE, TRANSCRIBE

__all__ = ["blob_store", "device"]

CHANGED = "바뀐 공지".encode()


def naming(sha256):
    """A Capture of a file with those bytes, as an app sends it once the Hub has them."""
    attachment = {"id": new_id(), "blob_sha256": sha256, "role": "file", "cloud_policy": "local_only"}
    return commit({"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [], "attachments": [attachment]})


async def meanwhile(monkeypatch, hub, core_db, blobs, hooks, job_type, how, pressed_by=None):
    """As the first job of job_type has stored its result: "purged", its first input purged and its handler stopped as the
    local UI does; "cancelled", Cancel pressed on it; "held", purged once a Capture held the same bytes. The result's Blob."""
    made, stops = [], []

    async def comes(stored):
        running = [job for job in await hub.jobs(job_type) if job.state is JobState.RUNNING]
        if not running or made:
            return
        [job] = running
        made.append(stored)
        if how == "cancelled":
            stops.append(asyncio.create_task(hub.runner.cancel(job.id)))
            await asyncio.sleep(0.1)
            return
        if how == "held":
            assert [each["result"] for each in await apply(core_db, pressed_by, naming(stored))] == ["applied"]
        done = await purge.purge_blob(core_db, blobs, job.inputs[0] if job.inputs else sha(NOTICE), hooks=hooks)
        assert done.finished and job.id in done.cancelled
        stops.extend(asyncio.create_task(hub.runner.cancel(each)) for each in done.cancelled)

    once_stored(monkeypatch, blobs, comes)
    await hub.settle()
    await asyncio.gather(*stops)
    [stored] = made
    return stored


@pytest.mark.parametrize("how", ["purged", "cancelled", "held"])
@pytest.mark.parametrize("job_type, made", [(TRANSCRIBE, "transcript"), (NOTE, "lecture_note"), (SEE, "image_description")])
async def test_a_lectures_result_that_is_not_recorded_leaves_no_file(tmp_path, monkeypatch, job_type, made, how):
    async with lecture_hub(tmp_path) as hub:
        core = hub.core
        await hub.recording(await hub.session(), photos=[(camera_photo(), PHOTO_AT_NS)])
        stored = await meanwhile(monkeypatch, hub, core.db, core.blobs, core.purge_hooks, job_type, how, core.hub_device)
        assert stored not in [row["content_blob"] for row in await hub.artifacts(made)]
        assert core.blobs.path_of(stored).exists() == (how == "held")


@pytest.mark.parametrize("how", ["purged", "cancelled", "held"])
async def test_a_page_that_is_not_recorded_leaves_no_file(db, device, blob_store, tmp_path, monkeypatch, how):
    """A purge takes the page the Capture had while another fetch of it stores what the page is now."""
    routes = {"/notice": text_page()}
    async with web_server(routes) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()
        await db.write(lambda tx: hub.registry.enqueue(tx, web_snapshots.fetch_spec(capture["id"], "again"), now=hub.clock()))
        monkeypatch.setattr(web_snapshots.WebSnapshots, "settled", lambda *_: False)
        routes["/notice"] = text_page(CHANGED)
        stored = await meanwhile(monkeypatch, hub, db, blob_store, purge.PurgeHooks(), web_snapshots.FETCH, how, device)
        assert stored == sha(CHANGED) not in [row["content_blob"] for row in await hub.artifacts("web_snapshot")]
        assert blob_store.path_of(stored).exists() == (how == "held")


async def test_a_page_another_fetch_recorded_first_leaves_no_file(db, device, blob_store, tmp_path, monkeypatch):
    """The later one records nothing, and says no more of it than that it is done."""
    async with web_server({"/notice": text_page(CHANGED)}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        first = (await blob_store.put_bytes(NOTICE)).sha256
        other = await db.write(lambda tx: hub.registry.enqueue(tx, web_snapshots.fetch_spec(capture["id"], "first"), now=hub.clock() + timedelta(days=1)))
        made = []

        async def recorded_by_the_other(stored):
            if stored == sha(CHANGED):
                made.append(stored)
                await db.write(lambda tx: artifacts.record(tx, other, "web_snapshot", first, fetched={"final_url": URL, "media_type": "text/plain"}))

        once_stored(monkeypatch, blob_store, recorded_by_the_other)
        await hub.settle()
        [_, fetch] = await hub.jobs(web_snapshots.FETCH)
        assert made and fetch.state is JobState.SUCCEEDED and [row["content_blob"] for row in await hub.artifacts("web_snapshot")] == [first]
        assert not blob_store.path_of(sha(CHANGED)).exists() and blob_store.path_of(first).exists()


async def two_that_draw_the_same(one, tmp_path):
    """The jobs for two strokes files, of two PDFs, whose ink looks the same."""
    ink, drawing = await one.bench.ink(1)
    same = await one.bench.put(json.dumps({**json.loads(one.bench.stored[ink]), "x_time": 5}).encode())
    other = (await imported(one.core, tmp_path, PDF + b" 2", "local_only")).removeprefix("blob:")
    for pdf, strokes in ((one.pdf, ink), (other, same)):
        assert (await one.bench.send(one.pad, save(new_id(), pdf, strokes, drawing)))[0]["result"] == "applied"
    await one.hub.settle()
    await overlays.plan(one.core.db)
    return {job.inputs[0]: job for job in await one.hub.jobs("overlay")}, ink, same


async def test_bytes_another_job_is_recording_are_not_taken_by_the_refusal_of_the_same(tmp_path, monkeypatch):
    """Two jobs made the same picture; one is cancelled between the other's store and its record."""
    async with writing(tmp_path) as one:
        planned, ink, same = await two_that_draw_the_same(one, tmp_path)
        core, runner, stored = one.core, one.hub.runner, []

        async def the_other_is_refused(sha256):
            stored.append(sha256)
            if len(stored) == 1:
                [refused] = await core.db.write(lambda tx: [jobs.claim(tx, ["overlay"], now=datetime.now(UTC))])
                handler = asyncio.create_task(one.hub.registry.handler("overlay")(refused, runner.context))
                while len(stored) < 2:
                    await asyncio.sleep(0.01)
                with pytest.raises(artifacts.InvalidArtifact):
                    await handler
                await core.blobs.collect_garbage(datetime.now(UTC))
            else:
                await core.db.write(lambda tx: [jobs.cancel(tx, job.id) for job in planned.values() if job.inputs != (first.inputs[0],)])

        first = min(planned.values(), key=lambda job: job.next_attempt_at)
        once_stored(monkeypatch, core.blobs, the_other_is_refused)
        await runner.run_one()
        done = await one.hub.job(first.id)
        assert len(stored) == 2 and len(set(stored)) == 1 and (done.state, done.attempts) == (JobState.SUCCEEDED, 1)
        assert set(await one.drawn()) == {first.inputs[0]} <= {ink, same} and core.blobs.path_of(stored[0]).exists()


@pytest.mark.parametrize("told", ["before", "between", "sending"])
async def test_bytes_an_app_sent_or_was_told_are_there_stay_or_come_with_its_upload(tmp_path, monkeypatch, told):
    """The app names them in a Capture after the job that made the same was refused."""
    async with writing(tmp_path) as one:
        core, made = one.core, []
        await one.write(new_id(), 1)
        await one.draw()
        [drawn] = (await one.drawn()).values()
        data = core.blobs.path_of(drawn["content_blob"]).read_bytes()
        await purge.purge_blob(core.db, core.blobs, one.pdf, hooks=core.purge_hooks)
        assert not core.blobs.path_of(drawn["content_blob"]).exists()
        one.pdf = (await imported(core, tmp_path, PDF, "local_only")).removeprefix("blob:")
        await one.write(new_id(), 1)
        await overlays.plan(core.db)
        sha256 = sha(data)
        if told != "between":
            await core.blobs.open_upload(one.pad, sha256, len(data))
            await core.blobs.put_chunk(one.pad, sha256, 0, data)
        if told == "before":
            await core.blobs.finalize(one.pad, sha256)

        async def refused(stored):
            made.append(stored)
            if told == "between":
                assert isinstance(await core.blobs.open_upload(one.pad, stored, len(data)), StoredBlob)
            await purge.purge_blob(core.db, core.blobs, one.pdf, hooks=core.purge_hooks)

        with monkeypatch.context() as patch:
            once_stored(patch, core.blobs, refused)
            await one.hub.runner.run_due()
        assert made == [sha256] and core.blobs.path_of(sha256).exists() == (told != "sending")
        if told == "sending":
            await core.blobs.finalize(one.pad, sha256)
        assert [each["result"] for each in await apply(core.db, one.pad, naming(sha256))] == ["applied"]
        assert core.blobs.path_of(sha256).read_bytes() == data


async def test_a_result_whose_file_went_as_it_was_stored_is_stored_again_and_goes_like_any_when_it_is_refused(tmp_path, monkeypatch):
    async with writing(tmp_path) as one:
        store, tried = one.core.blobs._store_from, []

        def taken_the_first_time(*asked):
            stored = store(*asked)
            tried.append(one.core.blobs.path_of(stored.sha256))
            if len(tried) == 1:
                lose_file(one.core.blobs, stored.sha256)
            return stored

        def refuses(tx, stored):
            assert tried[0].exists()
            raise artifacts.InvalidArtifact("refused")

        monkeypatch.setattr(one.core.blobs, "_store_from", taken_the_first_time)
        with pytest.raises(artifacts.InvalidArtifact, match="refused"):
            await results.keep(one.hub.runner.context, b"what a job made", refuses)
        assert len(tried) == 2 and not tried[0].exists()


async def test_a_hub_that_died_between_the_store_and_the_record_leaves_no_file_once_it_opens(tmp_path, monkeypatch):
    """What the disk held then, opened as the next start does; the purge that comes next finds nothing left to miss."""
    async with writing(tmp_path) as one:
        await one.write(new_id(), 1)
        await overlays.plan(one.core.db)
        made = []

        async def dies(stored):
            made.append(stored)
            shutil.copytree(one.core.layout.root, tmp_path / "died", ignore=shutil.ignore_patterns("hub.lock", "*-shm"))

        once_stored(monkeypatch, one.core.blobs, dies)
        await one.hub.runner.run_due()
        assert one.core.blobs.path_of(made[0]).exists()

    async with open_core(tmp_path / "died", create=False, sync_roots=[]) as core:
        [(state,)] = await core.db.read(lambda snap: snap.execute("SELECT state FROM processing_jobs WHERE job_type = 'overlay'").fetchall())
        assert state == JobState.RETRY_WAIT and not core.blobs.path_of(made[0]).exists()
        done = await purge.purge_blob(core.db, core.blobs, one.pdf, hooks=core.purge_hooks)
        assert done.finished and not core.blobs.path_of(made[0]).exists()


async def test_a_refused_result_that_is_in_use_is_logged_and_goes_with_the_next_collection(tmp_path, caplog):
    """Windows moves no file that something holds open, as a virus scanner does for a moment."""
    async with lecture_hub(tmp_path) as hub:
        blobs, made = hub.core.blobs, []

        def in_use(source, target):
            if source.is_relative_to(blobs.path_of(made[0]).parent.parent if made else tmp_path / "none"):
                raise WindowsError_(32)
            os.replace(source, target)

        def refused(tx, stored):
            made.append(stored)
            raise artifacts.InvalidArtifact("refused")

        files = blobs._files
        blobs._files = replace(files, replace=in_use)
        with pytest.raises(artifacts.InvalidArtifact), caplog.at_level(logging.WARNING):
            await results.keep(hub.runner.context, b"what was made of what a purge took", refused)
        path = blobs.path_of(made[0])
        assert path.exists() and [record.getMessage() for record in caplog.records if str(path) in record.getMessage()]
        blobs._files = files
        assert await blobs.collect_garbage(datetime.now(UTC)) == [] and not path.exists()

