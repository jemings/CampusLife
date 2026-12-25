"""Where strokes are drawn (#17 decision 16), and what goes by it: the search and its filters, evidence, and a question's citations."""

import json
from contextlib import asynccontextmanager

import pytest
from fake_provider import FakeProvider, imported, set_up
from handwriting_bench import Bench, add_device, adopt, new_id, resolve
from test_admin import ORIGIN, hub, log_in
from test_handwriting_admin import attached, rendition
from test_qa import asked, course, gateway_of, indexed

from campuslife_hub import artifacts, evidence, handwriting, jobs
from campuslife_hub.handwriting import Page
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.providers.sent import of_blobs
from campuslife_hub.search import scope
from campuslife_hub.search.index import Query

SAID = "이진트리필기"


class Desk:
    """A signed-in Hub with a tablet, and what a model is said to have read of its strokes."""

    def __init__(self, client, admin, pad):
        self.client, self.admin, self.core, self.pad = client, admin, admin.core, pad
        self.bench = Bench(admin.core.db, admin.core.blobs)

    async def write(self, pdf, *ink, layer=None, base=None, page=1, pad=None, mutation_id=None):
        """The layer saved and its strokes."""
        layer = layer or new_id()
        result = await self.bench.write(pad or self.pad, layer, pdf, *ink, base=base, page=page, mutation_id=mutation_id)
        assert result == {"result": "applied"}
        return layer, (await self.bench.ink(*ink))[0]

    async def read_as(self, strokes, text=SAID):
        """The ocr Artifact of the strokes, citing every page they are on."""
        places = (await self.core.db.read(lambda snap: handwriting.drawn_at(snap, [strokes])))[strokes]
        body = {"v": 1, "blocks": [{"id": "b0", "block_type": "paragraph", "text": text, "refs": [place.locator for place in places]}]}
        content = await self.bench.put(json.dumps(body, ensure_ascii=False).encode())
        job = await self.core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("ocr.fake", f"blob:{strokes}", (strokes,)), Pipeline("fake-1")))
        await self.core.db.write(lambda tx: artifacts.record(tx, job, "ocr", content))
        await indexed(self.admin)

    async def found(self, words=SAID, **filter):
        page = await self.core.search.query(self.core.db, Query.parse(words, filter=scope.Filter(**filter), limit=20))
        return [hit.source for hit in page.hits]

    async def places(self, strokes):
        places = await self.core.db.read(lambda snap: handwriting.drawn_at(snap, [strokes]))
        assert set(places) <= {strokes}, "asked of these strokes alone"
        return [(place.page, place.layer) for place in places.get(strokes, ())]


@asynccontextmanager
async def desk_on(tmp_path):
    async with hub(tmp_path, gateway_of=gateway_of(FakeProvider(text=f"{SAID}입니다[B:1]."))) as (client, admin):
        await log_in(client)
        yield Desk(client, admin, await add_device(admin.core.db))


async def uploaded(desk, name="week3.pdf"):
    pdf = await desk.bench.pdf(name)
    await attached(desk.core, pdf, name)
    return pdf


async def rendered(desk, version="slides"):
    office = await desk.bench.put(b"PK synthetic deck")
    await attached(desk.core, office, "deck.pptx")
    return await rendition(desk.bench, office, version)


async def test_strokes_are_drawn_where_a_drawn_layer_with_ink_holds_them_now(tmp_path):
    async with desk_on(tmp_path) as desk:
        one, two = await desk.bench.pdf("one"), await desk.bench.pdf("two")
        first, strokes = await desk.write(one, 1, page=3)
        second, _ = await desk.write(two, 1)
        assert await desk.places(strokes) == sorted([(Page(one, 3), first), (Page(two, 1), second)], key=lambda each: each[0].target_blob_sha256)

        copy = new_id()
        await desk.bench.send(desk.pad, adopt(first, copy))
        assert (Page(one, 3), copy) in await desk.places(strokes) and (Page(one, 3), first) not in await desk.places(strokes)

        await desk.write(one, 1, 2, layer=copy, base=(1,), page=3)
        assert await desk.places(strokes) == [(Page(two, 1), second)]
        _, erased = await desk.write(two, layer=second, base=(1,))
        assert await desk.places(strokes) == await desk.places(erased) == []


