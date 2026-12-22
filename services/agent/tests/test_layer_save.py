"""layer.save on the Hub (#17 decision 14, HARNESS "레이어 op의 적용 규칙"): the order of its answers, one test a row of the
table, and what the rules' model leaves out."""

import asyncio
import hashlib

import pytest
from blob_files import lose_file
from handwriting_bench import Bench, add_device, drawn, new_id, save
from test_capture_commit import blob_store

from campuslife_hub import mutations

__all__ = ["blob_store"]

APPLIED = {"result": "applied"}


def rejected(reason):
    return {"result": "rejected", "reason": reason}


@pytest.fixture
def bench(db, blob_store):
    return Bench(db, blob_store)


async def test_a_first_save_makes_the_layer_its_id_names_as_the_device_that_sent_it(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    strokes, drawing = await bench.ink(1, 2)

    assert await bench.send(pad, save(layer, pdf, strokes, drawing, page=3)) == [APPLIED]

    [row] = await bench.feed()
    assert row["data"] == {
        "id": layer, "target_blob_sha256": pdf, "page_number": 3, "author_device_id": pad, "drawing_blob": drawing, "strokes_blob": strokes,
        "has_ink": True, "rev": row["rev"],
    }


async def test_a_save_over_the_strokes_it_saw_changes_the_layer(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)

    assert await bench.write(pad, layer, pdf, 1, 2, base=(1,)) == APPLIED

    [(held, row)] = (await bench.layers()).items()
    assert (held, row["ink"]) == (layer, {1, 2})


async def test_a_layer_whose_strokes_were_all_erased_says_it_has_no_ink(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, layer, pdf, base=(1,))
    assert (await bench.layers())[layer]["has_ink"] is False


async def test_strokes_of_a_version_the_hub_does_not_know_count_as_ink(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    strokes = await bench.put(drawn(v=2))
    await bench.send(pad, save(layer, pdf, strokes, (await bench.ink())[1]))
    assert (await bench.layers())[layer]["has_ink"] is True


@pytest.mark.parametrize("why", ["other strokes", "no strokes", "another device"])
async def test_a_save_that_does_not_fit_the_layer_is_kept_beside_it(bench, why):
    pad, other, pdf, layer, sent = await add_device(bench.db), await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await bench.write(pad, layer, pdf, 1, page=2)

    base = {"other strokes": (9,), "no strokes": None, "another device": (1,)}[why]
    writer = other if why == "another device" else pad
    assert await bench.write(writer, layer, pdf, 2, base=base, page=2, mutation_id=sent) == APPLIED

    rows = await bench.layers()
    assert {name: row["ink"] for name, row in rows.items()} == {layer: {1}, sent: {2}}
    assert rows[sent]["conflict_of"] == layer and "conflict_of" not in rows[layer]
    assert (rows[sent]["author_device_id"], rows[sent]["target_blob_sha256"], rows[sent]["page_number"]) == (writer, pdf, 2)


async def test_the_saves_that_follow_one_that_became_a_sibling_go_on_in_the_sibling(bench):
    """Two windows of one app, or an app that sent several saves before it heard of the sibling (rule 3)."""
    pad, pdf, layer, first = await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, layer, pdf, 2, mutation_id=first)

    assert await bench.write(pad, layer, pdf, 2, 3, base=(2,)) == APPLIED
    assert await bench.write(pad, layer, pdf, 2, 3, 4, base=(2, 3)) == APPLIED

    assert {name: row["ink"] for name, row in (await bench.layers()).items()} == {layer: {1}, first: {2, 3, 4}}


async def test_a_save_that_names_a_sibling_goes_on_in_the_root_when_the_device_wrote_that(bench):
    pad, pdf, layer, first = await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, layer, pdf, 2, mutation_id=first)

    await bench.write(pad, first, pdf, 1, 5, base=(1,))

    assert {name: row["ink"] for name, row in (await bench.layers()).items()} == {layer: {1, 5}, first: {2}}


