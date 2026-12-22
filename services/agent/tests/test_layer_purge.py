"""The purge of a PDF with handwriting on it (#17 decision 5 and 14, U2): what goes, what stays, and that the ink does not come back.
Every file is synthetic."""

import json

import pytest
from blob_files import lose_file
from handwriting_bench import Bench, add_device, adopt, new_id, resolve, save
from test_capture_commit import apply, blob_store, commit, device
from test_purge import made

from campuslife_hub import purge
from campuslife_hub.blobs import NoUploadSession
from campuslife_hub.purge import PurgeHooks

__all__ = ["blob_store", "device"]

APPLIED = {"result": "applied"}


def rejected(reason):
    return {"result": "rejected", "reason": reason}


@pytest.fixture
def bench(db, blob_store):
    return Bench(db, blob_store)


async def purged(bench, sha256, **options):
    done = await purge.purge_blob(bench.db, bench.blobs, sha256, hooks=PurgeHooks(), **options)
    assert done.finished
    return done


async def attached(bench, device, sha256, policy="local_only"):
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
               "attachments": [{"id": new_id(), "blob_sha256": sha256, "role": "file", "cloud_policy": policy}]}
    assert (await apply(bench.db, device, commit(capture)))[0]["result"] == "applied"


async def test_a_purge_takes_the_layers_on_the_pdf_every_revision_of_them_and_the_ones_that_lost(bench, device):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await attached(bench, device, pdf)
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, layer, pdf, 1, 2, base=(1,))
    sibling, copy = new_id(), new_id()
    await bench.write(await add_device(bench.db), layer, pdf, 3, mutation_id=sibling)
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[sibling], rows[layer], "original"), adopt(layer, copy))
    await bench.write(pad, new_id(), pdf, 4, page=5)
    before = await bench.db.read(lambda snap: purge.plan(snap, pdf))

    done = await purged(bench, pdf)

    assert await bench.layers() == {}
    assert {layer, sibling, copy} <= set(done.target.layers) == await bench.gone()
    assert len(done.target.layers) == 4
    assert before.handwritten_pages == 2
    assert [sha for sha in bench.stored if await bench.holds(sha) or bench.blobs.path_of(sha).exists()] == []


async def test_a_purge_leaves_the_handwriting_on_other_pdfs_and_the_strokes_it_shares(bench, device):
    """Two empty pages of one size have the same strokes, byte for byte."""
    pad, one, two = await add_device(bench.db), await bench.pdf("one"), await bench.pdf("two")
    for pdf in (one, two):
        await attached(bench, device, pdf)
    kept = new_id()
    await bench.write(pad, new_id(), one, 1)
    await bench.write(pad, kept, two, 1)
    before = (await bench.layers())[kept]

    await purged(bench, one)

    assert await bench.layers() == {kept: before}
    assert all([await bench.holds(sha) for sha in (two, before["strokes_blob"], before["drawing_blob"])])


async def test_a_purge_of_a_document_takes_the_handwriting_on_its_renditions(bench, device, tmp_path):
    pad, office = await add_device(bench.db), await bench.put(b"synthetic slides, not a pdf")
    await attached(bench, device, office)
    renditions = []
    for version in (b"one", b"two"):
        content = b"%PDF-1.7 rendition " + version
        renditions.append((await made_rendition(bench, tmp_path, office, content))["content_blob"])
        bench.stored[renditions[-1]] = content
        await bench.write(pad, new_id(), renditions[-1], 1)
    assert (await bench.db.read(lambda snap: purge.plan(snap, office))).handwritten_pages == 2

    done = await purged(bench, office)

    assert await bench.layers() == {} and len(done.target.layers) == 2
    assert not any([await bench.holds(sha) for sha in bench.stored])


async def made_rendition(bench, tmp_path, office, content):
    return await made(bench.db, bench.blobs, tmp_path, "rendition." + content.decode().rsplit(" ")[-1], f"blob:{office}", [office], content)


