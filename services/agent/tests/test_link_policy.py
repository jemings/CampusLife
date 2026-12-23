"""#187: a link Capture's cloud_policy let go or made stricter from the Captures page, as a file's is (#8 decisions 28
and 32(a)). Without an Attachment the Capture itself holds the policy; with one, loosening its files also runs again
what its snapshot's policy held back. Synthetic pages from a test web server, the fake cloud provider."""

import html
import re
import uuid
from datetime import UTC, datetime

import pytest

from fake_provider import LLM, PROMPT
from lecture_harness import SEGMENT_1, admin_client, form_of, lecture_hub, new_id
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN
from test_capture_policy import held_back, loosened_from, outside_a_lecture, patch_policy
from test_inbox_producer import NOTICE, classified, classifying
from test_lecture_admin import HELD_BY_ITS_POLICY, WRITTEN_ONCE_READ
from test_lectures import tightened_once_the_note_is_planned
from test_web_snapshots import fetching, response, text_page
from web_server import web_server

from campuslife_hub import capture_policy, conflict_records, lectures, mutations, policy, store
from campuslife_hub.classify import CLASSIFY
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import NOTE, OCR, TRANSCRIBE
from campuslife_hub.providers import Capability
from campuslife_hub.providers.gateway import Denied, DenyReason
from campuslife_hub.providers.sent import of_blobs
from campuslife_hub.store import Entity, EntityRef

URL = "http://school.test/notice"
SAME = "http://school.test/same"
CONFLICTS_PAGE = '<a href="/conflicts">Conflicts page</a>'


def pages(**more):
    return {"/notice": text_page(NOTICE), "/same": text_page(NOTICE), **more}


async def changed_from(client, page, capture, way, to, form=None):
    """클라우드 전송 허용 (loosen) or 막기 (restrict) sent from page: the POST's answer and the result page it leads to."""
    form = form or form_of(page, f"/captures/{capture['id']}/{way}")
    posted = await client.post(f"/captures/{capture['id']}/{way}", headers=ORIGIN, data={**form, "to": to})
    shown = await client.get(posted.headers["location"]) if posted.status_code == 303 else posted
    return posted, shown


def rows_of(answer):
    return re.findall(r"<li>(.*?)</li>", answer.text)


def row_of(page, capture):
    """The Captures page's row of the capture: the one whose forms post to it."""
    [row] = [each for each in re.findall(r"<tr>(.*?)</tr>", page.text, re.S) if f"/captures/{capture['id']}/" in each]
    return row


async def capture_row(hub, capture):
    return await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.CAPTURE, capture["id"])))


def held(found):
    return [job for job in found if job.state is JobState.BLOCKED and job.outcome_code is OutcomeCode.POLICY_BLOCKED]