async def test_of_two_layers_that_both_hold_what_the_save_saw_the_one_with_the_smallest_id_goes_on(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    siblings = sorted([new_id(), new_id()])
    await bench.write(pad, layer, pdf, 1)
    for sibling in reversed(siblings):
        strokes, drawing = await bench.ink(2)
        other = new_id()
        await bench.write(pad, layer, pdf, int(sibling[:4], 16) % 90000 + 10, mutation_id=sibling)
        now = (await bench.layers())[sibling]["strokes_blob"]
        assert await bench.send(pad, save(sibling, pdf, strokes, drawing, now, mutation_id=other)) == [APPLIED]

    await bench.write(pad, layer, pdf, 2, 3, base=(2,))

    rows = await bench.layers()
    assert {name: rows[name]["ink"] for name in siblings} == {siblings[0]: {2, 3}, siblings[1]: {2}}


async def test_the_layer_a_save_names_comes_before_a_sibling_with_a_smaller_id_that_holds_the_same_ink(bench):
    pad, pdf = await add_device(bench.db), await bench.pdf()
    first, layer = sorted([new_id(), new_id()])
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, layer, pdf, 1, base=(9,), mutation_id=first)
    assert await bench.write(pad, layer, pdf, 1, 2, base=(1,)) == APPLIED
    assert {name: row["ink"] for name, row in (await bench.layers()).items()} == {layer: {1, 2}, first: {1}}


async def test_no_sibling_takes_an_id_that_is_a_layer_already(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)
    before = await bench.feed()

    assert await bench.write(pad, layer, pdf, 2, mutation_id=layer) == rejected("id_reuse")

    assert await bench.feed() == before


async def test_a_save_sent_again_changes_nothing(bench):
    pad, pdf, layer, sent = await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await bench.write(pad, layer, pdf, 1, mutation_id=sent)
    await bench.write(pad, layer, pdf, 1, 2, base=(1,))
    before = await bench.feed()

    assert await bench.write(pad, layer, pdf, 1, mutation_id=sent) == {"result": "duplicate", "original": {"mutation_id": sent, "result": "applied"}}

    assert await bench.feed() == before


@pytest.mark.parametrize("held", ["the target", "the drawing", "the strokes", "none of them"])
async def test_a_save_waits_for_every_blob_the_hub_lacks_the_pdf_among_them(bench, held):
    """An app restored behind may send its handwriting before the PDF is back (decision 14): a refusal would be remembered."""
    pad, layer = await add_device(bench.db), new_id()
    names = {"the target": "aa" * 32, "the drawing": "bb" * 32, "the strokes": "cc" * 32}
    if held == "the target":
        names[held] = await bench.pdf()
    elif held != "none of them":
        strokes, drawing = await bench.ink(1)
        names[held] = drawing if held == "the drawing" else strokes
    sent = save(layer, names["the target"], names["the strokes"], names["the drawing"])

    [result] = await bench.send(pad, sent)

    assert result == {"result": "retry", "missing_blobs": sorted(sha for name, sha in names.items() if name != held)}
    assert await bench.feed() == []


async def test_a_save_that_waited_is_applied_once_its_blobs_are_here(bench):
    pad, layer, late = await add_device(bench.db), new_id(), drawn(1, 2)
    pdf, drawing = await bench.pdf(), (await bench.ink(1))[1]
    sent = save(layer, pdf, hashlib.sha256(late).hexdigest(), drawing)
    assert (await bench.send(pad, sent))[0]["result"] == "retry"
    await bench.put(late)
    assert await bench.send(pad, sent) == [APPLIED]


async def test_strokes_that_came_after_the_hub_looked_for_them_are_asked_for_again(bench, monkeypatch):
    """The Hub reads them before the save's transaction, and never stores handwriting it has not looked at."""
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    strokes, drawing = await bench.ink(1)
    look = mutations.strokes.look

    async def too_early(blobs, sha256):
        return mutations.strokes.NoInk.ABSENT

    monkeypatch.setattr(mutations.strokes, "look", too_early)
    sent = save(layer, pdf, strokes, drawing)
    assert await bench.send(pad, sent) == [{"result": "retry", "missing_blobs": [strokes]}]
    monkeypatch.setattr(mutations.strokes, "look", look)
    assert await bench.send(pad, sent) == [APPLIED]


