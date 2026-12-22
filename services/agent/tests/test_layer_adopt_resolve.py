"""layer.adopt and layer.resolve on the Hub (#17 decisions 13 and 14, HARNESS "레이어 op의 적용 규칙")."""

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id, resolve, save
from test_capture_commit import blob_store

__all__ = ["blob_store"]

APPLIED = {"result": "applied"}


def rejected(reason):
    return {"result": "rejected", "reason": reason}


@pytest.fixture
def bench(db, blob_store):
    return Bench(db, blob_store)


def shown(rows):
    """Each layer's ink and what it points at."""
    return {name: (row["ink"], row.get("conflict_of"), row.get("adopted_by")) for name, row in rows.items()}


async def written(bench, *ink, page=1):
    """A layer of a tablet of its own on a PDF: the tablet, the PDF and the layer."""
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, *ink, page=page)
    return pad, pdf, layer


async def conflicted(bench):
    """A layer holding ink 1 and a sibling another tablet wrote holding 2, on page 1."""
    pad, pdf, layer = await written(bench, 1)
    other, sibling = await add_device(bench.db), new_id()
    await bench.write(other, layer, pdf, 2, base=(1,), mutation_id=sibling)
    return pad, other, pdf, layer, sibling


async def test_adopting_a_layer_copies_it_as_the_callers_own_and_leaves_the_original_undrawn(bench):
    _, pdf, layer = await written(bench, 1, 2, page=4)
    new, copy = await add_device(bench.db), new_id()

    assert await bench.send(new, adopt(layer, copy)) == [APPLIED]

    rows = await bench.layers()
    assert shown(rows) == {layer: ({1, 2}, None, copy), copy: ({1, 2}, None, None)}
    kept = ("target_blob_sha256", "page_number", "drawing_blob", "strokes_blob", "has_ink")
    assert [rows[copy][name] for name in kept] == [rows[layer][name] for name in kept]
    assert rows[copy]["author_device_id"] == new
    assert await bench.write(new, copy, pdf, 1, 2, 3, base=(1, 2), page=4) == APPLIED
    assert shown(await bench.layers())[copy] == ({1, 2, 3}, None, None)


async def test_a_late_save_to_an_adopted_layer_is_kept_beside_the_copy(bench):
    pad, pdf, layer = await written(bench, 1)
    copy, late = new_id(), new_id()
    await bench.send(await add_device(bench.db), adopt(layer, copy))

    assert await bench.write(pad, layer, pdf, 1, 5, base=(1,), mutation_id=late) == APPLIED

    assert shown(await bench.layers()) == {layer: ({1}, None, copy), copy: ({1}, None, None), late: ({1, 5}, copy, None)}


async def test_adopting_a_root_moves_its_siblings_to_the_copy(bench):
    _, _, _, layer, sibling = await conflicted(bench)
    copy = new_id()
    await bench.send(await add_device(bench.db), adopt(layer, copy))
    assert shown(await bench.layers()) == {layer: ({1}, None, copy), copy: ({1}, None, None), sibling: ({2}, copy, None)}


async def test_adopting_a_sibling_gives_the_copy_its_conflict(bench):
    _, _, _, layer, sibling = await conflicted(bench)
    copy = new_id()
    await bench.send(await add_device(bench.db), adopt(sibling, copy))
    assert shown(await bench.layers()) == {layer: ({1}, None, None), sibling: ({2}, None, copy), copy: ({2}, layer, None)}


async def test_adopting_a_layer_twice_keeps_the_second_copy_beside_the_first(bench):
    _, _, layer = await written(bench, 1)
    first, second = new_id(), new_id()
    for copy in (first, second):
        assert await bench.send(await add_device(bench.db), adopt(layer, copy)) == [APPLIED]
    assert shown(await bench.layers()) == {layer: ({1}, None, first), first: ({1}, None, None), second: ({1}, first, None)}


async def test_adopting_a_layer_that_lost_copies_its_last_strokes_beside_the_one_that_stayed(bench):
    pad, other, pdf, layer, sibling = await conflicted(bench)
    await bench.write(other, sibling, pdf, 2, 3, base=(2,))
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[sibling], rows[layer], "original"))
    new, copy = await add_device(bench.db), new_id()

    assert await bench.send(new, adopt(sibling, copy)) == [APPLIED]

    after = await bench.layers()
    assert shown(after) == {layer: ({1}, None, None), copy: ({2, 3}, layer, None)}
    assert (after[copy]["author_device_id"], after[copy]["has_ink"], after[copy]["drawing_blob"]) == (new, True, rows[sibling]["drawing_blob"])


async def test_a_copy_of_a_layer_that_lost_with_nothing_on_it_holds_no_ink(bench):
    """has_ink keeps a client on the rendition the layer is on (HARNESS "material vector")."""
    pad, other, pdf, layer, sibling = await conflicted(bench)
    await bench.write(other, sibling, pdf, base=(2,))
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[sibling], rows[layer], "original"))
    copy = new_id()
    assert await bench.send(await add_device(bench.db), adopt(sibling, copy)) == [APPLIED]
    after = await bench.layers()
    assert (after[copy]["ink"], after[copy]["has_ink"]) == (set(), False)


async def test_a_copy_that_lost_before_anything_was_written_on_it_can_be_adopted_too(bench):
    _, _, _, layer, sibling = await conflicted(bench)
    copy, again = new_id(), new_id()
    user = await add_device(bench.db)
    await bench.send(user, adopt(sibling, copy))
    rows = await bench.layers()
    await bench.send(user, resolve(rows[copy], rows[layer], "original"))
    assert await bench.send(user, adopt(copy, again)) == [APPLIED]
    assert shown(await bench.layers())[again] == ({2}, layer, None)