async def test_a_link_let_go_from_the_captures_page_is_classified_once_by_the_cloud_provider(tmp_path):
    """The completion criterion: a link left at D8's default sends nothing; let go, its held classification runs once."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            [blocked] = held(await hub.jobs(CLASSIFY))
            sent_before = list(hub.sent(Capability.GENERATE))
            async with admin_client(hub) as client:
                page = await client.get("/")
                posted, shown = await changed_from(client, page, capture, "loosen", "cloud_allowed")
                await hub.settle()
                after = await client.get("/")
            [job] = await hub.jobs(CLASSIFY)
            rows = await hub.suggestions()
            stored = await capture_row(hub, capture)

    assert sent_before == [] and "local_only" in row_of(page, capture) and "기본값" in row_of(page, capture)
    assert posted.status_code == 303 and [URL in row and ": made cloud_allowed" in row for row in rows_of(shown)] == [True]
    assert stored["cloud_policy"] == "cloud_allowed"
    assert (job.id, job.state) == (blocked.id, JobState.SUCCEEDED) and len(classified(hub)) == 1
    assert [row["state"] for row in rows] == ["open"] * 4
    assert "cloud_allowed" in row_of(after, capture) and "명시값" in row_of(after, capture)


async def test_a_link_let_go_only_as_far_as_local_only_keeps_the_choice_as_its_own_value_and_sends_nothing(tmp_path):
    """local_only is what the link already takes, but the user chose it: it is kept as the Capture's own value, so a
    course default that changes later does not change it (#187 Fix 1 F4), and nothing is sent."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "local_only")
            await hub.settle()
            found = await hub.jobs(CLASSIFY)
            stored = await capture_row(hub, capture)

    assert stored["cloud_policy"] == "local_only"
    assert [": made local_only" in row for row in rows_of(shown)] == [True]
    assert len(held(found)) == len(found) == 1 and classified(hub) == []


async def test_a_link_made_stricter_after_it_went_out_refuses_the_next_send_and_says_how_many_went(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            async with admin_client(hub) as client:
                await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
                await hub.settle()
                page = await client.get("/")
                _, shown = await changed_from(client, page, capture, "restrict", "local_only")
            [snapshot] = await hub.artifacts("web_snapshot")
            denied = await hub.gateway.generate([f"blob:{snapshot['content_blob']}"], PROMPT, route=LLM)
            stored = await capture_row(hub, capture)

    assert "1회 전송됨" in row_of(page, capture)
    assert stored["cloud_policy"] == "local_only"
    assert [": made local_only" in row and "이미 1회 전송됨(회수 불가)" in row for row in rows_of(shown)] == [True]
    assert isinstance(denied, Denied) and denied.reason == DenyReason.POLICY_BLOCKED


async def test_a_link_changed_since_the_page_was_drawn_keeps_its_value_and_points_to_the_conflicts_page(tmp_path):
    """The page's from is the value stored, absent here: another device's value since loses nothing (D18)."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            async with admin_client(hub) as client:
                page = await client.get("/")
                [done] = await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "capture", "id": capture["id"],
                                                              "set": {"cloud_policy": {"from": None, "to": "blocked"}}}], hub.core.hub_device)
                _, shown = await changed_from(client, page, capture, "loosen", "cloud_allowed")
            await hub.settle()
            found = await hub.jobs(CLASSIFY)
            stored = await capture_row(hub, capture)

    assert done["result"] == "applied" and stored["cloud_policy"] == "blocked"
    assert CONFLICTS_PAGE in shown.text and ["stays blocked" in row for row in rows_of(shown)] == [True]
    assert len(held(found)) == 1 and classified(hub) == []


async def test_a_stricter_value_an_open_record_of_the_link_asks_for_keeps_its_classification_held_back(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            patch = {"op": "patch", "entity": "capture", "id": capture["id"]}
            await mutations.apply(hub.core.db, [
                {**patch, "mutation_id": str(uuid.uuid4()), "set": {"cloud_policy": {"from": None, "to": "local_only"}}},
                {**patch, "mutation_id": str(uuid.uuid4()), "set": {"cloud_policy": {"from": None, "to": "blocked"}}},
            ], hub.core.hub_device)
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
            await hub.settle()
            found = await hub.jobs(CLASSIFY)

    assert [": made cloud_allowed" in row and "held back: an open conflict asks for blocked" in row for row in rows_of(shown)] == [True]
    assert len(held(found)) == 1 and classified(hub) == []


async def test_a_link_whose_page_another_link_holds_at_its_default_keeps_its_classification_held_back(tmp_path):
    """D2: the two snapshots are one Blob, so the other link's local_only holds it back."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.link(SAME)
            await hub.settle()
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
            await hub.settle()
            found = await hub.jobs(CLASSIFY)
            snapshots = await hub.artifacts("web_snapshot")

    assert len({each["content_blob"] for each in snapshots}) == 1
    assert [": made cloud_allowed" in row and "held back: another Capture holds the same file as local_only" in row for row in rows_of(shown)] == [True]
    assert len(held(found)) == len(found) == 1 and classified(hub) == []


async def test_loosening_the_file_of_a_link_with_a_file_also_runs_its_snapshots_classification_again(tmp_path):
    """#187 decision 6: a share of a page with a file holds the policy in the file; letting it go lets the snapshot go."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            attachment = {"id": new_id(), "blob_sha256": await hub._put("첨부 파일 공지".encode()), "role": "file", "declared_mime": "text/plain",
                          "original_filename": "notice.txt", "cloud_policy": "local_only"}
            capture = await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": URL,
                                            "links": [], "attachments": [attachment]})
            await hub.settle()
            blocked = held(await hub.jobs(CLASSIFY))
            async with admin_client(hub) as client:
                page = await client.get("/")
                _, shown = await changed_from(client, page, capture, "loosen", "cloud_allowed")
            await hub.settle()
            found = await hub.jobs(CLASSIFY)
            [snapshot] = await hub.artifacts("web_snapshot")
            stored = await capture_row(hub, capture)

    assert sorted(job.subject_ref for job in blocked) == sorted([f"blob:{attachment['blob_sha256']}", f"blob:{snapshot['content_blob']}"])
    assert "cloud_policy" not in stored and "기본값" not in row_of(page, capture)
    assert [": made cloud_allowed" in row for row in rows_of(shown)] == [True]
    assert {job.state for job in found} == {JobState.SUCCEEDED} and len(found) == 2 and len(classified(hub)) == 2


async def test_a_link_let_go_before_its_page_was_fetched_is_classified_once_the_page_is_read(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            async with admin_client(hub) as client:
                posted, _ = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
            await hub.settle()
            [job] = await hub.jobs(CLASSIFY)

    assert posted.status_code == 303
    assert job.state is JobState.SUCCEEDED and len(classified(hub)) == 1


async def test_a_scanned_pdf_link_let_go_reads_its_pages_and_then_is_classified_once(tmp_path):
    """#8 PR7b F2: the page reading held back runs first, and its end plans the one classification."""
    scanned = response(body=pdf_bytes([Page(text="모집 안내"), IMAGE]), headers=(("Content-Type", "application/pdf"),))
    async with web_server(pages(**{"/notice": scanned})) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            [reading] = held(await hub.jobs(OCR))
            before = await hub.jobs(CLASSIFY)
            async with admin_client(hub) as client:
                await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
            await hub.settle()
            [read] = await hub.jobs(OCR)
            [job] = await hub.jobs(CLASSIFY)

    assert before == []
    assert (read.id, read.state) == (reading.id, JobState.SUCCEEDED)
    assert job.state is JobState.SUCCEEDED and len(classified(hub)) == 1


async def capture_rev(hub, capture):
    return await hub.core.db.read(
        lambda snap: snap.execute("SELECT rev FROM sync_index WHERE entity = 'capture' AND id = ?", (capture["id"],)).fetchone()[0])


async def test_the_same_form_sent_again_repeats_its_patch_and_says_the_same(tmp_path):
    """The patch's id is made of the page's seed, the Capture and the choice: sent again, it is a duplicate."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            async with admin_client(hub) as client:
                page = await client.get("/")
                form = form_of(page, f"/captures/{capture['id']}/loosen")
                _, first = await changed_from(client, page, capture, "loosen", "cloud_allowed", form)
                rev = await capture_rev(hub, capture)
                _, again = await changed_from(client, page, capture, "loosen", "cloud_allowed", form)
            stored = await capture_row(hub, capture)
            after = await capture_rev(hub, capture)

    assert stored["cloud_policy"] == "cloud_allowed" and after == rev
    assert first.text == again.text


SCANNED = response(body=pdf_bytes([Page(text="모집 안내"), IMAGE]), headers=(("Content-Type", "application/pdf"),))


async def filed_into(hub, capture, session):
    """The Capture made about the session by a Relation of its own, as a client files a shared link into a lecture."""
    [done] = await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "relation",
                                                  "id": f"capture:{capture['id']}|about|item:{session}",
                                                  "data": {"from": f"capture:{capture['id']}", "type": "about", "to": f"item:{session}"}}],
                                     hub.core.hub_device)
    assert done["result"] == "applied", done


@pytest.mark.parametrize(("restricted_to", "shown"), [(None, "local_only (기본값)"), ("blocked", "blocked (명시값)")],
                         ids=["at_its_default", "made_blocked"])
async def test_a_link_about_a_lecture_is_let_go_from_the_captures_page(tmp_path, restricted_to, shown):
    """#200: a link without a file feeds no note, so no session page names it; the Captures page lets it go, at its
    default or made stricter, and the page reading its policy held back before it was filed into the lecture runs again."""
    async with web_server(pages(**{"/notice": SCANNED})) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            [reading] = held(await hub.jobs(OCR))
            await filed_into(hub, capture, await hub.session(await hub.course()))
            async with admin_client(hub) as client:
                if restricted_to is not None:
                    await changed_from(client, await client.get("/"), capture, "restrict", restricted_to)
                page = await client.get("/")
                posted, _ = await changed_from(client, page, capture, "loosen", "cloud_allowed")
                await hub.settle()
                after = await client.get("/")
            [read] = await hub.jobs(OCR)
            [snapshot] = await hub.artifacts("web_snapshot")
            sent = await hub.gateway.generate([f"blob:{snapshot['content_blob']}"], PROMPT, route=LLM)

    assert shown in row_of(page, capture)
    assert posted.status_code == 303 and "cloud_allowed (명시값)" in row_of(after, capture)
    assert (read.id, read.state) == (reading.id, JobState.SUCCEEDED)
    assert not isinstance(sent, Denied)


async def lecture_link(hub, session):
    """A shared link filed into the session as it is shared: about it by a Relation of its own, with no file."""
    return await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": URL,
                                 "links": [{"type": "about", "to": f"item:{session}"}], "attachments": []})


@pytest.mark.parametrize("by_its_own_relation", [False, True], ids=["filed_as_it_is_committed", "filed_later_by_its_own_relation"])
async def test_a_capture_holding_only_its_page_about_a_lecture_is_let_go_from_the_captures_page(tmp_path, by_its_own_relation):
    """#200 decision 2: a web_snapshot is not what a session reads (lectures.INPUT_ROLES), so its Capture feeds no note,
    its session page does not name it, and the Captures page lets it go. Filed as it is committed, the about Relation is
    the web_snapshot's (capture.commit links each Attachment); filed later by a client, it is the Capture's own, which
    counts only for a Capture holding an input."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        attachment = {"id": new_id(), "blob_sha256": await hub._put(NOTICE), "role": "web_snapshot", "declared_mime": "text/plain",
                      "cloud_policy": "local_only"}
        links = [] if by_its_own_relation else [{"type": "about", "to": f"item:{session}"}]
        capture = await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": URL,
                                        "links": links, "attachments": [attachment]})
        if by_its_own_relation:
            await filed_into(hub, capture, session)
        async with admin_client(hub) as client:
            session_page = await client.get(f"/lectures/{session}")
            posted, _ = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
        stored = await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment["id"])))

    assert "allow-cloud" not in session_page.text
    assert posted.status_code == 303 and stored["cloud_policy"] == "cloud_allowed"


