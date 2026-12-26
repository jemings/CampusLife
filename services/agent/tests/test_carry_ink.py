"""Accepting a carry_ink on the Hub (#17 decision 17, HARNESS "필기 이월"): the ink drawn on one edition of a PDF is
copied to the same pages of another."""

import asyncio
import hashlib
from contextlib import asynccontextmanager
from dataclasses import dataclass

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id, resolve
from test_capture_commit import blob_store
from test_layer_purge import attached, purged
from test_policy import effective

from campuslife_hub import artifacts, backup, fsck, handwriting, jobs, page_matches, purge, store, suggestions
from campuslife_hub.core import open_core
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.store import Entity, EntityRef

__all__ = ["blob_store", "suggestions_made_by_hand"]

APPLIED = {"result": "applied"}
LOST = {"result": "conflict", "applied_fields": [], "conflicted_fields": ["state"]}


@pytest.fixture(autouse=True)
def suggestions_made_by_hand(monkeypatch):
    """The tests here and in the files that import this propose with no supersedes and no real PDF, so the planner, which has
    its own (test_page_matches.py), would take their Suggestions back."""

    async def nothing(db):
        return 0

    monkeypatch.setattr(page_matches, "plan", nothing)


def rejected(reason):
    return {"result": "rejected", "reason": reason}


def copy_of(layer, new):
    """The id of a layer's copy, worked out as the rule says it."""
    digest = bytearray(hashlib.sha256(f"carry_ink {layer} {new}".encode()).digest()[:16])
    digest[6], digest[8] = digest[6] & 0x0F | 0x40, digest[8] & 0x3F | 0x80
    text = digest.hex()
    return "-".join((text[:8], text[8:12], text[12:16], text[16:20], text[20:]))


def accepting(suggestion, **more):
    return {"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"], **more}


@dataclass
class Editions:
    """Two editions of a PDF, a tablet that writes on them, and the user's own device, which decides."""

    bench: Bench
    old: str
    new: str
    pad: str
    user: str

    async def propose(self, evidence=None, inputs=None, pipeline="1"):
        """A carry_ink from old to new, of an Artifact made of inputs, by default both."""
        content = await self.bench.put(f"synthetic page match {pipeline}".encode())
        evidence = [{"v": 1, "kind": "document", "blob": pdf} for pdf in (self.old, self.new)] if evidence is None else evidence

        def write(tx):
            job = jobs.enqueue(tx, JobSpec("page_match", f"blob:{self.new}", inputs or (self.old, self.new), {}), Pipeline(pipeline, "local", "none", "1"))
            made = artifacts.record(tx, job, "page_match", content)
            return suggestions.propose(tx, made["id"], "carry_ink", {"from": self.old, "to": self.new}, evidence)

        return await self.bench.db.write(write)

    async def state(self, suggestion):
        return (await self.bench.db.read(lambda snap: store.get(snap, EntityRef(Entity.SUGGESTION, suggestion["id"]))))["state"]

    async def accept(self, suggestion=None, device=None, **more):
        [result] = await self.bench.send(device or self.user, accepting(suggestion or await self.propose(), **more))
        return result

    async def write(self, *ink, layer=None, base=None, page=1, on=None, pad=None, mutation_id=None):
        layer = layer or new_id()
        assert await self.bench.write(pad or self.pad, layer, on or self.old, *ink, base=base, page=page, mutation_id=mutation_id) == APPLIED
        return layer

    async def conflicted(self, *, page=1):
        """A layer of the tablet's holding ink 1 on old, and a sibling another tablet wrote, holding 2."""
        layer, other, sibling = await self.write(1, page=page), await add_device(self.bench.db), new_id()
        await self.write(2, layer=layer, base=(1,), page=page, pad=other, mutation_id=sibling)
        return layer, sibling, other

    async def on(self, pdf):
        """The layers a client draws on the PDF, by id: the page, the ink, the author and the root it is a sibling of."""
        return {
            each: (row["page_number"], row["ink"], row["author_device_id"], row.get("conflict_of"))
            for each, row in (await self.bench.layers()).items() if row["target_blob_sha256"] == pdf and "adopted_by" not in row
        }


