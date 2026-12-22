"""The local UI's pages of PDFs with the handwriting on them (#17 decision 3): whose layers, conflicts, and what is kept."""

import html
import json
import re
from contextlib import asynccontextmanager

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id, resolve, save
from pdf_files import IMAGE, Page, pdf_bytes
from sync_client import syncing
from test_admin import ORIGIN, hub, log_in
from test_handwriting_admin import attached, rendition
from test_overlay_drawing import picture

from campuslife_hub import overlays, page_views
from campuslife_hub.extract import page_view
from campuslife_hub.extract.limits import Limits
from campuslife_hub.page_views import NoPicture
from campuslife_hub.pipelines import build_registry

BOX = {"w": 200, "h": 100, "rotation": 0}
RED, BLUE = "#ff0000ff", "#0000ffff"
TOP, BOTTOM = 0.25, 0.75


def line(color, y):
    return {"ink": "pen", "color": color, "width": 20, "points": [{"x": 0.2, "y": y}, {"x": 0.8, "y": y}]}


class Desk:
    """The local UI, and tablets that write lines on a PDF of three pages."""

    def __init__(self, client, admin):
        self.client, self.admin, self.bench = client, admin, Bench(admin.core.db, admin.core.blobs)

    async def pdf(self, pages=3):
        sha256 = await self.bench.put(pdf_bytes([Page(text="가"), IMAGE, Page(text="다")][:pages]))
        await attached(self.admin.core, sha256)
        return sha256

    async def write(self, device, layer, pdf, *lines, base=None, number=1, mutation_id=None, plan=True):
        strokes = await self.bench.put(json.dumps({"v": 1, "page_box": BOX, "strokes": list(lines)}).encode())
        drawing = await self.bench.put(b"synthetic drawing " + strokes.encode())
        [result] = await self.bench.send(device, save(layer, pdf, strokes, drawing, base, page=number, mutation_id=mutation_id))
        assert result == {"result": "applied"}
        if plan:
            await self.draw()
        return strokes

    async def draw(self):
        await overlays.plan(self.admin.core.db)
        await self.admin.runner.run_due()

    async def look(self, address):
        """The page's text, and the color of its image a quarter and three quarters down, None without an image."""
        shown = await self.client.get(address)
        source = re.search(r'<img class="page" src="([^"]+)"', shown.text)
        if source is None:
            return shown.text, None
        image = await self.client.get(html.unescape(source[1]))
        assert (image.status_code, image.headers["content-type"], image.headers["cache-control"]) == (200, "image/png", "no-store")
        width, height, at = picture(image.content)
        return shown.text, tuple({(255, 0, 0): "red", (0, 0, 255): "blue"}.get(at(width / 2, height * y), "none") for y in (TOP, BOTTOM))


@asynccontextmanager
async def at_the_desk(tmp_path):
    async with hub(tmp_path, registry=build_registry(())) as (client, admin):
        await log_in(client)
        yield Desk(client, admin)


async def named_device(desk, name):
    device = await add_device(desk.admin.core.db)
    await desk.admin.core.db.write(lambda tx: tx.execute("UPDATE devices SET device_name = ? WHERE id = ?", (name, device)))
    return device


def address(pdf, number=1, layer=None):
    return f"/handwriting/{pdf}/pages/{number}" + (f"?layer={layer}" if layer else "")