async def test_a_url_and_file_capture_about_a_lecture_is_let_go_from_its_session_page_not_here(tmp_path):
    """#200 decision 7: its file is what the session's note reads, so the session page names it (lectures.releases)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        capture, attachment = await url_and_file(hub, "local_only", links=[{"type": "about", "to": f"item:{session}"}])
        async with admin_client(hub) as client:
            page = await client.get("/")
            session_page = await client.get(f"/lectures/{session}")
            refused = await client.post(f"/captures/{capture['id']}/loosen", headers=ORIGIN,
                                        data={f"from:{attachment['id']}": "local_only", "seed": new_id(), "to": "cloud_allowed"})
        stored = await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment["id"])))

    assert f'action="/captures/{capture["id"]}/loosen"' not in page.text
    assert form_of(session_page, f"/lectures/{session}/allow-cloud")["capture"] == capture["id"]
    assert refused.status_code == 400 and stored["cloud_policy"] == "local_only"


async def test_a_links_classification_held_back_before_it_was_filed_into_a_lecture_fails_once_let_go_and_sends_nothing(tmp_path):
    """#200 decision 4: let go, the classification planned while the link was unfiled runs again, and finds it filed
    (classify.py: a filed Capture is not the Inbox's to classify)."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            [blocked] = held(await hub.jobs(CLASSIFY))
            await filed_into(hub, capture, await hub.session(await hub.course()))
            async with admin_client(hub) as client:
                posted, _ = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
            await hub.settle()
            [job] = await hub.jobs(CLASSIFY)

    assert posted.status_code == 303
    assert (job.id, job.state) == (blocked.id, JobState.FAILED) and "is unclassified any more" in job.error
    assert hub.sent(Capability.GENERATE) == [] and classified(hub) == []


async def test_letting_a_lecture_link_go_neither_retries_nor_plans_its_sessions_note(tmp_path):
    """#200 decision 4: capture_policy.loosen runs again only what the Capture's policy held back on its own bytes; a
    session's note is the session page's to retry or plan (lectures.allow_cloud)."""
    async with lecture_hub(tmp_path) as hub:
        recording = await tightened_once_the_note_is_planned(hub)
        [session] = [link["to"].removeprefix("item:") for link in recording["links"]]
        notes = await hub.jobs(NOTE)
        capture = await lecture_link(hub, session)
        done = await capture_policy.loosen(hub.core, hub.gateway, capture["id"], {capture["id"]: None}, "cloud_allowed", new_id(), now=datetime.now(UTC))
        await hub.settle()
        after = await hub.jobs(NOTE)

    assert held(notes) == notes[:1]
    assert [result["result"] for result in done.results] == ["applied"] and done.retried == ()
    assert [(job.id, job.state, job.attempts) for job in after] == [(job.id, job.state, job.attempts) for job in notes]


async def test_letting_a_lecture_link_go_that_holds_a_sessions_file_back_leaves_the_note_to_the_session_page(tmp_path):
    """#200 decision 5: the link's page is the same bytes as a file of the session (D2), so the link's value is in that
    file's minimum and the note waits; let go from the Captures page, nothing plans the note, and the session page
    offers 다시 만들기."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture = await lecture_link(hub, session)
            await hub.settle()
            await hub.document(session, NOTICE, name="notice.txt", mime="text/plain")
            await hub.settle()
            async with admin_client(hub) as client:
                held_page = await client.get(f"/lectures/{session}")
                posted, _ = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
                await hub.settle()
                let_go_page = await client.get(f"/lectures/{session}")
            notes = await hub.jobs(NOTE)

    assert "another Capture holds the same file as local_only" in held_page.text
    assert posted.status_code == 303 and notes == []
    assert "nothing it waits for is left" in let_go_page.text and f'action="/lectures/{session}/regenerate"' in let_go_page.text


async def test_restricting_a_link_reports_how_many_times_its_snapshot_went_out(tmp_path):
    """N of a link is its snapshot's: the Blob the classification sent."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            async with admin_client(hub) as client:
                await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            done = await capture_policy.restrict(hub.core, capture["id"], {capture["id"]: "cloud_allowed"}, "blocked", new_id())

    assert [result["result"] for result in done.results] == ["applied"]
    assert list(done.sent) == [snapshot["content_blob"]] and done.sent[snapshot["content_blob"]].count == 1


def capture_patch(capture, was, to):
    return {"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "capture", "id": capture["id"], "set": {"cloud_policy": {"from": was, "to": to}}}


async def effective(hub, inputs):
    return await hub.core.db.read(lambda snap: policy.effective_policy(snap, inputs))


async def url_and_file(hub, file_policy, links=()):
    """A shared page with a file, as Android and iPad shares make (#187 decision 6)."""
    attachment = {"id": new_id(), "blob_sha256": await hub._put("첨부 파일 공지".encode()), "role": "file", "declared_mime": "text/plain",
                  "original_filename": "notice.txt", "cloud_policy": file_policy}
    capture = await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": URL,
                                    "links": list(links), "attachments": [attachment]})
    return capture, attachment


async def course_link(hub, *defaults):
    """A link about a course of each default given (D8's course default)."""
    courses = [await hub._created({"kind": "course", "title": f"과목 {index}", "fields": {"default_cloud_policy": each}}) for index, each in enumerate(defaults)]
    return await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": URL,
                                 "links": [{"type": "about", "to": f"item:{course}"} for course in courses], "attachments": []})


async def conflicting_course(hub, course, stored, asked):
    """An open conflict that asks for asked as the default of the course, which stays stored."""
    lost = next(each for each in ("blocked", "local_only", "cloud_allowed") if each not in (stored, asked))
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": course.removeprefix("item:"),
                                                    "set": {"fields.default_cloud_policy": {"from": lost, "to": asked}}}], hub.core.hub_device)
    assert result["result"] == "conflict", result


@pytest.mark.parametrize("asked", ["blocked", "local_only", None])
async def test_a_link_without_a_value_is_held_back_by_an_open_conflict_over_its_courses_default_and_the_pages_say_so(tmp_path, asked):
    """#228 decision 2: the link's content does not go while the course's default may be the stricter one asked for."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            async with admin_client(hub) as client:
                before = await client.get("/")
                await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", asked)
                page = await client.get("/")
            sent = await hub.gateway.generate([f"blob:{snapshot['content_blob']}"], PROMPT, route=LLM)
            why = await held_stricter(hub, snapshot["content_blob"], capture)
            calls = hub.sent(Capability.GENERATE)

    held_to = asked or "local_only"
    assert isinstance(sent, Denied) and sent.reason is DenyReason.POLICY_BLOCKED and calls == []
    assert why == (policy.Holds.COURSE_CONFLICT, f"an open conflict asks for {held_to} as a course's default; settle it on the Conflicts page")
    assert "cloud_allowed (기본값)" in row_of(before, capture)
    assert f"{held_to} (기본값, 과목 기본값의 열린 충돌)" in row_of(page, capture)


async def settled(hub):
    """The one open conflict settled as the Hub has it: what was asked for is dropped."""
    [record] = await hub.core.db.read(lambda snap: [row[0] for row in snap.execute("SELECT id FROM conflict_records WHERE json_type(data, '$.set') IS NOT NULL")])
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "conflict.resolve", "entity": "item", "conflict_record_id": record}], hub.core.hub_device)
    assert result["result"] == "applied", result


@pytest.mark.parametrize("opened", ["before", "after"])
@pytest.mark.parametrize(("asked", "choice", "kept"), [
    ("blocked", "local_only", "blocked"), ("blocked", "blocked", "blocked"), ("local_only", "local_only", "local_only"),
    ("local_only", "blocked", "blocked"), (None, "local_only", "local_only"),
])
async def test_a_link_restricted_while_a_conflict_over_its_course_is_open_stays_restricted_once_that_is_settled(tmp_path, opened, asked, choice, kept):
    """#228 decision 2 as amended: the conflict's strictness is borrowed, so the user's restrict is stored as the link's
    own value, the stricter of the choice and of what applies now, and the page says which and why."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            async with admin_client(hub) as client:
                page = await client.get("/")
                await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", asked)
                if opened == "after":
                    page = await client.get("/")
                form = form_of(page, f"/captures/{capture['id']}/restrict")
                _, shown = await changed_from(client, page, capture, "restrict", choice, form)
                await settled(hub)
                _, again = await changed_from(client, page, capture, "restrict", choice, form)
            stored = await capture_row(hub, capture)
            sent = await hub.gateway.generate([f"blob:{snapshot['content_blob']}"], PROMPT, route=LLM)
            records = await hub.core.db.read(lambda snap: snap.execute("SELECT count(*) FROM conflict_records").fetchone()[0])

    assert stored["cloud_policy"] == kept and isinstance(sent, Denied) and sent.reason is DenyReason.POLICY_BLOCKED
    [row] = rows_of(shown)
    assert f": made {kept}" in row and f"<p>Made {kept}:" in shown.text
    assert ("stricter than the local_only chosen" in row and "open conflict over its course's default asked for blocked" in row) == (kept != choice)
    assert rows_of(again) == [row] and records == 1