async def editions_on(db, blobs):
    bench = Bench(db, blobs)
    return Editions(bench, await bench.pdf("week3"), await bench.pdf("week3 revised"), await add_device(db), await add_device(db, "android"))


@pytest.fixture
def editions(db, blob_store):
    return asyncio.run(editions_on(db, blob_store))


async def test_every_layer_drawn_on_the_old_edition_is_copied_to_the_same_page_of_the_new_as_its_writers_own(editions):
    one, seven = await editions.write(1, 2), await editions.write(3, page=7)
    suggestion = await editions.propose()

    assert await editions.accept(suggestion) == APPLIED

    assert await editions.state(suggestion) == "accepted"
    assert await editions.on(editions.new) == {
        copy_of(one, editions.new): (1, {1, 2}, editions.pad, None), copy_of(seven, editions.new): (7, {3}, editions.pad, None),
    }
    rows = await editions.bench.layers()
    shared = ("drawing_blob", "strokes_blob", "has_ink")
    for layer in (one, seven):
        assert [rows[copy_of(layer, editions.new)][name] for name in shared] == [rows[layer][name] for name in shared]


async def test_nothing_that_was_there_changes(editions):
    """Not the layers of the old edition, not the ink the new one has, and not a byte of either PDF."""
    await editions.write(1)
    await editions.conflicted(page=2)
    mine = await editions.write(8, on=editions.new)
    adopted = await editions.write(5, page=3)
    await editions.bench.send(editions.user, adopt(adopted, new_id()))
    before = {row["id"]: row for row in await editions.bench.feed()}

    def revisions(snap):
        return set(snap.execute("SELECT * FROM annotation_layer_revisions").fetchall())

    kept = await editions.bench.db.read(revisions)

    assert await editions.accept() == APPLIED

    after = {row["id"]: row for row in await editions.bench.feed()}
    assert {each: after[each] for each in before} == before and mine in before
    assert len(after) == len(before) + 4
    assert kept <= await editions.bench.db.read(revisions)
    for pdf in (editions.old, editions.new):
        assert hashlib.sha256(editions.bench.blobs.path_of(pdf).read_bytes()).hexdigest() == pdf


async def test_siblings_both_go_over_and_the_copy_is_a_sibling_of_the_copy(editions):
    """Whatever the ids sort like: the feed gives a client the root before what names it."""
    pairs = [await editions.conflicted(page=page) for page in range(1, 9)]

    assert await editions.accept() == APPLIED

    new = editions.new
    assert await editions.on(new) == {
        copy: each
        for page, (layer, sibling, other) in enumerate(pairs, 1)
        for copy, each in ((copy_of(layer, new), (page, {1}, editions.pad, None)), (copy_of(sibling, new), (page, {2}, other, copy_of(layer, new))))
    }
    order = [row["id"] for row in await editions.bench.feed()]
    assert all(order.index(copy_of(layer, new)) < order.index(copy_of(sibling, new)) for layer, sibling, _ in pairs)


async def test_the_conflict_that_went_over_is_settled_there_alone(editions):
    layer, sibling, other = await editions.conflicted()
    await editions.accept()
    rows = await editions.bench.layers()
    root, beside = rows[copy_of(layer, editions.new)], rows[copy_of(sibling, editions.new)]

    assert await editions.bench.send(editions.pad, resolve(beside, root, "original")) == [APPLIED]

    assert await editions.on(editions.new) == {root["id"]: (1, {1}, editions.pad, None)}
    assert await editions.on(editions.old) == {layer: (1, {1}, editions.pad, None), sibling: (1, {2}, other, layer)}


async def test_the_device_that_wrote_the_ink_goes_on_in_the_copy_and_another_does_not(editions):
    layer = await editions.write(1)
    await editions.accept()
    copy, sibling = copy_of(layer, editions.new), new_id()

    await editions.write(1, 2, layer=copy, base=(1,), on=editions.new)
    await editions.write(1, 3, layer=copy, base=(1,), on=editions.new, pad=editions.user, mutation_id=sibling)

    assert await editions.on(editions.new) == {copy: (1, {1, 2}, editions.pad, None), sibling: (1, {1, 3}, editions.user, copy)}
    assert await editions.on(editions.old) == {layer: (1, {1}, editions.pad, None)}


