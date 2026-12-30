"""클라우드 전송 막기 (#8 decisions 28 and 31, D8): a Capture's files made stricter from the Captures page, and N, the
external sends that already reached each file's bytes, shown beside its policy, after restricting, before a purge and
after an import. Synthetic recordings and photos, the fake provider."""

import hashlib
import re
import uuid

import pytest

from jpeg_files import camera_photo
from fake_provider import FakeProvider
from lecture_harness import PHOTO_AT_NS, STT, admin_client, answering, form_of, lecture_hub, new_id
from test_admin import ORIGIN, multipart

from campuslife_hub import capture_policy, mutations, purge, store
from campuslife_hub.db import Snapshot
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import TRANSCRIBE
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers import Audio
from campuslife_hub.providers.gateway import Denied, DenyReason
from campuslife_hub.providers.sent import of_blobs
from campuslife_hub.store import Entity, EntityRef

SENT = "회 전송됨"
GONE = "(회수 불가)"
CONFLICTS_PAGE = '<a href="/conflicts">Conflicts page</a>'
"""The answer's pointer to the Conflicts page; the nav's own link to it is not this."""


async def n_of(hub, sha):
    found = await hub.core.db.read(lambda snap: of_blobs(snap, [sha]))
    return found[sha].count if sha in found else 0


async def policy_of(hub, attachment_id):
    return (await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment_id))))["cloud_policy"]


def seen_of(capture):
    return {each["id"]: each["cloud_policy"] for each in capture["attachments"]}


async def patch_policy(hub, attachment_id, old, new):
    """Another device's patch of a file's policy, as the applier takes it."""
    [done] = await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": attachment_id,
                                                  "set": {"cloud_policy": {"from": old, "to": new}}}], hub.core.hub_device)
    assert done["result"] == "applied", done


async def restricted_from(client, page, capture, to, form=None):
    """클라우드 전송 막기 sent from page (or as form): the POST's answer, and the result page it redirects to."""
    form = form or form_of(page, f"/captures/{capture['id']}/restrict")
    posted = await client.post(f"/captures/{capture['id']}/restrict", headers=ORIGIN, data={**form, "to": to})
    shown = await client.get(posted.headers["location"]) if posted.status_code == 303 else posted
    return posted, shown


def rows_of(answer):
    """The result page's rows, one per file."""
    return re.findall(r"<li>(.*?)</li>", answer.text)


async def open_record_of(hub, attachment_id):
    rows = await hub.core.db.read(lambda snap: snap.execute(
        "SELECT id FROM conflict_records WHERE json_extract(data, '$.entity_ref') = ? AND json_type(data, '$.set') IS NOT NULL",
        (f"attachment:{attachment_id}",)).fetchall())
    [(record,)] = rows
    return record


async def lecture(hub, *, settled=True):
    session = await hub.session(await hub.course())
    recording = await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
    if settled:
        await hub.settle()
    return recording


async def test_a_capture_restricted_keeps_its_files_from_the_next_send_and_leaves_its_jobs_alone(tmp_path):
    """Decision 28: the patch goes through the applier from what the page showed; the gateway stops the next call, and
    no job is retried, cancelled or planned."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub)
        segment = recording["attachments"][0]
        jobs_before = [(job.id, job.state) for job in await hub.jobs()]
        n = await n_of(hub, segment["blob_sha256"])

        done = await capture_policy.restrict(hub.core, recording["id"], seen_of(recording), "local_only", new_id())
        denied = await hub.gateway.transcribe([f"blob:{segment['blob_sha256']}"], Audio(b"RIFF....WAVE", "audio/wav", duration_ms=1000))

        assert [result["result"] for result in done.results] == ["applied"] * len(recording["attachments"])
        assert {each["id"]: await policy_of(hub, each["id"]) for each in recording["attachments"]} == {each["id"]: "local_only" for each in recording["attachments"]}
        assert n > 0 and done.sent[segment["blob_sha256"]].count == n
        assert isinstance(denied, Denied) and denied.reason == DenyReason.POLICY_BLOCKED
        assert [(job.id, job.state) for job in await hub.jobs()] == jobs_before


async def test_restricting_changes_only_files_looser_than_the_choice(tmp_path):
    """A file already as strict as the choice, or stricter, is not patched: restricting never loosens."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment, photo = recording["attachments"][0]["id"], recording["attachments"][-1]["id"]
        [blocked] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": photo,
                                                         "set": {"cloud_policy": {"from": "cloud_allowed", "to": "blocked"}}}], hub.core.hub_device)
        seen = {**seen_of(recording), photo: "blocked"}

        done = await capture_policy.restrict(hub.core, recording["id"], seen, "local_only", new_id())

        assert blocked["result"] == "applied"
        assert len(done.results) == len(recording["attachments"]) - 1
        assert (await policy_of(hub, segment), await policy_of(hub, photo)) == ("local_only", "blocked")