async def test_a_link_restricted_from_an_old_page_is_kept_as_strict_as_the_default_its_course_has_since(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            async with admin_client(hub) as client:
                page = await client.get("/")
                await course_default(hub, capture, "cloud_allowed", "blocked")
                _, shown = await changed_from(client, page, capture, "restrict", "local_only")
                await course_default(hub, capture, "blocked", "cloud_allowed")
            got = await effective(hub, [f"capture:{capture['id']}"])

    [row] = rows_of(shown)
    assert got == "blocked" and ": made blocked" in row and "its course's default was blocked" in row and "conflict" not in row


async def test_a_link_let_go_as_far_as_local_only_keeps_that_though_the_conflict_that_held_it_was_settled_meanwhile(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", "blocked")
            async with admin_client(hub) as client:
                page = await client.get("/")
                await settled(hub)
                await changed_from(client, page, capture, "loosen", "local_only")
            got = await effective(hub, [f"capture:{capture['id']}"])

    assert got == "local_only"


@pytest.mark.parametrize("asked", ["blocked", "local_only", None])
async def test_a_link_restricted_from_a_page_that_showed_its_own_value_is_kept_though_that_value_was_removed_since(tmp_path, asked):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await hub.settle()
            await mutations.apply(hub.core.db, [capture_patch(capture, None, "local_only")], hub.core.hub_device)
            async with admin_client(hub) as client:
                page = await client.get("/")
                await mutations.apply(hub.core.db, [capture_patch(capture, "local_only", None)], hub.core.hub_device)
                await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", asked)
                _, shown = await changed_from(client, page, capture, "restrict", "local_only")
                _, again = await changed_from(client, page, capture, "restrict", "local_only")
            await settle_course(hub, capture["links"][0]["to"])
            got = await effective(hub, [f"capture:{capture['id']}"])
            [record] = await hub.core.db.read(lambda snap: conflict_records.submitted(snap, [f"capture:{capture['id']}"], "cloud_policy").values())

    kept = "blocked" if asked == "blocked" else "local_only"
    assert got == kept and record == [kept] and rows_of(again) == rows_of(shown)
    [row] = rows_of(shown)
    assert "its conflict</a>" in row and ("asks for blocked" in row and "stricter than the local_only chosen" in row) == (kept == "blocked")


async def settle_course(hub, course):
    """The open conflict over the course's default settled as the Hub has it."""
    [record] = await hub.core.db.read(lambda snap: [row[0] for row in snap.execute(
        "SELECT id FROM conflict_records WHERE json_type(data, '$.set') IS NOT NULL AND json_extract(data, '$.entity_ref') = ?", (course,))])
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "conflict.resolve", "entity": "item", "conflict_record_id": record}], hub.core.hub_device)
    assert result["result"] == "applied", result


async def test_a_restrict_that_lost_says_when_its_conflict_asks_for_more_than_was_chosen(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "blocked")
            await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed")], hub.core.hub_device)
            async with admin_client(hub) as client:
                page = await client.get("/")
                await mutations.apply(hub.core.db, [capture_patch(capture, "cloud_allowed", None)], hub.core.hub_device)
                _, shown = await changed_from(client, page, capture, "restrict", "local_only")

    [row] = rows_of(shown)
    assert "its conflict</a> asks for blocked (stricter than the local_only chosen: its course's default was blocked" in row


@pytest.mark.parametrize("choice", ["local_only", "blocked"])
async def test_a_restrict_kept_as_an_open_conflict_says_that_it_holds_the_link_back_and_at_what_value(tmp_path, choice):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed")], hub.core.hub_device)
            async with admin_client(hub) as client:
                page = await client.get("/")
                await mutations.apply(hub.core.db, [capture_patch(capture, "cloud_allowed", None)], hub.core.hub_device)
                _, shown = await changed_from(client, page, capture, "restrict", choice)
                listed = await client.get("/")
            got = await effective(hub, [f"capture:{capture['id']}"])
            [holder] = await hub.core.db.read(lambda snap: capture_policy.holders_of(snap, capture["id"]))

    [row] = rows_of(shown)
    assert got == holder.held_at == choice and holder.shown == "cloud_allowed"
    assert "its conflict</a>; while that conflict is open it is held back at " + choice in row and "stays" not in row
    assert f"cloud_allowed (기본값) · 열린 충돌이 {choice}로 막는 중" in listed.text


@pytest.mark.parametrize(("since", "to", "said"), [
    ("stored", "cloud_allowed", True), ("conflict", "cloud_allowed", True), ("stored", "local_only", True), ("nothing", "cloud_allowed", True),
    ("looser", "cloud_allowed", False),
])
async def test_a_link_let_go_past_its_courses_default_says_that_it_stays_let_go(tmp_path, since, to, said):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "local_only")
            async with admin_client(hub) as client:
                page = await client.get("/")
                if since == "stored":
                    await course_default(hub, capture, "local_only", "blocked")
                elif since == "looser":
                    await course_default(hub, capture, "local_only", "cloud_allowed")
                elif since == "conflict":
                    await conflicting_course(hub, capture["links"][0]["to"], "local_only", "blocked")
                _, shown = await changed_from(client, page, capture, "loosen", to)

    [row] = rows_of(shown)
    now = "local_only" if since == "nothing" else "blocked"
    assert f": made {to}" in row
    assert (f"the default it would take is {now} now" in row and f"it keeps {to} of its own" in row) == said == ("it would take" in row)
    assert ("an open conflict over its course's default asks for that" in row) == (since == "conflict")


async def test_a_link_with_a_value_of_its_own_is_restricted_to_the_choice_whatever_its_course_says(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "blocked")
            await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed")], hub.core.hub_device)
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "restrict", "local_only")
            stored = await capture_row(hub, capture)

    [row] = rows_of(shown)
    assert stored["cloud_policy"] == "local_only" and ": made local_only" in row and "stricter than" not in row


async def course_default(hub, capture, was, to):
    """The default of the course the link is about, changed."""
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "item", "id": capture["links"][0]["to"].removeprefix("item:"),
                                                    "set": {"fields.default_cloud_policy": {"from": was, "to": to}}}], hub.core.hub_device)
    assert result["result"] == "applied", result


async def why_of(hub, capture, to):
    [snapshot] = {each["content_blob"] for each in await hub.artifacts("web_snapshot")}
    why = await hub.core.db.read(lambda snap: policy.held_stricter(snap, snapshot, capture["id"], to))
    return why.holds, why.policy


async def test_a_stored_default_that_holds_a_link_by_itself_is_named_and_not_the_conflict_beside_it(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "local_only")
            await hub.settle()
            await conflicting_course(hub, capture["links"][0]["to"], "local_only", "blocked")
            to_cloud, to_local = await why_of(hub, capture, "cloud_allowed"), await why_of(hub, capture, "local_only")

    assert to_cloud == (policy.Holds.DEFAULT, "local_only")
    assert to_local == (policy.Holds.COURSE_CONFLICT, "blocked")


