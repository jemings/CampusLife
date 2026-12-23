"""The local UI's pages of PDFs with the handwriting on them (#17 decision 3): whose layers, conflicts, and what is kept."""

import asyncio
import html
import json
import re
from contextlib import asynccontextmanager

import pytest
from blob_files import lose_file
from handwriting_bench import Bench, add_device, adopt, new_id, resolve, save
from pdf_files import IMAGE, Page, pdf_bytes
from sync_client import syncing
from test_admin import ORIGIN, hub, log_in
from test_handwriting_admin import attached, rendition
from test_overlay_drawing import picture

from campuslife_hub import admin as admin_module
from campuslife_hub import jobs, overlays, page_views
from campuslife_hub.extract import framework, page_view
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.running import ChildCrashed
from campuslife_hub.item_form import in_display_zone
from campuslife_hub.jobs import JobState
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


async def pressed(desk, text, button):
    """Send the form of the one button so named; the page it leads to."""
    [(action, fields)] = [(action, fields) for action, fields, label in re.findall(r'<form method="post" action="([^"]+)">(.*?)<button>([^<]+)</button></form>', text) if label == button]
    sent = await desk.client.post(html.unescape(action), data=dict(re.findall(r'name="([^"]+)" value="([^"]*)"', fields)), headers=ORIGIN)
    assert sent.status_code == 303
    return sent.headers["location"]


async def overlay_jobs(desk):
    return [job for job in await desk.admin.core.db.read(lambda snap: jobs.latest(snap, 1000)) if job.job_type == "overlay"]


@pytest.mark.parametrize("ended", ["failed", "cancelled", "lost"])
async def test_an_overlay_there_is_not_is_asked_for_again_beside_its_layer(tmp_path, monkeypatch, ended):
    async with at_the_desk(tmp_path) as desk:
        pdf, first, second = await desk.pdf(), await named_device(desk, "first"), await named_device(desk, "second")
        layer, limits = new_id(), overlays.overlay.LIMITS
        await desk.write(second, new_id(), pdf, line(BLUE, BOTTOM))
        whole, _ = await desk.look(address(pdf))
        strokes = await desk.write(first, layer, pdf, line(RED, TOP), plan=False)
        await overlays.plan(desk.admin.core.db)
        [job] = [job for job in await overlay_jobs(desk) if job.inputs == (strokes,)]
        if ended == "cancelled":
            await desk.admin.runner.cancel(job.id)
        elif ended == "failed":
            monkeypatch.setattr(overlays.overlay, "LIMITS", Limits(timeout_s=0.01))
        await desk.admin.runner.run_due()
        monkeypatch.setattr(overlays.overlay, "LIMITS", limits)
        if ended == "lost":
            found = await desk.admin.core.db.read(lambda snap: overlays.of_strokes(snap, [strokes]))
            lose_file(desk.admin.core.blobs, found[strokes].pdf)

        text, colors = await desk.look(address(pdf))
        [row] = [row for row in re.findall(r"<li>.*?</li>", text) if "first" in row]
        said = {"failed": "could not draw it: the child ran past", "cancelled": "could not draw it: cancelled", "lost": "the file of its drawing is missing"}[ended]
        assert colors == ("none", "blue") and said in row and "다시 그리기" in row and "with the handwriting of second" in text
        assert "다시 그리기" not in whole

        woken = []
        monkeypatch.setattr(desk.admin.runner, "wake", lambda: woken.append(True))
        assert await pressed(desk, text, "다시 그리기") == address(pdf) and woken
        waiting, _ = await desk.look(address(pdf))
        assert "has yet to draw it" in waiting and "다시 그리기" not in waiting
        await desk.client.post(f"/handwriting/{pdf}/pages/1/layers/{layer}/again", headers=ORIGIN)
        assert sum(job.state is JobState.PENDING for job in await overlay_jobs(desk)) == 1
        await desk.admin.runner.run_due()
        assert (await desk.look(address(pdf)))[1] == ("red", "blue")
        count = len(await overlay_jobs(desk))
        await desk.client.post(f"/handwriting/{pdf}/pages/1/layers/{layer}/again", headers=ORIGIN)
        assert len(await overlay_jobs(desk)) == count
        for path in (address(pdf) + f"/layers/{new_id()}/again", address(pdf, 2) + f"/layers/{layer}/again", address("ab" * 32) + "/again"):
            assert (await desk.client.post(path, headers=ORIGIN)).status_code == 404


