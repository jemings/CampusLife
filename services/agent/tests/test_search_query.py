"""Searching with filters (#11 decisions 4 and 7, PR3): what a query finds, what it belongs to, and how long it waits.

Every text here is synthetic.
"""

import asyncio
import time
from dataclasses import dataclass, field
from datetime import date

import pytest

from test_capture_commit import apply, blob_store, commit, device, new_id, store_bytes
from test_search_index import create_item, extraction, index, item_op
from test_search_scope import web_snapshot

from campuslife_hub import purge, store
from campuslife_hub.extract.limits import Limits
from campuslife_hub.search import index as search_index
from campuslife_hub.search.index import Query
from campuslife_hub.search.scope import FILE_KIND, DateRange, Filter
from campuslife_hub.store import Entity, EntityRef

__all__ = ["blob_store", "device", "index"]

QUERY_WAIT_BOUND = 0.5
"""The longest a query may wait while the index writes (local synthetic, D27 "질의 지연"). A batch indexing the largest
body (20,000 blocks, 8M characters) holds the writing lock for about 2 s, and forget's optimize of a 100k-block index
for about 0.2 s; a query that took that lock waited as long (2.14 s here). On its own connection it waits 0.01-0.04 s."""


async def found(db, index, text, **query):
    return [hit.source for hit in (await index.query(db, Query.parse(text, **query))).hits]


async def test_a_query_reads_the_index_built_again_not_the_file_it_replaced(db, device, blob_store, index, monkeypatch):
    first = new_id()
    await apply(db, device, create_item(first, "재구축 첫째"))
    await index.catch_up(db, blob_store)
    assert await found(db, index, "재구축") == [f"item:{first}"]
    monkeypatch.setattr(search_index, "INDEX_VERSION", "0:other")
    await index.catch_up(db, blob_store)
    second = new_id()
    await apply(db, device, create_item(second, "재구축 둘째"))
    await index.catch_up(db, blob_store)

    assert set(await found(db, index, "재구축")) == {f"item:{first}", f"item:{second}"}


async def worst_wait_while(db, index, work, text):
    """The longest one query for text waited while work ran, querying again and again until it ended."""
    worst, answers = 0.0, []
    running = asyncio.create_task(work)
    while not running.done():
        started = time.monotonic()
        answers.append(await found(db, index, text))
        worst = max(worst, time.monotonic() - started)
        await asyncio.sleep(0.01)
    await running
    return worst, answers


async def largest_body(db, blob_store, tmp_path):
    limits = Limits()
    per_block = limits.max_text_chars // limits.max_blocks
    line = ("이진탐색트리 균형 회전 " * per_block)[:per_block]
    return await extraction(db, blob_store, tmp_path, [(line, []) for _ in range(limits.max_blocks)])


async def test_a_query_is_answered_while_a_batch_indexes_the_largest_body(db, device, blob_store, tmp_path, index):
    note = new_id()
    await apply(db, device, create_item(note, "검색표식 노트"))
    await index.catch_up(db, blob_store)
    await largest_body(db, blob_store, tmp_path)

    worst, answers = await worst_wait_while(db, index, index.catch_up(db, blob_store), "검색표식")

    assert len(answers) > 1 and all(answer == [f"item:{note}"] for answer in answers)
    assert worst < QUERY_WAIT_BOUND, worst
    print(f"worst query wait under the largest batch {worst:.3f} s over {len(answers)} queries")


async def test_queries_while_forget_rewrites_the_index_neither_wait_for_it_nor_keep_it_from_emptying_the_wal(db, device, blob_store, tmp_path, index):
    note, gone = new_id(), new_id()
    await apply(db, device, create_item(note, "검색표식 노트"), create_item(gone, "지울노트"))
    await largest_body(db, blob_store, tmp_path)
    await index.catch_up(db, blob_store)
    started = time.monotonic()

    worst, answers = await worst_wait_while(db, index, asyncio.to_thread(index.forget, purge.PurgeTarget(items=(gone,))), "검색표식")

    assert len(answers) > 1 and all(answer == [f"item:{note}"] for answer in answers)
    assert worst < QUERY_WAIT_BOUND, worst
    assert await index.find("지울노트") == []
    print(f"worst query wait under forget {worst:.3f} s over {len(answers)} queries; forget took {time.monotonic() - started:.3f} s")


