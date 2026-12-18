"""fetch.web_snapshot (#63): planned for a link Capture, fetched through the gate from a server the test runs, kept as
a web_snapshot Artifact the file pipeline then reads, and never fetched again once it is held or purged."""

import hashlib
from dataclasses import replace
from datetime import timedelta

import pytest
from campuslife_contracts import validate
from extract_harness import hub_with
from test_capture_commit import blob_store, device
from web_server import PUBLIC, Connector, Resolver, redirect, response, web_server

from campuslife_hub import artifacts, changes, ingest, jobs, purge, web_snapshots, webfetch
from campuslife_hub.artifacts import WEB_SNAPSHOT
from campuslife_hub.extract.extractors import ALL, HTML
from campuslife_hub.extract.framework import IDENTIFY
from campuslife_hub.ingest import INGEST, REPROCESS
from campuslife_hub.jobs import JobState, OutcomeCode, Pipeline
from campuslife_hub.pipelines import build_registry
from campuslife_hub.purge import PurgeHooks
from campuslife_hub.web_snapshots import FETCH, PURGED, WebSnapshots
from campuslife_hub.webfetch import FETCH_LIMITS, Fetched, Gate

__all__ = ["blob_store", "device"]

NOTICE = "장학금 신청 안내\n\n마감은 금요일입니다.".encode()
PAGE = "<html><body><h1>모집</h1><p>신청하세요</p></body></html>".encode()
LIMITS = replace(FETCH_LIMITS, connect_s=2.0, read_s=2.0, total_s=10.0)
WITHOUT_HTML = tuple(extractor for extractor in ALL if extractor is not HTML)
URL = "http://school.test/notice"


def sha(data):
    return hashlib.sha256(data).hexdigest()


def fetching(server):
    """WebSnapshots whose gate resolves school.test to a global address and connects it to the test's server."""
    return lambda files: WebSnapshots(files, LIMITS, gate=lambda: Gate(Resolver({"school.test": [[PUBLIC]]}), Connector(server)))


def text_page(body=NOTICE):
    return response(body=body, headers=(("Content-Type", "text/plain; charset=utf-8"),))


async def reprocess(hub, capture):
    return await hub.db.write(lambda tx: ingest.reprocess(tx, [capture["id"]], now=hub.clock()))


async def feed_artifacts(hub):
    body = await hub.db.read(lambda snap: changes.page(snap, 0, 1000))
    assert validate("sync/changes_page", body) == []
    return [row["data"] for row in body["changes"] if row["entity"] == "artifact" and not row.get("deleted")]


async def status(hub, capture):
    [(_, of)] = hub.registry.capture_statuses
    return await hub.db.read(lambda snap: of(snap, capture["id"]))


async def test_a_link_capture_is_fetched_kept_as_a_web_snapshot_extracted_and_sent_in_the_feed(db, device, blob_store, tmp_path):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)

        await hub.settle()

    [fetch] = await hub.jobs(FETCH)
    assert (fetch.state, fetch.subject_ref, fetch.inputs, fetch.params) == (JobState.SUCCEEDED, f"capture:{capture['id']}", (), {"capture_id": capture["id"]})
    assert fetch.pipeline == Pipeline(f"web_snapshot-1+L{LIMITS.hash8()}")
    [snapshot] = await hub.artifacts("web_snapshot")
    assert validate("artifact/artifact", snapshot) == []
    assert (snapshot["subject_ref"], snapshot["job_key"], snapshot["input_hashes"], snapshot["content_blob"]) == (
        f"capture:{capture['id']}", fetch.job_key, [], sha(NOTICE),
    )
    assert snapshot["fetched"] == {"final_url": URL, "media_type": "text/plain"}
    assert blob_store.path_of(sha(NOTICE)).read_bytes() == NOTICE
    assert [(job.job_type, job.subject_ref, job.state) for job in await hub.jobs() if job.job_type not in (INGEST, FETCH)] == [
        (IDENTIFY, f"blob:{sha(NOTICE)}", JobState.SUCCEEDED), ("extract.text", f"blob:{sha(NOTICE)}", JobState.SUCCEEDED),
    ]
    [extraction] = await hub.artifacts("extraction")
    body, _ = await hub.body(extraction)
    assert [block["text"] for block in body["blocks"]] == ["장학금 신청 안내", "마감은 금요일입니다."]
    assert {(row["artifact_type"], row["id"]) for row in await feed_artifacts(hub)} >= {("web_snapshot", snapshot["id"]), ("extraction", extraction["id"])}
    assert server.requests[0].target == "/notice"


