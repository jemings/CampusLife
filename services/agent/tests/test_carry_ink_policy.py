"""The policy of handwriting on a PDF it was carried to (#17 decision 17): that of the PDF it came from holds it too."""

from contextlib import asynccontextmanager

import pytest
from handwriting_bench import Bench, new_id
from test_admin import hub, log_in
from test_carry_ink import APPLIED, Editions, copy_of, editions_on, rejected
from test_carry_ink_admin import desk, words
from test_ink_ocr import desk_on, forms
from test_layer_purge import attached, purged
from test_policy import effective

from campuslife_hub import backup, handwriting, policy, purge
from campuslife_hub.core import open_core
from campuslife_hub.mutations import apply


@asynccontextmanager
async def hub_with(tmp_path, old, new):
    """A Hub with two editions of these policies."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        editions = await editions_on(core.db, core.blobs)
        await attached(editions.bench, core.hub_device, editions.old, old)
        await attached(editions.bench, core.hub_device, editions.new, new)
        yield core, editions


async def another(core, editions, name, of):
    """One more PDF of this policy, after those of editions: carried to from editions.new."""
    pdf = await editions.bench.pdf(name)
    await attached(editions.bench, core.hub_device, pdf, of)
    return Editions(editions.bench, editions.new, pdf, editions.pad, editions.user)


async def of_ink(core, editions, *ink):
    """The policy of the strokes that hold ink, which that of their drawing equals."""
    strokes, drawing = await editions.bench.ink(*ink)
    found = await effective(core, [f"blob:{strokes}"])
    assert await effective(core, [f"blob:{drawing}"]) == found
    return found


async def set_policy(core, pdf, to):
    [(attachment, now)] = await core.db.read(lambda snap: snap.execute(
        "SELECT id, json_extract(data, '$.cloud_policy') FROM attachments WHERE blob_sha256 = ?", (pdf,)).fetchall())
    mutation = {"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": attachment, "set": {"cloud_policy": {"from": now, "to": to}}}
    assert (await apply(core.db, [mutation], core.hub_device))[0]["result"] == "applied"


async def carries(core):
    return await core.db.read(lambda snap: snap.execute("SELECT source, target, kept_policy FROM carried_ink ORDER BY source, target").fetchall())


async def planned(core, pdf):
    return await core.db.read(lambda snap: purge.plan(snap, pdf))


@pytest.mark.parametrize(("old", "new", "held"), [
    ("local_only", "cloud_allowed", "local_only"), ("blocked", "local_only", "blocked"), ("cloud_allowed", "local_only", "local_only"),
    ("cloud_allowed", "cloud_allowed", "cloud_allowed"),
])
async def test_what_is_written_on_the_new_edition_after_a_carry_takes_the_stricter_policy_of_the_two(tmp_path, old, new, held):
    async with hub_with(tmp_path, old, new) as (core, editions):
        layer = await editions.write(1)
        await editions.accept()
        await editions.write(1, 2, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)
        await editions.write(3, page=9, on=editions.new)

        assert [await of_ink(core, editions, *ink) for ink in ((1,), (1, 2), (3,))] == [held] * 3
        for pdf, own in ((editions.old, old), (editions.new, new)):
            assert await effective(core, [f"blob:{pdf}"]) == own


async def test_a_send_of_it_counts_for_its_strokes_alone(tmp_path):
    async with hub_with(tmp_path, "cloud_allowed", "cloud_allowed") as (core, editions):
        layer = await editions.write(1)
        await editions.accept()
        await editions.write(1, 2, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)
        [strokes, _] = await editions.bench.ink(1, 2)
        assert (await core.db.read(lambda snap: policy.traced(snap, [f"blob:{strokes}"]))).went == {strokes}


async def test_a_carry_changes_the_policy_of_no_handwriting_but_that_on_its_new_edition(tmp_path):
    """The old edition's own, one's of a PDF beside them, and all of them before any carry."""
    async with hub_with(tmp_path, "cloud_allowed", "local_only") as (core, editions):
        beside = await another(core, editions, "beside", "cloud_allowed")
        await editions.write(1)
        await editions.write(2, on=beside.new)
        await editions.write(3, on=editions.new)
        inputs = [f"blob:{sha}" for ink in (1, 2, 3) for sha in await editions.bench.ink(ink)]
        before = [await core.db.read(lambda snap, each=each: policy.traced(snap, [each])) for each in inputs]
        assert [each.policy for each in before] == ["cloud_allowed"] * 4 + ["local_only"] * 2
        await editions.write(4, page=2)

        await editions.accept()

        assert await of_ink(core, editions, 4) == "local_only"
        assert [await core.db.read(lambda snap, each=each: policy.traced(snap, [each])) for each in inputs[2:4]] == before[2:4]
        assert await of_ink(core, editions, 3) == before[4].policy
        await editions.write(5, page=3)
        assert await of_ink(core, editions, 5) == "cloud_allowed"


async def test_a_policy_made_stricter_on_the_old_edition_later_holds_and_made_looser_again_lets_go(tmp_path):
    async with hub_with(tmp_path, "cloud_allowed", "cloud_allowed") as (core, editions):
        layer = await editions.write(1)
        await editions.accept()
        await editions.write(1, 2, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)
        found = []
        for to in ("blocked", "local_only", "cloud_allowed"):
            await set_policy(core, editions.old, to)
            found.append(await of_ink(core, editions, 1, 2))
        assert found == ["blocked", "local_only", "cloud_allowed"]


@pytest.mark.parametrize("old", ["blocked", "local_only", "cloud_allowed"])
async def test_a_purge_of_the_old_edition_leaves_its_policy_on_what_was_carried(tmp_path, old):
    async with hub_with(tmp_path, old, "cloud_allowed") as (core, editions):
        layer = await editions.write(1)
        await editions.accept()
        await purged(editions.bench, editions.old)
        await editions.write(1, 2, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)

        assert [await of_ink(core, editions, 1), await of_ink(core, editions, 1, 2)] == [old] * 2
        assert await carries(core) == [(editions.old, editions.new, old)]


@pytest.mark.parametrize(("before", "after"), [("local_only", "cloud_allowed"), ("cloud_allowed", "local_only")])
async def test_an_old_edition_that_comes_back_holds_by_the_stricter_of_what_it_was_and_is(tmp_path, before, after):
    async with hub_with(tmp_path, before, "cloud_allowed") as (core, editions):
        await editions.write(1)
        await editions.accept()
        await purged(editions.bench, editions.old)
        await editions.bench.put(editions.bench.stored[editions.old])
        assert await of_ink(core, editions, 1) == before
        await attached(editions.bench, core.hub_device, editions.old, after)
        assert await of_ink(core, editions, 1) == "local_only"
        await purged(editions.bench, editions.old)
        assert await of_ink(core, editions, 1) == "local_only"


@pytest.mark.parametrize("purge_the", ["", "middle", "first", "middle first", "first middle"])
async def test_a_chain_of_carries_is_followed_to_its_start(tmp_path, purge_the):
    """week 3, revised, and revised again: what is written on the last is held by the first."""
    async with hub_with(tmp_path, "local_only", "cloud_allowed") as (core, editions):
        last = await another(core, editions, "week3 last", "cloud_allowed")
        layer = await editions.write(1)
        await editions.accept()
        await last.accept()
        await last.write(1, 2, layer=copy_of(copy_of(layer, editions.new), last.new), base=(1,), on=last.new)
        for each in purge_the.split():
            await purged(editions.bench, {"first": editions.old, "middle": editions.new}[each])

        assert [await of_ink(core, last, 1), await of_ink(core, last, 1, 2)] == ["local_only"] * 2


async def test_two_editions_carried_to_each_other_hold_each_other_and_the_trace_ends(tmp_path):
    async with hub_with(tmp_path, "local_only", "cloud_allowed") as (core, editions):
        back = Editions(editions.bench, editions.new, editions.old, editions.pad, editions.user)
        await editions.write(1)
        await editions.accept()
        await back.accept()
        await editions.write(2, page=2, on=editions.new)
        assert await of_ink(core, editions, 2) == "local_only"
        await set_policy(core, editions.old, "cloud_allowed")
        assert await of_ink(core, editions, 2) == "cloud_allowed"
        await set_policy(core, editions.new, "blocked")
        await editions.write(3, page=3)
        assert await of_ink(core, editions, 3) == "blocked"


async def test_a_purge_of_the_new_edition_ends_it(tmp_path):
    async with hub_with(tmp_path, "local_only", "cloud_allowed") as (core, editions):
        await editions.write(1)
        await editions.accept()
        await purged(editions.bench, editions.new)
        assert await carries(core) == []
        await editions.bench.put(editions.bench.stored[editions.new])
        await attached(editions.bench, core.hub_device, editions.new, "cloud_allowed")
        await editions.write(5, on=editions.new)
        assert await of_ink(core, editions, 5) == "cloud_allowed"


async def test_a_carry_that_copied_nothing_again_holds_all_the_same_and_one_of_no_ink_holds_nothing(tmp_path):
    """The copies the user purged with the new edition do not come back; what is written there next is held even so."""
    async with hub_with(tmp_path, "local_only", "cloud_allowed") as (core, editions):
        layer = await editions.write(1)
        await editions.accept()
        await purged(editions.bench, editions.new)
        await editions.bench.put(editions.bench.stored[editions.new])
        await attached(editions.bench, core.hub_device, editions.new, "cloud_allowed")
        await editions.accept(await editions.propose(pipeline="2"))
        assert await editions.on(editions.new) == {}
        assert (await planned(core, editions.old)).carried_policy is None, "the purge page would speak of copies that are not there"
        await editions.write(5, on=editions.new)
        assert await of_ink(core, editions, 5) == "local_only"
        assert (await planned(core, editions.old)).carried_policy == "local_only"

        bare = await another(core, editions, "bare", "cloud_allowed")
        await editions.write(layer=layer, base=(1,))
        assert await Editions(editions.bench, editions.old, bare.new, editions.pad, editions.user).accept() == APPLIED
        assert await carries(core) == [(editions.old, editions.new, None)]


async def test_a_refused_accept_ties_nothing(tmp_path):
    async with hub_with(tmp_path, "local_only", "cloud_allowed") as (core, editions):
        await editions.write(1)
        suggestion = await editions.propose()
        assert await editions.accept(suggestion, edits={"title": "synthetic"}) == rejected("schema")
        assert await carries(core) == []


async def test_an_old_edition_with_nothing_left_that_says_how_private_it_is_blocks(tmp_path):
    """Its handwriting alone named it, and that was purged by its strokes."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        editions = await editions_on(core.db, core.blobs)
        await attached(editions.bench, core.hub_device, editions.new, "cloud_allowed")
        layer = await editions.write(1)
        await editions.accept()
        await editions.write(2, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)
        await core.db.write(lambda tx: handwriting.destroy(tx, [layer]))
        assert await of_ink(core, editions, 2) == "blocked"