def item(item_id, kind, title, fields=None, **columns):
    data = {"kind": kind, "title": title, "fields": fields or {}, **columns}
    return {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": data}


def related(source, kind, target):
    return {"mutation_id": new_id(), "op": "create", "entity": "relation", "id": f"{source}|{kind}|{target}", "data": {"from": source, "type": kind, "to": target}}


def seoul_day(day):
    return {"date": day, "tz": "Asia/Seoul"}


@dataclass
class Campus:
    """Two terms with a course each; what belongs to each course reaches it a different way, and one Blob is shared."""

    first_term: str = field(default_factory=new_id)
    second_term: str = field(default_factory=new_id)
    algorithms: str = field(default_factory=new_id)
    systems: str = field(default_factory=new_id)
    session: str = field(default_factory=new_id)
    assignment: str = field(default_factory=new_id)
    note: str = field(default_factory=new_id)
    tag: str = field(default_factory=new_id)
    files: dict = field(default_factory=dict)
    """name → (attachment id, Blob sha256)"""


async def attach(db, device, blob_store, tmp_path, campus, name, content, links, *, captured_at=None, created_at="2026-03-02T00:30:00.000Z"):
    """A Capture of one file named "<name> 트리.pdf" whose Blob holds content and whose extraction has one block, "<name> 트리"."""
    sha, _ = await extraction(db, blob_store, tmp_path, [(f"{name} 트리", [{"v": 1, "kind": "document"}])], subject_bytes=content)
    attachment = {"id": new_id(), "blob_sha256": sha, "role": "file", "original_filename": f"{name} 트리.pdf", "cloud_policy": "local_only"}
    if captured_at is not None:
        attachment["captured_at"] = captured_at
    capture = {"id": new_id(), "created_at": created_at, "origin": {"type": "import"}, "links": [{"type": "about", "to": link} for link in links],
               "attachments": [attachment]}
    [result] = await apply(db, device, commit(capture))
    assert result["result"] == "applied", result
    campus.files[name] = (attachment["id"], sha)
    return attachment["id"], sha


@pytest.fixture
def campus(db, device, blob_store, tmp_path, index):
    return asyncio.run(a_campus(db, device, blob_store, tmp_path, index))


async def a_campus(db, device, blob_store, tmp_path, index):
    made = Campus()
    await apply(
        db, device,
        item(made.first_term, "term", "2026 1학기", {"year": 2026, "semester": "first", "starts_on": seoul_day("2026-03-02"), "ends_on": seoul_day("2026-06-20")}),
        item(made.second_term, "term", "2026 2학기", {"year": 2026, "semester": "second", "starts_on": seoul_day("2026-09-01"), "ends_on": seoul_day("2026-12-20")}),
        item(made.algorithms, "course", "알고리즘 트리", {"term_id": made.first_term}),
        item(made.systems, "course", "운영체제 트리", {"term_id": made.second_term}),
        item(made.session, "lecture_session", "3주차 트리", {"course_id": made.algorithms, "date": seoul_day("2026-03-16")}),
        item(made.assignment, "assignment", "과제 트리", {"course_id": made.algorithms}, due_at="2026-04-01T14:59:00.000Z"),
        item(made.note, "note", "메모 트리"),
        {"mutation_id": new_id(), "op": "create", "entity": "tag", "id": made.tag, "data": {"name": "시험범위", "color": "#336699"}},
    )
    await apply(db, device, related(f"item:{made.note}", "about", f"item:{made.systems}"), related(f"item:{made.note}", "tagged", f"tag:{made.tag}"))
    await attach(db, device, blob_store, tmp_path, made, "session-slides", b"slides", [f"item:{made.session}"], captured_at="2026-03-16T01:00:00.000Z")
    shared = await attach(db, device, blob_store, tmp_path, made, "shared-handout", b"shared", [f"item:{made.algorithms}"])
    await attach(db, device, blob_store, tmp_path, made, "shared-handout-again", b"shared", [f"item:{made.systems}"], created_at="2026-09-02T00:30:00.000Z")
    assert made.files["shared-handout-again"][1] == shared[1]
    await attach(db, device, blob_store, tmp_path, made, "kernel", b"kernel", [f"item:{made.systems}"], created_at="2026-09-03T00:30:00.000Z")
    await attach(db, device, blob_store, tmp_path, made, "tagged-scan", b"scan", [f"item:{made.note}"], created_at="2026-05-01T00:30:00.000Z")
    await attach(db, device, blob_store, tmp_path, made, "loose", b"loose", [], created_at="2026-05-02T00:30:00.000Z")
    await index.catch_up(db, blob_store)
    return made


def file_sources(campus, *names):
    return {source for name in names for source in (f"attachment:{campus.files[name][0]}", f"blob:{campus.files[name][1]}")}


async def test_a_course_filter_finds_the_course_what_names_it_and_what_is_about_it_or_its_sessions(db, index, campus):
    assert set(await found(db, index, "트리", filter=Filter(course=campus.algorithms))) == {
        f"item:{campus.algorithms}", f"item:{campus.session}", f"item:{campus.assignment}",
        *file_sources(campus, "session-slides", "shared-handout"),
    }


async def test_a_blob_two_courses_share_is_found_under_both(db, index, campus):
    shared = f"blob:{campus.files['shared-handout'][1]}"

    assert shared in await found(db, index, "shared", filter=Filter(course=campus.algorithms))
    assert shared in await found(db, index, "shared", filter=Filter(course=campus.systems))
    assert f"attachment:{campus.files['shared-handout-again'][0]}" not in await found(db, index, "shared", filter=Filter(course=campus.algorithms))


async def test_a_course_filter_keeps_out_what_belongs_to_another_course_only(db, index, campus):
    assert set(await found(db, index, "트리", filter=Filter(course=campus.systems))) == {
        f"item:{campus.systems}", f"item:{campus.note}",
        *file_sources(campus, "shared-handout-again", "kernel"), f"blob:{campus.files['shared-handout'][1]}",
    }


async def test_a_term_filter_finds_the_term_and_what_belongs_to_its_courses(db, index, campus):
    assert set(await found(db, index, "트리", filter=Filter(term=campus.first_term))) == {
        f"item:{campus.algorithms}", f"item:{campus.session}", f"item:{campus.assignment}",
        *file_sources(campus, "session-slides", "shared-handout"),
    }
    assert set(await found(db, index, "2026", filter=Filter(term=campus.first_term))) == {f"item:{campus.first_term}"}


async def test_a_tag_filter_finds_the_tagged_items_and_the_files_about_them(db, index, campus):
    assert set(await found(db, index, "트리", filter=Filter(tag=campus.tag))) == {f"item:{campus.note}", *file_sources(campus, "tagged-scan")}


async def test_a_kind_filter_finds_items_of_that_kind_or_files(db, index, campus):
    assert set(await found(db, index, "트리", filter=Filter(kind="assignment"))) == {f"item:{campus.assignment}"}
    assert set(await found(db, index, "트리", filter=Filter(kind=FILE_KIND))) == file_sources(campus, *campus.files)


async def test_a_date_range_finds_what_happened_or_falls_due_on_its_days_in_seoul(db, index, campus):
    march = DateRange(date(2026, 3, 16), date(2026, 4, 1))

    assert set(await found(db, index, "트리", filter=Filter(dates=march))) == {
        f"item:{campus.session}", f"item:{campus.assignment}", *file_sources(campus, "session-slides"),
    }
    assert set(await found(db, index, "트리", filter=Filter(dates=DateRange(date(2026, 4, 2), None)))) >= file_sources(campus, "kernel", "loose")
    assert f"item:{campus.assignment}" not in await found(db, index, "트리", filter=Filter(dates=DateRange(None, date(2026, 3, 31))))


async def test_filters_together_let_a_shared_blob_through_only_where_one_holder_meets_them_all(db, index, campus):
    assert set(await found(db, index, "트리", filter=Filter(course=campus.algorithms, kind=FILE_KIND, dates=DateRange(date(2026, 3, 16), None)))) == (
        file_sources(campus, "session-slides")
    )


async def test_an_item_in_the_trash_is_not_found_even_before_the_index_catches_up(db, device, blob_store, index):
    kept, trashed = new_id(), new_id()
    await apply(db, device, create_item(trashed, "휴지통 노트"), create_item(kept, "휴지통 노트 남김"))
    await index.catch_up(db, blob_store)
    await apply(db, device, item_op("delete", trashed))

    assert await found(db, index, "휴지통") == [f"item:{kept}"]
    assert await found(db, index, "휴지통", filter=Filter(kind="note")) == [f"item:{kept}"]


async def test_a_query_wanting_one_hit_passes_over_hits_the_database_no_longer_holds(db, device, blob_store, index):
    first, second, third = new_id(), new_id(), new_id()
    await apply(db, device, create_item(first, "순서표식 순서표식 순서표식"), create_item(second, "순서표식 하나"), create_item(third, "순서표식 둘"))
    await index.catch_up(db, blob_store)
    assert (await found(db, index, "순서표식"))[0] == f"item:{first}"
    await apply(db, device, item_op("delete", first))

    page = await index.query(db, Query.parse("순서표식", limit=1))

    assert [hit.source for hit in page.hits] in ([f"item:{second}"], [f"item:{third}"]) and page.more
    assert not (await index.query(db, Query.parse("순서표식", limit=2))).more


async def test_a_web_snapshot_whose_capture_is_gone_is_not_found(db, device, blob_store, tmp_path, index):
    link = new_id()
    capture = {"id": link, "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "share"}, "links": [], "attachments": [], "url": "https://example.invalid/notice"}
    await apply(db, device, commit(capture))
    page, _ = await extraction(db, blob_store, tmp_path, [("스냅샷 공지 본문", [])], subject_bytes=b"<html>synthetic notice</html>")
    snapshot = web_snapshot(link, page)
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, snapshot["id"]), snapshot))
    await index.catch_up(db, blob_store)
    assert await found(db, index, "스냅샷", filter=Filter(kind=FILE_KIND)) == [f"blob:{page}"]

    await db.write(lambda tx: store.write(tx, EntityRef(Entity.CAPTURE, link), None))

    assert await found(db, index, "스냅샷") == []
    assert await found(db, index, "스냅샷", filter=Filter(kind=FILE_KIND)) == []


