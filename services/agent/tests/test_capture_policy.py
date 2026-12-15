"""클라우드 전송 막기 (#8 decisions 28 and 31, D8): a Capture's files made stricter from the Captures page, and N, the
external sends that already reached each file's bytes, shown beside its policy, after restricting, before a purge and
after an import. Synthetic recordings and photos, the fake provider."""

import hashlib
import re
import uuid

from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, admin_client, form_of, lecture_hub, new_id
from test_admin import ORIGIN, multipart

from campuslife_hub import capture_policy, mutations, store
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

    assert policies == ["blocked"] * len(others)
    assert CONFLICTS_PAGE in answer.text
    assert n > 0 and f"이미 {n}{SENT}{GONE}" in answer.text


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
        assert re.search(rf'href="/attachments/{attachment_id}/original">[^<]*</a> <small>cloud_allowed · {n}{SENT}</small>', page), (attachment_id, n)


async def test_a_capture_whose_files_are_all_blocked_offers_no_restrict(tmp_path):
    """Review #7: nothing of it is looser than blocked, so 클라우드 전송 막기 is not drawn."""
    async with lecture_hub(tmp_path) as hub:
        loose = await lecture(hub, settled=False)
        blocked = await hub.recording(await hub.session(await hub.course("운영체제")), segments=([(20_000, True)],), policy="blocked")
        async with admin_client(hub) as client:
            page = (await client.get("/")).text

    assert f'action="/captures/{loose["id"]}/restrict"' in page
    assert f'action="/captures/{blocked["id"]}/restrict"' not in page