@pytest.fixture
def looked(monkeypatch):
    """The strokes Blobs the Hub read, in order."""
    look, looked = mutations.strokes.look, []

    async def counted(blobs, sha256):
        looked.append(sha256)
        return await look(blobs, sha256)

    monkeypatch.setattr(mutations.strokes, "look", counted)
    return looked


async def test_a_batch_reads_each_strokes_blob_once(bench, looked):
    pad, pdf = await add_device(bench.db), await bench.pdf()
    (first, drawing), (second, _) = await bench.ink(1), await bench.ink(2)
    unreadable = await bench.put(b"not strokes")
    results = await bench.send(pad, *(save(new_id(), pdf, strokes, drawing) for strokes in (first, second, unreadable, unreadable, first, second)))
    assert results == [APPLIED, APPLIED, rejected("schema"), rejected("schema"), APPLIED, APPLIED]
    assert sorted(looked) == sorted([first, second, unreadable])
    assert sorted((sorted(layer["ink"]), layer["has_ink"]) for layer in (await bench.layers()).values()) == [([1], True), ([1], True), ([2], True), ([2], True)]


async def test_a_batch_cut_off_and_sent_again_reads_only_what_has_no_result(bench, looked, monkeypatch):
    """An app gives up on an answer after 60 s and sends the whole batch again: a batch that takes longer would never end if
    each send read all of it from the start."""
    pad, pdf = await add_device(bench.db), await bench.pdf()
    inks = [await bench.ink(each) for each in range(1, 5)]
    batch = [save(new_id(), pdf, *ink, page=page) for page, ink in enumerate(inks, 1)]
    counted = mutations.strokes.look

    async def cut_off_at_the_third(blobs, sha256):
        if sha256 == inks[2][0]:
            raise asyncio.CancelledError
        return await counted(blobs, sha256)

    monkeypatch.setattr(mutations.strokes, "look", cut_off_at_the_third)
    with pytest.raises(asyncio.CancelledError):
        await bench.send(pad, *batch)
    assert looked == [inks[0][0], inks[1][0]]
    looked.clear()
    monkeypatch.setattr(mutations.strokes, "look", counted)

    results = await bench.send(pad, *batch)

    assert [result["result"] for result in results] == ["duplicate", "duplicate", "applied", "applied"]
    assert looked == [inks[2][0], inks[3][0]]
    assert len(await bench.layers()) == 4


async def test_a_mutation_id_the_same_batch_has_answered_reads_nothing(bench, looked):
    pad, pdf = await add_device(bench.db), await bench.pdf()
    (first, drawing), (second, _) = await bench.ink(1), await bench.ink(2)
    sent = save(new_id(), pdf, first, drawing)

    results = await bench.send(pad, sent, save(new_id(), pdf, second, drawing, mutation_id=sent["mutation_id"]))

    assert results == [APPLIED, {"result": "duplicate", "original": {"mutation_id": sent["mutation_id"], **APPLIED}}]
    assert looked == [first]


async def test_a_save_answered_before_its_files_were_lost_is_a_duplicate(bench, looked):
    pad, pdf = await add_device(bench.db), await bench.pdf()
    strokes, drawing = await bench.ink(1)
    sent = save(new_id(), pdf, strokes, drawing)
    assert await bench.send(pad, sent) == [APPLIED]
    looked.clear()
    for sha256 in (strokes, drawing, pdf):
        lose_file(bench.blobs, sha256)

    assert await bench.send(pad, sent) == [{"result": "duplicate", "original": {"mutation_id": sent["mutation_id"], **APPLIED}}]
    assert looked == []