async def test_a_purge_of_a_document_ends_the_upload_of_its_rendition(bench, device, tmp_path):
    """The Hub had lost the rendition's file and asked a tablet for it."""
    office = await bench.put(b"PK synthetic deck")
    await attached(bench, device, office)
    content = b"%PDF-1.7 rendition one"
    pdf = (await made_rendition(bench, tmp_path, office, content))["content_blob"]
    lose_file(bench.blobs, pdf)
    await bench.blobs.open_upload(device, pdf, len(content))
    await bench.blobs.put_chunk(device, pdf, 0, content)

    await purged(bench, office)

    with pytest.raises(NoUploadSession):
        await bench.blobs.finalize(device, pdf)
    assert not await bench.holds(pdf)


async def test_a_rendition_another_document_also_has_stays_with_its_handwriting(bench, device, tmp_path):
    pad, layer = await add_device(bench.db), new_id()
    documents = [await bench.put(b"synthetic slides " + name) for name in (b"one", b"two")]
    for document in documents:
        await attached(bench, device, document)
    for number, document in zip(("one", "two"), documents, strict=True):
        rendition = (await made(bench.db, bench.blobs, tmp_path, f"rendition.{number}", f"blob:{document}", [document], b"%PDF-1.7 the same"))["content_blob"]
    await bench.write(pad, layer, rendition, 1)

    await purged(bench, documents[0])

    assert set(await bench.layers()) == {layer} and await bench.holds(rendition)


async def test_what_was_made_from_handwriting_goes_with_it_and_a_note_written_from_that_is_marked(bench, device, tmp_path):
    pad, pdf, layer, note = await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await attached(bench, device, pdf)
    await bench.write(pad, layer, pdf, 1)
    strokes = (await bench.layers())[layer]["strokes_blob"]
    await bench.write(pad, layer, pdf, 1, 2, base=(1,))
    overlay = await made(bench.db, bench.blobs, tmp_path, "overlay", f"blob:{strokes}", [strokes], b"%PDF-1.7 overlay")
    cited = new_id()
    evidence = {"v": 1, "kind": "annotation", "blob": pdf, "page": 1, "layer": layer, "strokes": strokes}
    sent = await apply(bench.db, device, *(
        {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item, "data": {"kind": "note", "title": "정리", "fields": fields}}
        for item, fields in ((note, {"forked_from_artifact": overlay["id"]}), (cited, {"refs": [{"key": "1", "locators": [evidence]}]}))
    ))
    assert [result["result"] for result in sent] == ["applied"] * 2

    done = await purged(bench, pdf)

    assert done.target.artifacts == (overlay["id"],) and not await bench.holds(overlay["content_blob"])
    assert set(done.marked) == {note, cited}


async def test_ink_of_a_purged_pdf_does_not_come_back_though_the_pdf_does(bench, device):
    """Decision 14: neither the layer, nor one that lost, nor an adopted original, nor a copy the purge refused."""
    pad, other, pdf, layer = await add_device(bench.db), await add_device(bench.db), await bench.pdf(), new_id()
    sibling, copy, late_copy = new_id(), new_id(), new_id()
    await bench.write(pad, layer, pdf, 1)
    await bench.write(other, layer, pdf, 2, mutation_id=sibling)
    rows = await bench.layers()
    await bench.send(pad, resolve(rows[sibling], rows[layer], "original"), adopt(layer, copy))
    await purged(bench, pdf)

    assert await bench.send(other, adopt(copy, late_copy)) == [rejected("deleted")]
    names = (layer, sibling, copy, late_copy)
    assert [await bench.write(pad, name, pdf, 1, page=2) for name in names] == [rejected("deleted")] * 4
    await bench.pdf()
    assert [await bench.write(pad, name, pdf, 1) for name in names] == [rejected("deleted")] * 4
    assert await bench.send(pad, adopt(new_id(), late_copy)) == [rejected("id_reuse")]
    assert await bench.layers() == {}


async def test_no_sibling_takes_the_id_of_a_layer_that_was_purged(bench):
    pad, pdf, gone, layer = await add_device(bench.db), await bench.pdf(), new_id(), new_id()
    await bench.write(pad, gone, pdf, 1)
    await purged(bench, pdf)
    await bench.pdf()
    await bench.write(pad, layer, pdf, 2)
    assert await bench.write(pad, layer, pdf, 3, mutation_id=gone) == rejected("id_reuse")
    assert set(await bench.layers()) == {layer}