async def test_a_form_that_names_another_captures_file_or_a_looser_choice_is_refused(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        other = await lecture(hub, settled=False)

        for capture_id, seen, to in [
            (recording["id"], seen_of(other), "local_only"),
            (recording["id"], seen_of(recording), "cloud_allowed"),
            (recording["id"], {}, "blocked"),
            (recording["id"], {recording["attachments"][0]["id"]: "anything"}, "blocked"),
            (recording["id"], {str(uuid.uuid4()): "cloud_allowed"}, "blocked"),
        ]:
            try:
                await capture_policy.restrict(hub.core, capture_id, seen, to, new_id())
            except capture_policy.NotRestrictable:
                continue
            raise AssertionError((capture_id, seen, to))


async def test_n_is_shown_beside_a_files_policy_only_once_something_was_sent(tmp_path):
    """Decision 31: before restricting, N beside the policy; no words when N is 0."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        async with admin_client(hub) as client:
            unsent = (await client.get("/")).text
            await hub.settle()
            sent = (await client.get("/")).text
        n = await n_of(hub, recording["attachments"][0]["blob_sha256"])

    assert SENT not in unsent
    assert n > 0 and f"{n}{SENT}" in sent


async def test_restricting_from_the_captures_page_says_what_already_went_and_cannot_be_taken_back(tmp_path):
    """Decision 31: after restricting, 이미 N회 전송됨(회수 불가) for each file whose bytes went out; nothing for a file
    whose did not."""
    async with lecture_hub(tmp_path) as hub:
        sent_one = await lecture(hub)
        unsent = await hub.recording(await hub.session(await hub.course("운영체제")), segments=([(20_000, True)],))
        n = await n_of(hub, sent_one["attachments"][0]["blob_sha256"])
        async with admin_client(hub) as client:
            page = await client.get("/")
            posted, restricted = await restricted_from(client, page, sent_one, "blocked")
            _, quiet = await restricted_from(client, page, unsent, "local_only")
            reloaded = await client.get(posted.headers["location"])

        policies = [await policy_of(hub, each["id"]) for each in (*sent_one["attachments"], *unsent["attachments"])]

    assert posted.status_code == 303
    assert restricted.status_code == 200 and f"이미 {n}{SENT}{GONE}" in restricted.text
    assert all(": made blocked" in row for row in rows_of(restricted))
    assert reloaded.text == restricted.text
    assert quiet.status_code == 200 and SENT not in quiet.text
    assert policies == ["blocked"] * len(sent_one["attachments"]) + ["local_only"] * len(unsent["attachments"])


async def test_a_restrict_that_lost_its_compare_and_set_points_to_the_conflicts_page(tmp_path):
    """Decision 28 (D18): the page's policy is the patch's from; a file changed since keeps what it has."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment = recording["attachments"][0]["id"]
        async with admin_client(hub) as client:
            page = await client.get("/")
            await patch_policy(hub, segment, "cloud_allowed", "blocked")
            _, lost = await restricted_from(client, page, recording, "local_only")

        kept = await policy_of(hub, segment)

    assert CONFLICTS_PAGE in lost.text
    assert kept == "blocked"


async def test_the_purge_page_and_an_import_of_bytes_that_went_out_say_so(tmp_path):
    """Decision 31: a purge removes the file here, not at the provider; bytes imported again bring their N back (D2)."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub)
        segment = recording["attachments"][0]["blob_sha256"]
        n = await n_of(hub, segment)
        data = hub.core.blobs.path_of(segment).read_bytes()
        async with admin_client(hub) as client:
            purge_page = (await client.get(f"/blobs/{segment}/purge")).text
            again = await client.post("/import", headers=ORIGIN, **multipart(("again.wav", data)))
            fresh = await client.post("/import", headers=ORIGIN, **multipart(("fresh.txt", b"never sent")))
            imported = (await client.get(again.headers["location"])).text
            fresh_page = (await client.get(fresh.headers["location"])).text
            fresh_purge = (await client.get(f"/blobs/{hashlib.sha256(b'never sent').hexdigest()}/purge")).text

    assert n > 0 and f"이미 {n}{SENT}{GONE}" in purge_page
    assert again.status_code == 303 and f"이미 {n}{SENT}{GONE}" in imported
    assert SENT not in fresh_page.split("<table>")[0] and SENT not in fresh_purge



async def test_a_file_loosened_after_the_page_was_drawn_is_sent_to_the_conflicts_page_not_left_cloud_allowed(tmp_path):
    """Orchestrator decision 1 (review #1): the page showed local_only and the file was let go since; restricting to
    local_only patches it from what the page showed, so its compare-and-set is lost and kept as a ConflictRecord, whose
    stricter value the gateway reads (#18 decision 11), and the answer names the Conflicts page, never "nothing
    changed"."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment = recording["attachments"][0]
        for each in recording["attachments"]:
            await patch_policy(hub, each["id"], "cloud_allowed", "local_only")
        async with admin_client(hub) as client:
            page = await client.get("/")
            await patch_policy(hub, segment["id"], "local_only", "cloud_allowed")
            _, answer = await restricted_from(client, page, recording, "local_only")
        denied = await hub.gateway.transcribe([f"blob:{segment['blob_sha256']}"], Audio(b"RIFF....WAVE", "audio/wav", duration_ms=1000))

    assert "nothing changed" not in answer.text
    assert CONFLICTS_PAGE in answer.text
    assert isinstance(denied, Denied) and denied.reason == DenyReason.POLICY_BLOCKED


async def test_the_same_form_sent_again_with_a_stricter_choice_does_not_claim_it_was_made(tmp_path):
    """Orchestrator decision 2 (review #2a): a patch's id is the page's seed, the file and the choice, so the form sent
    again with blocked makes new patches; from what the page showed they lose to the first, and the answer says so."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        async with admin_client(hub) as client:
            page = await client.get("/")
            form = form_of(page, f"/captures/{recording['id']}/restrict")
            _, first = await restricted_from(client, page, recording, "local_only", form)
            _, second = await restricted_from(client, page, recording, "blocked", form)
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert policies == {"local_only"}
    assert "Made local_only" in first.text
    assert "Made blocked" not in second.text and CONFLICTS_PAGE in second.text


async def test_a_lost_restrict_sent_again_still_points_to_the_conflicts_page(tmp_path):
    """Orchestrator decision 3 (review #2b): the outcome is rebuilt from what the applier recorded, so a repeat of the
    POST, or a reload of its answer, still says the file kept what it had."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment = recording["attachments"][0]["id"]
        async with admin_client(hub) as client:
            page = await client.get("/")
            form = form_of(page, f"/captures/{recording['id']}/restrict")
            await patch_policy(hub, segment, "cloud_allowed", "local_only")
            posted, lost = await restricted_from(client, page, recording, "blocked", form)
            _, again = await restricted_from(client, page, recording, "blocked", form)
            reloaded = await client.get(posted.headers["location"]) if posted.status_code == 303 else posted
        kept = await policy_of(hub, segment)

    assert kept == "local_only"
    for answer in (lost, again, reloaded):
        assert CONFLICTS_PAGE in answer.text and "Made blocked" in answer.text
    assert again.text == lost.text == reloaded.text


async def test_a_partly_lost_restrict_says_which_files_it_did_make_stricter_and_their_n(tmp_path):
    """Orchestrator decision 3 (review #3): one file lost, the others were made stricter; the answer says both, with N
    of each file made stricter."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub)
        segment, others = recording["attachments"][0]["id"], recording["attachments"][1:]
        n = await n_of(hub, others[0]["blob_sha256"])
        async with admin_client(hub) as client:
            page = await client.get("/")
            await patch_policy(hub, segment, "cloud_allowed", "local_only")
            _, answer = await restricted_from(client, page, recording, "blocked")
        policies = [await policy_of(hub, each["id"]) for each in others]
        record = await open_record_of(hub, segment)

    [lost_row] = [row for row in rows_of(answer) if "changed since the page was drawn" in row]

    assert policies == ["blocked"] * len(others)
    assert CONFLICTS_PAGE in answer.text
    assert n > 0 and f"이미 {n}{SENT}{GONE}" in answer.text
    assert GONE not in lost_row and SENT not in lost_row
    assert f'href="/conflicts/{record}"' in lost_row


async def test_each_file_shows_the_n_of_its_own_bytes(tmp_path):
    """Orchestrator decision 4 (review #4): two files of one Capture whose bytes went out a different number of times
    each show their own N."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub)
        ns = {each["id"]: await n_of(hub, each["blob_sha256"]) for each in recording["attachments"]}
        async with admin_client(hub) as client:
            page = (await client.get("/")).text

    assert len(set(ns.values())) > 1 and min(ns.values()) > 0
    for attachment_id, n in ns.items():
        assert re.search(rf'href="/attachments/{attachment_id}/original">[^<]*</a>(?: <a [^>]*>보기</a>)? <small>cloud_allowed · {n}{SENT}</small>', page), (attachment_id, n)


async def test_a_capture_whose_files_are_all_blocked_offers_no_restrict(tmp_path):
    """Review #7: nothing of it is looser than blocked, so 클라우드 전송 막기 is not drawn."""
    async with lecture_hub(tmp_path) as hub:
        loose = await lecture(hub, settled=False)
        blocked = await hub.recording(await hub.session(await hub.course("운영체제")), segments=([(20_000, True)],), policy="blocked")
        async with admin_client(hub) as client:
            page = (await client.get("/")).text

    assert f'action="/captures/{loose["id"]}/restrict"' in page
    assert f'action="/captures/{blocked["id"]}/restrict"' not in page


async def test_a_file_let_go_after_a_restrict_is_restricted_again_from_a_new_page(tmp_path):
    """Fix 2 item 1 (re-review #1): a patch's id holds the page's seed, so a later page's restrict to the same choice is
    a new patch, not a duplicate of the first, and the file let go in between is made stricter again."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment = recording["attachments"][0]["id"]
        async with admin_client(hub) as client:
            _, first = await restricted_from(client, await client.get("/"), recording, "local_only")
            await patch_policy(hub, segment, "local_only", "cloud_allowed")
            _, second = await restricted_from(client, await client.get("/"), recording, "local_only")
        kept = await policy_of(hub, segment)

    assert "Made local_only" in first.text
    assert kept == "local_only"
    assert "Made local_only" in second.text


async def test_a_result_page_with_no_record_of_a_file_does_not_call_a_loose_file_already_strict(tmp_path):
    """Fix 2 item 2 (re-review #2): a seed no restrict used (another page's, mistyped, or older than RESULT_RETENTION)
    left no record; the page reads the files as they are and says 기록 없음 with each one's policy, never "already" or
    "nothing changed" for a file looser than the choice."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        async with admin_client(hub) as client:
            shown = await client.get(f"/captures/{recording['id']}/restricted?to=blocked&seed={uuid.uuid4()}")
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert policies == {"cloud_allowed"}
    assert shown.status_code == 200
    assert "already" not in shown.text and "nothing changed" not in shown.text
    assert rows_of(shown) and all("기록 없음" in row and "cloud_allowed" in row for row in rows_of(shown))


async def test_a_conflict_resolved_after_the_restrict_is_not_said_to_wait(tmp_path):
    """Fix 2 item 3 (re-review #3): the warning reads whether the ConflictRecord is open now; once it is settled the row
    says so and shows the file's policy as it is."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment = recording["attachments"][0]["id"]
        async with admin_client(hub) as client:
            page = await client.get("/")
            await patch_policy(hub, segment, "cloud_allowed", "local_only")
            posted, lost = await restricted_from(client, page, recording, "blocked")
            record = await open_record_of(hub, segment)
            closed = await client.post(f"/conflicts/{record}/resolve", headers=ORIGIN, data={"mutation_id": str(uuid.uuid4())})
            reloaded = await client.get(posted.headers["location"])
    [settled_row] = [row for row in rows_of(reloaded) if "changed since the page was drawn" in row]

    assert closed.status_code in (200, 303), closed.text
    assert "wait as conflicts" in lost.text and CONFLICTS_PAGE in lost.text
    assert "wait as conflicts" not in reloaded.text and CONFLICTS_PAGE not in reloaded.text
    assert "settled" in settled_row and "local_only" in settled_row


async def test_a_file_purged_after_the_page_was_drawn_does_not_stop_the_others_from_being_restricted(tmp_path):
    """Fix 2 item 4 (re-review #4): the files still held are restricted and the purged one reads as 사라짐."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment, photo = recording["attachments"][0], recording["attachments"][-1]
        async with admin_client(hub) as client:
            page = await client.get("/")
            await purge.purge_blob(hub.core.db, hub.core.blobs, photo["blob_sha256"], hooks=hub.core.purge_hooks)
            posted, shown = await restricted_from(client, page, recording, "blocked")
            reloaded = await client.get(posted.headers["location"])
        kept = [await policy_of(hub, each["id"]) for each in recording["attachments"][:-1]]
    [gone_row] = [row for row in rows_of(shown) if "사라짐" in row]

    assert posted.status_code == 303
    assert kept == ["blocked"] * len(kept) and segment["id"] != photo["id"]
    assert photo["id"][:8] in gone_row
    assert reloaded.text == shown.text


async def test_a_restrict_where_nothing_was_looser_says_nothing_changed(tmp_path):
    """Review #5 (r6): every file as strict as the choice already: no patch, and the page says nothing changed."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        for each in recording["attachments"]:
            await patch_policy(hub, each["id"], "cloud_allowed", "local_only")
        async with admin_client(hub) as client:
            _, shown = await restricted_from(client, await client.get("/"), recording, "local_only")

    assert "No file of the Capture was looser than local_only; nothing changed." in shown.text
    assert all("already local_only" in row for row in rows_of(shown))


async def test_a_result_page_for_a_choice_that_is_not_stricter_is_refused(tmp_path):
    """Review #5 (r13): the result page takes only local_only or blocked."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        async with admin_client(hub) as client:
            shown = await client.get(f"/captures/{recording['id']}/restricted?to=cloud_allowed&seed={uuid.uuid4()}")

    assert shown.status_code == 400


async def outside_a_lecture(hub, policy, segments=None):
    """A recording first about a session, whose jobs its policy held back, then taken out of the session: a Capture
    outside a lecture with BLOCKED policy_blocked jobs."""
    session = await hub.session(await hub.course())
    recording = await hub.recording(session, policy=policy, **({"segments": segments} if segments else {}))
    await hub.settle()
    await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "delete", "entity": "relation",
                                         "id": f"attachment:{each['id']}|about|item:{session}"} for each in recording["attachments"]],
                          hub.core.hub_device)
    return recording


def held_back(found):
    return [job for job in found if job.state is JobState.BLOCKED and job.outcome_code is OutcomeCode.POLICY_BLOCKED]


async def loosened_from(client, page, capture, to):
    """클라우드 전송 허용 sent from page: the POST's answer, and the result page it redirects to."""
    form = form_of(page, f"/captures/{capture['id']}/loosen")
    posted = await client.post(f"/captures/{capture['id']}/loosen", headers=ORIGIN, data={**form, "to": to})
    shown = await client.get(posted.headers["location"]) if posted.status_code == 303 else posted
    return posted, shown


async def test_loosening_a_capture_outside_a_lecture_runs_again_the_jobs_its_policy_held_back(tmp_path):
    """Decision 32(a): a Capture outside a lecture is loosened from the Captures page; its files are patched through the
    applier and the BLOCKED policy_blocked jobs of their bytes are retried, no new job beside them."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        blocked = held_back(await hub.jobs(TRANSCRIBE))
        async with admin_client(hub) as client:
            posted, shown = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
            reloaded = await client.get(posted.headers["location"])
        retried = await hub.jobs(TRANSCRIBE)
        await hub.settle()
        ran = await hub.jobs(TRANSCRIBE)
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert len(blocked) == len(recording["attachments"])
    assert posted.status_code == 303 and policies == {"cloud_allowed"}
    assert all(": made cloud_allowed" in row for row in rows_of(shown)) and reloaded.text == shown.text
    assert {job.state for job in retried} == {JobState.PENDING}
    assert [(job.id, job.state) for job in ran] == [(job.id, JobState.SUCCEEDED) for job in blocked]


async def test_a_capture_about_a_lecture_is_loosened_from_its_session_page_not_here(tmp_path):
    """Decision 32(a): a lecture's Capture needs its note planned again, which only lectures.allow_cloud does."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.session(await hub.course()), policy="local_only")
        async with admin_client(hub) as client:
            page = await client.get("/")
            form = {**{f"from:{each['id']}": "local_only" for each in recording["attachments"]}, "seed": new_id(), "to": "cloud_allowed"}
            refused = await client.post(f"/captures/{recording['id']}/loosen", headers=ORIGIN, data=form)
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert f'action="/captures/{recording["id"]}/loosen"' not in page.text
    assert refused.status_code == 400 and policies == {"local_only"}


async def lecture_photos(hub, session):
    return await hub.photos(session, camera_photo(), policy="local_only")


async def lecture_text(hub, session):
    return await hub.document(session, "강의 메모".encode(), name="memo.txt", mime="text/plain", role="text", policy="local_only")


@pytest.mark.parametrize("made", [lecture_photos, lecture_text], ids=["photo", "text"])
async def test_a_lecture_photo_or_text_capture_is_loosened_from_its_session_page_not_here(tmp_path, made):
    """#200 decision 2: a photo and a text are inputs of the session (lectures.INPUT_ROLES), so the Captures page refuses
    their Capture and the session page names it."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        capture = await made(hub, session)
        async with admin_client(hub) as client:
            page = await client.get("/")
            session_page = await client.get(f"/lectures/{session}")
            form = {**{f"from:{each['id']}": "local_only" for each in capture["attachments"]}, "seed": new_id(), "to": "cloud_allowed"}
            refused = await client.post(f"/captures/{capture['id']}/loosen", headers=ORIGIN, data=form)
        policies = {await policy_of(hub, each["id"]) for each in capture["attachments"]}

    assert f'action="/captures/{capture["id"]}/loosen"' not in page.text
    assert form_of(session_page, f"/lectures/{session}/allow-cloud")["capture"] == capture["id"]
    assert refused.status_code == 400 and policies == {"local_only"}


async def test_a_file_loosened_short_of_what_its_provider_takes_keeps_its_jobs_held_back_and_says_so(tmp_path):
    """Decision 32(a): blocked to local_only, while the provider set takes only cloud_allowed: nothing is retried, and
    the answer says why the jobs still wait."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "blocked")
        async with admin_client(hub) as client:
            _, shown = await loosened_from(client, await client.get("/"), recording, "local_only")
        after = await hub.jobs(TRANSCRIBE)
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert policies == {"local_only"}
    assert len(held_back(after)) == len(after) == len(recording["attachments"])
    assert all(f"held back: planned for {STT.provider}, which needs cloud_allowed" in row for row in rows_of(shown))


async def test_a_file_whose_bytes_another_capture_holds_stricter_keeps_its_jobs_held_back_and_says_why(tmp_path):
    """Decision 32(a): the same bytes in another Capture kept blocked hold the Blob back (D2), so nothing is retried."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        await hub.recording(await hub.session(await hub.course("운영체제")), policy="blocked")
        async with admin_client(hub) as client:
            _, shown = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        after = await hub.jobs(TRANSCRIBE)

    assert len(held_back(after)) == len(after) == len(recording["attachments"])
    assert all("held back: another Capture holds the same file as blocked" in row for row in rows_of(shown))


NOTHING_HOLDS = "nothing holds it back now"


async def test_a_provider_off_the_allow_list_keeps_the_jobs_held_back_and_says_so(tmp_path):
    """Fix 1 item 2: the gateway refuses a provider off the allow-list as policy_blocked, so loosening does not retry
    the job, and the answer names why, by the one judgment the gateway makes."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        await hub.core.db.write(lambda tx: provider_settings.allow(tx, STT.provider, False))
        async with admin_client(hub) as client:
            _, shown = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        after = await hub.jobs(TRANSCRIBE)

    assert len(held_back(after)) == len(after) == len(recording["attachments"])
    assert all(f"held back: {STT.provider} is not on the provider allow-list" in row for row in rows_of(shown))
    assert not any(NOTHING_HOLDS in row for row in rows_of(shown))


def transcribing(capability, payload):
    return f"synthetic {payload.duration_ms} ms" if capability is Capability.TRANSCRIBE else answering()(capability, payload)


async def test_a_job_is_judged_by_the_route_it_was_planned_for_not_the_one_set_since(tmp_path):
    """Fix 1 item 2: a retried job calls the route in its params; a local provider set since does not let go a job
    planned for the cloud one."""
    async with lecture_hub(tmp_path, answer=transcribing, others=[FakeProvider(name="local", local=True, answer=transcribing)]) as hub:
        recording = await outside_a_lecture(hub, "blocked")
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.TRANSCRIBE, Route("local", "fake-local-stt")))
        async with admin_client(hub) as client:
            _, shown = await loosened_from(client, await client.get("/"), recording, "local_only")
        after = await hub.jobs(TRANSCRIBE)

    assert len(held_back(after)) == len(after) == len(recording["attachments"])
    assert all(f"held back: planned for {STT.provider}, which needs cloud_allowed" in row for row in rows_of(shown))


async def test_a_loosen_that_lost_its_compare_and_set_changes_nothing_and_points_to_the_conflicts_page(tmp_path):
    """Fix 1 item 3 (m11): the page's policy is the patch's from (D18); a file changed since keeps what it has, its
    jobs stay held back, and the answer names the Conflicts page."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        async with admin_client(hub) as client:
            page = await client.get("/")
            for each in recording["attachments"]:
                await patch_policy(hub, each["id"], "local_only", "blocked")
            _, shown = await loosened_from(client, page, recording, "cloud_allowed")
        after = await hub.jobs(TRANSCRIBE)
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert policies == {"blocked"}
    assert CONFLICTS_PAGE in shown.text
    assert len(held_back(after)) == len(after) == len(recording["attachments"])


@pytest.mark.parametrize("code", ["confirmation_required", "not_set_up", "budget_blocked"])
async def test_a_job_held_back_by_something_other_than_policy_is_not_retried_by_a_loosen(tmp_path, code):
    """Fix 1 item 3: decision 32(a) retries the BLOCKED policy_blocked jobs only; a job waiting for a confirmation, a
    setting or the budget waits for that."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        await hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET outcome_code = ? WHERE state = 'blocked'", (code,)))
        async with admin_client(hub) as client:
            await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        after = await hub.jobs(TRANSCRIBE)

    assert len(after) == len(recording["attachments"])
    assert {(job.state, job.outcome_code) for job in after} == {(JobState.BLOCKED, OutcomeCode(code))}