async def test_a_sibling_is_drawn_until_another_is_chosen_over_it(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf, sibling = await uploaded(desk), new_id()
        layer, _ = await desk.write(pdf, 1)
        _, strokes = await desk.write(pdf, 2, layer=layer, pad=await add_device(desk.core.db), mutation_id=sibling)
        assert await desk.places(strokes) == [(Page(pdf, 1), sibling)]
        rows = await desk.bench.layers()
        await desk.bench.send(desk.pad, resolve(rows[sibling], rows[layer], "original"))
        assert await desk.places(strokes) == []


@pytest.mark.parametrize("on", [uploaded, rendered])
async def test_what_was_read_of_handwriting_is_found_and_leads_to_its_page(tmp_path, on):
    async with desk_on(tmp_path) as desk:
        pdf = await on(desk)
        layer, strokes = await desk.write(pdf, 1, page=4)
        await desk.read_as(strokes)
        assert await desk.found() == [f"blob:{strokes}"]
        shown = (await desk.client.get("/search", params={"q": SAID})).text
        address = f"/handwriting/{pdf}/pages/4?layer={layer}"
        assert "/original" in shown and {uploaded: "week3.pdf", rendered: "deck.pptx"}[on] in shown
        assert "p.4" in shown and "필기 보기" in shown and f'href="{address}"' in shown
        assert (await desk.client.get(address)).status_code == 200


@pytest.mark.parametrize("then", ["erased", "written on", "erased and taken back"])
async def test_only_handwriting_a_page_shows_is_found_before_the_index_hears_of_it(tmp_path, then):
    async with desk_on(tmp_path) as desk:
        pdf = await uploaded(desk)
        layer, strokes = await desk.write(pdf, 1)
        await desk.read_as(strokes)
        await desk.write(pdf, *({"written on": (1, 2)}.get(then, ())), layer=layer, base=(1,))
        assert await desk.found() == []
        if then == "erased and taken back":
            await desk.write(pdf, 1, layer=layer, base=())
            assert await desk.found() == [f"blob:{strokes}"]


async def test_what_was_read_of_handwriting_stands_beside_the_text_of_the_page_under_it(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await uploaded(desk)
        _, strokes = await desk.write(pdf, 1)
        body = {"v": 1, "blocks": [{"id": "b0", "block_type": "page", "text": "스캔쪽글", "refs": [{"v": 1, "kind": "pdf_page", "blob": pdf, "page": 1}]}]}
        content = await desk.bench.put(json.dumps(body, ensure_ascii=False).encode())
        job = await desk.core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("ocr.pdf", f"blob:{pdf}", (pdf,)), Pipeline("ocr-1")))
        await desk.core.db.write(lambda tx: artifacts.record(tx, job, "ocr", content))
        await desk.read_as(strokes)
        assert (await desk.found("스캔쪽글"), await desk.found()) == ([f"blob:{pdf}"], [f"blob:{strokes}"])


@pytest.mark.parametrize("on", ["a PDF", "the rendition of a document"])
async def test_a_filter_goes_by_the_document_the_handwriting_is_on(tmp_path, on):
    async with desk_on(tmp_path) as desk:
        mine, other = await course(desk.admin, "자료구조"), await course(desk.admin, "운영체제")
        document = (await imported(desk.core, tmp_path, b"%PDF synthetic or a deck", None, links=[f"item:{mine}"])).removeprefix("blob:")
        pdf = document if on == "a PDF" else await rendition(desk.bench, document, "slides")
        _, strokes = await desk.write(pdf, 1)
        await desk.read_as(strokes)
        assert await desk.found(course=mine) == await desk.found(kind="file") == [f"blob:{strokes}"]
        assert await desk.found(course=other) == []


