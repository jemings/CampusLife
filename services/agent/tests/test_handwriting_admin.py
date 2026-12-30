"""The local UI's part of handwriting (#17 decision 5 and 14): what a purge says of it, the list of the PDFs with it, and the
ones only it holds."""

import html
import re
from urllib.parse import unquote

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id
from test_admin import ORIGIN, hub, log_in

from campuslife_hub import admin as admin_module
from campuslife_hub import artifacts, handwriting, jobs, mutations, page_views
from campuslife_hub.jobs import JobSpec, Pipeline


async def attached(core, sha256, name="week3.pdf"):
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
               "attachments": [{"id": new_id(), "blob_sha256": sha256, "role": "file", "cloud_policy": "local_only", **({"original_filename": name} if name else {})}]}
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


LOOK_AFTER = ("Handwriting without a Capture", "Handwriting its document does not open")


def parts(text):
    """The groups to look after, and the list of every PDF with handwriting."""
    groups, _, every = text.split("<main>")[1].partition("<h2>Every PDF with handwriting</h2>")
    return groups.removeprefix("<h1>Handwriting</h1>"), every


def rows(every):
    """The PDF, name, pages and state of each row."""
    found = re.findall(r'<tr><td><a href="/handwriting/(\w+)/pages/(\d+)">([^<]*)</a></td><td>필기 (\d+)쪽</td><td>[^<]*</td><td>([^<]*)</td></tr>', every)
    return [(pdf, html.unescape(name), (int(first), int(pages)), said) for pdf, first, name, pages, said in found]


def older(every):
    link = re.search(r'<a rel="next" href="([^"]+)">', every)
    return link and html.unescape(link[1])


async def saved_on(monkeypatch, bench, pad, day, pdf, *ink, layer=None, **more):
    monkeypatch.setattr(handwriting, "now_instant", lambda: f"2026-03-{day:02}T00:00:00.000Z")
    assert (await bench.write(pad, layer or new_id(), pdf, *ink, **more))["result"] == "applied"


async def test_handwriting_is_reached_from_every_page_however_many_captures_came_after(tmp_path, monkeypatch):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        bench, pad = Bench(admin.core.db, admin.core.blobs), await add_device(admin.core.db)
        none = (await client.get("/handwriting")).text
        pdf, note = await bench.pdf(), await bench.put(b"a later note")
        await attached(admin.core, pdf, "강의 <1>.pdf")
        await saved_on(monkeypatch, bench, pad, 2, pdf, 1, page=3)
        await saved_on(monkeypatch, bench, pad, 2, pdf, 1, page=7)
        monkeypatch.setattr(admin_module, "PAGE_ROWS", 1)
        await attached(admin.core, note)
        captures, listed, jobs_page = [(await client.get(path)).text for path in ("/", "/handwriting", "/jobs")]

    assert "No PDF has handwriting yet" in none and older(none) is None
    assert pdf not in captures and all('<a href="/handwriting">Handwriting</a>' in each.split("</nav>")[0] for each in (captures, listed, jobs_page))
    assert rows(parts(listed)[1]) == [(pdf, "강의 <1>.pdf", (3, 2), "")] and older(listed) is None


async def test_every_pdf_with_handwriting_is_listed_once_the_last_saved_first_with_a_link_to_the_rest(tmp_path, monkeypatch):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        core = admin.core
        bench, pad = Bench(core.db, core.blobs), await add_device(core.db)
        named = {name: await bench.pdf(name) for name in ("a", "b", "c", "d", "e", "erased")}
        for name, pdf in named.items():
            if name != "e":
                await attached(core, pdf, None if name == "d" else f"{name}.pdf")
        for day, name in ((1, "e"), (2, "d"), (3, "b"), (3, "c"), (4, "a")):
            await saved_on(monkeypatch, bench, pad, day, named[name], 1)
        await saved_on(monkeypatch, bench, pad, 5, named["erased"], 1, layer=(layer := new_id()))
        await adopted_and_erased(core, bench, pad, layer, named["erased"])
        monkeypatch.setattr(admin_module, "PAGE_ROWS", 2)
        tied = sorted((named["b"], named["c"]), reverse=True)

        at, pages, groups = "/handwriting", [], []
        while at:
            text = (await client.get(at)).text
            group, every = parts(text)
            pages.append(rows(every))
            groups.append(group)
            at = older(every)
            if len(pages) == 1:
                await saved_on(monkeypatch, bench, pad, 9, named["a"], 2)
                await client.post(f"/blobs/{tied[0]}/purge", headers=ORIGIN)
        again = rows(parts((await client.get("/handwriting")).text)[1])
        broken = [(await client.get(path)).status_code for path in ("/handwriting?saved=x", "/handwriting?pdf=x", "/handwriting?saved=x&pdf=x")]

    assert [[pdf for pdf, *_ in page] for page in pages] == [[named["a"], tied[0]], [tied[1], named["d"]], [named["e"]]]
    names = {pdf: (name, said) for page in pages for pdf, name, _, said in page}
    assert names[named["d"]] == ("파일 2026-03-02 09.30.00", "") and names[named["c"]] == ("c.pdf", "") and names[named["e"]][1] == "No Capture"
    assert LOOK_AFTER[0] in groups[0] and groups[1:] == ["", ""]
    assert again[0][0] == named["a"] and broken == [200] * 3


