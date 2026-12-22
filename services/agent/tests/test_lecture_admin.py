"""Lecture sessions and their AI notes on the local UI (#8 PR4a; decisions 21, 22, 24, 25 and 27): a session's note with
its evidence played where it points, forked into a Note of the user's own, and written again on request.

Every recording, photo and reply is synthetic, answered by the fake provider.
"""

import html
import json
from decimal import Decimal

import pytest
from fake_provider import FakeProvider
from jpeg_files import camera_photo
from test_admin import ORIGIN
from lecture_harness import PHOTO_AT_NS, PHOTO_TEXT, SEGMENT_0, SEGMENT_1, WHOLE_IMAGE, admin_client, answering, block, form_of, lecture_hub, new_id

from campuslife_contracts import validate
from campuslife_hub import artifacts, evidence, media, mutations, purge, qa, store
from campuslife_hub.admin_auth import PAGE_HEADERS
from campuslife_hub.evidence import FileOnly, Picture, Playable, Unplaceable
from campuslife_hub.jobs import JobState
from campuslife_hub.lecture_admin import fork_body
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, TRANSCRIBE
from campuslife_hub.purge import PurgeHooks
from campuslife_hub.store import Entity, EntityRef
from campuslife_hub.providers import Capability, ProviderFailed, Route
from campuslife_hub.providers import settings as provider_settings

EVIL = '<script>alert(1)</script>"><img src=x onerror=alert(2)>'


def media_time(start_ms, end_ms, *, capture=None, blob=None):
    anchor = {"capture": capture} if capture is not None else {"blob": blob}
    return {"v": 1, "kind": "media_time", **anchor, "start_ms": start_ms, "end_ms": end_ms}


def whole(photo_sha):
    return {"v": 1, "kind": "image_region", "blob": photo_sha, "box": WHOLE_IMAGE}


def ids(capture):
    return [attachment["id"] for attachment in capture["attachments"]]


def blobs(capture):
    return [attachment["blob_sha256"] for attachment in capture["attachments"]]


async def current_note(hub, session):
    return await hub.core.db.read(lambda snap: artifacts.current(snap, f"item:{session}", LECTURE_NOTE))


async def placed(hub, locator):
    return await hub.core.db.read(lambda snap: evidence.place(snap, locator))


async def committed(hub, *attachments, session=None, filename=None, attachment_ids=None):
    """A Capture of files with the given (role, declared_mime, bytes), about session when one is given, each named
    filename when one is given and with attachment_ids, in order, when they are given."""
    capture = {"id": new_id(), "created_at": "2026-03-02T00:50:00.000Z", "origin": {"type": "share"}, "links": [], "attachments": [
        {"id": attachment_ids[index] if attachment_ids else new_id(), "blob_sha256": (await hub.core.blobs.put_bytes(data)).sha256, "role": role,
         "declared_mime": mime, "cloud_policy": "cloud_allowed", **({"original_filename": filename} if filename else {})}
        for index, (role, mime, data) in enumerate(attachments)
    ]}
    if session is not None:
        capture["links"].append({"type": "about", "to": f"item:{session}"})
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "capture.commit", "capture": capture}], hub.core.hub_device)
    assert result["result"] == "applied", result
    return capture


# 1. Nothing a model or a user wrote runs on the page.

