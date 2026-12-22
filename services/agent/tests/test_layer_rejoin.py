"""Handwriting on a rendition after a restore (#17 decision 14, D42): the app brings back the document, the rendition's PDF and
the ink, but the row that says what the PDF renders is the Hub's to make again. Every file is synthetic."""

import hashlib
import json
from datetime import timedelta

import pytest
from campuslife_contracts import current_artifact
from campuslife_contracts.material import material
from extract_harness import hub_with
from fake_provider import imported
from handwriting_bench import Bench, add_device, ink_of, new_id, save
from sync_client import syncing
from test_capture_commit import commit
from test_host import serving, until
from test_policy import effective
from test_renditions import SLIDES, converter, line_of, sha, with_line

from campuslife_hub import backup, ingest, policy, purge, renditions
from campuslife_hub.core import open_core
from campuslife_hub.pipelines import build_registry
from campuslife_hub.purge import PurgeHooks

APPLIED = {"result": "applied"}


def reading(core, tmp_path, *converters):
    return hub_with(core.db, core.blobs, core.hub_device, tmp_path, *converters, base=())


def other_bytes(mark="after"):
    """The same converter, whose output holds something of the run, as LibreOffice's holds its time."""
    return converter(accepts={"text/plain": {"mark": mark}})


async def rendered(tmp_path, later="restored", *, data=SLIDES, mark="before"):
    """The PDF a Hub that is gone now made of data. The one in the folder later is that Hub again, restored without
    anything: the hub_id is all the two share."""
    async with open_core(tmp_path / later, create=True, sync_roots=[]) as core:
        hub_id = core.identity.hub_id
    root = tmp_path / f"before-{mark}-{sha(data)[:8]}"
    async with open_core(root, create=True, sync_roots=[]) as core:
        await core.db.write(lambda tx: tx.execute("UPDATE hub_state SET hub_id = ?", (hub_id,)))
        hub = reading(core, root, other_bytes(mark))
        await hub.capture(("slides.txt", data))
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


OUTSIDE = b"%PDF-1.7 a file from elsewhere\nstartxref\n0\n%%EOF\n"


def rendition_line(pdf):
    [line] = [line for line in pdf.splitlines(keepends=True) if line.startswith(b"%CampusLife-rendition-of:")]
    return line


def before_and_after(pdf):
    before, _, after = pdf.partition(rendition_line(pdf))
    return before, after


FORGED = {
    "no line": lambda real, own: OUTSIDE,
    "the line of a real rendition": lambda real, own: with_line(OUTSIDE, rendition_line(real)),
    "that line, naming these bytes": lambda real, own: with_line(OUTSIDE, rendition_line(real).replace(rendition_line(real).split()[1], sha(OUTSIDE).encode())),
    "the line of another Hub": lambda real, own: with_line(OUTSIDE, line_of(OUTSIDE, sha(SLIDES), new_id())),
    "the line of a document the Hub lacks": lambda real, own: with_line(OUTSIDE, line_of(OUTSIDE, "ab" * 32, own)),
    "that line, naming one it has": lambda real, own: with_line(OUTSIDE, line_of(OUTSIDE, "ab" * 32, own).replace(b"ab" * 32, sha(SLIDES).encode())),
    "a byte changed before the line": lambda real, own: real.replace(b"%PDF-1.7", b"%PDF-1.6"),
    "a byte changed after the line": lambda real, own: real.replace(b"startxref\n0", b"startxref\n1"),
    "a byte more at the end": lambda real, own: real + b"\n",
    "the line after the last startxref": lambda real, own: real.replace(rendition_line(real), b"") + rendition_line(real),
    "the line in the middle": lambda real, own: b"%PDF-1.7\n" + rendition_line(real) + real.replace(rendition_line(real), b"").removeprefix(b"%PDF-1.7\n"),
    "the line twice": lambda real, own: real.replace(rendition_line(real), 2 * rendition_line(real)),
    "the line cut at its end": lambda real, own: real.replace(rendition_line(real), rendition_line(real)[:-2] + b"\n"),
    "the line cut at its start": lambda real, own: real.replace(rendition_line(real), rendition_line(real)[1:]),
    "the line without its newline": lambda real, own: real.replace(rendition_line(real), rendition_line(real)[:-1]),
    "capital digits": lambda real, own: real.replace(rendition_line(real), rendition_line(real)[:-65] + rendition_line(real)[-65:].upper()),
    "the form before decision 15": lambda real, own: real.replace(rendition_line(real), b"") + b"\n%CampusLife-rendition-of:" + sha(SLIDES).encode() + b"\n",
}


@pytest.mark.parametrize("forge", FORGED.values(), ids=FORGED)
async def test_only_the_line_this_hub_wrote_for_these_very_bytes_joins_a_pdf(tmp_path, forge):
    real = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored")
        await hub.capture(("slides.txt", SLIDES))
        forged = forge(real, core.identity.hub_id)
        assert forged != real
        await written_on(core, forged, 1)
        assert await joined(core) == 0

        await written_on(core, real, 1)
        assert await joined(core) == 1
        await hub.settle()
        assert [each["content_blob"] for each in await hub.artifacts("rendition")] == [sha(real)]