async def test_a_conflict_no_stricter_than_what_a_link_is_let_go_to_is_not_named(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, same = await course_link(hub, "cloud_allowed"), await hub.link(SAME)
            await hub.settle()
            await mutations.apply(hub.core.db, [capture_patch(same, None, "blocked")], hub.core.hub_device)
            await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", "local_only")
            why = await why_of(hub, capture, "local_only")

    assert why == (policy.Holds.ANOTHER_CAPTURE, "blocked")


async def test_a_conflict_that_asks_for_the_default_a_course_has_since_is_named_nowhere(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await hub.settle()
            await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", "local_only")
            await course_default(hub, capture, "cloud_allowed", "local_only")
            async with admin_client(hub) as client:
                page = await client.get("/")
            why = await why_of(hub, capture, "cloud_allowed")

    assert "local_only (기본값)" in row_of(page, capture) and why == (policy.Holds.DEFAULT, "local_only")


async def test_a_page_of_links_reads_the_conflict_records_twice_however_many_there_are(tmp_path):
    """Those over the courses' defaults, and those over the links' own values."""
    class Counting:
        def __init__(self, snap):
            self.snap, self.reads = snap, 0

        def execute(self, sql, *args):
            self.reads += "conflict_records" in sql
            return self.snap.execute(sql, *args)

    async with lecture_hub(tmp_path) as hub:
        captures = [await course_link(hub, "cloud_allowed", "cloud_allowed") for _ in range(4)]
        await conflicting_course(hub, captures[2]["links"][1]["to"], "cloud_allowed", "blocked")

        def look(snap):
            counting = Counting(snap)
            found = capture_policy.holders_by_capture(counting, [each["id"] for each in captures])
            return [found[each["id"]][0].shown for each in captures], counting.reads
        shown, reads = await hub.core.db.read(look)

    assert shown == ["cloud_allowed", "cloud_allowed", "blocked", "cloud_allowed"] and reads == 2


async def test_a_links_own_value_goes_over_an_open_conflict_over_its_courses_default(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", "blocked")
            await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed")], hub.core.hub_device)
            got = await effective(hub, [f"capture:{capture['id']}"])

    assert got == "cloud_allowed"


async def test_a_link_another_links_course_conflict_holds_back_is_told_of_the_conflict(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, same = await course_link(hub, "cloud_allowed"), await hub.link(SAME)
            await hub.settle()
            await mutations.apply(hub.core.db, [capture_patch(same, None, "cloud_allowed")], hub.core.hub_device)
            await conflicting_course(hub, capture["links"][0]["to"], "cloud_allowed", "blocked")
            [page_blob] = {each["content_blob"] for each in await hub.artifacts("web_snapshot")}
            holds, _ = await held_stricter(hub, page_blob, same)

    assert holds is policy.Holds.COURSE_CONFLICT


async def test_an_open_record_that_asks_a_link_back_to_its_default_holds_it_to_that_default(tmp_path):
    """D24 decision 11: while a record is open a call takes the stricter of the two; a link's null is its default."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            results = await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed"), capture_patch(capture, None, None)], hub.core.hub_device)
            [snapshot] = await hub.artifacts("web_snapshot")
            got = await effective(hub, [f"capture:{capture['id']}"])
            sent = await hub.gateway.generate([f"blob:{snapshot['content_blob']}"], PROMPT, route=LLM)

    assert [result["result"] for result in results] == ["applied", "conflict"]
    assert got == "local_only" and isinstance(sent, Denied)


async def test_a_url_and_file_captures_own_stricter_value_holds_back_its_file_too(tmp_path):
    """#187 decision 2: with files the Capture's value is min(Attachments, its own value), the file's bytes included."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await url_and_file(hub, "cloud_allowed")
            [result] = await mutations.apply(hub.core.db, [capture_patch(capture, None, "blocked")], hub.core.hub_device)
            got = [await effective(hub, [each]) for each in (f"blob:{attachment['blob_sha256']}", f"attachment:{attachment['id']}", f"capture:{capture['id']}")]
            sent = await hub.gateway.generate([f"blob:{attachment['blob_sha256']}"], PROMPT, route=LLM)

    assert result["result"] == "applied"
    assert got == ["blocked"] * 3 and isinstance(sent, Denied)


async def test_an_open_record_of_a_url_and_file_capture_holds_back_its_page_and_its_file(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await url_and_file(hub, "cloud_allowed")
            await hub.settle()
            results = await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed"), capture_patch(capture, None, "blocked")], hub.core.hub_device)
            [snapshot] = await hub.artifacts("web_snapshot")
            got = [await effective(hub, [f"blob:{each}"]) for each in (snapshot["content_blob"], attachment["blob_sha256"])]

    assert [result["result"] for result in results] == ["applied", "conflict"]
    assert got == ["blocked", "blocked"]


async def test_a_link_made_local_only_at_its_default_stays_local_only_when_a_cloud_course_is_linked_later(tmp_path):
    """#187 Fix 1 F4: the user's restrict is kept as the Capture's own value even when the default already is it."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            done = await capture_policy.restrict(hub.core, capture["id"], {capture["id"]: None}, "local_only", new_id())
            course = await hub._created({"kind": "course", "title": "동아리", "fields": {"default_cloud_policy": "cloud_allowed"}})
            await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "relation", "id": str(uuid.uuid4()),
                                                 "data": {"type": "about", "from": f"capture:{capture['id']}", "to": f"item:{course}"}}], hub.core.hub_device)
            got = await effective(hub, [f"capture:{capture['id']}"])
            stored = await capture_row(hub, capture)

    assert [result["result"] for result in done.results] == ["applied"]
    assert stored["cloud_policy"] == "local_only" and got == "local_only"


async def test_a_link_about_a_cloud_course_shows_that_default_and_is_made_local_only_from_it(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed")
            await hub.settle()
            async with admin_client(hub) as client:
                page = await client.get("/")
                _, shown = await changed_from(client, page, capture, "restrict", "local_only")
            stored = await capture_row(hub, capture)

    assert "cloud_allowed (기본값)" in row_of(page, capture)
    assert [": made local_only" in row for row in rows_of(shown)] == [True] and stored["cloud_policy"] == "local_only"


async def test_a_link_about_two_courses_takes_the_stricter_default(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "cloud_allowed", "blocked")
            async with admin_client(hub) as client:
                page = await client.get("/")
            got = await effective(hub, [f"capture:{capture['id']}"])

    assert got == "blocked" and "blocked (기본값)" in row_of(page, capture)


async def test_restricting_a_url_and_file_capture_says_how_many_times_its_page_went_out(tmp_path):
    """#8 decision 31: what the change cannot take back, the page's sends included."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await url_and_file(hub, "cloud_allowed")
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            page_sent = await hub.core.db.read(lambda snap: of_blobs(snap, [snapshot["content_blob"]]))
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "restrict", "blocked")
            done = await capture_policy.restrict(hub.core, capture["id"], {attachment["id"]: "cloud_allowed"}, "blocked", new_id())

    assert page_sent[snapshot["content_blob"]].count == 1
    assert snapshot["content_blob"] in done.sent
    assert any(row.startswith(f"page {URL}:") and "이미 1회 전송됨(회수 불가)" in row for row in rows_of(shown))


async def test_loosening_the_file_of_a_url_and_file_capture_says_why_its_page_still_waits(tmp_path):
    """#187 decision 6: another link holds the same page (D2) at local_only, so the page's classification waits."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, _ = await url_and_file(hub, "local_only")
            await hub.link(SAME)
            await hub.settle()
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")

    assert any(row.startswith(f"page {URL}:") and "held back: another Capture holds the same file as local_only" in row for row in rows_of(shown))


async def test_a_link_given_a_newer_snapshot_still_counts_what_its_older_one_sent(tmp_path):
    """#187 Fix 1 F6: N counts every snapshot the Capture was given; the bytes an older one sent stay sent."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            async with admin_client(hub) as client:
                await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
                await hub.settle()
                [older] = await hub.artifacts("web_snapshot")
                newer = {**older, "id": str(uuid.uuid4()), "job_key": f"{older['job_key']}:again", "content_blob": await hub._put("바뀐 공지".encode()),
                         "created_at": "2100-01-01T00:00:00.000Z"}
                await hub.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, newer["id"]), newer))
                current = await hub.core.db.read(lambda snap: capture_policy.snapshot_blob(snap, capture["id"]))
                page = await client.get("/")
                _, shown = await changed_from(client, page, capture, "restrict", "blocked")

    assert current == newer["content_blob"] and "1회 전송됨" in row_of(page, capture)
    assert [": made blocked" in row and "이미 1회 전송됨(회수 불가)" in row for row in rows_of(shown)] == [True]


async def own_valued(hub, file_policy, own):
    """A url and file Capture whose own value was set through the API (#187 decision 2), its jobs settled."""
    capture, attachment = await url_and_file(hub, file_policy)
    [result] = await mutations.apply(hub.core.db, [capture_patch(capture, None, own)], hub.core.hub_device)
    assert result["result"] == "applied"
    await hub.settle()
    return capture, attachment


async def test_a_url_and_file_captures_own_value_is_shown_and_let_go_with_its_file_by_the_same_form(tmp_path):
    """#195 decision 1: with files, the Capture's own value is one of what the form patches, so letting the Capture go
    lets its page go too; before, the file was let go and the Capture's blocked left no form to send."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await own_valued(hub, "local_only", "blocked")
            async with admin_client(hub) as client:
                page = await client.get("/")
                _, shown = await changed_from(client, page, capture, "loosen", "cloud_allowed")
                await hub.settle()
                after = await client.get("/")
            stored = await capture_row(hub, capture)
            got = await effective(hub, [f"capture:{capture['id']}"])
            found = await hub.jobs(CLASSIFY)

    assert "Capture: blocked (명시값)" in row_of(page, capture)
    assert rows_of(shown) == ["notice.txt: made cloud_allowed", "Capture: made cloud_allowed"]
    assert stored["cloud_policy"] == "cloud_allowed" and got == "cloud_allowed"
    assert "Capture: cloud_allowed (명시값)" in row_of(after, capture) and f"/captures/{capture['id']}/loosen" not in row_of(after, capture)
    assert {job.state for job in found} == {JobState.SUCCEEDED} and len(classified(hub)) == 2


async def test_a_form_drawn_before_a_url_and_file_capture_had_its_own_value_names_it_and_the_page_drawn_again_lets_it_go(tmp_path):
    """#195 decision 1: the earlier form names the file only, so the answer says the Capture's own value holds it back,
    and the page drawn again offers that value to let go."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, _ = await url_and_file(hub, "local_only")
            await hub.settle()
            async with admin_client(hub) as client:
                earlier = await client.get("/")
                await mutations.apply(hub.core.db, [capture_patch(capture, None, "blocked")], hub.core.hub_device)
                _, first = await changed_from(client, earlier, capture, "loosen", "cloud_allowed")
                again = await client.get("/")
                _, second = await changed_from(client, again, capture, "loosen", "cloud_allowed")
                await hub.settle()
            got = await effective(hub, [f"capture:{capture['id']}"])
            found = await hub.jobs(CLASSIFY)

    assert any(row.startswith("notice.txt: made cloud_allowed")
               and "held back: this Capture&#x27;s own cloud_policy is blocked (set through the API)" in row for row in rows_of(first))
    assert "Capture: blocked (명시값)" in row_of(again, capture) and f"/captures/{capture['id']}/loosen" in row_of(again, capture)
    assert rows_of(second) == ["notice.txt: already cloud_allowed", "Capture: made cloud_allowed"]
    assert got == "cloud_allowed" and {job.state for job in found} == {JobState.SUCCEEDED} and len(classified(hub)) == 2


async def test_the_form_of_a_url_and_file_captures_own_value_sent_twice_repeats_its_patches(tmp_path):
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, _ = await own_valued(hub, "local_only", "blocked")
            async with admin_client(hub) as client:
                page = await client.get("/")
                form = form_of(page, f"/captures/{capture['id']}/loosen")
                _, first = await changed_from(client, page, capture, "loosen", "cloud_allowed", form)
                rev = await capture_rev(hub, capture)
                _, again = await changed_from(client, page, capture, "loosen", "cloud_allowed", form)
            after = await capture_rev(hub, capture)
            stored = await capture_row(hub, capture)
            records = await hub.core.db.read(lambda snap: snap.execute("SELECT count(*) FROM conflict_records").fetchone()[0])

    assert stored["cloud_policy"] == "cloud_allowed" and after == rev and records == 0
    assert "Capture: made cloud_allowed" in first.text and first.text == again.text


async def test_a_form_drawn_before_the_captures_own_value_was_removed_is_refused_and_changes_nothing(tmp_path):
    """#195 decision 1: the Capture is among what the form patches only while it has a value of its own; once that is
    removed the form names what is no longer there, and is refused as the form of a file purged is not: draw it again."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await own_valued(hub, "local_only", "blocked")
            async with admin_client(hub) as client:
                page = await client.get("/")
                [removed] = await mutations.apply(hub.core.db, [capture_patch(capture, "blocked", None)], hub.core.hub_device)
                refused, _ = await changed_from(client, page, capture, "loosen", "cloud_allowed")
            stored = await capture_row(hub, capture)
            file = await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment["id"])))

    assert removed["result"] == "applied"
    assert refused.status_code == 400 and "cloud_policy" not in stored and file["cloud_policy"] == "local_only"


async def test_an_open_record_that_removes_a_course_links_value_asks_for_the_course_default(tmp_path):
    """#187 decision 3: a link's null is the default it takes, here its course's blocked, not D8's global local_only."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await course_link(hub, "blocked")
            results = await mutations.apply(hub.core.db, [capture_patch(capture, None, "cloud_allowed"), capture_patch(capture, None, None)], hub.core.hub_device)
            got = await effective(hub, [f"capture:{capture['id']}"])

    assert [result["result"] for result in results] == ["applied", "conflict"]
    assert got == "blocked"


async def test_a_links_blobs_are_its_current_snapshot_first_then_the_older_ones(tmp_path):
    """Holder.current is the first Blob, the one its jobs run on: the newer snapshot, though the older one came first."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            await hub.settle()
            [older] = await hub.artifacts("web_snapshot")
            newer = {**older, "id": str(uuid.uuid4()), "job_key": f"{older['job_key']}:again", "content_blob": await hub._put("바뀐 공지".encode()),
                     "created_at": "2100-01-01T00:00:00.000Z"}
            await hub.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ARTIFACT, newer["id"]), newer))
            [holder] = await hub.core.db.read(lambda snap: capture_policy.holders_of(snap, capture["id"]))

    assert holder.blobs == (newer["content_blob"], older["content_blob"]) and holder.current == newer["content_blob"]


async def test_loosening_a_url_and_file_capture_whose_page_went_out_does_not_say_it_went_out(tmp_path):
    """#8 decision 31: what cannot be taken back is said when a file is made stricter, not when it is let go."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, _ = await url_and_file(hub, "cloud_allowed")
            await hub.settle()
            async with admin_client(hub) as client:
                _, restricted = await changed_from(client, await client.get("/"), capture, "restrict", "local_only")
                _, loosened = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")

    assert any(row.startswith(f"page {URL}:") and "이미 1회 전송됨(회수 불가)" in row for row in rows_of(restricted))
    assert [": made cloud_allowed" in row for row in rows_of(loosened)] == [True] and "이미" not in loosened.text


async def test_letting_only_a_url_and_file_captures_own_value_go_runs_what_it_held_back_on_its_file_again(tmp_path):
    """#195 Fix 1: the Capture's own value is in the minimum over its file's bytes too, so letting only that value go
    retries the file's held jobs as well as its page's (D38 decision 6)."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await own_valued(hub, "cloud_allowed", "blocked")
            before = held(await hub.jobs(CLASSIFY))
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
                await hub.settle()
            found = await hub.jobs(CLASSIFY)
            got = await effective(hub, [f"blob:{attachment['blob_sha256']}"])

    assert len(before) == 2 and got == "cloud_allowed"
    assert rows_of(shown) == ["notice.txt: already cloud_allowed", "Capture: made cloud_allowed"]
    assert sorted(job.id for job in found) == sorted(job.id for job in before)
    assert {job.state for job in found} == {JobState.SUCCEEDED} and len(classified(hub)) == 2


async def test_letting_a_url_and_file_captures_own_value_go_leaves_its_file_held_while_another_capture_holds_it(tmp_path):
    """#195 Fix 1: the file's jobs are retried only when nothing still holds them back (why_held): here another Capture
    holds the same bytes at local_only, so the file's classification waits and the page's runs."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await own_valued(hub, "cloud_allowed", "blocked")
            await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:21:00.000Z", "origin": {"type": "share"}, "links": [],
                                  "attachments": [{**attachment, "id": new_id(), "cloud_policy": "local_only"}]})
            await hub.settle()
            [page_blob] = [each["content_blob"] for each in await hub.artifacts("web_snapshot")]
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
                await hub.settle()
            found = {job.subject_ref: job.state for job in await hub.jobs(CLASSIFY)}

    assert "notice.txt: already cloud_allowed; held back: another Capture holds the same file as local_only" in rows_of(shown)
    assert found == {f"blob:{attachment['blob_sha256']}": JobState.BLOCKED, f"blob:{page_blob}": JobState.SUCCEEDED}


