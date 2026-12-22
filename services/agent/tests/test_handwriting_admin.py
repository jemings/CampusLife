"""The local UI's part of handwriting (#17 decision 5 and 14): what a purge says of it, and the PDFs only it holds."""

import pytest
from handwriting_bench import Bench, add_device, new_id
from test_admin import ORIGIN, hub, log_in

from campuslife_hub import mutations


async def attached(core, sha256):
    capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
               "attachments": [{"id": new_id(), "blob_sha256": sha256, "role": "file", "cloud_policy": "local_only", "original_filename": "week3.pdf"}]}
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

    assert 'href="/handwriting"' not in nothing[0] and left not in nothing[1]
    assert 'href="/handwriting"' in captures and "PDF 1개" in captures
    assert f'href="/blobs/{left}/purge"' in listed and "필기 2쪽" in listed and kept not in listed
    assert (download.status_code, download.content) == (200, bench.stored[left])
    assert download.headers["content-disposition"].startswith("attachment")
    assert refused == [404] * 3
    assert purged.status_code == 200 and left not in after


@pytest.mark.parametrize("path", ["/handwriting", f"/handwriting/{'ab' * 32}/original"])
async def test_the_handwriting_pages_need_a_login(tmp_path, path):
    async with hub(tmp_path) as (client, _):
        assert (await client.get(path)).status_code in (303, 401)