async def test_a_layer_the_hub_never_held_cannot_be_adopted_and_no_copy_is_made(bench):
    """After a restore: the app then sends the copy as a layer.save, which rule 1 makes."""
    pad, pdf, layer = await written(bench, 1)
    copy = new_id()
    assert await bench.send(pad, adopt(new_id(), copy)) == [rejected("link_target_missing")]
    assert set(await bench.layers()) == {layer}
    assert await bench.write(pad, copy, pdf, 8) == APPLIED


@pytest.mark.parametrize("state", ["drawn", "adopted", "lost"])
async def test_a_copy_cannot_take_an_id_that_was_a_layer_whatever_the_source_is(bench, state):
    pad, _, _, layer, sibling = await conflicted(bench)
    rows = await bench.layers()
    if state == "adopted":
        await bench.send(pad, adopt(sibling, new_id()))
    if state == "lost":
        await bench.send(pad, resolve(rows[sibling], rows[layer], "original"))
    before = await bench.feed()
    for source in (layer, sibling, new_id()):
        assert await bench.send(pad, adopt(source, sibling)) == [rejected("id_reuse")]
    assert await bench.feed() == before


@pytest.mark.parametrize("keep", ["both", "sibling", "original"])
async def test_a_resolve_leaves_what_the_user_kept_without_a_conflict(bench, keep):
    pad, _, _, layer, sibling = await conflicted(bench)
    rows = await bench.layers()

    assert await bench.send(pad, resolve(rows[sibling], rows[layer], keep)) == [APPLIED]

    both = {layer: ({1}, None, None), sibling: ({2}, None, None)}
    stays = {"both": both, "sibling": {sibling: both[sibling]}, "original": {layer: both[layer]}}[keep]
    assert shown(await bench.layers()) == stays
    assert await bench.gone() == set(both) - set(stays)


@pytest.mark.parametrize("keep", ["sibling", "original"])
async def test_the_other_siblings_go_to_the_layer_that_stayed(bench, keep):
    """The conflict the user has not answered is still there to answer."""
    pad, other, pdf, layer, sibling = await conflicted(bench)
    third = new_id()
    await bench.write(await add_device(bench.db), layer, pdf, 3, base=(1,), mutation_id=third)
    rows = await bench.layers()

    await bench.send(pad, resolve(rows[sibling], rows[layer], keep))

    assert shown(await bench.layers())[third] == ({3}, sibling if keep == "sibling" else layer, None)


async def test_a_late_save_to_a_layer_that_lost_is_kept_beside_the_one_that_stayed_however_long_ago_that_was(bench):
    """The root of a tombstone: the Hub follows what each layer lost to, through later answers and adopts."""
    pad, other, pdf, layer, sibling = await conflicted(bench)
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[sibling], rows[layer], "sibling"))
    copy, late = new_id(), new_id()
    await bench.send(other, adopt(sibling, copy))
    third = new_id()
    await bench.write(pad, copy, pdf, 4, base=(2,), mutation_id=third)
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[third], rows[copy], "sibling"))

    assert await bench.write(pad, layer, pdf, 1, 6, base=(1,), mutation_id=late) == APPLIED

    assert shown(await bench.layers()) == {sibling: ({2}, None, copy), third: ({4}, None, None), late: ({1, 6}, third, None)}


@pytest.mark.parametrize("changed", ["the sibling's strokes", "the original's strokes", "another original", "never held"])
async def test_a_resolve_of_what_is_no_longer_so_changes_nothing(bench, changed):
    """An answer given offline comes late: handwriting the user did not see is not dropped by it."""
    pad, other, pdf, layer, sibling = await conflicted(bench)
    seen = await bench.layers()
    answers = [resolve(seen[sibling], seen[layer], keep) for keep in ("both", "sibling", "original")]
    if changed == "the sibling's strokes":
        await bench.write(other, sibling, pdf, 2, 9, base=(2,))
    if changed == "the original's strokes":
        await bench.write(pad, layer, pdf, 1, 9, base=(1,))
    if changed == "another original":
        await bench.send(pad, adopt(layer, new_id()))
    if changed == "never held":
        for answer in answers:
            answer["sibling_id"] = new_id()
    before = await bench.feed()

    assert await bench.send(pad, *answers) == [APPLIED] * 3

    assert await bench.feed() == before


async def test_a_resolve_of_two_layers_that_are_no_conflict_changes_nothing(bench):
    pad, _, _, layer, sibling = await conflicted(bench)
    rows = await bench.layers()
    turned = resolve(rows[layer], rows[sibling], "original")
    await bench.send(pad, resolve(rows[sibling], rows[layer], "both"))
    before = await bench.feed()
    assert await bench.send(pad, turned, resolve(rows[sibling], rows[layer], "original")) == [APPLIED] * 2
    assert await bench.feed() == before


async def test_a_save_that_names_the_page_of_an_undrawn_layer_wrongly_is_refused(bench):
    pad, other, pdf, layer, sibling = await conflicted(bench)
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[sibling], rows[layer], "original"))
    await bench.send(other, adopt(layer, new_id()))
    strokes, drawing = await bench.ink(1)
    elsewhere = await bench.pdf("other")
    before = await bench.feed()
    for undrawn in (sibling, layer):
        assert await bench.send(pad, save(undrawn, pdf, strokes, drawing, page=2)) == [rejected("id_reuse")]
        assert await bench.send(pad, save(undrawn, elsewhere, strokes, drawing)) == [rejected("id_reuse")]
    assert await bench.feed() == before
