"""The overlay job (#17 decision 3): which strokes get one, once, and what a restore, a purge and the policy do with it."""

import asyncio
from contextlib import asynccontextmanager
from datetime import timedelta

import pypdfium2
import pytest
from blob_files import lose_file, once_stored
from campuslife_contracts import validate
from extract_harness import hub_with
from fake_provider import imported
from handwriting_bench import Bench, add_device, adopt, new_id, resolve, save
from sync_client import syncing
from test_carry_ink import Editions
from test_host import serving, until
from test_layer_history import long_after
from test_policy import effective

from campuslife_hub import artifacts, backup, changes, fsck, overlays, purge, results
from campuslife_hub.core import open_core
from campuslife_hub.extract.limits import Limits
from campuslife_hub.jobs import JobState, OutcomeCode, Pipeline
from campuslife_hub.pipelines import build_registry

PDF = b"%PDF-1.7 synthetic slides"


class Hand:
    """A Hub, its runner, and a tablet writing on one PDF."""

    def __init__(self, core, tmp_path, pad, pdf):
        self.core, self.pad, self.pdf = core, pad, pdf
        self.bench, self.hub = Bench(core.db, core.blobs), hub_with(core.db, core.blobs, core.hub_device, tmp_path, base=())

    async def write(self, layer, *ink, base=None, **more):
        assert await self.bench.write(self.pad, layer, self.pdf, *ink, base=base, **more) == {"result": "applied"}
        return (await self.bench.ink(*ink))[0]

    async def draw(self):
        """Plan and run: how many jobs were planned."""
        planned = await overlays.plan(self.core.db)
        await self.hub.settle()
        return planned

    async def drawn(self):
        """The strokes with an overlay, by the overlay's Blob."""
        return {row["subject_ref"].removeprefix("blob:"): row for row in await self.hub.artifacts("overlay")}


async def hand(core, tmp_path, policy="local_only", pad=None):
    pdf = (await imported(core, tmp_path, PDF, policy)).removeprefix("blob:")
    return Hand(core, tmp_path, pad or await add_device(core.db), pdf)


@asynccontextmanager
async def writing(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        yield await hand(core, tmp_path)


async def test_the_strokes_of_a_layer_become_one_overlay_the_feed_carries(tmp_path):
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 50_000)
        assert await one.draw() == 1
        row = (await one.drawn())[strokes]

        assert (row["subject_ref"], row["input_hashes"], row["pipeline_version"]) == (f"blob:{strokes}", [strokes], overlays.PIPELINE.version)
        pdf = one.core.blobs.path_of(row["content_blob"]).read_bytes()
        assert pypdfium2.PdfDocument(pdf)[0].get_size() == pytest.approx((595.2, 841.8))
        page = await one.core.db.read(lambda snap: changes.page(snap, 0, 500))
        assert validate("sync/changes_page", page) == []
        assert [change["data"] for change in page["changes"] if change["entity"] == "artifact" and change["id"] == row["id"]] == [row]
        assert await one.draw() == 0 and len(await one.hub.artifacts("overlay")) == 1


async def test_only_drawn_layers_with_ink_get_one_and_each_revision_once_it_is_the_layers_own(tmp_path):
    async with writing(tmp_path) as one:
        layer, sibling, lost, copy = (new_id() for _ in range(4))
        never = await one.write(layer, 1)
        first = await one.write(layer, 1, 2, base=(1,))
        empty = await one.write(new_id(), page=2)
        other = await add_device(one.core.db)
        await one.bench.write(other, layer, one.pdf, 3, mutation_id=sibling)
        await one.bench.write(other, layer, one.pdf, 4, mutation_id=lost)
        rows = await one.bench.layers()
        await one.bench.send(one.pad, resolve(rows[lost], rows[layer], "original"), adopt(layer, copy))
        await one.write(copy, 1, 2, 5, base=(1, 2))
        current = [(await one.bench.ink(*ink))[0] for ink in ((1, 2, 5), (3,))]

        assert await one.draw() == 2
        assert set(await one.drawn()) == set(current) and not {never, first, empty} & set(current)

        after = await one.write(copy, 6, base=(1, 2, 5))
        assert await one.draw() == 1
        assert set(await one.drawn()) == {*current, after}