async def test_a_backup_and_a_restore_keep_what_holds_the_ink(tmp_path):
    async with hub_with(tmp_path, "local_only", "cloud_allowed") as (core, editions):
        last = await another(core, editions, "week3 last", "cloud_allowed")
        await editions.write(1)
        await editions.accept()
        await last.accept()
        await purged(editions.bench, editions.old)
        held = await carries(core)
        assert held == sorted([(editions.old, editions.new, "local_only"), (editions.new, last.new, None)])
        assert (await backup.back_up(core, tmp_path / "drive")).missing == ()
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        last.bench = Bench(core.db, core.blobs, editions.bench.stored)
        await last.write(7, on=last.new)
        assert await carries(core) == held and await of_ink(core, last, 7) == "local_only"


async def test_ink_of_a_local_only_edition_is_not_offered_to_a_provider_however_the_copy_is_written_on(tmp_path):
    async with desk_on(tmp_path) as on:
        old, new = await on.pdf("one", "local_only"), await on.pdf("two")
        layer, _ = await on.write(old, 1)
        editions = Editions(on.bench, old, new, on.pad, on.pad)
        await editions.accept()
        await on.write(new, 1, 2, layer=copy_of(layer, new), base=(1,))

        held = await on.page()
        await purged(on.bench, old)
        kept = await on.page()

        said = "이월된 필기는 옛 판의 정책도 따릅니다"
        for page, pages in ((held, 2), (kept, 1)):
            assert forms(page) == [] and f"읽지 않는 필기 {pages}쪽" in page.text and said in page.text
        assert on.sent == []