async def test_a_file_whose_capture_is_gone_is_not_found_by_its_name_or_its_text(db, device, blob_store, tmp_path, index):
    campus = Campus()
    attachment, sha = await attach(db, device, blob_store, tmp_path, campus, "gone-capture", b"gone", [])
    await index.catch_up(db, blob_store)
    assert set(await found(db, index, "gone", filter=Filter(kind=FILE_KIND))) == {f"attachment:{attachment}", f"blob:{sha}"}
    capture_id = await db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment))["capture_id"])

    await db.write(lambda tx: store.write(tx, EntityRef(Entity.CAPTURE, capture_id), None))

    assert await found(db, index, "gone") == []
    assert await found(db, index, "gone", filter=Filter(kind=FILE_KIND)) == []


async def test_a_one_syllable_query_scanned_without_the_index_keeps_to_the_course_filter(db, index, campus):
    assert set(await found(db, index, "트", filter=Filter(course=campus.algorithms), limit=50)) == {
        f"item:{campus.algorithms}", f"item:{campus.session}", f"item:{campus.assignment}",
        *file_sources(campus, "session-slides", "shared-handout"),
    }


async def test_an_item_about_a_session_belongs_to_its_course_and_one_about_a_term_to_the_term(db, device, blob_store, index, campus):
    of_session, of_term = new_id(), new_id()
    await apply(db, device, create_item(of_session, "덧붙인메모 수업"), create_item(of_term, "덧붙인메모 학기"))
    await apply(db, device, related(f"item:{of_session}", "about", f"item:{campus.session}"), related(f"item:{of_term}", "about", f"item:{campus.first_term}"))
    await index.catch_up(db, blob_store)

    assert await found(db, index, "덧붙인메모", filter=Filter(course=campus.algorithms)) == [f"item:{of_session}"]
    assert set(await found(db, index, "덧붙인메모", filter=Filter(term=campus.first_term))) == {f"item:{of_session}", f"item:{of_term}"}
    assert await found(db, index, "덧붙인메모", filter=Filter(term=campus.second_term)) == []