async def test_accepting_twice_copies_once(editions):
    await editions.write(1)
    suggestion = await editions.propose()
    first, second = accepting(suggestion), accepting(suggestion)

    assert await editions.bench.send(editions.user, first) == [APPLIED]
    copied = await editions.bench.feed()
    assert await editions.bench.send(editions.pad, second) == [LOST]
    [again] = await editions.bench.send(editions.user, first)

    assert again == {"result": "duplicate", "original": {"mutation_id": first["mutation_id"], **APPLIED}}
    assert await editions.bench.feed() == copied


async def test_a_pair_the_user_decided_is_not_proposed_again(editions):
    await editions.write(1)
    await editions.accept()
    assert await editions.propose(pipeline="2") is None


async def between_erased(editions, layer):
    await editions.write(layer=layer, base=(1,))
    return {}


async def between_written_on(editions, layer):
    await editions.write(1, 2, layer=layer, base=(1,))
    return {copy_of(layer, editions.new): (1, {1, 2}, editions.pad, None)}


async def between_adopted(editions, layer):
    copy = new_id()
    assert await editions.bench.send(editions.user, adopt(layer, copy)) == [APPLIED]
    return {copy_of(copy, editions.new): (1, {1}, editions.user, None)}


async def between_chosen_against(editions, layer):
    other, sibling = await add_device(editions.bench.db), new_id()
    await editions.write(2, layer=layer, base=(1,), pad=other, mutation_id=sibling)
    rows = await editions.bench.layers()
    assert await editions.bench.send(editions.user, resolve(rows[sibling], rows[layer], "sibling")) == [APPLIED]
    return {copy_of(sibling, editions.new): (1, {2}, other, None)}


async def between_purged(editions, layer):
    [strokes, _] = await editions.bench.ink(1)
    await purged(editions.bench, strokes)
    return {}


@pytest.mark.parametrize("change", [between_erased, between_written_on, between_adopted, between_chosen_against, between_purged])
async def test_what_is_drawn_when_the_user_accepts_goes_over_and_not_what_was_when_it_was_shown(editions, change):
    layer, kept = await editions.write(1), await editions.write(9, page=2)
    suggestion = await editions.propose()
    now = await change(editions, layer)

    assert await editions.accept(suggestion) == APPLIED

    assert await editions.on(editions.new) == {copy_of(kept, editions.new): (2, {9}, editions.pad, None), **now}


async def test_erased_layers_are_not_copied_and_do_not_make_a_page_of_handwriting(editions):
    layer = await editions.write(1)
    await editions.write(layer=layer, base=(1,))
    assert await editions.accept() == APPLIED
    assert await editions.on(editions.new) == {}
    assert (await editions.bench.db.read(lambda snap: purge.plan(snap, editions.new))).handwritten_pages == 0


async def test_a_sibling_of_an_erased_root_goes_over_as_a_layer_of_its_own_and_beside_the_roots_copy_once_there_is_one(editions):
    layer, sibling, other = await editions.conflicted()
    await editions.write(layer=layer, base=(1,))
    assert await editions.accept() == APPLIED
    assert await editions.on(editions.new) == {copy_of(sibling, editions.new): (1, {2}, other, None)}

    root, late, third = await editions.write(3, page=2), new_id(), await add_device(editions.bench.db)
    await editions.bench.db.write(lambda tx: handwriting.carry(tx, handwriting.Carry(editions.old, editions.new)))
    await editions.write(4, layer=root, base=(9,), page=2, pad=third, mutation_id=late)
    await editions.write(layer=root, base=(3,), page=2)
    await editions.bench.db.write(lambda tx: handwriting.carry(tx, handwriting.Carry(editions.old, editions.new)))
    assert (await editions.on(editions.new))[copy_of(late, editions.new)] == (2, {4}, third, copy_of(root, editions.new))