async def test_a_purged_pdf_takes_new_handwriting_only_once_it_was_added_again(bench):
    """While it is gone a save is refused, not asked for the PDF: the user destroyed that."""
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, new_id(), pdf, 1)
    await purged(bench, pdf)

    assert await bench.send(pad, save(layer, pdf, "cc" * 32, "bb" * 32)) == [rejected("link_target_missing")]
    await bench.pdf()
    assert await bench.write(pad, layer, pdf, 5) == APPLIED


async def test_a_pdf_only_handwriting_holds_can_be_purged(bench):
    """After a restore from before the PDF came, the app brings it back with no Attachment (decision 14)."""
    pad, pdf = await add_device(bench.db), await bench.pdf()
    await bench.write(pad, new_id(), pdf, 1)
    done = await purged(bench, pdf)
    assert (len(done.target.layers), done.target.attachments, await bench.holds(pdf)) == (1, (), False)


async def test_a_purge_of_a_strokes_blob_takes_the_whole_page_it_is_on_so_nothing_points_at_a_layer_that_is_gone(bench, device):
    """Nothing in the UI offers it, but the purge takes any Blob the Hub holds, a file sent as strokes among them."""
    pad, pdf, layer, sibling, elsewhere = await add_device(bench.db), await bench.pdf(), new_id(), new_id(), new_id()
    await attached(bench, device, pdf)
    await bench.write(pad, layer, pdf, 1)
    await bench.write(await add_device(bench.db), layer, pdf, 2, mutation_id=sibling)
    await bench.write(pad, elsewhere, pdf, 3, page=2)
    strokes = (await bench.layers())[layer]["strokes_blob"]

    done = await purged(bench, strokes)

    assert set(await bench.layers()) == {elsewhere} and set(done.target.layers) == {layer, sibling}
    assert await bench.holds(pdf) and not await bench.holds(strokes)


async def test_a_note_written_from_strokes_is_marked_when_a_purge_takes_them_and_not_their_pdf(bench, device):
    pad, pdf, layer, other, note, apart = await add_device(bench.db), await bench.pdf(), *(new_id() for _ in range(4))
    await attached(bench, device, pdf)
    await bench.write(pad, layer, pdf, 1)
    await bench.write(pad, other, pdf, 2, page=2)
    rows = await bench.layers()
    fields = {
        item: {"refs": [{"key": "1", "locators": [{"v": 1, "kind": "annotation", "blob": pdf, "page": page, "layer": of, "strokes": rows[of]["strokes_blob"]}]}]}
        for item, of, page in ((note, layer, 1), (apart, other, 2))
    }
    sent = await apply(bench.db, device, *(
        {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item, "data": {"kind": "note", "title": "정리", "fields": each}} for item, each in fields.items()
    ))
    assert [result["result"] for result in sent] == ["applied"] * 2

    strokes = rows[layer]["strokes_blob"]
    assert [each.id for each in (await bench.db.read(lambda snap: purge.plan(snap, strokes))).dependents] == [note]
    done = await purged(bench, strokes)

    assert done.marked == (note,) and await bench.holds(pdf)
    share = await bench.db.read(lambda snap: purge.purged_share(snap, fields[note]))
    assert (share.gone, share.total) == (1, 2)


async def test_a_purge_leaves_none_of_the_handwritings_ids_or_hashes_outside_its_journal(bench, device):
    pad, pdf, layer = await add_device(bench.db), await bench.pdf(), new_id()
    await bench.write(pad, layer, pdf, 1)
    strokes = (await bench.layers())[layer]["strokes_blob"]
    await purged(bench, pdf)

    def naming(snap, text):
        tables = [name for (name,) in snap.execute("SELECT name FROM sqlite_schema WHERE type = 'table'")]
        return {table for table in tables if any(text in json.dumps(row, default=str) for row in snap.execute(f"SELECT * FROM {table}").fetchall())}

    assert await bench.db.read(lambda snap: naming(snap, strokes)) == {"purge_journal"}
    assert await bench.db.read(lambda snap: naming(snap, layer)) == {"purge_journal", "purged_annotation_layers", "sync_index"}


def test_a_journal_from_before_layers_reads_with_none():
    assert purge.PurgeTarget.from_json('{"blobs": ["%s"]}' % ("aa" * 32)).layers == ()