async def test_handwriting_carried_to_another_edition_needs_no_other_overlay(tmp_path):
    async with writing(tmp_path) as one:
        await one.write(new_id(), 1)
        await one.write(new_id(), 2, page=2)
        assert await one.draw() == 2
        editions = Editions(one.bench, one.pdf, (await imported(one.core, tmp_path, PDF + b" 2", "local_only")).removeprefix("blob:"), one.pad, one.pad)

        assert await editions.accept() == {"result": "applied"}

        assert len(await editions.on(editions.new)) == 2
        assert await one.draw() == 0 and len(await one.drawn()) == 2


async def test_a_hub_that_gains_the_renderer_or_a_new_one_draws_the_layers_it_has_when_the_runner_starts(tmp_path, monkeypatch):
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        assert await one.hub.runner.catch_up() == 1
        assert not await one.core.db.write(lambda tx: overlays.draw_again(tx, one.core.blobs, strokes)), "it waits its turn"
        await one.hub.settle()
        old = (await one.drawn())[strokes]

        monkeypatch.setattr(overlays, "PIPELINE", Pipeline("overlay-next"))
        newer = Hand(one.core, one.hub.tmp_path, one.pad, one.pdf)
        assert await newer.hub.runner.catch_up() == 1
        await newer.hub.settle()

        found = await one.core.db.read(lambda snap: overlays.of_strokes(snap, [strokes]))
        versions = [row["pipeline_version"] for row in await one.hub.artifacts("overlay")]
        assert versions == [old["pipeline_version"], "overlay-next"] and found[strokes].pdf is not None
        assert await newer.hub.runner.catch_up() == 0


async def test_a_purge_takes_the_overlay_and_the_same_ink_on_the_pdf_added_again_is_drawn_again(tmp_path):
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        await one.draw()
        [row] = (await one.drawn()).values()
        done = await purge.purge_blob(one.core.db, one.core.blobs, one.pdf, hooks=one.core.purge_hooks)
        assert done.finished and row["id"] in done.target.artifacts and not one.core.blobs.path_of(row["content_blob"]).exists()
        assert await one.draw() == 0 and not await one.core.db.write(lambda tx: overlays.draw_again(tx, one.core.blobs, strokes))

        await imported(one.core, tmp_path, PDF, "local_only")
        await one.write(new_id(), 1)
        assert await one.draw() == 1
        assert set(await one.drawn()) == {strokes}


async def test_a_purge_leaves_the_overlay_of_strokes_another_pdf_shares(tmp_path):
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        other = (await imported(one.core, tmp_path, PDF + b" 2", "local_only")).removeprefix("blob:")
        await one.bench.write(one.pad, new_id(), other, 1)
        await one.draw()
        await purge.purge_blob(one.core.db, one.core.blobs, one.pdf, hooks=one.core.purge_hooks)
        assert set(await one.drawn()) == {strokes} and await one.draw() == 0