async def test_an_error_in_the_middle_of_a_carry_leaves_nothing_of_it_and_the_same_accept_goes_through_later(editions, monkeypatch):
    for page in (1, 2, 3):
        await editions.write(page, page=page)
    suggestion, before = await editions.propose(), await editions.bench.feed()
    written, write = [], handwriting._write_revision

    def failing(tx, layer):
        written.append(layer["id"])
        if len(written) == 3:
            raise RuntimeError("synthetic")
        write(tx, layer)

    accept = accepting(suggestion)
    with monkeypatch.context() as patched, pytest.raises(RuntimeError, match="synthetic"):
        patched.setattr(handwriting, "_write_revision", failing)
        await editions.bench.send(editions.user, accept)

    assert len(written) == 3 and await editions.bench.feed() == before and await editions.state(suggestion) == "open"
    assert await editions.bench.db.read(lambda snap: snap.execute("SELECT count(*) FROM carried_ink").fetchone()) == (0,)
    assert await editions.bench.send(editions.user, accept) == [APPLIED]
    assert len(await editions.on(editions.new)) == 3


async def test_with_nothing_drawn_any_more_the_accept_writes_nothing(editions):
    assert await editions.accept() == APPLIED
    assert await editions.bench.feed() == []


@pytest.mark.parametrize("which", ["old", "new"])
async def test_the_suggestion_goes_with_either_pdf_purged(editions, which):
    await editions.write(1)
    suggestion = await editions.propose()
    await purged(editions.bench, getattr(editions, which))

    assert await editions.accept(suggestion) == rejected("deleted")
    assert await editions.on(editions.new) == {}


@pytest.mark.parametrize("which", ["old", "new"])
async def test_a_suggestion_left_when_a_pdf_was_purged_is_refused_and_stays_open(editions, which):
    """One whose Artifact does not say it was made from the PDF."""
    await editions.write(1)
    gone, stays = (editions.old, editions.new) if which == "old" else (editions.new, editions.old)
    suggestion = await editions.propose(evidence=[{"v": 1, "kind": "document", "blob": stays}], inputs=(stays,))
    await purged(editions.bench, gone)

    assert await editions.accept(suggestion) == rejected("link_target_missing")
    assert (await editions.state(suggestion), await editions.on(editions.new)) == ("open", {})
    with pytest.raises(suggestions.InvalidSuggestion, match="gone for good"):
        await editions.propose(evidence=[{"v": 1, "kind": "document", "blob": stays}], inputs=(stays,), pipeline="2")


async def test_ink_purged_from_the_new_edition_does_not_come_back_though_the_pdf_does(editions):
    layer = await editions.write(1)
    await editions.accept()
    await purged(editions.bench, editions.new)
    await editions.bench.put(editions.bench.stored[editions.new])
    later = await editions.write(5, page=2)

    assert await editions.accept(await editions.propose(pipeline="2")) == APPLIED

    assert await editions.on(editions.new) == {copy_of(later, editions.new): (2, {5}, editions.pad, None)}
    assert layer in await editions.on(editions.old)


async def test_a_sibling_whose_roots_copy_was_purged_goes_over_as_a_layer_of_its_own(editions):
    layer = await editions.write(1)
    await editions.accept()
    await purged(editions.bench, editions.new)
    await editions.bench.put(editions.bench.stored[editions.new])
    sibling, other = new_id(), await add_device(editions.bench.db)
    await editions.write(2, layer=layer, base=(1,), pad=other, mutation_id=sibling)

    assert await editions.accept(await editions.propose(pipeline="2")) == APPLIED

    assert await editions.on(editions.new) == {copy_of(sibling, editions.new): (1, {2}, other, None)}


async def test_the_copies_stay_when_the_old_edition_is_purged(editions):
    layer, sibling, other = await editions.conflicted()
    await editions.accept()

    await purged(editions.bench, editions.old)

    copy = copy_of(layer, editions.new)
    assert await editions.on(editions.new) == {copy: (1, {1}, editions.pad, None), copy_of(sibling, editions.new): (1, {2}, other, copy)}
    for row in (await editions.bench.layers()).values():
        assert await editions.bench.holds(row["strokes_blob"]) and await editions.bench.holds(row["drawing_blob"])