async def test_a_notes_text_quiz_and_title_are_escaped_on_the_session_page_and_in_its_fork(tmp_path):
    note = {"blocks": [
        block("heading", EVIL),
        block("paragraph", EVIL, "B:1"),
        block("quiz", EVIL, "B:2", choices=[EVIL, "둘째"], answer=0, explanation=EVIL),
        block("question", EVIL),
    ], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as hub:
        session = await hub.session(await hub.course(EVIL), title=EVIL)
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        written = await current_note(hub, session)
        await hub.core.db.write(lambda tx: tx.execute("UPDATE artifacts SET data = json_set(data, '$.model', ?) WHERE id = ?", (EVIL, written["id"])))
        async with admin_client(hub) as client:
            listed = await client.get("/lectures")
            shown = await client.get(f"/lectures/{session}")
            forked = await client.post(f"/lectures/{session}/fork", data=form_of(shown, f"/lectures/{session}/fork"), headers=ORIGIN)
            fork = await client.get(forked.headers["location"])
            with_fork = await client.get(f"/lectures/{session}")

    assert shown.status_code == 200 and forked.status_code == 303
    assert f"{EVIL} 노트".replace("<", "&lt;").replace(">", "&gt;").replace('"', "&quot;") in with_fork.text
    for page in (listed, shown, fork, with_fork):
        assert "<script>" not in page.text and "<img src=x" not in page.text, page.text
        assert "&lt;script&gt;alert(1)&lt;/script&gt;&quot;&gt;&lt;img src=x onerror=alert(2)&gt;" in page.text
    assert shown.text.count("&lt;script&gt;") >= 6


# 2. Evidence plays where it is: the media route.

async def test_a_recording_is_sent_inline_with_its_byte_ranges_and_cannot_run_in_this_origin(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        [segment] = ids(recording)
        size = hub.core.blobs.path_of(blobs(recording)[0]).stat().st_size
        async with admin_client(hub) as client:
            whole_file = await client.get(f"/attachments/{segment}/media")
            part = await client.get(f"/attachments/{segment}/media", headers={"range": "bytes=0-9"})
            past = await client.get(f"/attachments/{segment}/media", headers={"range": f"bytes={size + 10}-{size + 20}"})
            download = await client.get(f"/attachments/{segment}/original")

    assert whole_file.status_code == 200 and len(whole_file.content) == size
    assert whole_file.headers["content-type"] == "audio/wav"
    assert not whole_file.headers.get("content-disposition", "inline").startswith("attachment")
    assert whole_file.headers["x-content-type-options"] == "nosniff"
    assert whole_file.headers["content-security-policy"] == "sandbox"
    assert part.status_code == 206 and part.headers["content-range"] == f"bytes 0-9/{size}" and len(part.content) == 10
    assert past.status_code == 416
    assert download.headers["content-type"] == "application/octet-stream"
    assert download.headers["content-disposition"].startswith("attachment")


@pytest.mark.parametrize("mime", ["image/svg+xml", "text/html", "application/pdf", "audio/x-unknown"])
async def test_a_file_of_a_type_a_browser_would_run_or_cannot_play_is_not_sent_for_playing(tmp_path, mime):
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", mime, b"<svg xmlns='http://www.w3.org/2000/svg'><script>alert(1)</script></svg>"))
        async with admin_client(hub) as client:
            response = await client.get(f"/attachments/{ids(capture)[0]}/media")

    assert response.status_code == 415
    assert "<script>" not in response.text


async def test_what_the_hub_read_of_a_files_bytes_decides_over_what_it_was_sent_as(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", "image/png", b"<svg/>"), ("file", "application/octet-stream", b"RIFF"))
        disguised, recognised = capture["attachments"]
        await hub.core.db.write(lambda tx: (media.set_detected_mime(tx, disguised, "image/svg+xml"), media.set_detected_mime(tx, recognised, "audio/wav")))
        async with admin_client(hub) as client:
            refused = await client.get(f"/attachments/{disguised['id']}/media")
            played = await client.get(f"/attachments/{recognised['id']}/media")

    assert refused.status_code == 415
    assert (played.status_code, played.headers["content-type"]) == (200, "audio/wav")


@pytest.mark.parametrize("mime", ["audio/mp4", "audio/mpeg", "audio/wav", "audio/ogg", "audio/webm", "audio/flac", "video/mp4", "video/webm",
                                  "image/jpeg", "image/png", "image/gif", "image/webp"])
async def test_each_type_on_the_list_is_sent_as_itself(tmp_path, mime):
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", mime, b"synthetic media"))
        async with admin_client(hub) as client:
            response = await client.get(f"/attachments/{ids(capture)[0]}/media")

    assert response.status_code == 200
    assert response.headers["content-type"] == mime


async def test_a_purged_recording_or_an_unknown_attachment_is_not_found_and_without_a_session_nothing_is_sent(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_1,))
        [segment] = ids(recording)
        async with admin_client(hub, logged_in=False) as stranger:
            anonymous = await stranger.get(f"/attachments/{segment}/media")
        await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(recording)[0], delete_items=[], hooks=PurgeHooks())
        async with admin_client(hub) as client:
            purged = await client.get(f"/attachments/{segment}/media")
            unknown = await client.get(f"/attachments/{new_id()}/media")

    assert anonymous.status_code == 401
    assert (purged.status_code, unknown.status_code) == (404, 404)


# 3. A page lets media of this origin play.

async def test_a_page_lets_its_audio_and_pictures_load_from_the_hub_alone(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        async with admin_client(hub) as client:
            response = await client.get(f"/lectures/{session}")

    policy = response.headers["content-security-policy"]
    assert "media-src 'self'" in policy.split("; ")
    assert policy.startswith("default-src 'none'")
    assert policy == PAGE_HEADERS["content-security-policy"]


# 4. #t=: where a Locator plays.

async def test_a_place_on_the_recording_plays_in_the_segment_it_falls_in_from_that_segments_own_time(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), photos=[(camera_photo(), PHOTO_AT_NS)])
        capture = recording["id"]
        first, second, photo = ids(recording)
        later = await placed(hub, media_time(100_000, 140_000, capture=capture))
        at_the_start = await placed(hub, media_time(100_000, 100_000, capture=capture))
        just_before = await placed(hub, media_time(99_999, 99_999, capture=capture))
        across = await placed(hub, media_time(90_000, 110_000, capture=capture))
        the_shutter = await placed(hub, media_time(120_000, 120_000, capture=capture))
        on_a_segment = await placed(hub, media_time(45_990, 100_000, blob=blobs(recording)[0]))
        the_photo = await placed(hub, whole(blobs(recording)[2]))

    assert later == Playable(second, Decimal("0"), Decimal("40"))
    assert at_the_start == Playable(second, Decimal("0"), Decimal("0"))
    assert just_before == Playable(first, Decimal("99.999"), Decimal("99.999"))
    assert across == Playable(first, Decimal("90"), Decimal("100"))
    assert the_shutter == Playable(second, Decimal("20"), Decimal("20"))
    assert on_a_segment == Playable(first, Decimal("45.99"), Decimal("100"))
    assert the_photo == Picture(photo)


async def test_the_session_page_plays_each_place_the_note_cites_and_shows_the_photo(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        first, second, photo = ids(recording)
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert f'<audio controls preload="none" src="/attachments/{second}/media#t=0,40">' in page
    assert f'src="/attachments/{second}/media#t=20"' in page
    assert f'src="/attachments/{first}/media#t=0,45.99"' in page
    assert f'<img src="/attachments/{photo}/media"' in page
    assert "<script" not in page


async def test_a_place_that_cannot_be_played_says_why_and_a_file_without_a_time_is_offered_as_a_file(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        untimed = await hub.recording(await hub.session(), with_timeline=False)
        timed = await hub.recording(await hub.session())
        handout = await committed(hub, ("file", "application/pdf", b"%PDF-1.4 synthetic"))
        no_timeline = await placed(hub, media_time(1_000, 2_000, capture=untimed["id"]))
        unknown_capture = await placed(hub, media_time(1_000, 2_000, capture=new_id()))
        unknown_blob = await placed(hub, media_time(1_000, 2_000, blob="0" * 64))
        a_page = await placed(hub, {"v": 1, "kind": "pdf_page", "blob": blobs(handout)[0], "page": 2})
        await purge.purge_blob(hub.core.db, hub.core.blobs, blobs(timed)[0], delete_items=[], hooks=PurgeHooks())
        in_a_purged_segment = await placed(hub, media_time(1_000, 2_000, capture=timed["id"]))
        after_it = await placed(hub, media_time(120_000, 121_000, capture=timed["id"]))

    assert isinstance(no_timeline, Unplaceable) and "timeline" in no_timeline.reason
    assert isinstance(unknown_capture, Unplaceable) and isinstance(unknown_blob, Unplaceable)
    assert a_page == FileOnly(ids(handout)[0], "p.2")
    assert isinstance(in_a_purged_segment, Unplaceable)
    assert after_it == Playable(ids(timed)[1], Decimal("20"), Decimal("21"))


# 5. What a note does not rest on, and what it warns of.

async def test_a_block_with_no_evidence_says_so_and_each_warning_is_a_sentence(tmp_path):
    from jpeg_files import APP0, DHT, DQT, SOF0, jpeg

    heic = b"\x00\x00\x00\x18ftypheic\x00\x00\x00\x00mif1heic" + b"\x00" * 32
    note = {"blocks": [
        block("heading", "근거 없는 제목"),
        block("paragraph", "인용이 틀린 문단", "B:99"),
        block("table", "모르는 블록"),
    ], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.photos(session, jpeg(APP0, DQT, SOF0, DHT, scan=b"\x05"), policy="blocked")
        await hub.photos(session, heic)
        await hub.settle()
        body = await hub.body(await current_note(hub, session))
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert {each["code"] for each in body["warnings"]} == {"inputs_excluded", "inputs_unprocessed", "citations_refused", "blocks_refused"}
    assert page.count("근거 없음") == 2
    assert "1개 제외" in page
    assert "1 input the Hub could not read is not in this note" in page
    assert "1 citation the Hub could not check was taken out" in page
    assert "1 block the Hub could not read is left out" in page


async def test_a_block_or_warning_of_a_type_this_hub_does_not_know_is_shown_plainly(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        note = await current_note(hub, session)
        newer = {"v": 1, "blocks": [{"id": "a" * 64, "block_type": "diagram", "text": "도식 <b>", "refs": []}],
                 "warnings": [{"code": "future_<code>", "payload": {"count": 3}}]}
        content = await hub.core.blobs.put_bytes(json.dumps(newer).encode())
        await hub.core.db.write(lambda tx: tx.execute(
            "UPDATE artifacts SET data = json_set(data, '$.content_blob', ?) WHERE id = ?", (content.sha256, note["id"])))
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert "도식 &lt;b&gt;" in page and "diagram" in page
    assert "future_&lt;code&gt;" in page
    assert "근거 없음" in page


# 6. Fork: the note as a Note of the user's own.

FORKED_BODY = (
    "## 이진 트리\n\n"
    "삽입은 루트에서 비교하며 내려가 리프에 붙인다.[^1]\n\n"
    "Q. 삽입 뒤 트리가 한쪽으로 기울면 무엇이 느려지는가?[^2]\n\n"
    "균형 잡힌 이진 탐색 트리의 탐색 시간은?\n1. O(1)\n2. O(log n)\n정답: 2\n해설: 높이가 log n이다.[^3]"
)


async def test_a_fork_is_a_note_of_the_blocks_in_order_with_a_footnote_for_each_block_that_cites(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(title="3주차")
        recording = await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        note = await current_note(hub, session)
        body = await hub.body(note)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/fork")
            first = await client.post(f"/lectures/{session}/fork", data=form, headers=ORIGIN)
            again = await client.post(f"/lectures/{session}/fork", data=form, headers=ORIGIN)
            forks = [item for item in await hub.items() if item["kind"] == "note"]
            item_page = (await client.get(first.headers["location"])).text
            session_page = (await client.get(f"/lectures/{session}")).text
        plan = await hub.core.db.read(lambda snap: purge.plan(snap, blobs(recording)[1]))

    [fork] = forks
    assert first.status_code == 303 and first.headers["location"] == f"/items/{fork['id']}"
    assert again.status_code == 200 and "sent before" in again.text
    assert fork["title"] == "3주차 노트"
    assert fork["body"] == FORKED_BODY
    paragraph, question, quiz = body["blocks"][1:]
    assert fork["fields"] == {"forked_from_artifact": note["id"], "refs": [
        {"key": "1", "locators": paragraph["refs"]}, {"key": "2", "locators": question["refs"]}, {"key": "3", "locators": quiz["refs"]},
    ]}
    create = {"mutation_id": new_id(), "op": "create", "entity": "item", "id": fork["id"],
              "data": {key: fork[key] for key in ("kind", "title", "body", "fields")}}
    assert validate("mutation/mutation", create) == []
    assert [each.id for each in plan.dependents] == [fork["id"]]
    assert "/media#t=0,40" in item_page and "새 버전 있음" not in item_page
    assert f'href="/items/{fork["id"]}"' in session_page


async def test_a_footnote_mark_the_model_wrote_does_not_reach_the_fork_as_a_mark(tmp_path):
    note = {"blocks": [block("paragraph", "참고[^9] 그리고 [^x 끝", "B:1"), block("question", "왜 [^ 인가?")], "suggestions": []}
    async with lecture_hub(tmp_path, answer=answering(note)) as hub:
        session = await hub.session(title="4주차")
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            await client.post(f"/lectures/{session}/fork", data=form_of(shown, f"/lectures/{session}/fork"), headers=ORIGIN)
        [fork] = [item for item in await hub.items() if item["kind"] == "note"]

    assert fork["body"] == "참고 그리고 [ ^x 끝[^1]\n\nQ. 왜 [ ^ 인가?"
    assert [ref["key"] for ref in fork["fields"]["refs"]] == ["1"]


async def test_a_fork_of_a_note_a_newer_one_replaced_says_there_is_a_new_version(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            forked = await client.post(f"/lectures/{session}/fork", data=form_of(shown, f"/lectures/{session}/fork"), headers=ORIGIN)
            regenerated = await client.post(f"/lectures/{session}/regenerate", data=form_of(shown, f"/lectures/{session}/regenerate"),
                                            headers=ORIGIN)
            await hub.settle()
            item_page = (await client.get(forked.headers["location"])).text

    assert regenerated.status_code == 303
    assert "새 버전 있음" in item_page
    assert f'href="/lectures/{session}"' in item_page


async def test_a_card_of_a_note_is_not_one_of_my_notes_and_says_when_there_is_a_new_version(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        [note] = await hub.artifacts("lecture_note")
        card_id = await hub._created({"kind": "flashcard", "title": "스택의 연산은?", "fields": {"forked_from_artifact": note["id"]}})
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            before = (await client.get(f"/items/{card_id}")).text
            await client.post(f"/lectures/{session}/regenerate", data=form_of(shown, f"/lectures/{session}/regenerate"), headers=ORIGIN)
            await hub.settle()
            after = (await client.get(f"/items/{card_id}")).text

    assert "스택의 연산은?" not in shown.text and "My notes" not in shown.text
    assert "새 버전 있음" not in before and "새 버전 있음" in after


# 7. 다시 만들기: the note alone, written again.

async def test_regenerating_writes_a_new_note_under_a_new_job_key_from_the_same_transcripts(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        before = await current_note(hub, session)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/regenerate")
            sent = await client.post(f"/lectures/{session}/regenerate", data=form, headers=ORIGIN)
            again = await client.post(f"/lectures/{session}/regenerate", data=form, headers=ORIGIN)
            await hub.settle()
            after_page = (await client.get(f"/lectures/{session}")).text
        notes = await hub.jobs(NOTE)
        after = await current_note(hub, session)
        transcribing = await hub.jobs(TRANSCRIBE)

    assert "다시 만들기" in shown.text
    assert sent.status_code == 303 and again.status_code == 303
    assert [job.state for job in notes] == [JobState.SUCCEEDED] * 2
    assert notes[1].params["reprocess"] == form["nonce"] and "reprocess" not in notes[0].params
    assert notes[1].job_key != notes[0].job_key
    assert [job.state for job in transcribing] == [JobState.SUCCEEDED]
    assert len(hub.sent(Capability.TRANSCRIBE)) == 2 and len(hub.sent(Capability.GENERATE)) == 2
    assert after["id"] != before["id"] and after["job_key"] == notes[1].job_key
    assert f"?version={before['id']}" in after_page


async def test_a_note_still_being_written_or_waiting_is_not_regenerated(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            await client.post(f"/lectures/{session}/regenerate", data=form_of(shown, f"/lectures/{session}/regenerate"), headers=ORIGIN)
            waiting = await client.get(f"/lectures/{session}")
            stale = {**form_of(shown, f"/lectures/{session}/regenerate"), "nonce": new_id()}
            refused = await client.post(f"/lectures/{session}/regenerate", data=stale, headers=ORIGIN)
            notes = await hub.jobs(NOTE)
            await hub.core.db.write(lambda tx: provider_settings.set_confirm_each_send(tx, True))
            await hub.settle()
            blocked = await client.get(f"/lectures/{session}")
            refused_blocked = await client.post(f"/lectures/{session}/regenerate", data={**stale, "nonce": new_id()}, headers=ORIGIN)
        states = [job.state for job in await hub.jobs(NOTE)]

    assert f'action="/lectures/{session}/regenerate"' not in waiting.text and "pending" in waiting.text
    assert refused.status_code == 409 and refused_blocked.status_code == 409
    assert len(notes) == 2
    assert states == [JobState.SUCCEEDED, JobState.BLOCKED]
    assert f'action="/lectures/{session}/regenerate"' not in blocked.text
    assert "blocked" in blocked.text and 'href="/jobs"' in blocked.text


async def test_a_session_whose_inputs_are_not_settled_has_no_note_to_regenerate(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_0,))
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")
            refused = await client.post(f"/lectures/{session}/regenerate", data={"nonce": new_id()}, headers=ORIGIN)
        notes = await hub.jobs(NOTE)

    assert f'action="/lectures/{session}/regenerate"' not in page.text
    assert refused.status_code == 409 and notes == []


# Quotes: what was heard at a place the note cites, and what a photo shows.

async def test_the_note_and_its_suggestion_quote_what_was_heard_and_seen_where_they_cite(tmp_path):
    """#8 decision 22: the blocks of the current transcript and photo description whose place meets a Locator are
    quoted beside it, on the session page and on the review page of the Suggestion the note made."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        [proposed] = await hub.suggestions()
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text
            review = (await client.get(f"/suggestions/{proposed['id']}")).text

    assert "<blockquote>45990 ms 동안 말한 내용</blockquote>" in page
    assert "<blockquote>40000 ms 동안 말한 내용</blockquote>" in page
    assert f"<blockquote>{PHOTO_TEXT}</blockquote>" in page
    assert "<blockquote>54010 ms 동안 말한 내용</blockquote>" in page
    assert "<blockquote>30000 ms 동안 말한 내용</blockquote>" not in page
    assert "<blockquote>30000 ms 동안 말한 내용</blockquote>" in review
    assert review.count("<blockquote>") == 1



# Fix 1 of the review of #157.

async def test_what_a_model_heard_and_a_files_name_are_escaped_beside_the_evidence(tmp_path):
    """The quotes come from a speech or vision model and the name from a phone: neither runs on the page."""
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", "audio/wav", b"RIFF synthetic"), filename=EVIL)
        place = media_time(0, 1_000, blob=blobs(capture)[0])
        drawn = await hub.core.db.read(lambda snap: evidence.html(snap, [place], {evidence.said(place): [evidence.Quote(EVIL)]}))

    assert "<script>" not in drawn and "<img src=x" not in drawn, drawn
    assert drawn.count("&lt;script&gt;alert(1)&lt;/script&gt;&quot;&gt;&lt;img src=x onerror=alert(2)&gt;") == 2


async def test_a_transcript_block_is_quoted_where_a_place_overlaps_it_and_not_where_it_only_touches_it(tmp_path):
    """#8 decision 22: a block whose span overlaps the Locator's is quoted, not only one whose span is the same."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session())
        await hub.settle()
        inside = media_time(110_000, 120_000, capture=recording["id"])
        up_to_a_cut = media_time(20_000, 45_990, blob=blobs(recording)[0])
        quotes = await evidence.quotes(hub.core, [inside, up_to_a_cut])

    assert quotes == {evidence.said(inside): [evidence.Quote("40000 ms 동안 말한 내용")], evidence.said(up_to_a_cut): [evidence.Quote("45990 ms 동안 말한 내용")]}


async def test_an_extraction_block_is_quoted_only_where_it_rests_on_the_very_same_place(tmp_path):
    """#10 decision 7 stays: an OCR block is quoted for its own place, not for an overlapping box nor for the whole image."""
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", "image/png", b"synthetic scan"))
        sha = blobs(capture)[0]
        region = lambda box: {"v": 1, "kind": "image_region", "blob": sha, "box": box}  # noqa: E731
        body = {"v": 1, "blocks": [
            {"id": "b" * 64, "block_type": "paragraph", "text": "왼쪽 위", "refs": [region([0, 0, 0.5, 0.5])]},
            {"id": "c" * 64, "block_type": "paragraph", "text": "오른쪽 아래", "refs": [region([0.5, 0.5, 0.5, 0.5])]},
        ]}
        content = await hub.core.blobs.put_bytes(json.dumps(body).encode())
        extraction = {"id": new_id(), "artifact_type": "extraction", "subject_ref": f"blob:{sha}", "job_key": "e" * 64, "pipeline_version": "extract-1",
                      "input_hashes": [sha], "content_blob": content.sha256, "created_at": "2026-03-02T01:00:00.000Z"}
        await hub.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, extraction["id"]), extraction))
        same, overlapping = region([0, 0, 0.5, 0.5]), region([0.25, 0.25, 0.5, 0.5])
        boxless = {"v": 1, "kind": "image_region", "blob": sha}
        quotes = await evidence.quotes(hub.core, [same, overlapping, boxless])

    assert quotes == {evidence.said(same): [evidence.Quote("왼쪽 위")]}


async def test_a_fork_of_a_quiz_the_contract_lets_go_without_choices_writes_its_question_alone(tmp_path):
    """A quiz block needs no payload under the contract: its fork is its text, with no choice or answer made up."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        note = await current_note(hub, session)
        body = await hub.body(note)
        quiz = next(each for each in body["blocks"] if each["block_type"] == "quiz")
        quiz.pop("payload")
        assert validate("artifact/lecture_note", body) == []
        content = await hub.core.blobs.put_bytes(json.dumps(body).encode())
        await hub.core.db.write(lambda tx: tx.execute(
            "UPDATE artifacts SET data = json_set(data, '$.content_blob', ?) WHERE id = ?", (content.sha256, note["id"])))
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            forked = await client.post(f"/lectures/{session}/fork", data=form_of(shown, f"/lectures/{session}/fork"), headers=ORIGIN)
        [fork] = [item for item in await hub.items() if item["kind"] == "note"]

    assert shown.status_code == 200 and forked.status_code == 303, forked.text
    assert fork["body"].endswith("\n\n균형 잡힌 이진 탐색 트리의 탐색 시간은?[^2]")


async def test_a_note_job_waiting_to_try_again_is_not_regenerated(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            await client.post(f"/lectures/{session}/regenerate", data=form_of(shown, f"/lectures/{session}/regenerate"), headers=ORIGIN)
            hub.provider.fail = ProviderFailed("the provider did not answer this time")
            await hub.settle()
            waiting = await client.get(f"/lectures/{session}")
            refused = await client.post(f"/lectures/{session}/regenerate", data={"nonce": new_id()}, headers=ORIGIN)
        states = [job.state for job in await hub.jobs(NOTE)]

    assert states == [JobState.SUCCEEDED, JobState.RETRY_WAIT]
    assert f'action="/lectures/{session}/regenerate"' not in waiting.text and "retry_wait" in waiting.text
    assert refused.status_code == 409


async def test_a_fork_of_an_older_note_is_listed_on_the_session_page(tmp_path):
    """#8 decision 25: the session page finds the forks of every note of the session, not of the current one alone."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        older = await current_note(hub, session)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            await client.post(f"/lectures/{session}/regenerate", data=form_of(shown, f"/lectures/{session}/regenerate"), headers=ORIGIN)
            await hub.settle()
            forked = await client.post(f"/lectures/{session}/fork", data={"seed": new_id(), "artifact": older["id"]}, headers=ORIGIN)
            page = (await client.get(f"/lectures/{session}")).text

    assert forked.status_code == 303
    assert f'href="{forked.headers["location"]}"' in page


async def test_a_type_the_hub_read_with_parameters_or_capitals_is_played_as_its_plain_type(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", "application/octet-stream", b"synthetic m4a"))
        [attachment] = capture["attachments"]
        await hub.core.db.write(lambda tx: media.set_detected_mime(tx, attachment, "Audio/MP4; codecs=mp4a.40.2"))
        async with admin_client(hub) as client:
            response = await client.get(f"/attachments/{attachment['id']}/media")

    assert (response.status_code, response.headers["content-type"]) == (200, "audio/mp4")


async def test_a_place_on_a_file_held_twice_plays_from_the_attachment_the_hub_can_play(tmp_path):
    first, second = "00000000-0000-4000-8000-000000000001", "00000000-0000-4000-8000-000000000002"
    async with lecture_hub(tmp_path) as hub:
        capture = await committed(hub, ("file", "application/octet-stream", b"RIFF same"), ("file", "audio/wav", b"RIFF same"), attachment_ids=[first, second])
        played = await placed(hub, media_time(1_000, 2_000, blob=blobs(capture)[0]))

    assert played == Playable(second, Decimal("1"), Decimal("2"))


async def test_an_answers_citation_on_a_recording_plays_where_it_points(tmp_path, monkeypatch):
    """#11's citations show evidence through the evidence module, so one on a recording plays at its place."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), segments=(SEGMENT_0, SEGMENT_1))
        place = media_time(110_000, 120_000, capture=recording["id"])

        async def answered(*_, **__):
            return qa.Answer((("들은 내용", 1),), (qa.Cited(1, "B:1", (place,)),), 0, 0, None, ())

        monkeypatch.setattr(qa, "ask", answered)
        async with admin_client(hub) as client:
            page = (await client.post("/ask", headers=ORIGIN, data={"nonce": new_id(), "q": "무엇을 말했나?"})).text

    assert f'src="/attachments/{ids(recording)[1]}/media#t=10,20"' in page


async def test_a_fork_whose_create_breaks_the_contract_is_refused_before_anything_is_sent(tmp_path, monkeypatch):
    """A note cites a place of a kind a Note's refs may not hold: the create is checked and refused, not sent."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        note = await current_note(hub, session)
        body = await hub.body(note)
        body["blocks"][1]["refs"] = [{"v": 1, "kind": "hologram", "blob": "0" * 64}]
        content = await hub.core.blobs.put_bytes(json.dumps(body).encode())
        await hub.core.db.write(lambda tx: tx.execute(
            "UPDATE artifacts SET data = json_set(data, '$.content_blob', ?) WHERE id = ?", (content.sha256, note["id"])))
        sent = []
        applying = mutations.apply

        async def counted(*args, **kwargs):
            sent.append(args[1])
            return await applying(*args, **kwargs)

        monkeypatch.setattr(mutations, "apply", counted)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            forked = await client.post(f"/lectures/{session}/fork", data=form_of(shown, f"/lectures/{session}/fork"), headers=ORIGIN)
        forks = [item for item in await hub.items() if item["kind"] == "note"]

    assert forked.status_code == 400 and "Nothing was written" in forked.text
    assert sent == [] and forks == []


# The re-review of #157: what PR4a left unguarded.

async def test_a_part_of_a_photo_quotes_the_description_of_the_whole_photo(tmp_path):
    """#8 decision 22: an image_description block whose box overlaps the place is quoted, not only one with the same box."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        part = {"v": 1, "kind": "image_region", "blob": blobs(recording)[2], "box": [0.25, 0.25, 0.5, 0.5]}
        quotes = await evidence.quotes(hub.core, [part])

    assert quotes == {evidence.said(part): [evidence.Quote(PHOTO_TEXT)]}


async def test_a_point_on_a_recording_quotes_the_transcript_block_it_falls_in(tmp_path):
    """#8 decision 22: a point (start = end), as a photo's place on the recording is, meets the span it is in."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session())
        await hub.settle()
        point = media_time(120_000, 120_000, capture=recording["id"])
        quotes = await evidence.quotes(hub.core, [point])

    assert quotes == {evidence.said(point): [evidence.Quote("40000 ms 동안 말한 내용")]}


def test_a_footnote_mark_a_model_wrote_in_a_quizs_choice_or_explanation_is_taken_out_of_the_fork():
    """#8 decision 25 holds in a quiz's choices and explanation as in its text: otherwise the fork Note reads the model's
    mark as a citation of its own refs."""
    quiz = {"id": "a" * 64, "block_type": "quiz", "text": "탐색 시간은?", "refs": [{"v": 1, "kind": "document", "blob": "0" * 64}],
            "payload": {"choices": ["O(1)[^1]", "O(log n) [^x"], "answer": 1, "explanation": "높이가 log n이다[^1]."}}
    body, refs = fork_body([quiz])

    assert body == "탐색 시간은?\n1. O(1)\n2. O(log n) [ ^x\n정답: 2\n해설: 높이가 log n이다.[^1]"
    assert [ref["key"] for ref in refs] == ["1"]


async def test_a_fork_names_a_note_of_the_session_it_is_posted_to(tmp_path):
    """A fork posted to one session's page with another session's note is refused: the title would be the wrong session's."""
    async with lecture_hub(tmp_path) as hub:
        first, second = await hub.session(title="1주차"), await hub.session(title="2주차")
        await hub.recording(first, segments=(SEGMENT_1,))
        await hub.settle()
        note = await current_note(hub, first)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{first}"), f"/lectures/{first}/fork")
            forked = await client.post(f"/lectures/{second}/fork", data=form, headers=ORIGIN)
        notes = [item for item in await hub.items() if item["kind"] == "note"]

    assert form["artifact"] == note["id"]
    assert forked.status_code == 404 and notes == []


# #203 decision 1: why a session has no note is said by lectures in one place, and the page and 다시 만들기 read it.

WRITTEN_ONCE_READ = "No note is planned yet: it is written once every recording and photo of the session has been read"
HELD_BY_ITS_POLICY = "No note is planned: what the session has read is held back from the note's provider by its policy"


def heard_here(capability, payload):
    return f"연결리스트 {payload.duration_ms} ms" if capability is Capability.TRANSCRIBE else answering()(capability, payload)


def main_text(page) -> str:
    return html.unescape(page.text.split("<main>")[1])


async def test_a_session_whose_one_recording_was_heard_here_but_may_not_go_to_the_cloud_note_says_its_policy_holds_the_note(tmp_path):
    """R1: the recording is read, on this computer, and its local_only keeps it from the cloud note's provider, so no
    note is planned; the page says that, not that the session is still being read, and 다시 만들기 answers the same."""
    async with lecture_hub(tmp_path, answer=heard_here, others=[FakeProvider(name="local", local=True, answer=heard_here)],
                           stt=Route("local", "fake-local-stt")) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        [heard] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")
            regenerated = await client.post(f"/lectures/{session}/regenerate", data={"nonce": new_id()}, headers=ORIGIN)
        notes = await hub.jobs(NOTE)

    shown = main_text(page)
    assert heard.state is JobState.SUCCEEDED and notes == []
    assert HELD_BY_ITS_POLICY in shown and WRITTEN_ONCE_READ not in shown and "<h2>Held back</h2>" in shown
    assert regenerated.status_code == 409 and "may go to the note's provider" in html.unescape(regenerated.text)


async def test_a_session_still_being_read_says_its_note_is_written_once_it_is_read(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")
            regenerated = await client.post(f"/lectures/{session}/regenerate", data={"nonce": new_id()}, headers=ORIGIN)

    shown = main_text(page)
    assert WRITTEN_ONCE_READ in shown and HELD_BY_ITS_POLICY not in shown
    assert regenerated.status_code == 409 and "still being read" in regenerated.text


async def test_a_session_nothing_of_which_is_read_says_its_note_is_written_once_it_is_read(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")

    shown = main_text(page)
    assert WRITTEN_ONCE_READ in shown and HELD_BY_ITS_POLICY not in shown


async def test_a_session_with_a_note_says_nothing_of_a_note_not_planned(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        [note] = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")

    assert note.state is JobState.SUCCEEDED and "No note is planned" not in main_text(page)


async def test_a_session_with_an_input_its_policy_holds_back_and_one_still_being_read_says_its_note_is_written_once_it_is_read(tmp_path):
    """#203 decision 1: still being read comes before held back by its policy, so the recording its policy keeps from
    the cloud note does not make the session say its policy holds the note while another is still to be heard."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        await hub.recording(session, segments=(SEGMENT_0,))
        planned = await hub.plan(session)
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")

    shown = main_text(page)
    assert NOTE not in [spec.job_type for spec in planned]
    assert WRITTEN_ONCE_READ in shown and HELD_BY_ITS_POLICY not in shown