async def test_a_file_an_open_conflict_holds_stricter_keeps_its_jobs_held_back_and_says_why(tmp_path):
    """Fix 1 item 7 (m8): an open ConflictRecord asks for blocked; the gateway reads it (#18 decision 11), so the job
    stays held back and the answer points to the conflict."""
    async with lecture_hub(tmp_path) as hub:
        recording = await outside_a_lecture(hub, "local_only")
        for each in recording["attachments"]:
            await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": each["id"],
                                                 "set": {"cloud_policy": {"from": "cloud_allowed", "to": "blocked"}}}], hub.core.hub_device)
        async with admin_client(hub) as client:
            _, shown = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        after = await hub.jobs(TRANSCRIBE)

    assert len(held_back(after)) == len(after) == len(recording["attachments"])
    assert all("held back: an open conflict asks for blocked" in row for row in rows_of(shown))


async def test_a_capture_about_a_session_in_the_trash_is_loosened_from_the_captures_page(tmp_path):
    """Fix 1 item 6: a session in the trash has no page to let its Capture go and its planner plans nothing, so the
    Capture counts as outside a lecture."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        recording = await hub.recording(session, policy="local_only")
        await hub.settle()
        await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "delete", "entity": "item", "id": session}], hub.core.hub_device)
        async with admin_client(hub) as client:
            posted, _ = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert posted.status_code == 303 and policies == {"cloud_allowed"}


class Counting:
    """A snapshot that counts its queries."""

    def __init__(self, snap):
        self.snap, self.queries = snap, 0

    def execute(self, *args):
        self.queries += 1
        return self.snap.execute(*args)


async def test_the_captures_page_finds_which_captures_are_about_a_lecture_in_a_fixed_number_of_queries(tmp_path):
    """Fix 1 item 5: the first page asks once for its Captures, not once a Capture (each would read every Relation)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        lectures = [await hub.recording(session, segments=([(20_000 + index, True)],)) for index in range(3)]
        outside = [await outside_a_lecture(hub, "local_only", segments=([(30_000 + index, True)],)) for index in range(3)]
        ids = [each["id"] for each in (*lectures, *outside)]

        def asked(snap, chosen):
            counting = Counting(snap)
            return capture_policy.holding_lecture_inputs(counting, chosen), counting.queries

        few, few_queries = await hub.core.db.read(lambda snap: asked(snap, ids[:2] + ids[3:4]))
        every, every_queries = await hub.core.db.read(lambda snap: asked(snap, ids))

    assert every == {each["id"] for each in lectures} and few == {ids[0], ids[1]}
    assert every_queries == few_queries


