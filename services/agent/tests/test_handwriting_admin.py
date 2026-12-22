"""The local UI's part of handwriting (#17 decision 5 and 14): what a purge says of it, and the PDFs only it holds."""

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id
from test_admin import ORIGIN, hub, log_in

from campuslife_hub import artifacts, handwriting, jobs, mutations
from campuslife_hub.jobs import JobSpec, Pipeline


async def attached(core, sha256):
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
               "attachments": [{"id": new_id(), "blob_sha256": sha256, "role": "file", "cloud_policy": "local_only", "original_filename": "week3.pdf"}]}
    [result] = await mutations.apply(core.db, [{"mutation_id": new_id(), "op": "capture.commit", "capture": capture}], core.hub_device)
    assert result["result"] == "applied"


async def test_the_purge_pages_say_how_many_pages_of_handwriting_go(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        bench, pad = Bench(admin.core.db, admin.core.blobs), await add_device(admin.core.db)
        pdf, bare = await bench.pdf(), await bench.pdf("nobody wrote on")
        for sha256 in (pdf, bare):
            await attached(admin.core, sha256)
        for page in (1, 1, 4):
            await bench.write(pad, new_id(), pdf, page, page=page)

        shown, without = [(await client.get(f"/blobs/{sha256}/purge")).text for sha256 in (pdf, bare)]
        done = await client.post(f"/blobs/{pdf}/purge", headers=ORIGIN)

    assert "필기 2쪽" in shown and "필기" not in without
    assert "3 layers of handwriting" in done.text


async def test_a_pdf_only_handwriting_holds_is_listed_downloaded_and_purged(tmp_path):
    """After a restore from before its Capture no other page names it, and it would stay for good."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        bench, pad = Bench(admin.core.db, admin.core.blobs), await add_device(admin.core.db)
        kept, left = await bench.pdf("in a Capture"), await bench.pdf("left")
        await attached(admin.core, kept)
        await bench.write(pad, new_id(), kept, 1)
        nothing = [(await client.get(path)).text for path in ("/", "/handwriting")]
        for page in (2, 3):
            await bench.write(pad, new_id(), left, 1, page=page)

        captures, listed = (await client.get("/")).text, (await client.get("/handwriting")).text
        download = await client.get(f"/handwriting/{left}/original")
        refused = [(await client.get(f"/handwriting/{sha256}/original")).status_code for sha256 in (kept, "ab" * 32, "x")]
        purged = await client.post(f"/blobs/{left}/purge", headers=ORIGIN)
        after = (await client.get("/handwriting")).text

    assert 'href="/handwriting"' not in nothing[0] and left not in nothing[1]
    assert 'href="/handwriting"' in captures and "PDF 1개" in captures
    assert f'href="/blobs/{left}/purge"' in listed and "필기 2쪽" in listed and kept not in listed
    assert (download.status_code, download.content) == (200, bench.stored[left])
    assert download.headers["content-disposition"].startswith("attachment")
    assert refused == [404] * 3
    assert purged.status_code == 200 and left not in after


async def rendition(bench, office, name):
    """A PDF recorded as what one version of a converter made of office."""
    pdf = await bench.pdf(name)
    job = await bench.db.write(lambda tx: jobs.enqueue(tx, JobSpec("render.fake", f"blob:{office}", (office,), {}), Pipeline(f"fake-{name}")))
    await bench.db.write(lambda tx: artifacts.record(tx, job, "rendition", pdf))
    return pdf


async def test_a_rendition_whose_ink_its_document_does_not_open_is_listed_until_it_does(tmp_path):
    """Both renditions of a document may have ink: after a restore, or when two tablets wrote on one each."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        core = admin.core
        bench, pad = Bench(core.db, core.blobs), await add_device(core.db)
        office = await bench.put(b"PK synthetic deck")
        await attached(core, office)
        old, new = [await rendition(bench, office, name) for name in ("old", "new")]
        layers = {old: new_id(), new: new_id()}
        await bench.write(pad, layers[old], old, 1)
        await bench.write(pad, layers[new], new, page=2)
        one_with_ink = (await client.get("/handwriting")).text
        await bench.write(pad, layers[new], new, 2, base=(), page=2)

        captures, listed = (await client.get("/")).text, (await client.get("/handwriting")).text
        statuses = [(await client.get(f"/handwriting/{sha256}/original")).status_code for sha256 in (old, new)]
        await bench.write(pad, layers[new], new, base=(2,), page=2)
        erased = (await client.get("/handwriting")).text

    assert old not in one_with_ink and new not in one_with_ink
    assert "렌디션 1개" in captures and 'href="/handwriting"' in captures
    assert old in listed and new not in listed and statuses == [200, 404]
    assert old not in erased


async def adopted_and_erased(core, bench, pad, layer, rendition):
    copy = new_id()
    [taken] = await bench.send(pad, adopt(layer, copy))
    assert taken["result"] == (await bench.write(pad, copy, rendition, base=(1,)))["result"] == "applied"


async def given_a_capture(core, bench, pad, layer, rendition):
    await attached(core, rendition)


@pytest.mark.parametrize("then", [adopted_and_erased, given_a_capture])
async def test_a_rendition_with_no_ink_drawn_or_with_a_capture_of_its_own_is_not_hidden(tmp_path, then):
    """An adopted layer keeps its ink but is drawn no more, as its copy is; and a Capture opens the PDF itself."""
    async with hub(tmp_path) as (_, admin):
        core = admin.core
        bench, pad, layer = Bench(core.db, core.blobs), await add_device(core.db), new_id()
        office = await bench.put(b"PK synthetic deck")
        await attached(core, office)
        old, new = [await rendition(bench, office, name) for name in ("old", "new")]
        await bench.write(pad, layer, old, 1)
        await bench.write(pad, new_id(), new, 2, page=2)
        before = await core.db.read(handwriting.hidden_pdfs)
        await then(core, bench, pad, layer, old)
        after = await core.db.read(handwriting.hidden_pdfs)

    assert (before, after) == ({old}, set())


async def test_the_pdf_last_written_on_is_listed_first_with_when_that_was(tmp_path, monkeypatch):
    async with hub(tmp_path) as (_, admin):
        core = admin.core
        bench, pad = Bench(core.db, core.blobs), await add_device(core.db)
        pdfs = {name: await bench.pdf(name) for name in ("first", "second")}
        layers = {name: new_id() for name in pdfs}
        for day, name, ink in ((1, "first", (1,)), (2, "second", (1,)), (3, "first", (1, 2))):
            monkeypatch.setattr(handwriting, "now_instant", lambda: f"2026-03-0{day}T00:00:00.000Z")
            assert (await bench.write(pad, layers[name], pdfs[name], *ink, base=ink[:-1] or None))["result"] == "applied"
        listed = await core.db.read(lambda snap: handwriting.summaries(snap, handwriting.unkept_pdfs(snap)))
    assert [(each.pdf, each.pages, each.last_saved_at[:10]) for each in listed] == [(pdfs["first"], 1, "2026-03-03"), (pdfs["second"], 1, "2026-03-02")]


@pytest.mark.parametrize("path", ["/handwriting", f"/handwriting/{'ab' * 32}/original"])
async def test_the_handwriting_pages_need_a_login(tmp_path, path):
    async with hub(tmp_path) as (client, _):
        assert (await client.get(path)).status_code in (303, 401)