async def held_stricter(hub, sha256, capture):
    why = await hub.core.db.read(lambda snap: policy.held_stricter(snap, sha256, capture["id"], "cloud_allowed"))
    return why.holds, why.said


async def test_what_holds_a_url_and_file_captures_file_and_page_back_is_named_by_what_it_is(tmp_path):
    """#195 decision 2: the file's bytes are held by this file, the page by a file of this Capture; with the file let go,
    by this Capture's own value, set through the API since the Capture has a file."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await own_valued(hub, "local_only", "blocked")
            [snapshot] = await hub.artifacts("web_snapshot")
            by_file = [await held_stricter(hub, each, capture) for each in (attachment["blob_sha256"], snapshot["content_blob"])]
            [let_go] = await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": attachment["id"],
                                                            "set": {"cloud_policy": {"from": "local_only", "to": "cloud_allowed"}}}], hub.core.hub_device)
            by_own = [await held_stricter(hub, each, capture) for each in (attachment["blob_sha256"], snapshot["content_blob"])]

    assert by_file == [(policy.Holds.FILE, "this file is still local_only"), (policy.Holds.CAPTURE_FILE, "a file of this Capture is still local_only")]
    assert let_go["result"] == "applied"
    assert by_own == [(policy.Holds.OWN_VALUE, "this Capture's own cloud_policy is blocked (set through the API)")] * 2


async def test_what_holds_a_links_page_back_is_its_default_its_own_value_or_another_capture(tmp_path):
    """#195 decision 2: a link without a file takes its default, or its own value, which the Captures page sets; seen
    from another link with the same page (D2), it is another Capture."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture = await hub.link(URL)
            same = await hub.link(SAME)
            await hub.settle()
            [page_blob] = {each["content_blob"] for each in await hub.artifacts("web_snapshot")}
            by_default = await held_stricter(hub, page_blob, capture)
            [own, other] = await mutations.apply(hub.core.db, [capture_patch(capture, None, "blocked"), capture_patch(same, None, "cloud_allowed")], hub.core.hub_device)
            by_own = await held_stricter(hub, page_blob, capture)
            from_same = await held_stricter(hub, page_blob, same)

    assert by_default == (policy.Holds.DEFAULT, "this Capture takes local_only by default")
    assert (own["result"], other["result"]) == ("applied", "applied")
    assert by_own == (policy.Holds.OWN_VALUE, "this Capture's own cloud_policy is blocked")
    assert from_same == (policy.Holds.ANOTHER_CAPTURE, "another Capture holds the same file as blocked")