async def test_the_captures_page_leads_to_a_page_with_the_ink_on_it(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        pdf, pad = await desk.pdf(), await named_device(desk, "내 <iPad>")
        await desk.write(pad, new_id(), pdf, line(RED, TOP), number=2)
        await desk.write(pad, new_id(), pdf, line(RED, TOP), number=3)
        assert f'<a href="{address(pdf, 2)}">필기 2쪽</a>' in (await desk.client.get("/")).text

        text, colors = await desk.look(address(pdf, 2))
        assert colors == ("red", "none")
        assert 'alt="Page 2 of week3.pdf with the handwriting of 내 &lt;iPad&gt;"' in text and "<iPad>" not in text
        assert "Page 2 of 3" in text and 'role="navigation" aria-label="Pages"' in text
        assert f'rel="prev" href="{address(pdf, 1)}"' in text and f'rel="next" href="{address(pdf, 3)}"' in text
        assert '<strong aria-current="page">2</strong>' in text and f'href="{address(pdf, 3)}" aria-label="Page 3, with handwriting"' in text
        assert "warning" not in text

        without, colors = await desk.look(address(pdf, 1))
        assert colors == ("none", "none") and "No handwriting on this page" in without and 'rel="prev"' not in without
        assert 'rel="next"' not in (await desk.look(address(pdf, 3)))[0]


async def test_siblings_are_both_drawn_the_page_says_so_and_each_is_shown_alone(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        pdf, pad, other = await desk.pdf(), await named_device(desk, "first"), await named_device(desk, "second")
        layer, sibling = new_id(), new_id()
        await desk.write(pad, layer, pdf, line(RED, TOP))
        await desk.write(other, layer, pdf, line(BLUE, BOTTOM), mutation_id=sibling)

        text, colors = await desk.look(address(pdf))
        assert colors == ("red", "blue") and "필기 충돌 1개" in text and "in conflict with the handwriting of first" in text
        assert f'href="{address(pdf, layer=layer)}" aria-label="Show only the handwriting of first saved' in text
        assert (await desk.look(address(pdf, layer=layer)))[1] == ("red", "none")
        alone, colors = await desk.look(address(pdf, layer=sibling))
        assert colors == ("none", "blue") and "Only one of them is drawn here" in alone and f'href="{address(pdf)}"' in alone

        rows = await desk.bench.db.read(lambda snap: {row["id"]: row for row in (json.loads(d) for (d,) in snap.execute("SELECT data FROM annotation_layers"))})
        await desk.bench.send(pad, resolve(rows[sibling], rows[layer], "sibling"))
        settled, colors = await desk.look(address(pdf))
        assert colors == ("none", "blue") and "필기 충돌" not in settled
        assert (await desk.client.get(address(pdf, layer=layer))).status_code == 404


async def test_layers_of_two_devices_are_drawn_in_the_order_of_their_ids_and_an_adopted_one_is_not(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        pdf, pad, other = await desk.pdf(), await named_device(desk, "old"), await named_device(desk, "new")
        low, high = sorted((new_id(), new_id()))
        ink = await desk.write(pad, high, pdf, line(BLUE, TOP))
        await desk.write(other, low, pdf, line(RED, TOP), line(RED, BOTTOM))
        text, colors = await desk.look(address(pdf))
        assert colors == ("blue", "red") and "필기 충돌" not in text

        copy = new_id()
        await desk.bench.send(other, adopt(high, copy))
        await desk.write(other, copy, pdf, base=ink)
        erased, colors = await desk.look(address(pdf))
        assert colors == ("red", "red") and "old" not in erased and "everything on it was erased" in erased


async def test_ink_yet_to_be_drawn_and_ink_that_cannot_be_is_said(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf, pad = await desk.pdf(), await named_device(desk, "pad")
        await desk.write(pad, new_id(), pdf, line(RED, TOP), plan=False)
        waiting, colors = await desk.look(address(pdf))
        assert colors == ("none", "none") and "has yet to draw it" in waiting and "no handwriting drawn" in waiting

        monkeypatch.setattr(overlays.overlay, "LIMITS", Limits(rendition_max_bytes=100))
        await desk.draw()
        failed, colors = await desk.look(address(pdf))
        assert colors == ("none", "none") and "could not draw it" in failed and "takes more than 100 bytes" in failed


async def test_a_document_leads_to_the_rendition_its_ink_is_on(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        office = await desk.bench.put(b"PK synthetic deck")
        await attached(desk.admin.core, office)
        made = await rendition(desk.bench, office, "slides")
        assert "필기" not in (await desk.client.get("/")).text
        await desk.write(await named_device(desk, "pad"), new_id(), made, line(RED, TOP))
        assert f'href="{address(made)}">필기 1쪽' in (await desk.client.get("/")).text
        text, colors = await desk.look(address(made))
        newer = await rendition(desk.bench, office, "slides again")
        captures = (await desk.client.get("/")).text
        assert f'href="{address(made)}">필기 1쪽' in captures and newer not in captures
        assert "Handwriting on week3.pdf, page 1" in text and colors is None and "The page could not be drawn" in text


async def test_the_captures_page_counts_the_pages_with_ink_that_is_drawn(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        pdf, pad, layer, copy = await desk.pdf(), await named_device(desk, "pad"), new_id(), new_id()
        ink = await desk.write(pad, layer, pdf, line(RED, TOP))
        await desk.write(pad, new_id(), pdf, line(RED, TOP), number=3)
        both = (await desk.client.get("/")).text
        await desk.bench.send(pad, adopt(layer, copy))
        await desk.write(pad, copy, pdf, base=ink)
        assert "필기 2쪽" in both
        assert f'href="{address(pdf, 3)}">필기 1쪽' in (await desk.client.get("/")).text


async def test_what_was_not_written_on_or_is_no_page_is_not_shown(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        pdf, bare = await desk.pdf(), await desk.pdf(pages=2)
        await desk.write(await named_device(desk, "pad"), new_id(), pdf, line(RED, TOP))
        for path in (address(bare), address("ab" * 32), address(pdf, layer=new_id()), address("x"), address(bare) + "/image", address(pdf, 9) + "/image"):
            assert (await desk.client.get(path)).status_code == 404, path
        assert [(await desk.client.get(address(pdf, number))).status_code for number in (0, -1, 2**63)] == [422] * 3
        past = (await desk.client.get(address(pdf, 9))).text
        assert "could not be drawn" in past and "has 3 pages" in past and 'rel="next"' not in past


async def test_a_picture_is_drawn_once_and_a_purge_drops_it(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf, pad, layer = await desk.pdf(), await named_device(desk, "pad"), new_id()
        strokes = await desk.write(pad, layer, pdf, line(RED, TOP))
        views, runs = desk.admin.core.page_views, []
        drawing = page_views.run_once

        async def counted(request, *rest):
            runs.append(request["params"]["page"])
            return await drawing(request, *rest)

        monkeypatch.setattr(page_views, "run_once", counted)
        for _ in range(2):
            assert (await desk.look(address(pdf)))[1] == ("red", "none")
        assert runs == [1]
        await desk.write(pad, layer, pdf, line(BLUE, TOP), base=strokes)
        assert (await desk.look(address(pdf)))[1] == ("blue", "none") and runs == [1, 1]
        assert views._kept and not list(desk.admin.core.layout.work.glob("page-view-*"))

        await desk.client.post(f"/blobs/{pdf}/purge", headers=ORIGIN)
        assert not views._kept and (await desk.client.get(address(pdf))).status_code == 404


async def test_a_picture_asked_for_before_a_purge_is_not_kept(tmp_path):
    async with at_the_desk(tmp_path) as desk:
        pdf = await desk.pdf()
        views = desk.admin.core.page_views
        asked = views.forgotten
        views.forget()
        assert not isinstance(await views.picture(pdf, 1, [], forgotten=asked), NoPicture)
        assert not views._kept
        await views.picture(pdf, 1, [], forgotten=views.forgotten)
        assert views._kept


async def test_the_pictures_kept_are_bounded_and_the_one_not_looked_at_longest_goes_first(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf = await desk.pdf()
        views = desk.admin.core.page_views
        sizes = [len((await views.picture(pdf, number, [], forgotten=0)).png) for number in (1, 2, 3)]
        views.forget()
        monkeypatch.setattr(page_views, "KEPT_BYTES", sum(sizes) - 1)
        for number in (1, 2, 1, 3):
            await views.picture(pdf, number, [], forgotten=1)
        assert [key[1] for key in views._kept] == [1, 3]


async def test_a_page_that_takes_too_long_or_a_child_that_dies_is_said_and_leaves_nothing(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(await named_device(desk, "pad"), new_id(), pdf, line(RED, TOP))
        monkeypatch.setattr(page_view, "LIMITS", Limits(timeout_s=0.01))
        text, colors = await desk.look(address(pdf))
        assert colors is None and "the child ran past 0.01s" in text
        assert not list(desk.admin.core.layout.work.glob("page-view-*")) and not desk.admin.core.page_views._kept


async def test_the_sync_listener_has_no_page_of_handwriting(tmp_path):
    async with syncing(tmp_path) as (core, client, phone, _):
        bench = Bench(core.db, core.blobs)
        pdf = await bench.pdf()
        await bench.write(phone, new_id(), pdf, 1)
        answers = [await client.get(path) for path in ("/handwriting", address(pdf), address(pdf) + "/image")]
    assert [(answer.status_code, answer.json()["code"]) for answer in answers] == [(404, "not_found")] * 3


async def test_pages_of_handwriting_ask_for_a_session(tmp_path):
    async with hub(tmp_path) as (client, _):
        assert [(await client.get(path)).status_code for path in (address("ab" * 32), address("ab" * 32) + "/image")] == [(await client.get("/handwriting")).status_code] * 2