async def test_a_copy_made_before_is_left_as_the_user_has_it_and_a_later_sibling_stands_beside_its_root_now(editions):
    """A second carry of the same pair, as after a restore. Each copy was changed since: written on, adopted, chosen against."""
    written, adopted = await editions.write(1), await editions.write(1, page=2)
    root, lost, _ = await editions.conflicted(page=3)
    await editions.accept()
    new, copy = editions.new, new_id()
    await editions.write(1, 7, layer=copy_of(written, new), base=(1,), on=new)
    rows = await editions.bench.layers()
    await editions.bench.send(editions.user, adopt(copy_of(adopted, new), copy), resolve(rows[copy_of(lost, new)], rows[copy_of(root, new)], "original"))
    before = await editions.bench.feed()
    late, other = new_id(), await add_device(editions.bench.db)
    await editions.write(4, layer=adopted, base=(9,), page=2, pad=other, mutation_id=late)

    await editions.bench.db.write(lambda tx: handwriting.carry(tx, handwriting.Carry(editions.old, new)))

    assert await editions.on(new) == {
        copy_of(written, new): (1, {1, 7}, editions.pad, None), copy: (2, {1}, editions.user, None),
        copy_of(late, new): (2, {4}, other, copy), copy_of(root, new): (3, {1}, editions.pad, None),
    }
    after = await editions.bench.feed()
    assert [row for row in after if row["id"] not in {late, copy_of(late, new)}] == before


async def test_a_layer_on_a_page_the_new_edition_does_not_have_goes_over_as_it_is(editions):
    """The Hub does not count pages here, as in a layer.save: that they are equal is for what proposes to know, and the
    bytes of a Blob do not change after. Neither edition of this bench is a PDF with such a page."""
    layer = await editions.write(1, page=400)
    assert await editions.accept() == APPLIED
    assert await editions.on(editions.new) == {copy_of(layer, editions.new): (400, {1}, editions.pad, None)}


async def test_an_accept_with_edits_is_refused_and_a_pair_of_one_pdf_is_never_proposed(editions):
    await editions.write(1)
    suggestion = await editions.propose()
    assert await editions.accept(suggestion, edits={"title": "synthetic"}) == rejected("schema")
    assert (await editions.state(suggestion), await editions.on(editions.new)) == ("open", {})

    editions.new = editions.old
    with pytest.raises(suggestions.InvalidSuggestion, match="cannot be accepted"):
        await editions.propose(pipeline="2")


@pytest.mark.parametrize("which", ["old", "new"])
async def test_the_ink_takes_the_stricter_policy_of_the_two_editions(tmp_path, which):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        editions = await editions_on(core.db, core.blobs)
        for pdf in (editions.old, editions.new):
            await attached(editions.bench, core.hub_device, pdf, "local_only" if pdf == getattr(editions, which) else "cloud_allowed")
        await editions.write(1)
        payloads = [f"blob:{sha256}" for sha256 in await editions.bench.ink(1)]

        await editions.accept()

        assert [await effective(core, [each]) for each in payloads] == ["local_only"] * 2


@pytest.mark.parametrize("first", ["the save", "the accept"])
async def test_a_hub_restored_from_before_the_accept_makes_the_same_copies_whichever_of_a_save_on_a_copy_and_the_accept_comes_first(tmp_path, first):
    """The tablet wrote on in the copy, and sends that save again; the user's device sends the accept again."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        editions = await editions_on(core.db, core.blobs)
        for pdf in (editions.old, editions.new):
            await attached(editions.bench, core.hub_device, pdf)
        layer, sibling, other = await editions.conflicted()
        suggestion = await editions.propose()
        assert (await backup.back_up(core, tmp_path / "drive")).missing == ()
        accept = accepting(suggestion)
        await editions.bench.send(editions.user, accept)
        copy = copy_of(layer, editions.new)
        await editions.write(1, 7, layer=copy, base=(1,), on=editions.new)
        before = await editions.on(editions.new)
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        editions.bench = Bench(core.db, core.blobs, editions.bench.stored)

        async def save_again():
            await editions.write(1, 7, layer=copy, base=(1,), on=editions.new)

        async def accept_again():
            assert await editions.bench.send(editions.user, accept) == [APPLIED]

        for send in (save_again, accept_again) if first == "the save" else (accept_again, save_again):
            await send()

        assert await editions.on(editions.new) == before == {
            copy: (1, {1, 7}, editions.pad, None), copy_of(sibling, editions.new): (1, {2}, other, copy),
        }
        assert await fsck.check(core) == []


@asynccontextmanager
async def restored_to_the_proposal(tmp_path, drawn):
    """A Hub that drawn wrote on and that proposes the carry, backed up as it is then: gives the editions, what drawn gave and
    the accept. After the block tmp_path/restored is that backup, for the devices to send again to."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        editions = await editions_on(core.db, core.blobs)
        for pdf in (editions.old, editions.new):
            await attached(editions.bench, core.hub_device, pdf)
        layers = await drawn(editions)
        accept = accepting(await editions.propose())
        assert (await backup.back_up(core, tmp_path / "drive")).missing == ()
        yield editions, layers, accept
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])


