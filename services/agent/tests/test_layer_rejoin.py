"""Handwriting on a rendition after a restore (#17 decision 14, D42): the app brings back the document, the rendition's PDF and
the ink, but the row that says what the PDF renders is the Hub's to make again. Every file is synthetic."""

import json
from datetime import timedelta

import pytest
from campuslife_contracts.material import material
from extract_harness import hub_with
from handwriting_bench import Bench, add_device, ink_of, new_id, save
from sync_client import syncing
from test_capture_commit import commit
from test_host import serving, until
from test_renditions import SLIDES, converter, sha

from campuslife_hub import policy, purge, renditions
from campuslife_hub.core import open_core
from campuslife_hub.pipelines import build_registry
from campuslife_hub.purge import PurgeHooks

APPLIED = {"result": "applied"}


def reading(core, tmp_path, *converters):
    return hub_with(core.db, core.blobs, core.hub_device, tmp_path, *converters, base=())


def other_bytes(mark="after"):
    """The same converter, whose output holds something of the run, as LibreOffice's holds its time."""
    return converter(accepts={"text/plain": {"mark": mark}})


async def rendered(tmp_path):
    """The PDF a Hub that is gone now made of the slides."""
    async with open_core(tmp_path / "before", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "before", other_bytes("before"))
        await hub.capture(("slides.txt", SLIDES))
        await hub.settle()
        [rendition] = await hub.artifacts("rendition")
        return core.blobs.path_of(rendition["content_blob"]).read_bytes()


async def written_on(core, pdf, *ink):
    """An app sends its handwriting again, with the PDF it is on."""
    bench = Bench(core.db, core.blobs)
    layer = new_id()
    assert await bench.write(await add_device(core.db), layer, await bench.put(pdf), *ink) == APPLIED
    return layer


async def joined(core):
    return await renditions.plan_rejoins(core.db, core.blobs)


async def opens(hub, core):
    """The PDF a client opens for the slides, by the contract's rule, and the ink on it."""
    bench = Bench(core.db, core.blobs)
    rows = [{name: value for name, value in row["data"].items()} for row in await bench.feed() if not row["deleted"]]
    attachment = await hub.db.read(lambda snap: json.loads(snap.execute("SELECT data FROM attachments").fetchone()[0]))
    chosen = material(attachment, await hub.artifacts(), rows)
    ink = [ink_of(core.blobs.path_of(row["strokes_blob"]).read_bytes()) for row in rows if row["target_blob_sha256"] == chosen["blob"]]
    return core.blobs.path_of(chosen["blob"]).read_bytes(), ink


@pytest.mark.parametrize("first", ["the document", "the ink"])
async def test_ink_on_a_rendition_that_comes_out_otherwise_after_a_restore_opens_again_in_its_document(tmp_path, first):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored", other_bytes())
        if first == "the ink":
            await written_on(core, before, 1, 2)
            assert await joined(core) == 0
        await hub.capture(("slides.txt", SLIDES))
        await hub.settle()
        if first == "the document":
            await written_on(core, before, 1, 2)
        [made] = await hub.artifacts("rendition")
        assert made["content_blob"] != sha(before)

        assert await joined(core) == 1
        await hub.settle()

        assert await opens(hub, core) == (before, [{1, 2}])
        [_, again] = await hub.artifacts("rendition")
        assert (again["subject_ref"], again["input_hashes"], again["content_blob"]) == (f"blob:{sha(SLIDES)}", [sha(SLIDES)], sha(before))
        assert await core.db.read(lambda snap: policy.effective_policy(snap, [f"blob:{sha(before)}"])) == "local_only"


async def test_joining_again_and_again_makes_one_artifact(tmp_path):
    """The Hub may stop between any two steps: the next look finds what is left to do."""
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored")
        await hub.capture(("slides.txt", SLIDES))
        await written_on(core, before, 1)
        assert [await joined(core) for _ in range(2)] == [1, 1]
        await hub.settle()
        assert await joined(core) == 0
        await hub.settle()
        assert len(await hub.artifacts("rendition")) == 1