async def test_a_file_from_elsewhere_that_claims_a_freer_document_keeps_its_own_policy(tmp_path):
    """The review of PR #242: the app's handwriting comes back before the Capture that says the file is blocked."""
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored", other_bytes())
        await imported(core, tmp_path, SLIDES, "cloud_allowed")
        await hub.settle()
        claims = OUTSIDE + b"\n%CampusLife-rendition-of:" + sha(SLIDES).encode() + b"\n"
        await written_on(core, claims, 1)
        [strokes] = await core.db.read(lambda snap: [blob for (blob,) in snap.execute("SELECT strokes_blob FROM annotation_layer_revisions")])
        await joined(core)
        await hub.settle()

        assert await effective(core, [f"blob:{sha(claims)}"]) == await effective(core, [f"blob:{strokes}"]) == "blocked"
        [made] = await hub.artifacts("rendition")
        assert made["content_blob"] != sha(claims)


async def test_a_joined_rendition_that_is_a_file_of_its_own_too_has_the_lower_policy_of_the_two(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored", other_bytes())
        await imported(core, tmp_path, SLIDES, "cloud_allowed")
        await written_on(core, before, 1)
        await joined(core)
        await hub.settle()
        assert await effective(core, [f"blob:{sha(before)}"]) == "cloud_allowed"
        await imported(core, tmp_path, before, "local_only")
        assert await effective(core, [f"blob:{sha(before)}"]) == "local_only"


async def test_a_rendition_made_after_a_backup_is_known_to_the_hub_restored_from_it(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        await backup.back_up(core, tmp_path / "drive")
        hub = reading(core, tmp_path / "root", other_bytes("before"))
        await hub.capture(("slides.txt", SLIDES))
        await hub.settle()
        [rendition] = await hub.artifacts("rendition")
        before = core.blobs.path_of(rendition["content_blob"]).read_bytes()
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])
    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        await reading(core, tmp_path / "restored").capture(("slides.txt", SLIDES))
        await written_on(core, before, 1)
        assert await joined(core) == 1


async def test_nothing_of_the_hubs_id_is_in_a_rendition(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub_id = core.identity.hub_id
    assert not any(said.encode() in before for said in (hub_id, hub_id.replace("-", ""), hashlib.sha256(hub_id.encode()).hexdigest()))


async def erase(core, layer, pdf):
    """The app that wrote the layer saves it with no stroke left."""
    bench = Bench(core.db, core.blobs)
    (device, strokes) = await core.db.read(
        lambda snap: snap.execute("SELECT json_extract(data, '$.author_device_id'), json_extract(data, '$.strokes_blob') FROM annotation_layers WHERE id = ?", (layer,)).fetchone()
    )
    assert await bench.send(device, save(layer, sha(pdf), *await bench.ink(), strokes)) == [APPLIED]


async def current_pdf(hub):
    """The rendition an app that reads no layers opens."""
    return current_artifact(await hub.artifacts(), f"blob:{sha(SLIDES)}", "rendition")["content_blob"]


async def test_a_joined_rendition_opens_for_its_ink_alone_and_leaves_the_current_one_current(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored", other_bytes())
        await hub.capture(("slides.txt", SLIDES))
        await hub.settle()
        now = await current_pdf(hub)
        layer = await written_on(core, before, 1)
        for _ in range(2):
            await joined(core)
            await hub.settle()

        assert len(await hub.artifacts("rendition")) == 2
        assert await current_pdf(hub) == now != sha(before)
        assert (await opens(hub, core))[0] == before
        await erase(core, layer, before)
        assert sha((await opens(hub, core))[0]) == now


async def test_a_rendition_joined_where_there_is_none_gives_way_to_the_next_one_made(tmp_path):
    before = await rendered(tmp_path)
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored")
        capture = await hub.capture(("slides.txt", SLIDES))
        layer = await written_on(core, before, 1)
        await joined(core)
        await hub.settle()
        assert await current_pdf(hub) == sha(before)

        converting = reading(core, tmp_path / "restored", other_bytes())
        await core.db.write(lambda tx: ingest.reprocess(tx, [capture["id"]]))
        await converting.settle()
        assert await current_pdf(converting) not in (sha(before), None)
        assert (await opens(converting, core))[0] == before
        await erase(core, layer, before)
        assert sha((await opens(converting, core))[0]) == await current_pdf(converting)


async def test_two_renditions_joined_beside_a_current_one_both_stay_behind_it(tmp_path):
    olds = [await rendered(tmp_path, mark=mark) for mark in ("first", "second")]
    async with open_core(tmp_path / "restored", create=True, sync_roots=[]) as core:
        hub = reading(core, tmp_path / "restored", other_bytes())
        await hub.capture(("slides.txt", SLIDES))
        await hub.settle()
        now = await current_pdf(hub)
        for old in olds:
            await written_on(core, old, 1)
        assert await joined(core) == 2
        await hub.settle()
        made = await hub.artifacts("rendition")
        assert len({each["created_at"] for each in made}) == len(made) == 3
        assert await current_pdf(hub) == now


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
    before = await rendered(tmp_path, "root")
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
    before = await rendered(tmp_path, "root")
    async with serving(tmp_path, registry=build_registry(web_snapshots=False), config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
        await written_on(core, before, 1)
        await reading(core, tmp_path).capture(("slides.txt", SLIDES))

        async def held():
            return await core.db.read(lambda snap: snap.execute("SELECT count(*) FROM artifacts WHERE content_blob = ?", (sha(before),)).fetchone()[0])

        await until(held)
        assert await held() == 1
