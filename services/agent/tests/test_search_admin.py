"""Search in the local UI (#11 decisions 7 and 9, PR3): GET /search on the admin listener only, over the admin app as
test_admin serves it. Every text here is synthetic."""

import json
import unicodedata
import uuid

import pytest

from test_admin import hub, log_in, source
from test_search_scope import web_snapshot

from campuslife_hub import artifacts, jobs, mutations, store
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.local_import import import_files
from campuslife_hub.search.analyzer import MAX_QUERY_CHARS, MAX_QUERY_TERMS
from campuslife_hub.store import Entity, EntityRef

HOMEWORK = "과제"
"""A Korean word, so NFC and NFD differ."""


def new_id():
    return str(uuid.uuid4())


async def created(admin, *items):
    """Items made through the applier, as {"kind", "title", ...} each; their ids, in order."""
    ids = [new_id() for _ in items]
    batch = [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": {"fields": {}, **item}} for item_id, item in zip(ids, items)]
    results = await mutations.apply(admin.core.db, batch, admin.core.hub_device)
    assert all(result["result"] == "applied" for result in results), results
    return ids


async def indexed(admin):
    await admin.core.search.catch_up(admin.core.db, admin.core.blobs)


async def search(client, **params):
    return await client.get("/search", params=params)


async def test_every_page_links_to_search(tmp_path):
    async with hub(tmp_path) as (client, _):
        await log_in(client)
        page = await client.get("/")

    assert '<a href="/search">Search</a>' in page.text


async def test_a_search_shows_each_hit_with_its_snippet_and_a_link_to_what_holds_it(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        [note] = await created(admin, {"kind": "note", "title": "자료구조 정리", "body": "이진탐색트리는 정렬된 순서를 지킵니다."})
        await indexed(admin)

        page = await search(client, q="탐색")

    assert page.status_code == 200
    assert f'href="/items/{note}"' in page.text
    assert "이진<mark>탐색</mark>트리는" in page.text


async def test_a_file_name_imported_in_nfd_is_found_by_a_query_typed_in_nfc(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        name = unicodedata.normalize("NFD", f"{HOMEWORK} 안내.pdf")
        assert name != unicodedata.normalize("NFC", name)
        done = await import_files(admin.core, [source(tmp_path, f"{new_id()}.bin", b"%PDF synthetic")], names=[name])
        [(attachment_id,)] = await admin.core.db.read(lambda snap: snap.execute("SELECT id FROM attachments WHERE capture_id = ?", (done.capture_id,)).fetchall())
        await indexed(admin)

        page = await search(client, q=unicodedata.normalize("NFC", HOMEWORK))

    assert page.status_code == 200
    assert f'href="/attachments/{attachment_id}/original"' in page.text
    assert f"<mark>{unicodedata.normalize('NFC', HOMEWORK)}</mark>" in page.text


async def test_what_a_hit_holds_is_escaped_in_its_title_and_its_snippet(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        await created(admin, {"kind": "note", "title": "<script>alert(1)</script> 표식", "body": '"><img src=x onerror=alert(2)> 표식 <b>굵게</b>'})
        await import_files(admin.core, [source(tmp_path, f"{new_id()}.bin", b"synthetic")], names=["<svg onload=alert(3)> 표식.txt"])
        await indexed(admin)

        page = await search(client, q="표식")

    assert page.status_code == 200
    for raw in ("<script>alert(1)</script>", "<img src=x", "<svg onload", "<b>굵게</b>"):
        assert raw not in page.text
    assert "&lt;script&gt;alert(1)&lt;/script&gt; <mark>표식</mark>" in page.text
    assert "&lt;b&gt;굵게&lt;/b&gt;" in page.text and "&lt;svg onload=alert(3)&gt;" in page.text


@pytest.mark.parametrize(
    "typed",
    ['"', '"표식', "*", "표식*", "NEAR(표식 노트)", "NEAR(", "title:표식", "col:", "^표식", "^", "표식 AND 노트", "OR", "NOT 표식", "AND OR NOT", "(", ")", "-", "+"],
)
async def test_fts_operator_characters_are_searched_for_as_text_and_never_fail_the_page(tmp_path, typed):
    async with hub(tmp_path, raise_app_exceptions=False) as (client, admin):
        await log_in(client)
        await created(admin, {"kind": "note", "title": "표식 노트"})
        await indexed(admin)

        page = await search(client, q=typed)

    assert page.status_code == 200, page.text


async def test_a_query_too_long_or_with_too_many_terms_is_refused_with_400(tmp_path):
    async with hub(tmp_path, raise_app_exceptions=False) as (client, _):
        await log_in(client)
        too_long = await search(client, q="가" * (MAX_QUERY_CHARS + 1))
        too_many = await search(client, q=" ".join(["가나"] * (MAX_QUERY_TERMS + 1)))

    for page in (too_long, too_many):
        assert page.status_code == 400
        assert f"at most {MAX_QUERY_CHARS} characters" in too_long.text and f"at most {MAX_QUERY_TERMS} terms" in too_many.text


@pytest.mark.parametrize(
    "params",
    [{"course": "not-an-id"}, {"term": "../x"}, {"tag": "<x>"}, {"kind": "Note"}, {"from": "2026-13-01"}, {"to": "yesterday"}, {"from": "2026-03-02", "to": "2026-03-01"}],
)
async def test_a_filter_that_does_not_parse_is_refused_with_400(tmp_path, params):
    async with hub(tmp_path, raise_app_exceptions=False) as (client, _):
        await log_in(client)

        page = await search(client, q="표식", **params)

    assert page.status_code == 400, page.text


async def test_the_filters_of_the_form_narrow_the_search(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        algorithms, systems = await created(admin, {"kind": "course", "title": "알고리즘"}, {"kind": "course", "title": "운영체제"})
        mine, theirs, loose = await created(
            admin,
            {"kind": "assignment", "title": "과제 하나", "fields": {"course_id": algorithms}, "due_at": "2026-04-01T14:59:00.000Z"},
            {"kind": "assignment", "title": "과제 둘", "fields": {"course_id": systems}, "due_at": "2026-05-01T14:59:00.000Z"},
            {"kind": "note", "title": "과제 메모"},
        )
        await indexed(admin)

        everything = await search(client, q="과제")
        of_one_course = await search(client, q="과제", course=algorithms)
        of_a_kind = await search(client, q="과제", kind="note")
        in_april = await search(client, q="과제", **{"from": "2026-04-01", "to": "2026-04-30"})

    assert all(f'href="/items/{item}"' in everything.text for item in (mine, theirs, loose))
    for page, only in ((of_one_course, mine), (of_a_kind, loose), (in_april, mine)):
        assert page.status_code == 200
        assert [item for item in (mine, theirs, loose) if f'href="/items/{item}"' in page.text] == [only]
    assert f'<option value="{algorithms}" selected>' in of_one_course.text



async def extracted(admin, subject_bytes, text):
    """A Blob of subject_bytes and its extraction of one block holding text; the Blob."""
    sha = (await admin.core.blobs.put_bytes(subject_bytes)).sha256
    body = {"v": 1, "blocks": [{"id": "b0", "block_type": "paragraph", "text": text, "refs": [{"v": 1, "kind": "pdf_page", "blob": sha, "page": 2}]}]}
    content = (await admin.core.blobs.put_bytes(json.dumps(body, ensure_ascii=False).encode())).sha256
    job = await admin.core.db.write(lambda tx: jobs.enqueue(tx, JobSpec("extract.text", f"blob:{sha}", (sha,), {"n": new_id()}), Pipeline("text-1")))
    await admin.core.db.write(lambda tx: artifacts.record(tx, job, "extraction", content))
    return sha


async def test_a_block_hit_links_its_files_and_its_page_with_their_names_and_address_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        file_bytes = b"%PDF synthetic escaped"
        done = await import_files(admin.core, [source(tmp_path, f"{new_id()}.bin", file_bytes)], names=["<svg onload=alert(4)> 강의.pdf"])
        [(attachment_id,)] = await admin.core.db.read(lambda snap: snap.execute("SELECT id FROM attachments WHERE capture_id = ?", (done.capture_id,)).fetchall())
        await extracted(admin, file_bytes, "블록표식 파일")
        link = await import_files(admin.core, [source(tmp_path, f"{new_id()}.bin", b"other")], names=["other.txt"])
        page = await extracted(admin, b"<html>synthetic page</html>", "블록표식 페이지")
        snapshot = web_snapshot(link.capture_id, page) | {"fetched": {"final_url": "https://example.invalid/<svg onload=alert(5)>", "media_type": "text/html"}}
        await admin.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, snapshot["id"]), snapshot))
        await indexed(admin)

        found = await search(client, q="블록표식")

    assert found.status_code == 200
    assert "<svg" not in found.text
    assert f'<a href="/attachments/{attachment_id}/original">&lt;svg onload=alert(4)&gt; 강의.pdf</a>' in found.text
    assert "the page <code>https://example.invalid/&lt;svg onload=alert(5)&gt;</code>" in found.text
    assert "p.2" in found.text