async def test_an_overlay_is_kept_by_collection_and_comes_back_with_a_backup(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        one = await hand(core, tmp_path)
        strokes = await one.write(layer := new_id(), 1)
        await one.draw()
        before = await one.drawn()
        await core.blobs.collect_garbage(long_after())
        assert await fsck.check(core) == []
        await backup.back_up(core, tmp_path / "drive")
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        again = Hand(core, tmp_path / "restored", one.pad, one.pdf)
        assert await again.drawn() == before and core.blobs.path_of(before[strokes]["content_blob"]).is_file()
        assert await again.draw() == 0
        resent = await again.write(layer, 1, 2, base=(1,))
        assert await again.draw() == 1 and set(await again.drawn()) == {strokes, resent}


@pytest.mark.parametrize("pdfs", ["blocked", "local_only", "cloud_allowed"])
async def test_an_overlay_takes_the_policy_of_the_pdf(tmp_path, pdfs):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        one = await hand(core, tmp_path, pdfs)
        await one.write(new_id(), 1)
        await one.draw()
        [row] = (await one.drawn()).values()
        overlay = [f"blob:{row['content_blob']}", f"artifact:{row['id']}"]
        assert [await effective(core, [each]) for each in overlay] == [pdfs] * 2

        stricter = (await imported(core, tmp_path, PDF + b" 2", "blocked")).removeprefix("blob:")
        await one.bench.write(one.pad, new_id(), stricter, 1)
        assert [await effective(core, [each]) for each in overlay] == ["blocked"] * 2


async def test_strokes_that_take_too_much_to_draw_fail_their_job_and_the_others_are_drawn(tmp_path, monkeypatch):
    async with writing(tmp_path) as one:
        many = await one.write(new_id(), *range(1, 400))
        few = await one.write(new_id(), 1, page=2)
        monkeypatch.setattr(overlays.overlay, "LIMITS", Limits(rendition_max_bytes=1500))
        assert await one.draw() == 2

        assert set(await one.drawn()) == {few}
        [failed] = [job for job in await one.hub.jobs("overlay") if job.state is not JobState.SUCCEEDED]
        assert (failed.inputs, failed.state, failed.outcome_code) == ((many,), JobState.FAILED, OutcomeCode.UNSAFE_INPUT)
        assert await one.draw() == 0


async def test_an_overlay_whose_file_is_lost_is_drawn_again_at_the_next_maintenance_and_start(tmp_path):
    async with writing(tmp_path) as one:
        strokes, kept = await one.write(new_id(), 1), await one.write(new_id(), 2, page=2)
        await one.draw()
        before = {name: row["content_blob"] for name, row in (await one.drawn()).items()}
        lost = one.core.blobs.path_of(before[strokes])
        data = lost.read_bytes()
        assert await overlays.replace_lost(one.core.db, one.core.blobs) == 0
        lose_file(one.core.blobs, before[strokes])
        assert await overlays.replace_lost(one.core.db, one.core.blobs) == 1
        assert await overlays.replace_lost(one.core.db, one.core.blobs) == 0
        await one.hub.settle()
        assert lost.read_bytes() == data and await fsck.check(one.core) == []
        assert {name: row["content_blob"] for name, row in (await one.drawn()).items()} == before == {strokes: before[strokes], kept: before[kept]}

        lose_file(one.core.blobs, before[strokes])
        assert await one.hub.runner.catch_up() == 1


async def test_a_lost_overlay_of_lost_strokes_is_not_tried_until_the_strokes_are_back(tmp_path):
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        await one.draw()
        data = one.core.blobs.path_of(strokes).read_bytes()
        lose_file(one.core.blobs, (await one.drawn())[strokes]["content_blob"])
        lose_file(one.core.blobs, strokes)
        assert await overlays.replace_lost(one.core.db, one.core.blobs) == 0
        assert [job.state for job in await one.hub.jobs("overlay")] == [JobState.SUCCEEDED]
        one.core.blobs.path_of(strokes).write_bytes(data)
        assert await overlays.replace_lost(one.core.db, one.core.blobs) == 1


async def test_a_drawing_whose_file_went_before_its_record_is_not_done_but_made_again(tmp_path, monkeypatch):
    """The same bytes were purged, wherever else they were, between the store and the record."""
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        await overlays.plan(one.core.db)

        async def gone(stored):
            await purge.purge_blob(one.core.db, one.core.blobs, stored, hooks=one.core.purge_hooks)

        with monkeypatch.context() as patch:
            once_stored(patch, one.core.blobs, gone)
            await one.hub.settle()
        [waiting] = await one.hub.jobs("overlay")
        await one.hub.settle(retries=1)
        [job] = await one.hub.jobs("overlay")
        assert (waiting.state, job.state) == (JobState.RETRY_WAIT, JobState.SUCCEEDED) and strokes in await one.drawn()


@pytest.mark.parametrize("cancelling", [False, True], ids=["", "its handler cancelled"])
async def test_a_purge_between_storing_an_overlay_and_recording_it_leaves_no_file(tmp_path, monkeypatch, cancelling):
    """The local UI stops the handler of a job a purge cancelled, wherever it then is."""
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        await overlays.plan(one.core.db)
        [job] = await one.hub.jobs("overlay")
        write, made, stops = one.core.db.write, [], []

        async def purged_after(stored):
            made.append(stored)
            await purge.purge_blob(one.core.db, one.core.blobs, one.pdf, hooks=one.core.purge_hooks)
            if cancelling:
                monkeypatch.setattr(one.core.db, "write", stopped_during)

        async def stopped_during(fn):
            monkeypatch.setattr(one.core.db, "write", write)
            stops.append(asyncio.create_task(one.hub.runner.cancel(job.id)))
            return await write(fn)

        once_stored(monkeypatch, one.core.blobs, purged_after)
        await one.hub.runner.run_due()
        await asyncio.gather(*stops)
        assert len(stops) == cancelling and made and not one.core.blobs.path_of(made[0]).exists() and not one.core.blobs.path_of(strokes).exists()
        assert await one.drawn() == {} and await fsck.check(one.core) == []


async def test_what_a_refused_record_leaves_stays_while_something_names_it(tmp_path):
    """The same drawing, recorded before for strokes that stay."""
    async with writing(tmp_path) as one:
        strokes = await one.write(new_id(), 1)
        await one.draw()
        [job], content = await one.hub.jobs("overlay"), (await one.drawn())[strokes]["content_blob"]

        def refuses(tx, stored):
            assert stored == content
            raise artifacts.InvalidArtifact("refused")

        with pytest.raises(artifacts.InvalidArtifact):
            await results.keep(one.hub.runner.context, one.core.blobs.path_of(content), refuses)
        assert job.state is JobState.SUCCEEDED and one.core.blobs.path_of(content).exists() and await fsck.check(one.core) == []


async def test_an_app_that_saves_adopts_or_settles_handwriting_gets_the_overlay_planned_and_the_runner_woken(tmp_path):
    async with syncing(tmp_path) as (core, client, phone, runner):
        bench, layer, sibling, copy = Bench(core.db, core.blobs), new_id(), new_id(), new_id()
        strokes, drawing = await bench.ink(1)
        pdf = await bench.pdf()
        written = {"strokes_blob": strokes}
        sent = [save(layer, pdf, strokes, drawing), adopt(layer, copy), save(copy, pdf, strokes, drawing, mutation_id=sibling),
                resolve({"id": sibling, **written}, {"id": copy, **written}, "sibling")]
        for mutation in sent:
            await core.db.write(lambda tx: tx.execute("DELETE FROM processing_jobs"))
            woken = runner.wakes
            answered = await client.post("/v1/mutations", json={"mutations": [mutation]})
            assert answered.json()["results"][0]["result"] == "applied"
            planned = await core.db.read(lambda snap: snap.execute("SELECT job_type, subject_ref FROM processing_jobs").fetchall())
            assert planned == [("overlay", f"blob:{strokes}")] and runner.wakes == woken + 1


async def test_a_serving_hub_draws_what_no_batch_planned_at_its_next_maintenance(tmp_path):
    async with serving(tmp_path, registry=build_registry(web_snapshots=False), config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
        bench = Bench(core.db, core.blobs)
        await bench.write(await add_device(core.db), new_id(), await bench.pdf(), 1)

        async def drawn():
            return await core.db.read(lambda snap: snap.execute("SELECT count(*) FROM artifacts WHERE artifact_type = 'overlay'").fetchone()[0])

        await until(drawn)
        assert await drawn() == 1
        [content] = await core.db.read(lambda snap: snap.execute("SELECT content_blob FROM artifacts WHERE artifact_type = 'overlay'").fetchone())
        lose_file(core.blobs, content)

        async def back():
            return core.blobs.path_of(content).exists()

        await until(back)
        assert await back()