async def test_a_day_is_counted_in_seoul_where_it_differs_from_the_day_in_utc(db, device, blob_store, tmp_path, index):
    campus, due = Campus(), new_id()
    await apply(db, device, item(due, "task", "자정넘김 과제", {"progress": "inbox"}, due_at="2026-04-01T15:30:00.000Z"))
    await attach(db, device, blob_store, tmp_path, campus, "자정넘김", b"midnight", [], captured_at="2026-04-01T15:30:00.000Z", created_at="2026-04-01T15:31:00.000Z")
    await index.catch_up(db, blob_store)
    seoul, utc = DateRange(date(2026, 4, 2), date(2026, 4, 2)), DateRange(date(2026, 4, 1), date(2026, 4, 1))

    assert set(await found(db, index, "자정넘김", filter=Filter(dates=seoul))) == {f"item:{due}", *file_sources(campus, "자정넘김")}
    assert await found(db, index, "자정넘김", filter=Filter(dates=utc)) == []


@pytest.mark.parametrize("columns", [
    {"all_day": True, "starts_at": seoul_day("2026-05-20"), "ends_at": seoul_day("2026-05-22")},
    {"starts_at": "2026-05-20T01:00:00.000Z", "ends_at": "2026-05-22T09:00:00.000Z"},
], ids=["all-day", "timed"])
async def test_an_event_is_found_on_every_day_from_its_start_to_its_end(db, device, blob_store, index, columns):
    """#10 decision 2: the dates filter counts an Item's days as the agenda places them (agenda.days_of)."""
    festival = new_id()
    await apply(db, device, item(festival, "event", "축제기간 행사", None, **columns))
    await index.catch_up(db, blob_store)

    for day in (20, 21, 22):
        assert await found(db, index, "축제기간", filter=Filter(dates=DateRange(date(2026, 5, day), date(2026, 5, day)))) == [f"item:{festival}"]
    assert await found(db, index, "축제기간", filter=Filter(dates=DateRange(date(2026, 5, 23), None))) == []
    assert await found(db, index, "축제기간", filter=Filter(dates=DateRange(None, date(2026, 5, 19)))) == []