async def test_a_pdf_that_says_nothing_of_a_document_or_of_one_the_hub_lacks_stays_as_it_is(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "root")
        await hub.capture(("slides.txt", SLIDES))
        await core.blobs.put_bytes(b"held by nothing")
        for tail in (b"", renditions.mark("ab" * 32), renditions.mark(sha(b"held by nothing")), renditions.mark(sha(SLIDES))[:-2], renditions.mark(sha(SLIDES)) + b"more\n"):
            await written_on(core, b"%PDF-1.7 synthetic\n%%EOF\n" + tail, 1)
        assert await joined(core) == 0
        await hub.settle()
        assert await hub.artifacts("rendition") == []


async def test_a_pdf_whose_file_cannot_be_read_now_is_joined_the_next_time(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        await reading(core, tmp_path / "restored").capture(("slides.txt", SLIDES))
        await written_on(core, before, 1)
        kept, aside = core.blobs.path_of(sha(before)), tmp_path / "aside"
        kept.rename(aside)
        assert await joined(core) == 0
        kept.mkdir()
        assert await joined(core) == 0
        kept.rmdir()
        aside.rename(kept)
        assert await joined(core) == 1


async def test_a_purge_of_the_document_takes_a_joined_rendition_with_its_ink(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored", other_bytes())
        await hub.capture(("slides.txt", SLIDES))
        layer = await written_on(core, before, 1)
        await joined(core)
        await hub.settle()
        done = await purge.purge_blob(core.db, core.blobs, sha(SLIDES), hooks=PurgeHooks())
        assert done.target.layers == (layer,) and sha(before) in done.target.blobs
        assert await joined(core) == 0


async def test_a_join_whose_pdf_was_purged_before_it_ran_records_nothing(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored")
        await hub.capture(("slides.txt", SLIDES))
        await written_on(core, before, 1)
        assert await joined(core) == 1
        await purge.purge_blob(core.db, core.blobs, sha(before), hooks=PurgeHooks())
        await hub.settle()
        [job] = await hub.jobs(renditions.REJOIN)
        assert (str(job.state), await hub.artifacts("rendition")) == ("succeeded", [])


@pytest.mark.parametrize("last", ["the document", "the ink"])
async def test_an_app_that_sends_what_it_kept_gets_the_join_planned_and_the_runner_woken(tmp_path, last):
    before = await rendered(tmp_path)
    async with syncing(tmp_path) as (core, client, phone, runner):
        bench = Bench(core.db, core.blobs)
        strokes, drawing = await bench.ink(1)
        ink = save(new_id(), await bench.put(before), strokes, drawing)
        attachment = {"id": new_id(), "blob_sha256": await bench.put(SLIDES), "role": "file", "cloud_policy": "local_only"}
        document = commit({"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "share"}, "links": [], "attachments": [attachment]})
        for sent in (ink, document) if last == "the document" else (document, ink):
            woken = runner.wakes
            answered = await client.post("/v1/mutations", json={"mutations": [sent]})
            assert answered.json()["results"][0]["result"] == "applied"
        planned = await core.db.read(lambda snap: snap.execute("SELECT subject_ref FROM processing_jobs WHERE job_type = ?", (renditions.REJOIN,)).fetchall())
    assert planned == [(f"blob:{sha(SLIDES)}",)]
    assert runner.wakes > woken


async def test_a_serving_hub_joins_what_was_left_by_a_document_added_on_the_hub_itself(tmp_path):
    before = await rendered(tmp_path)
    async with serving(tmp_path, registry=build_registry(web_snapshots=False), config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
        await written_on(core, before, 1)
        await reading(core, tmp_path).capture(("slides.txt", SLIDES))

        async def held():
            return await core.db.read(lambda snap: snap.execute("SELECT count(*) FROM artifacts WHERE content_blob = ?", (sha(before),)).fetchone()[0])

        await until(held)
        assert await held() == 1