async def test_after_a_restore_ink_sent_after_the_accept_stays_on_the_old_edition_alone(tmp_path):
    """Why the iPad keeps an accept back until its own ink on the old edition is answered (HARNESS "필기 이월")."""
    async with restored_to_the_proposal(tmp_path, lambda editions: editions.write(1)) as (editions, layer, accept):
        await editions.write(1, 2, layer=layer, base=(1,))
        assert await editions.bench.send(editions.user, accept) == [APPLIED]
        assert await editions.on(editions.new) == {copy_of(layer, editions.new): (1, {1, 2}, editions.pad, None)}

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        editions.bench = Bench(core.db, core.blobs, editions.bench.stored)
        assert await editions.bench.send(editions.user, accept) == [APPLIED]
        await editions.write(1, 2, layer=layer, base=(1,))
        assert await editions.on(editions.new) == {copy_of(layer, editions.new): (1, {1}, editions.pad, None)}
        assert await editions.on(editions.old) == {layer: (1, {1, 2}, editions.pad, None)}


async def test_after_a_restore_an_adopt_on_the_old_edition_sent_before_the_accept_doubles_the_ink(tmp_path):
    """A limit (HARNESS "필기 이월"): the ids are those of other layers. No stroke is lost."""
    async with restored_to_the_proposal(tmp_path, lambda editions: editions.write(1)) as (editions, layer, accept):
        copy = new_id()
        adopts = adopt(layer, copy)
        assert await editions.bench.send(editions.user, accept, adopts) == [APPLIED] * 2
        await editions.write(1, 7, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        editions.bench = Bench(core.db, core.blobs, editions.bench.stored)
        assert await editions.bench.send(editions.user, adopts, accept) == [APPLIED] * 2
        await editions.write(1, 7, layer=copy_of(layer, editions.new), base=(1,), on=editions.new)
        assert await editions.on(editions.new) == {
            copy_of(layer, editions.new): (1, {1, 7}, editions.pad, None), copy_of(copy, editions.new): (1, {1}, editions.user, None),
        }


async def test_after_a_restore_a_choice_on_the_new_edition_sent_before_the_accept_brings_back_what_was_not_chosen(tmp_path):
    """A limit (HARNESS "필기 이월"): the choice names layers the Hub does not hold yet, so it settles nothing. No stroke is lost."""
    async with restored_to_the_proposal(tmp_path, lambda editions: editions.conflicted()) as (editions, (layer, sibling, other), accept):
        root, beside = copy_of(layer, editions.new), copy_of(sibling, editions.new)
        await editions.bench.send(editions.user, accept)
        rows = await editions.bench.layers()
        choice = resolve(rows[beside], rows[root], "sibling")
        assert await editions.bench.send(other, choice) == [APPLIED]
        await editions.write(2, 3, layer=beside, base=(2,), on=editions.new, pad=other)
        assert await editions.on(editions.new) == {beside: (1, {2, 3}, other, None)}

    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        editions.bench = Bench(core.db, core.blobs, editions.bench.stored)
        assert await editions.bench.send(other, choice) == [APPLIED]
        await editions.write(2, 3, layer=beside, base=(2,), on=editions.new, pad=other)
        assert await editions.bench.send(editions.user, accept) == [APPLIED]
        assert await editions.on(editions.new) == {beside: (1, {2, 3}, other, None), root: (1, {1}, editions.pad, None)}