async def test_a_url_and_file_capture_whose_file_is_blocked_is_made_blocked_by_its_own_value_too(tmp_path):
    """#195 decision 1: the restrict form is drawn while the Capture's own value is looser than blocked, though its file
    already is blocked, and makes that value blocked."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, _ = await own_valued(hub, "blocked", "local_only")
            async with admin_client(hub) as client:
                page = await client.get("/")
                _, shown = await changed_from(client, page, capture, "restrict", "blocked")
            stored = await capture_row(hub, capture)

    assert f"/captures/{capture['id']}/restrict" in row_of(page, capture)
    assert rows_of(shown) == ["notice.txt: already blocked", "Capture: made blocked"] and stored["cloud_policy"] == "blocked"


async def test_restricting_only_a_url_and_file_captures_own_value_counts_what_its_page_sent(tmp_path):
    """#8 decision 31: Restricted.sent counts the page when only the Capture's own value is made stricter."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, attachment = await url_and_file(hub, "cloud_allowed")
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            await mutations.apply(hub.core.db, [
                {"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": attachment["id"],
                 "set": {"cloud_policy": {"from": "cloud_allowed", "to": "blocked"}}},
                capture_patch(capture, None, "local_only"),
            ], hub.core.hub_device)
            done = await capture_policy.restrict(hub.core, capture["id"], {attachment["id"]: "blocked", capture["id"]: "local_only"}, "blocked", new_id())

    assert [result["result"] for result in done.results] == ["applied"]
    assert done.sent[snapshot["content_blob"]].count == 1


async def test_an_open_record_asking_a_url_and_file_capture_for_blocked_is_named_when_its_file_is_let_go(tmp_path):
    """#18 decision 11: a Capture with files and no value of its own still keeps what its open records ask for."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            capture, _ = await url_and_file(hub, "local_only")
            [lost] = await mutations.apply(hub.core.db, [capture_patch(capture, "local_only", "blocked")], hub.core.hub_device)
            await hub.settle()
            async with admin_client(hub) as client:
                _, shown = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")

    assert lost["result"] == "conflict"
    assert any(row.startswith("notice.txt: made cloud_allowed") and "held back: an open conflict asks for blocked" in row for row in rows_of(shown))


# #197 decision 4: what a loosen from the Captures page runs again.

async def test_a_loosen_that_patches_one_of_two_files_runs_again_what_the_other_file_held_back(tmp_path):
    """Once the applier lets any holder go, the jobs held back on every Blob the Capture covers are judged again
    (why_held), not only those of the files it patched: here the second file was let go through the API since, which
    retries nothing, so the form patches the first only."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        second = recording["attachments"][1]
        blocked = held_back(await hub.jobs(TRANSCRIBE))
        await patch_policy(hub, second["id"], "local_only", "cloud_allowed")
        async with admin_client(hub) as client:
            posted, shown = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        await hub.settle()
        ran = await hub.jobs(TRANSCRIBE)

    assert len(blocked) == 2 and posted.status_code == 303
    assert [": made cloud_allowed" in row for row in rows_of(shown)] == [True, False]
    assert [(job.id, job.state) for job in ran] == [(job.id, JobState.SUCCEEDED) for job in blocked]