async def test_ink_whose_drawing_waits_to_be_tried_again_says_why_and_when_and_is_tried_at_once_when_asked(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf, layer, runner, run_child = await desk.pdf(), new_id(), desk.admin.runner, framework.run_child

        async def no_space(*_):
            raise OSError(28, "No space left on device")

        monkeypatch.setattr(framework, "run_child", no_space)
        await desk.write(await named_device(desk, "pad"), layer, pdf, line(RED, TOP))
        [waiting] = await overlay_jobs(desk)
        text, colors = await desk.look(address(pdf))
        [row] = re.findall(r"<li>.*?</li>", text)
        said = f"the Hub could not draw it: OSError: [Errno 28] No space left on device; it tries again at {in_display_zone(waiting.next_attempt_at)}</span>"
        assert (waiting.state, colors) == (JobState.RETRY_WAIT, ("none", "none")) and said in row and "yet to draw" not in row

        monkeypatch.setattr(framework, "run_child", run_child)
        assert await runner.run_due() == 0
        assert await pressed(desk, text, "다시 그리기") == address(pdf)
        assert await runner.run_due() == 1
        [drawn] = await overlay_jobs(desk)
        assert (drawn.id, drawn.state, drawn.attempts) == (waiting.id, JobState.SUCCEEDED, 2) and (await desk.look(address(pdf)))[1] == ("red", "none")


@pytest.mark.parametrize("ended", ["lost", "failed", "waits"])
async def test_ink_whose_strokes_are_gone_too_is_not_asked_for_again(tmp_path, monkeypatch, ended):
    """There is nothing to draw it from."""
    async with at_the_desk(tmp_path) as desk:
        pdf, layer, core = await desk.pdf(), new_id(), desk.admin.core

        async def no_space(*_):
            raise OSError(28, "No space left on device")

        if ended == "failed":
            monkeypatch.setattr(overlays.overlay, "LIMITS", Limits(rendition_max_bytes=100))
        elif ended == "waits":
            monkeypatch.setattr(framework, "run_child", no_space)
        strokes = await desk.write(await named_device(desk, "pad"), layer, pdf, line(RED, TOP))
        found = await core.db.read(lambda snap: overlays.of_strokes(snap, [strokes]))
        if ended == "lost":
            lose_file(core.blobs, found[strokes].pdf)
        before = await overlay_jobs(desk)
        whole, _ = await desk.look(address(pdf))
        lose_file(core.blobs, strokes)
        text, colors = await desk.look(address(pdf))
        sent = await desk.client.post(f"{address(pdf)}/layers/{layer}/again", headers=ORIGIN)

        assert "다시 그리기" in whole and "다시 그리기" not in text and "the file of the strokes is missing too" in text and colors == ("none", "none")
        assert sent.status_code == 303 and await overlay_jobs(desk) == before


async def test_overlay_jobs_that_need_nothing_from_the_user_are_no_rows_of_jobs(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        monkeypatch.setattr(admin_module, "PAGE_ROWS", 3)
        pdf, pad, limits = await desk.pdf(), await named_device(desk, "pad"), overlays.overlay.LIMITS
        monkeypatch.setattr(overlays.overlay, "LIMITS", Limits(rendition_max_bytes=100))
        await desk.write(pad, new_id(), pdf, line(RED, TOP))
        monkeypatch.setattr(overlays.overlay, "LIMITS", limits)
        for number in range(4):
            await desk.write(pad, new_id(), pdf, line(RED, 0.1 * number), number=2, plan=number < 3)
        await overlays.plan(desk.admin.core.db)
        text = (await desk.client.get("/jobs")).text
        states = sorted(job.state for job in await overlay_jobs(desk))
        types = re.findall(r"<tr><td>([^<]+)</td><td>([^<]+)</td>", text)
        await desk.client.post(f"/blobs/{pdf}/purge", headers=ORIGIN)
        purged = (await desk.client.get("/jobs")).text
    assert "<td>overlay</td>" not in purged and states == ["failed", "pending", "succeeded", "succeeded", "succeeded"]
    assert [each for each in types if each[0] == "overlay"] == [("overlay", "failed")] and len(types) == 3 and text.count("/retry") == 1
    assert "A job that draws handwriting is listed only when it failed. The page the ink is on, under" in text and "shows the rest" not in text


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


async def test_a_purge_after_the_layers_of_a_page_were_read_keeps_no_picture_of_it(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(await named_device(desk, "pad"), new_id(), pdf, line(RED, TOP))
        views, db = desk.admin.core.page_views, desk.admin.core.db
        read = db.read

        async def then_purged(fn):
            found = await read(fn)
            views.forget()
            return found

        monkeypatch.setattr(db, "read", then_purged)
        assert '<img class="page"' in (await desk.client.get(address(pdf))).text
        assert not views._kept


class Slow:
    """page_views.run_once, held at a gate; how many children ran at once."""

    def __init__(self, monkeypatch):
        self.gate, self.runs, self.now, self.most = asyncio.Event(), 0, 0, 0
        self._run = page_views.run_once
        monkeypatch.setattr(page_views, "run_once", self)

    async def __call__(self, *asked):
        self.runs, self.now = self.runs + 1, self.now + 1
        self.most = max(self.most, self.now)
        try:
            await self.gate.wait()
            return await self._run(*asked)
        finally:
            self.now -= 1


async def test_a_kept_picture_waits_for_no_child_and_one_child_runs_at_a_time(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf, views = await desk.pdf(), desk.admin.core.page_views
        kept = await views.picture(pdf, 1, [], forgotten=0)
        slow = Slow(monkeypatch)
        others = [asyncio.create_task(views.picture(pdf, number, [], forgotten=0)) for number in (2, 3, 2)]
        while not slow.runs:
            await asyncio.sleep(0.01)
        assert await asyncio.wait_for(views.picture(pdf, 1, [], forgotten=0), 5) is kept
        slow.gate.set()
        two, _, again = await asyncio.gather(*others)
        assert (slow.most, slow.runs) == (1, 2) and again is two


@pytest.mark.parametrize(("limits", "said"), [(Limits(timeout_s=0.01), "the child ran past 0.01s"), (Limits(rendition_max_bytes=10), "its picture is too large")])
async def test_a_page_that_breaks_a_limit_is_tried_again_when_asked_or_after_a_purge(tmp_path, monkeypatch, limits, said):
    async with at_the_desk(tmp_path) as desk:
        pdf, layer, other = await desk.pdf(), new_id(), new_id()
        await desk.write(await named_device(desk, "first"), layer, pdf, line(RED, TOP))
        await desk.write(await named_device(desk, "second"), layer, pdf, line(BLUE, BOTTOM), mutation_id=other)
        slow, usual = Slow(monkeypatch), page_view.LIMITS
        slow.gate.set()
        monkeypatch.setattr(page_view, "LIMITS", limits)
        for path in (address(pdf), address(pdf, layer=other)):
            for _ in range(2):
                text, colors = await desk.look(path)
                assert colors is None and said in text
        assert slow.runs == 2

        monkeypatch.setattr(page_view, "LIMITS", usual)
        assert (await desk.look(address(pdf)))[1] is None
        assert await pressed(desk, text, "다시 그리기") == address(pdf, layer=other)
        assert (await desk.look(address(pdf, layer=other)))[1] == ("none", "blue") and slow.runs == 3
        assert (await desk.look(address(pdf)))[1] is None
        assert "다시 그리기" not in (await desk.look(address(pdf, layer=other)))[0]
        desk.admin.core.page_views.forget()
        assert (await desk.look(address(pdf)))[1] == ("red", "blue")


async def test_a_page_whose_child_died_or_whose_file_is_gone_is_tried_again_at_the_next_look(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(await named_device(desk, "pad"), new_id(), pdf, line(RED, TOP))
        drawing = page_views.run_once

        async def dies(*_):
            raise ChildCrashed("the child exited 9 without a result")

        monkeypatch.setattr(page_views, "run_once", dies)
        text, colors = await desk.look(address(pdf))
        assert colors is None and "exited 9" in text and "다시 그리기" not in text
        monkeypatch.setattr(page_views, "run_once", drawing)
        assert (await desk.look(address(pdf)))[1] == ("red", "none")
        desk.admin.core.page_views.forget()
        lose_file(desk.admin.core.blobs, pdf)
        gone, colors = await desk.look(address(pdf))
        assert colors is None and "missing from the Blob store" in gone and not desk.admin.core.page_views._kept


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


async def test_a_page_that_takes_too_long_is_said_and_leaves_no_file(tmp_path, monkeypatch):
    async with at_the_desk(tmp_path) as desk:
        pdf = await desk.pdf()
        await desk.write(await named_device(desk, "pad"), new_id(), pdf, line(RED, TOP))
        monkeypatch.setattr(page_view, "LIMITS", Limits(timeout_s=0.01))
        text, colors = await desk.look(address(pdf))
        assert colors is None and "the child ran past 0.01s" in text
        assert not list(desk.admin.core.layout.work.glob("page-view-*"))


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