async def test_a_pdf_whose_layer_is_saved_again_goes_to_the_top_of_the_list(tmp_path, monkeypatch):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        bench, pad, layer = Bench(admin.core.db, admin.core.blobs), await add_device(admin.core.db), new_id()
        first, second = await bench.pdf("first"), await bench.pdf("second")
        for pdf in (first, second):
            await attached(admin.core, pdf)
        await saved_on(monkeypatch, bench, pad, 1, first, 1, layer=layer)
        await saved_on(monkeypatch, bench, pad, 2, second, 1)
        before = rows(parts((await client.get("/handwriting")).text)[1])
        await saved_on(monkeypatch, bench, pad, 3, first, 1, 2, layer=layer, base=(1,))
        listed = rows(parts((await client.get("/handwriting")).text)[1])
    assert [[pdf for pdf, *_ in each] for each in (before, listed)] == [[second, first], [first, second]]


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

    assert "필기만 남은" not in nothing[0] and left not in nothing[1] and LOOK_AFTER[0] not in nothing[1]
    assert '<a href="/handwriting">보기</a>' in captures and "PDF 1개" in captures
    looked_after, every = parts(listed)
    assert f'href="/blobs/{left}/purge"' in looked_after and "필기 2쪽" in looked_after and kept not in looked_after
    assert {pdf: said for pdf, _, _, said in rows(every)} == {kept: "", left: "No Capture"}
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

    assert [parts(text)[0] for text in (one_with_ink, erased)] == ["", ""]
    assert "렌디션 1개" in captures and '<a href="/handwriting">보기</a>' in captures
    looked_after, every = parts(listed)
    assert old in looked_after and new not in looked_after and statuses == [200, 404]
    assert {pdf: (name, said) for pdf, name, _, said in rows(every)} == {old: ("week3.pdf", "Its document opens a newer PDF"), new: ("week3.pdf", "")}


@pytest.mark.parametrize(("name", "shown", "saved"), [
    ("3주차 <정렬>.pptx", "3주차 <정렬>.pptx", "3주차 <정렬>.pptx.pdf"),
    ("week3.PDF", "week3.PDF", "week3.PDF"),
    (None, "파일 2026-03-02 09.30.00", "파일 2026-03-02 09.30.00.pdf"),
])
async def test_a_rendition_to_look_after_is_shown_and_saved_under_its_documents_name_and_as_the_pdf_it_is(tmp_path, name, shown, saved):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        core = admin.core
        bench, pad = Bench(core.db, core.blobs), await add_device(core.db)
        office = await bench.put(b"PK synthetic deck")
        await attached(core, office, name)
        old, new = [await rendition(bench, office, each) for each in ("old", "new")]
        for pdf in (old, new):
            await bench.write(pad, new_id(), pdf, 1)

        looked_after, every = parts((await client.get("/handwriting")).text)
        download = await client.get(f"/handwriting/{old}/original")

    [(listed, called)] = re.findall(r'<a href="/handwriting/(\w+)/original">([^<]*)</a>', looked_after)
    assert (listed, html.unescape(called)) == (old, shown) and {each for _, each, *_ in rows(every)} == {shown}
    said = re.fullmatch(r"attachment; filename(?:\*=utf-8''(.+)|=\"(.+)\")", download.headers["content-disposition"])
    assert unquote(said[1] or said[2]) == saved and download.content == bench.stored[old]


async def test_a_pdf_goes_by_its_own_file_name_before_the_name_of_the_document_it_renders(tmp_path):
    async with hub(tmp_path) as (_, admin):
        core = admin.core
        bench = Bench(core.db, core.blobs)
        office = await bench.put(b"PK synthetic deck")
        await attached(core, office, "deck.pptx")
        made = await rendition(bench, office, "slides")
        names = []
        for name in (None, "exported.pdf", "exported again.pdf"):
            await attached(core, made, name)
            names.append((await core.db.read(lambda snap: page_views.names_of(snap, [made])))[made])
    assert names == ["deck.pptx", "exported.pdf", "exported.pdf"]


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