async def test_an_html_page_is_fetched_kept_and_its_text_extracted_by_its_headings_into_the_feed(db, device, blob_store, tmp_path):
    """The page is EUC-KR, as its meta and Content-Type say; neither reaches the extractor, which reads it as CP949
    once it is not UTF-8."""
    page = (
        '<html><head><meta charset="euc-kr"><title>학사 공지</title><script>track()</script></head>'
        "<body><h1>장학금</h1><p>신청은 금요일까지</p><h2>서류</h2><p>신청서</p></body></html>"
    ).encode("cp949")
    async with web_server({"/notice": response(body=page, headers=(("Content-Type", "text/html; charset=euc-kr"),))}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()

    [snapshot] = await hub.artifacts("web_snapshot")
    assert (snapshot["content_blob"], snapshot["fetched"]) == (sha(page), {"final_url": URL, "media_type": "text/html"})
    [read] = await hub.jobs("extract.html")
    assert (read.subject_ref, read.inputs, read.params, read.state) == (f"blob:{sha(page)}", (sha(page),), {}, JobState.SUCCEEDED)
    [extraction] = await hub.artifacts("extraction")
    body, _ = await hub.body(extraction)
    assert validate("artifact/extraction", body) == []
    assert [(block["block_type"], block["text"], block["refs"][0]["heading_path"]) for block in body["blocks"]] == [
        ("paragraph", "학사 공지", []), ("heading", "장학금", []), ("paragraph", "신청은 금요일까지", ["장학금"]),
        ("heading", "서류", ["장학금"]), ("paragraph", "신청서", ["장학금", "서류"]),
    ]
    assert all(block["refs"][0]["blob"] == sha(page) for block in body["blocks"])
    assert {(row["artifact_type"], row["id"]) for row in await feed_artifacts(hub)} >= {("web_snapshot", snapshot["id"]), ("extraction", extraction["id"])}
    said = await status(hub, capture)
    assert (said.detected_mime, said.facts) == ("text/html", ())


async def test_an_xhtml_page_is_read_by_the_html_extractor(db, device, blob_store, tmp_path):
    page = b'<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml"><body><h1>T</h1><p>body<br/>text</p></body></html>'
    async with web_server({"/notice": response(body=page, headers=(("Content-Type", "application/xhtml+xml"),))}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        await hub.capture(url=URL)
        await hub.settle()

    assert [job.state for job in await hub.jobs("extract.html")] == [JobState.SUCCEEDED]
    assert await hub.jobs("extract.text") == []
    [extraction] = await hub.artifacts("extraction")
    body, _ = await hub.body(extraction)
    assert [block["text"] for block in body["blocks"]] == ["T", "body\ntext"]


async def test_a_page_no_extractor_reads_is_kept_and_its_status_says_so(db, device, blob_store, tmp_path):
    async with web_server({"/notice": response(body=PAGE, headers=(("Content-Type", "TEXT/HTML; Charset=UTF-8"),))}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, base=WITHOUT_HTML, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()

    [snapshot] = await hub.artifacts("web_snapshot")
    assert snapshot["fetched"]["media_type"] == "text/html"
    said = await status(hub, capture)
    assert said.detected_mime == "text/html"
    assert "no extractor reads text/html" in said.facts
    assert [(job.job_type, job.state) for job in said.jobs] == [(FETCH, JobState.SUCCEEDED), (IDENTIFY, JobState.SUCCEEDED)]


async def test_the_url_a_redirect_ends_at_is_recorded_in_its_canonical_form(db, device, blob_store, tmp_path):
    """An upper-case scheme and raw UTF-8 in a Location would break the contract's url as they came."""
    async with web_server({"/notice": redirect("HTTP://School.TEST/공지 1?쪽=2"), "/%EA%B3%B5%EC%A7%80%201": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        await hub.capture(url=URL)
        await hub.settle()

    [snapshot] = await hub.artifacts("web_snapshot")
    assert snapshot["fetched"]["final_url"] == "http://school.test/%EA%B3%B5%EC%A7%80%201?%EC%AA%BD=2"
    assert validate("artifact/artifact", snapshot) == []


async def test_a_reader_the_hub_gains_catches_up_on_the_snapshots_it_holds(db, device, blob_store, tmp_path):
    """A Hub that held HTML snapshots before it had the html extractor reads each of them once when it gains it."""
    async with web_server({"/notice": response(body=PAGE)}) as server:
        before = hub_with(db, blob_store, device, tmp_path, base=WITHOUT_HTML, web=fetching(server))
        await before.runner.catch_up()
        await before.capture(url=URL)
        await before.settle()
    assert await before.jobs("extract.html") == []
    after = hub_with(db, blob_store, device, tmp_path, web=fetching(None))

    assert await after.runner.catch_up() == 1
    await after.settle()
    assert await after.runner.catch_up() == 0
    [read] = await after.jobs("extract.html")
    assert (read.subject_ref, read.state) == (f"blob:{sha(PAGE)}", JobState.SUCCEEDED)
    [extraction] = await after.artifacts("extraction")
    body, _ = await after.body(extraction)
    assert [block["text"] for block in body["blocks"]] == ["모집", "신청하세요"]


async def test_a_capture_without_a_url_plans_no_fetch_and_has_no_link_status(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path, web=fetching(None))
    capture = await hub.capture(("a.txt", NOTICE))

    await hub.settle()

    assert await hub.jobs(FETCH) == []
    assert await status(hub, capture) is None


async def test_the_link_status_shows_the_fetch_before_and_after_it_runs(db, device, blob_store, tmp_path):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.runner.run_one()
        before = await status(hub, capture)
        await hub.settle()

    assert (before.detected_mime, before.facts, [(job.job_type, job.state) for job in before.jobs]) == (None, (), [(FETCH, JobState.PENDING)])
    after = await status(hub, capture)
    assert (after.detected_mime, [(job.job_type, job.state) for job in after.jobs]) == (
        "text/plain", [(FETCH, JobState.SUCCEEDED), (IDENTIFY, JobState.SUCCEEDED), ("extract.text", JobState.SUCCEEDED)],
    )


async def test_a_reprocess_of_a_capture_with_a_snapshot_extracts_again_and_does_not_fetch_again(db, device, blob_store, tmp_path):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()

        done = await reprocess(hub, capture)
        await hub.settle()

    assert len(server.requests) == 1
    assert [job.params for job in await hub.jobs(FETCH)] == [{"capture_id": capture["id"]}]
    nonce = {REPROCESS: done.nonce}
    assert [job.params for job in await hub.jobs(IDENTIFY)] == [{}, nonce]
    assert [(job.params, job.state) for job in await hub.jobs("extract.text")][-1] == ({"syntax": "plain", **nonce}, JobState.SUCCEEDED)
    assert len(await hub.artifacts("web_snapshot")) == 1


async def test_a_reprocess_of_a_capture_whose_fetch_failed_fetches_again(db, device, blob_store, tmp_path):
    routes = {"/notice": response(404, b"gone", ())}
    async with web_server(routes) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()
        routes["/notice"] = text_page()

        done = await reprocess(hub, capture)
        await hub.settle()

    assert [(job.params, job.state, job.error) for job in await hub.jobs(FETCH)] == [
        ({"capture_id": capture["id"]}, JobState.FAILED, "http 404"), ({"capture_id": capture["id"], REPROCESS: done.nonce}, JobState.SUCCEEDED, None),
    ]
    assert len(await hub.artifacts("web_snapshot")) == 1


async def test_purging_the_snapshot_takes_its_readings_and_no_reprocess_fetches_the_page_again(db, device, blob_store, tmp_path):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()
        [snapshot] = await hub.artifacts("web_snapshot")

        purged = await purge.purge_blob(db, blob_store, sha(NOTICE), hooks=PurgeHooks())
        await reprocess(hub, capture)
        await hub.settle()

    assert len(server.requests) == 1
    assert purged.target.snapshots_of == (capture["id"],)
    assert snapshot["id"] in purged.target.artifacts
    assert await hub.artifacts() == []
    assert [job.state for job in await hub.jobs(FETCH)] == [JobState.SUCCEEDED]
    assert not blob_store.path_of(sha(NOTICE)).exists()
    said = await status(hub, capture)
    assert (said.facts, [job.job_type for job in said.jobs]) == ((PURGED,), [FETCH])


async def test_a_purge_cancels_the_fetches_still_to_run_for_a_capture_whose_snapshot_goes(db, device, blob_store, tmp_path):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()
        waiting = await hub.db.write(lambda tx: hub.registry.enqueue(tx, web_snapshots.fetch_spec(capture["id"], "a-later-reprocess"), now=hub.clock()))

        purged = await purge.purge_blob(db, blob_store, sha(NOTICE), hooks=PurgeHooks())
        await hub.settle()

    assert waiting.id in purged.cancelled
    assert (await hub.job(waiting.id)).state is JobState.CANCELLED
    assert len(server.requests) == 1
    assert await hub.artifacts("web_snapshot") == []


async def test_purging_a_file_of_a_link_capture_leaves_its_fetch(db, device, blob_store, tmp_path):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(("a.txt", b"attached notes"), url=URL)

        purged = await purge.purge_blob(db, blob_store, sha(b"attached notes"), hooks=PurgeHooks())
        await hub.settle()

    assert purged.target.snapshots_of == ()
    assert [job.state for job in await hub.jobs(FETCH)] == [JobState.SUCCEEDED]
    assert [artifact["subject_ref"] for artifact in await hub.artifacts("web_snapshot")] == [f"capture:{capture['id']}"]


async def test_a_reprocess_while_the_first_fetch_waits_to_be_tried_again_keeps_one_snapshot(db, device, blob_store, tmp_path):
    """The reprocess plans a second fetch, as no snapshot is held yet; once the first one keeps the page, the second
    finds it held when it runs and neither fetches nor records."""
    routes = {"/notice": response(503, b"busy", ())}
    async with web_server(routes) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        capture = await hub.capture(url=URL)
        await hub.settle()
        await reprocess(hub, capture)
        await hub.settle()
        routes["/notice"] = text_page()

        await hub.settle(retries=1)

    assert [job.state for job in await hub.jobs(FETCH)] == [JobState.SUCCEEDED, JobState.SUCCEEDED]
    assert len(await hub.artifacts("web_snapshot")) == 1
    assert len(server.requests) == 3


async def test_a_fetch_that_finds_a_snapshot_recorded_while_it_fetched_records_none(db, device, blob_store, tmp_path):
    """Two fetches of one Capture running at once: the one that records second finds the first's in its transaction."""
    hub = None
    first = {}

    async def meanwhile(_):
        other = await hub.db.write(lambda tx: hub.registry.enqueue(tx, web_snapshots.fetch_spec(first["capture"], "another"), now=hub.clock()))
        content = await hub.store(b"the page as another fetch kept it")
        first["artifact"] = await hub.db.write(lambda tx: artifacts.record(
            tx, other, WEB_SNAPSHOT, content, fetched={"final_url": URL, "media_type": "text/plain"}))
        yield text_page()

    async with web_server({"/notice": meanwhile}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        first["capture"] = (await hub.capture(url=URL))["id"]
        await hub.runner.run_one()
        [fetch] = await hub.jobs(FETCH)

        await hub.runner.run_one()

    assert (await hub.job(fetch.id)).state is JobState.SUCCEEDED
    assert [artifact["id"] for artifact in await hub.artifacts("web_snapshot")] == [first["artifact"]["id"]]


async def test_a_page_that_cannot_be_reached_now_is_tried_again(db, device, blob_store, tmp_path):
    routes = {"/notice": response(503, b"busy", ())}
    async with web_server(routes) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        await hub.capture(url=URL)
        await hub.settle()
        [waiting] = await hub.jobs(FETCH)
        routes["/notice"] = text_page()

        await hub.settle(retries=1)

    assert (waiting.state, waiting.attempts, waiting.error) == (JobState.RETRY_WAIT, 1, "Unreachable: http 503")
    [fetched] = await hub.jobs(FETCH)
    assert (fetched.state, fetched.attempts) == (JobState.SUCCEEDED, 2)


@pytest.mark.parametrize(("url", "outcome"), [
    ("http://127.0.0.1/notice", OutcomeCode.UNSAFE_INPUT),
    ("http://0x7f.1/notice", OutcomeCode.UNSAFE_INPUT),
    ("http://100.100.100.100/", OutcomeCode.UNSAFE_INPUT),
    ("http://user@school.test/notice", OutcomeCode.UNSUPPORTED),
    ("http://school.test:25/", OutcomeCode.UNSUPPORTED),
])
async def test_a_refused_url_fails_with_its_outcome_and_is_not_tried_again(db, device, blob_store, tmp_path, url, outcome):
    async with web_server({"/notice": text_page()}) as server:
        hub = hub_with(db, blob_store, device, tmp_path, web=fetching(server))
        await hub.capture(url=url)
        await hub.settle(retries=1)

    [fetch] = await hub.jobs(FETCH)
    assert (fetch.state, fetch.outcome_code, fetch.attempts) == (JobState.FAILED, outcome, 1)
    assert server.requests == []
    assert await hub.artifacts("web_snapshot") == []


async def test_what_the_contract_still_refuses_fails_unsupported_without_a_retry(db, device, blob_store, tmp_path, monkeypatch):
    async def odd(url, limits, dest, *, gate=None):
        dest.write_bytes(NOTICE)
        return Fetched(dest, "https://school.test/a b", "text/plain")

    monkeypatch.setattr(webfetch, "fetch", odd)
    hub = hub_with(db, blob_store, device, tmp_path, web=fetching(None))
    await hub.capture(url=URL)

    await hub.settle(retries=1)

    [fetch] = await hub.jobs(FETCH)
    assert (fetch.state, fetch.outcome_code, fetch.attempts) == (JobState.FAILED, OutcomeCode.UNSUPPORTED, 1)
    assert await hub.artifacts() == []


async def test_without_web_snapshots_nothing_is_fetched_or_planned(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(url=URL)

    await hub.settle()

    assert [job.job_type for job in await hub.jobs()] == [INGEST]
    assert hub.registry.capture_statuses == ()
    assert FETCH not in build_registry(web_snapshots=False).job_types
    assert capture["url"] == URL


def test_the_default_registry_fetches_and_gives_the_handler_the_whole_bound_and_a_minute():
    registry = build_registry()

    assert registry.pipeline(FETCH) == Pipeline(f"web_snapshot-1+L{FETCH_LIMITS.hash8()}")
    assert registry.timeout(FETCH) == timedelta(seconds=FETCH_LIMITS.total_s + 60)
    assert [name for name, _ in registry.planners] == ["files", "web_snapshots", "lectures", "inbox"]


async def test_the_fetch_job_reads_no_blob(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path, web=fetching(None))
    capture = await hub.capture(url=URL)
    await hub.runner.run_one()

    [fetch] = await hub.jobs(FETCH)
    assert fetch.inputs == ()
    assert jobs.job_key(web_snapshots.fetch_spec(capture["id"]), hub.registry.pipeline(FETCH)) == fetch.job_key