async def test_an_event_ending_at_00_00_in_seoul_is_not_found_on_the_next_day(db, device, blob_store, index):
    """Orchestrator decision 2026-12-05: the dates filter and the planner end a time at 00:00 in Seoul on the day before."""
    late = new_id()
    await apply(db, device, item(late, "event", "자정끝 행사", None, starts_at="2026-05-20T13:00:00.000Z", ends_at="2026-05-20T15:00:00.000Z"))
    await index.catch_up(db, blob_store)

    assert await found(db, index, "자정끝", filter=Filter(dates=DateRange(date(2026, 5, 20), date(2026, 5, 20)))) == [f"item:{late}"]
    assert await found(db, index, "자정끝", filter=Filter(dates=DateRange(date(2026, 5, 21), date(2026, 5, 21)))) == []


async def linked_page_with_a_file(db, device, blob_store, tmp_path, links):
    """A Capture of a url and a file, whose links commit puts on the file alone (A5), and the web snapshot of its page
    with an extraction; the page's Blob."""
    capture_id = new_id()
    attachment = {"id": new_id(), "blob_sha256": await store_bytes(blob_store, tmp_path, b"screenshot"), "role": "photo", "cloud_policy": "local_only"}
    capture = {"id": capture_id, "created_at": "2026-03-20T00:30:00.000Z", "origin": {"type": "share"}, "url": "https://example.invalid/notice",
               "links": [{"type": "about", "to": link} for link in links], "attachments": [attachment]}
    [result] = await apply(db, device, commit(capture))
    assert result["result"] == "applied", result
    page, _ = await extraction(db, blob_store, tmp_path, [("공지본문 스냅샷", [])], subject_bytes=b"<html>synthetic linked notice</html>")
    snapshot = web_snapshot(capture_id, page)
    await db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, snapshot["id"]), snapshot))
    starts = await db.read(lambda snap: {row for (row,) in snap.execute("SELECT json_extract(data, '$.from') FROM relations")})
    assert f"attachment:{attachment['id']}" in starts and f"capture:{capture_id}" not in starts
    return page


async def test_the_web_snapshot_of_a_capture_with_a_file_belongs_where_the_file_s_links_lead(db, device, blob_store, tmp_path, index, campus):
    for_course = await linked_page_with_a_file(db, device, blob_store, tmp_path, [f"item:{campus.session}"])
    for_tag = await linked_page_with_a_file(db, device, blob_store, tmp_path, [f"item:{campus.note}"])
    await index.catch_up(db, blob_store)

    assert await found(db, index, "공지본문", filter=Filter(course=campus.algorithms)) == [f"blob:{for_course}"]
    assert await found(db, index, "공지본문", filter=Filter(tag=campus.tag)) == [f"blob:{for_tag}"]