async def test_the_captures_page_asks_the_relations_the_same_number_of_times_however_many_captures_it_shows(tmp_path, monkeypatch):
    """Fix 2 item 3: the page itself, not only capture_policy.holding_lecture_inputs, asks once for its Captures; so does the
    default each link Capture without a value of its own shows (#187)."""
    asked, counting = [], [False]
    execute = Snapshot.execute

    def counted(self, sql, params=()):
        if counting[0] and "FROM relations" in sql:
            asked.append(sql)
        return execute(self, sql, params)

    monkeypatch.setattr(Snapshot, "execute", counted)

    async def relations_asked(client):
        asked.clear()
        counting[0] = True
        await client.get("/")
        counting[0] = False
        return len(asked)

    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        await hub.recording(session, segments=([(20_000, True)],))
        await outside_a_lecture(hub, "local_only", segments=([(30_000, True)],))
        await hub.link("http://school.test/0")
        async with admin_client(hub) as client:
            few = await relations_asked(client)
            for index in range(1, 4):
                await hub.recording(session, segments=([(20_000 + index, True)],))
                await outside_a_lecture(hub, "local_only", segments=([(30_000 + index, True)],))
                await hub.link(f"http://school.test/{index}")
            more = await relations_asked(client)

    assert few > 0 and more == few