async def test_a_loosen_that_patches_nothing_runs_no_files_job_again(tmp_path):
    """With nothing let go by the applier, only the Capture's current snapshot is judged again: files let go through
    the API since the page was drawn keep their held jobs, as nothing the form sent let them go."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        blocked = held_back(await hub.jobs(TRANSCRIBE))
        async with admin_client(hub) as client:
            page = await client.get("/")
            for each in recording["attachments"]:
                await patch_policy(hub, each["id"], "local_only", "cloud_allowed")
            posted, _ = await loosened_from(client, page, recording, "local_only")
        await hub.settle()
        after = await hub.jobs(TRANSCRIBE)

    assert len(blocked) == 2 and posted.status_code == 303
    assert [(job.id, job.state, job.outcome_code) for job in after] == [(job.id, JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED) for job in blocked]


# #203: the session page of a lecture link Capture, and what its 클라우드 처리 허용 runs again.

async def test_a_session_whose_one_file_a_lecture_links_default_holds_back_says_its_policy_holds_the_note(tmp_path):
    """P4 (#203 decision 1): the link's page is the same bytes as the session's one file (D2), so the link's default
    keeps the file from the note's provider, and no note is planned; the page says so, not that the file is being read."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            await lecture_link(hub, session)
            await hub.settle()
            await hub.document(session, NOTICE, name="notice.txt", mime="text/plain")
            await hub.settle()
            async with admin_client(hub) as client:
                page = await client.get(f"/lectures/{session}")
            notes = await hub.jobs(NOTE)

    shown = html.unescape(page.text)
    assert notes == [] and HELD_BY_ITS_POLICY in shown and WRITTEN_ONCE_READ not in shown


async def test_a_link_holding_back_a_sessions_file_beside_a_recording_leaves_it_out_of_the_note_and_let_go_offers_다시_만들기(tmp_path):
    """D38 decision 5 with a recording: the note is written from the recording without the file the link's default
    holds back, and none of the file's text is sent; let go from the Captures page, nothing plans the note again, and
    the session page offers 다시 만들기, not "nothing it waits for is left"."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture = await lecture_link(hub, session)
            await hub.settle()
            await hub.document(session, NOTICE, name="notice.txt", mime="text/plain")
            await hub.recording(session, segments=(SEGMENT_1,))
            await hub.settle()
            [before] = await hub.jobs(NOTE)
            async with admin_client(hub) as client:
                held_page = await client.get(f"/lectures/{session}")
                posted, _ = await changed_from(client, await client.get("/"), capture, "loosen", "cloud_allowed")
                await hub.settle()
                let_go_page = await client.get(f"/lectures/{session}")
            [after] = await hub.jobs(NOTE)
            left_out = await hub.left_out(before)
            sent = hub.sent(Capability.GENERATE)

    assert (before.state, left_out, len(before.params["inputs"])) == (JobState.SUCCEEDED, (1, 0), 1)
    assert not any("장학금" in str(payload) for payload in sent)
    assert "another Capture holds the same file as local_only" in held_page.text
    assert posted.status_code == 303 and (after.id, after.state) == (before.id, JobState.SUCCEEDED)
    assert "nothing it waits for is left" not in let_go_page.text and f'action="/lectures/{session}/regenerate"' in let_go_page.text
    assert f'action="/lectures/{session}/allow-cloud"' not in let_go_page.text


def froms(form):
    return {name: value for name, value in form.items() if name.startswith("from:")}


async def inbox_url_and_file_held_by_its_own_value(hub):
    """A url and file Capture given blocked as its own value in the Inbox, so its page's jobs are held back there."""
    capture, _ = await url_and_file(hub, "cloud_allowed")
    [done] = await mutations.apply(hub.core.db, [capture_patch(capture, None, "blocked")], hub.core.hub_device)
    assert done["result"] == "applied", done
    await hub.settle()
    return capture


async def allowed_from_the_session_page(hub, session):
    async with admin_client(hub) as client:
        form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
        posted = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
    await hub.settle()
    return form, posted


async def test_the_page_reading_a_url_and_file_capture_held_back_in_the_inbox_runs_again_once_its_session_lets_it_go(tmp_path):
    """#203 decision 3: the session's 클라우드 처리 허용 runs again the jobs held back on the current snapshot of the
    Capture it let go, as the Captures page does (capture_policy.covered): its page reading, planned before the Capture
    was filed into the lecture."""
    async with web_server(pages(**{"/notice": SCANNED})) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture = await inbox_url_and_file_held_by_its_own_value(hub)
            [reading] = held(await hub.jobs(OCR))
            await filed_into(hub, capture, session)
            form, posted = await allowed_from_the_session_page(hub, session)
            [read] = await hub.jobs(OCR)

    assert froms(form) == {f"from:{capture['id']}": "blocked"} and posted.status_code == 303
    assert (read.id, read.state) == (reading.id, JobState.SUCCEEDED)


async def test_the_inbox_classification_of_a_url_and_file_captures_page_ends_without_a_send_once_its_session_lets_it_go(tmp_path):
    """#203 decision 3: the snapshot's classify.inbox held back in the Inbox runs again and ends FAILED by design, the
    Capture being filed, sending nothing."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture = await inbox_url_and_file_held_by_its_own_value(hub)
            [snapshot] = await hub.artifacts("web_snapshot")
            page_of = f"blob:{snapshot['content_blob']}"
            [classifying_page] = [job for job in held(await hub.jobs(CLASSIFY)) if job.subject_ref == page_of]
            await filed_into(hub, capture, session)
            _, posted = await allowed_from_the_session_page(hub, session)
            [classified_page] = [job for job in await hub.jobs(CLASSIFY) if job.subject_ref == page_of]
            sent = classified(hub)

    assert posted.status_code == 303
    assert (classified_page.id, classified_page.state) == (classifying_page.id, JobState.FAILED) and sent == []


async def test_the_page_of_a_capture_the_session_lets_go_stays_held_while_another_capture_holds_its_bytes_stricter(tmp_path):
    """#203 decision 3: a snapshot is retried only when nothing else holds it back; another Capture in the Inbox holding
    the same bytes as local_only keeps it blocked, and still_blocked says why (policy.held_stricter)."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture = await inbox_url_and_file_held_by_its_own_value(hub)
            await hub.unfiled(NOTICE, policy="local_only")
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            page_of = f"blob:{snapshot['content_blob']}"
            await filed_into(hub, capture, session)
            done = await lectures.allow_cloud(hub.core, hub.runner.context, session, capture["id"], {capture["id"]: "blocked"}, new_id())
            await hub.settle()
            page_jobs = [job for job in await hub.jobs(CLASSIFY) if job.subject_ref == page_of]

    assert [result["result"] for result in done.results] == ["applied"]
    assert (snapshot["content_blob"], "another Capture holds the same file as local_only") in done.still_blocked
    assert page_jobs and all((job.state, job.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED) for job in page_jobs)


async def url_file_and_snapshot(hub, snapshot_policy):
    """A url and file Capture as a share that sends its page along makes: its file, then a web_snapshot Attachment."""
    attachment = {"id": new_id(), "blob_sha256": await hub._put("첨부 파일 공지".encode()), "role": "file", "declared_mime": "text/plain",
                  "original_filename": "notice.txt", "cloud_policy": "cloud_allowed"}
    snapshot = {"id": new_id(), "blob_sha256": await hub._put("공유한 페이지 본문".encode()), "role": "web_snapshot", "declared_mime": "text/plain",
                "cloud_policy": snapshot_policy}
    capture = await hub._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": URL,
                                    "links": [], "attachments": [attachment, snapshot]})
    return capture, snapshot


async def test_the_web_snapshot_attachment_of_a_url_and_file_lecture_capture_is_let_go_from_its_session_page(tmp_path):
    """#203 decision 6: the Captures page refuses a lecture input Capture whole (#200 decision 7), so the session page's
    form names its web_snapshot Attachment too, with the value it has; let go, what it held back runs again."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture, snapshot = await url_file_and_snapshot(hub, "local_only")
            await hub.settle()
            [page] = await hub.artifacts("web_snapshot")
            page_of = f"blob:{page['content_blob']}"
            [classifying_page] = [job for job in held(await hub.jobs(CLASSIFY)) if job.subject_ref == page_of]
            await filed_into(hub, capture, session)
            async with admin_client(hub) as client:
                shown = await client.get(f"/lectures/{session}")
                form = form_of(shown, f"/lectures/{session}/allow-cloud")
                posted = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
            now = await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, snapshot["id"])))
            [classified_page] = [job for job in await hub.jobs(CLASSIFY) if job.subject_ref == page_of]

    assert froms(form) == {f"from:{snapshot['id']}": "local_only"} and "링크 스냅샷: local_only" in shown.text
    assert posted.status_code == 303 and now["cloud_policy"] == "cloud_allowed"
    assert (classified_page.id, classified_page.state) == (classifying_page.id, JobState.FAILED)


async def test_a_form_drawn_before_the_web_snapshot_attachment_changed_is_a_conflict(tmp_path):
    """#197 decision 1 for the web_snapshot Attachment too: changed since the page was drawn, its patch loses its
    compare-and-set, and the answer is 409 with the way to the Conflicts page."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture, snapshot = await url_file_and_snapshot(hub, "local_only")
            await hub.settle()
            await filed_into(hub, capture, session)
            async with admin_client(hub) as client:
                form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
                await patch_policy(hub, snapshot["id"], "local_only", "blocked")
                posted = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            now = await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, snapshot["id"])))

    assert froms(form) == {f"from:{snapshot['id']}": "local_only"}
    assert posted.status_code == 409 and CONFLICTS_PAGE in posted.text and now["cloud_policy"] == "blocked"


async def test_letting_a_lecture_captures_own_value_go_runs_again_what_it_held_on_its_web_snapshot_attachment(tmp_path):
    """#203 Fix 1: the Capture's own value is in the minimum over each of its Attachments, its web_snapshot one too, so
    letting it go from the session page judges that Attachment's Blob again: its classify.inbox held back in the Inbox
    runs again and ends FAILED (the Capture is filed). The web_snapshot Attachment is already cloud_allowed, so the
    form does not name it."""
    async with web_server(pages()) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            session = await hub.session(await hub.course())
            capture, snapshot = await url_file_and_snapshot(hub, "cloud_allowed")
            [done] = await mutations.apply(hub.core.db, [capture_patch(capture, None, "blocked")], hub.core.hub_device)
            assert done["result"] == "applied", done
            await hub.settle()
            attached = f"blob:{snapshot['blob_sha256']}"
            [classifying_it] = [job for job in held(await hub.jobs(CLASSIFY)) if job.subject_ref == attached]
            await filed_into(hub, capture, session)
            form, posted = await allowed_from_the_session_page(hub, session)
            [classified_it] = [job for job in await hub.jobs(CLASSIFY) if job.subject_ref == attached]
            sent = classified(hub)

    assert froms(form) == {f"from:{capture['id']}": "blocked"} and posted.status_code == 303
    assert (classified_it.id, classified_it.state) == (classifying_it.id, JobState.FAILED) and sent == []