async def test_the_handwriting_page_speaks_of_an_old_edition_only_where_there_is_one(tmp_path):
    async with desk_on(tmp_path) as on:
        await on.write(await on.pdf("one", "local_only"), 1)
        page = await on.page()
    assert "읽지 않는 필기 1쪽" in page.text and "옛 판" not in page.text


async def test_the_purge_page_of_the_old_edition_says_that_the_copies_stay_and_what_holds_them(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        await editions.write(1)
        before = words(await client.get(f"/blobs/{editions.old}/purge"))
        await editions.accept()
        old, new = [words(await client.get(f"/blobs/{pdf}/purge")) for pdf in (editions.old, editions.new)]
        await purged(editions.bench, editions.new)
        alone = words(await client.get(f"/blobs/{editions.old}/purge"))

    said = "이 파일에서 다른 판으로 복사한 필기는 남고, 지울 때의 정책(local_only)을 계속 따릅니다"
    assert said in old and "나중에 느슨하게 할 수 없습니다" in old
    assert all("복사한 필기는 남고" not in each for each in (before, new, alone))


async def test_a_pdf_with_carried_ink_is_let_go_itself_as_before(tmp_path):
    """held_stricter answers for the file, which no handwriting holds."""
    async with hub_with(tmp_path, "local_only", "local_only") as (core, editions):
        await editions.write(1)
        await editions.accept()
        await set_policy(core, editions.new, "cloud_allowed")
        assert await effective(core, [f"blob:{editions.new}"]) == "cloud_allowed"
        assert await of_ink(core, editions, 1) == "local_only"