async def test_a_capture_about_a_course_not_a_session_is_loosened_from_the_captures_page(tmp_path):
    """Fix 2 item 3: only a lecture session holds a Capture to its page; a Capture about a course is outside a lecture."""
    async with lecture_hub(tmp_path) as hub:
        recording = await hub.recording(await hub.course(), policy="local_only")
        await hub.settle()
        async with admin_client(hub) as client:
            posted, _ = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert posted.status_code == 303 and policies == {"cloud_allowed"}


async def test_a_capture_tied_to_a_session_by_a_relation_other_than_about_is_loosened_from_the_captures_page(tmp_path):
    """Fix 2 item 3: only about puts a Capture in a lecture (capture.commit makes it; the lecture planner reads it). The
    contract lets a client tie a file to an Item by evidence too (only tagged is held to item → tag), and that does not."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        recording = await outside_a_lecture(hub, "local_only")
        hub_session = session
        await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "relation",
                                             "id": f"attachment:{each['id']}|evidence|item:{hub_session}",
                                             "data": {"from": f"attachment:{each['id']}", "type": "evidence", "to": f"item:{hub_session}"}}
                                            for each in recording["attachments"]], hub.core.hub_device)
        tied = await hub.core.db.read(lambda snap: snap.execute(
            "SELECT count(*) FROM relations WHERE json_extract(data, '$.type') = 'evidence'").fetchone()[0])
        async with admin_client(hub) as client:
            posted, _ = await loosened_from(client, await client.get("/"), recording, "cloud_allowed")

    assert tied == len(recording["attachments"])
    assert posted.status_code == 303


async def test_a_capture_about_a_lecture_by_a_relation_of_its_own_is_loosened_from_its_session_page_not_here(tmp_path):
    """#200 decision 2: a Capture filed into a session by an about Relation of its own feeds the note with its
    recordings (lectures._about_session reads its link), so its session page names it and the Captures page does not."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(await hub.course())
        recording = await outside_a_lecture(hub, "local_only")
        await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "relation",
                                             "id": f"capture:{recording['id']}|about|item:{session}",
                                             "data": {"from": f"capture:{recording['id']}", "type": "about", "to": f"item:{session}"}}],
                              hub.core.hub_device)
        async with admin_client(hub) as client:
            page = await client.get("/")
            session_page = await client.get(f"/lectures/{session}")
            form = {**{f"from:{each['id']}": "local_only" for each in recording["attachments"]}, "seed": new_id(), "to": "cloud_allowed"}
            refused = await client.post(f"/captures/{recording['id']}/loosen", headers=ORIGIN, data=form)
        policies = {await policy_of(hub, each["id"]) for each in recording["attachments"]}

    assert f'action="/captures/{recording["id"]}/loosen"' not in page.text
    assert form_of(session_page, f"/lectures/{session}/allow-cloud")["capture"] == recording["id"]
    assert refused.status_code == 400 and policies == {"local_only"}


def test_a_holder_with_no_value_of_its_own_and_no_default_cannot_be_made():
    """#195 decision 1: a file and a Capture with files always hold a value; only a link without a file has a default."""
    with pytest.raises(ValueError):
        capture_policy.Holder(EntityRef(Entity.CAPTURE, str(uuid.uuid4())), None, None, (), "Capture")