@pytest.mark.parametrize("which", ["strokes", "drawing", "pdf"])
async def test_a_blob_whose_file_is_gone_is_asked_for_taken_and_the_save_applied(bench, which):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    strokes, drawing = await bench.ink(1)
    lost = {"strokes": strokes, "drawing": drawing, "pdf": pdf}[which]
    lose_file(bench.blobs, lost)
    sent = save(layer, pdf, strokes, drawing)

    assert await bench.send(pad, sent, save(new_id(), pdf, strokes, drawing)) == [{"result": "retry", "missing_blobs": [lost]}, {"result": "not_attempted"}]
    data = bench.stored[lost]
    opened = await bench.blobs.open_upload(pad, lost, len(data))
    assert opened.body()["received"] == []
    await bench.blobs.put_chunk(pad, lost, 0, data)
    await bench.blobs.finalize(pad, lost)

    assert bench.blobs.path_of(lost).read_bytes() == data
    assert await bench.send(pad, sent) == [APPLIED]


async def test_strokes_that_cannot_be_read_are_refused_and_leave_the_layer_as_it_was(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)
    before, drawing = await bench.feed(), (await bench.ink(1))[1]
    current = (await bench.ink(1))[0]

    for data in (b"not strokes", drawn(1)[:-1], b"[" * 100_000):
        assert await bench.send(pad, save(layer, pdf, await bench.put(data), drawing, current)) == [rejected("schema")]
    assert await bench.feed() == before


async def test_strokes_are_taken_up_to_32_mib_and_not_a_byte_past_it(bench):
    pad, pdf, drawing = await add_device(bench.db), await bench.pdf(), (await bench.ink(1))[1]
    most = 32 * 1024 * 1024
    at_the_bound = drawn(1).ljust(most)
    assert await bench.send(pad, save(new_id(), pdf, await bench.put(at_the_bound), drawing)) == [APPLIED]
    assert await bench.send(pad, save(new_id(), pdf, await bench.put(at_the_bound + b" "), drawing)) == [rejected("schema")]


async def test_a_save_that_names_a_layer_on_another_page_or_pdf_is_refused(bench):
    pad, pdf, other, layer = await add_device(bench.db), await bench.pdf(), await bench.pdf("other"), new_id()
    await bench.write(pad, layer, pdf, 1, page=2)
    before = await bench.feed()

    assert await bench.write(pad, layer, pdf, 1, 2, base=(1,), page=3) == rejected("id_reuse")
    assert await bench.write(pad, layer, other, 1, 2, base=(1,), page=2) == rejected("id_reuse")

    assert await bench.feed() == before


async def test_a_save_that_names_another_page_is_refused_before_it_is_told_what_is_missing_or_unreadable(bench):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)
    unreadable = await bench.put(b"not strokes")
    assert await bench.send(pad, save(layer, pdf, "cc" * 32, "bb" * 32, page=2)) == [rejected("id_reuse")]
    assert await bench.send(pad, save(layer, "aa" * 32, unreadable, "bb" * 32)) == [rejected("id_reuse")]
    [result] = await bench.send(pad, save(layer, pdf, unreadable, "bb" * 32))
    assert result == {"result": "retry", "missing_blobs": ["bb" * 32]}


async def test_the_pages_of_a_pdf_and_two_pdfs_keep_to_themselves(bench):
    """Rule 3 and the root look only at the page a save is of, though the strokes on the others are the same bytes."""
    pad, one, two = await add_device(bench.db), await bench.pdf("one"), await bench.pdf("two")
    places = {new_id(): (pdf, page) for pdf in (one, two) for page in (1, 2)}
    for layer, (pdf, page) in places.items():
        await bench.write(pad, layer, pdf, 1, page=page)
    [first, *rest] = places
    pdf, page = places[first]
    other = await add_device(bench.db)
    beside = new_id()

    await bench.write(other, first, pdf, 7, base=(1,), page=page, mutation_id=beside)
    await bench.write(pad, first, pdf, 1, 2, base=(1,), page=page)

    rows = await bench.layers()
    assert {name: rows[name]["ink"] for name in places} == {first: {1, 2}, **{layer: {1} for layer in rest}}
    assert rows[beside]["conflict_of"] == first and not any("conflict_of" in rows[name] for name in places)