async def test_evidence_shows_the_layer_that_draws_the_strokes_now_and_what_was_read_of_them(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await rendered(desk)
        layer, strokes = await desk.write(pdf, 1, page=2)
        await desk.read_as(strokes)
        cited = {"v": 1, "kind": "annotation", "blob": pdf, "page": 2, "layer": layer, "strokes": strokes}
        copy = new_id()

        async def shown():
            quotes = await evidence.quotes(desk.core, [cited])
            return await desk.core.db.read(lambda snap: evidence.html(snap, [cited], quotes))

        assert f"/handwriting/{pdf}/pages/2?layer={layer}" in await shown()
        await desk.bench.send(desk.pad, adopt(layer, copy))
        adopted = await shown()
        await desk.write(pdf, 1, 2, layer=copy, base=(1,), page=2)
        changed = await shown()

        assert f"/handwriting/{pdf}/pages/2?layer={copy}" in adopted and "고쳐 쓴" not in adopted
        assert f'href="/handwriting/{pdf}/pages/2"' in changed and "고쳐 쓴" in changed
        assert all("deck.pptx" in each and SAID in each for each in (adopted, changed))


async def test_handwriting_a_purge_took_is_no_place(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await uploaded(desk)
        layer, strokes = await desk.write(pdf, 1)
        await desk.read_as(strokes)
        cited = {"v": 1, "kind": "annotation", "blob": pdf, "page": 1, "layer": layer, "strokes": strokes}
        assert (await desk.client.post(f"/blobs/{pdf}/purge", headers=ORIGIN)).status_code == 200
        placed = await desk.core.db.read(lambda snap: evidence.place(snap, cited))
        assert isinstance(placed, evidence.Unplaceable) and await desk.found() == []
        assert await evidence.quotes(desk.core, [cited]) == {}


async def test_an_answer_cites_the_page_the_handwriting_is_on_now(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.core.db.write(set_up)
        office = (await imported(desk.core, tmp_path, b"PK synthetic deck", "cloud_allowed")).removeprefix("blob:")
        pdf = await rendition(desk.bench, office, "slides")
        layer, strokes = await desk.write(pdf, 1, page=7)
        await desk.read_as(strokes)
        copy = new_id()
        await desk.bench.send(desk.pad, adopt(layer, copy))
        answer = (await asked(desk.client, "필기에 무엇이 있나?", words=SAID)).text
        assert f"/handwriting/{pdf}/pages/7?layer={copy}" in answer and layer not in answer
        assert "p.7" in answer and "필기 보기" in answer and ".txt</a>" in answer


async def test_a_question_that_sends_what_was_read_of_handwriting_is_no_send_of_the_page_under_it(tmp_path):
    async with desk_on(tmp_path) as desk:
        await desk.core.db.write(set_up)
        office = (await imported(desk.core, tmp_path, b"PK synthetic deck", "cloud_allowed")).removeprefix("blob:")
        pdf = await rendition(desk.bench, office, "slides")
        _, strokes = await desk.write(pdf, 1)
        await desk.read_as(strokes)
        await asked(desk.client, "필기에 무엇이 있나?", words=SAID)
        assert set(await desk.core.db.read(lambda snap: of_blobs(snap, [strokes, pdf, office]))) == {strokes}


async def test_strokes_erased_on_a_page_and_drawn_on_another_are_not_drawn_on_the_first(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await uploaded(desk)
        layer, strokes = await desk.write(pdf, 1, page=1)
        await desk.write(pdf, 1, page=2)
        await desk.write(pdf, layer=layer, base=(1,), page=1)
        cited = {"v": 1, "kind": "annotation", "blob": pdf, "page": 1, "layer": layer, "strokes": strokes}
        assert await desk.core.db.read(lambda snap: evidence.place(snap, cited)) == evidence.Handwriting(pdf, 1, None)


async def test_the_layer_cited_opens_when_two_on_its_page_hold_the_same_strokes(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await uploaded(desk)
        layers = [(await desk.write(pdf, 1, pad=pad))[0] for pad in (desk.pad, await add_device(desk.core.db))]
        strokes = (await desk.bench.ink(1))[0]
        for layer in layers:
            cited = {"v": 1, "kind": "annotation", "blob": pdf, "page": 1, "layer": layer, "strokes": strokes}
            assert await desk.core.db.read(lambda snap: evidence.place(snap, cited)) == evidence.Handwriting(pdf, 1, layer)


async def test_a_block_on_two_pages_names_each_once(tmp_path):
    async with desk_on(tmp_path) as desk:
        pdf = await uploaded(desk)
        _, strokes = await desk.write(pdf, 1, page=1)
        await desk.write(pdf, 1, page=2)
        stored = [place.locator for place in (await desk.core.db.read(lambda snap: handwriting.drawn_at(snap, [strokes])))[strokes]]
        assert len(stored) == 2 and await desk.core.db.read(lambda snap: handwriting.refs_now(snap, stored)) == stored
