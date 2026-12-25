"""The cloud_policy of handwriting (#17, D8, D12): never looser than the PDF it is on, and blocked on a PDF no Attachment holds."""

import pytest
from fake_provider import LLM, PROMPT, FakeProvider, imported, set_up
from handwriting_bench import Bench, add_device, new_id, resolve, save
from test_policy import effective, made
from test_provider_gateway import gateway_on

from campuslife_hub import policy
from campuslife_hub.core import open_core
from campuslife_hub.providers import Capability
from campuslife_hub.providers.gateway import Answered, Denied, DenyReason

PDF = b"%PDF-1.7 synthetic slides"


async def written(core, target, *ink, layer=None, base=None):
    """Handwriting on page 1 of target: the bench, its device and the refs of the strokes and the drawing."""
    bench = Bench(core.db, core.blobs)
    pad = await add_device(core.db)
    assert await bench.write(pad, layer or new_id(), target.removeprefix("blob:"), *ink, base=base) == {"result": "applied"}
    strokes, drawing = await bench.ink(*ink)
    return bench, pad, f"blob:{strokes}", f"blob:{drawing}"


@pytest.mark.parametrize("pdfs", ["blocked", "local_only", "cloud_allowed"])
async def test_strokes_and_drawings_take_the_policy_of_their_pdf(tmp_path, pdfs):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        pdf = await imported(core, tmp_path, PDF, pdfs)
        _, _, strokes, drawing = await written(core, pdf, 1)
        assert [await effective(core, [each]) for each in (strokes, drawing)] == [pdfs] * 2


async def test_strokes_two_pdfs_share_take_the_stricter_ones(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        loose, strict = await imported(core, tmp_path, PDF, "cloud_allowed"), await imported(core, tmp_path, PDF + b" 2", "local_only")
        _, _, strokes, _ = await written(core, loose, 1)
        assert await effective(core, [strokes]) == "cloud_allowed"
        await written(core, strict, 1)
        assert await effective(core, [strokes]) == "local_only"


async def test_earlier_strokes_and_those_of_a_layer_that_lost_keep_the_pdfs_policy(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        pdf = await imported(core, tmp_path, PDF, "local_only")
        layer, sibling = new_id(), new_id()
        bench, pad, first, _ = await written(core, pdf, 1, layer=layer)
        await bench.write(pad, layer, pdf.removeprefix("blob:"), 1, 2, base=(1,))
        await bench.write(await add_device(core.db), layer, pdf.removeprefix("blob:"), 3, mutation_id=sibling)
        rows = await bench.layers()
        await bench.send(pad, resolve(rows[sibling], rows[layer], "original"))
        lost, _ = await bench.ink(3)
        assert [await effective(core, [each]) for each in (first, f"blob:{lost}")] == ["local_only"] * 2


async def test_handwriting_on_a_rendition_takes_the_documents_policy_through_what_was_made_of_it(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        office = await imported(core, tmp_path, b"synthetic slides, no pdf", "local_only")
        rendition = await made(core, tmp_path, "rendition", (office.removeprefix("blob:"),), PDF)
        _, _, strokes, _ = await written(core, f"blob:{rendition['content_blob']}", 1)
        read = await made(core, tmp_path, "ocr", (strokes.removeprefix("blob:"),), b"what the pages say")
        assert [await effective(core, [each]) for each in (strokes, f"artifact:{read['id']}")] == ["local_only"] * 2


async def test_a_pdf_only_handwriting_holds_is_blocked_with_everything_on_it(tmp_path):
    """After a restore an app brings back a PDF whose Capture is gone: how private it was is not known."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        pdf = f"blob:{(await core.blobs.put_bytes(PDF)).sha256}"
        _, _, strokes, drawing = await written(core, pdf, 1)
        loose = await imported(core, tmp_path, b"handout", "cloud_allowed")
        assert [await effective(core, [each]) for each in (pdf, strokes, drawing)] == ["blocked"] * 3
        assert await effective(core, [loose, strokes]) == "blocked"
        await imported(core, tmp_path, PDF, "cloud_allowed")
        assert await effective(core, [strokes]) == "cloud_allowed"


async def test_a_blob_nothing_holds_still_reaches_no_policy(tmp_path):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        stray = f"blob:{(await core.blobs.put_bytes(PDF)).sha256}"
        with pytest.raises(policy.Untraced):
            await effective(core, [stray])


@pytest.mark.parametrize("pdfs", ["blocked", "no attachment"])
async def test_handwriting_on_a_blocked_pdf_never_reaches_a_provider(tmp_path, pdfs):
    fake = FakeProvider()
    async with gateway_on(tmp_path, fake) as (core, gateway, _):
        await core.db.write(set_up)
        if pdfs == "blocked":
            pdf = await imported(core, tmp_path, PDF, "blocked")
        else:
            pdf = f"blob:{(await core.blobs.put_bytes(PDF)).sha256}"
        _, _, strokes, drawing = await written(core, pdf, 1)
        for sent in ([strokes], [drawing], [strokes, drawing]):
            denied = await gateway.call(Capability.GENERATE, sent, PROMPT)
            assert isinstance(denied, Denied) and denied.reason is DenyReason.POLICY_BLOCKED
    assert fake.calls == []


async def test_a_send_counts_for_what_went_and_what_it_was_made_of_and_the_policy_looks_at_the_pdf_too(tmp_path):
    """What is read of handwriting was made of the strokes, not of the page under them; the PDF counts when it went itself."""
    async with gateway_on(tmp_path, FakeProvider()) as (core, gateway, _):
        await core.db.write(set_up)
        office = await imported(core, tmp_path, b"synthetic slides, no pdf", "cloud_allowed")
        pdf = f"blob:{(await made(core, tmp_path, 'rendition', (office.removeprefix('blob:'),), PDF))['content_blob']}"
        _, _, strokes, drawing = await written(core, pdf, 1)
        read = await made(core, tmp_path, "ocr", (strokes.removeprefix("blob:"),), b"what was read of the strokes")
        said = await made(core, tmp_path, "transcript", (office.removeprefix("blob:"),), b"what was read of the document")

        async def counted(*inputs):
            answered = await gateway.call(Capability.GENERATE, list(inputs), PROMPT)
            assert isinstance(answered, Answered) and answered.route == LLM
            rows = await core.db.read(lambda snap: snap.execute("SELECT sha256 FROM provider_send_blobs WHERE call_id = ?", (answered.call_id,)).fetchall())
            return {f"blob:{sha}" for (sha,) in rows}

        ink, text = f"artifact:{read['id']}", f"artifact:{said['id']}"
        assert [await counted(*each) for each in ([strokes], [drawing], [ink])] == [{strokes}, {drawing}, {strokes}]
        assert await counted(ink, text) == {strokes, office}
        assert await counted(strokes, pdf) == {strokes, pdf, office}
        # no send of handwriting: everything on the way counts, as before, and the strokes on the page do not
        assert [await counted(*each) for each in ([pdf], [office], [text], [text, pdf])] == [{pdf, office}, {office}, {office}, {pdf, office}]


async def test_handwriting_a_client_put_on_strokes_that_name_each_other_is_blocked_too(tmp_path):
    """The Hub takes any Blob as the target of a layer; a circle of them ends at no Attachment."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        bench = Bench(core.db, core.blobs)
        pad, (one, drawing), (two, _) = await add_device(core.db), await bench.ink(1), await bench.ink(2)
        assert await bench.send(pad, save(new_id(), one, two, drawing), save(new_id(), two, one, drawing)) == [{"result": "applied"}] * 2
        assert await effective(core, [f"blob:{one}"]) == "blocked"
