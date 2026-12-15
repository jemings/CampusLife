"""클라우드 전송 막기 (#8 decisions 28 and 31, D8): a Capture's files made stricter from the Captures page, and N, the
external sends that already reached each file's bytes, shown beside its policy, after restricting, before a purge and
after an import. Synthetic recordings and photos, the fake provider."""

import hashlib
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


async def n_of(hub, sha):
    found = await hub.core.db.read(lambda snap: of_blobs(snap, [sha]))
    return found[sha].count if sha in found else 0


async def policy_of(hub, attachment_id):
    return (await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment_id))))["cloud_policy"]


def seen_of(capture):
    return {each["id"]: each["cloud_policy"] for each in capture["attachments"]}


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
            restricted = await client.post(f"/captures/{sent_one['id']}/restrict", headers=ORIGIN,
                                           data={**form_of(page, f"/captures/{sent_one['id']}/restrict"), "to": "blocked"})
            quiet = await client.post(f"/captures/{unsent['id']}/restrict", headers=ORIGIN,
                                      data={**form_of(page, f"/captures/{unsent['id']}/restrict"), "to": "local_only"})

        policies = [await policy_of(hub, each["id"]) for each in (*sent_one["attachments"], *unsent["attachments"])]

    assert restricted.status_code == 200 and f"이미 {n}{SENT}{GONE}" in restricted.text
    assert quiet.status_code == 200 and SENT not in quiet.text
    assert policies == ["blocked"] * len(sent_one["attachments"]) + ["local_only"] * len(unsent["attachments"])


async def test_a_restrict_that_lost_its_compare_and_set_points_to_the_conflicts_page(tmp_path):
    """Decision 28 (D18): the page's policy is the patch's from; a file changed since keeps what it has."""
    async with lecture_hub(tmp_path) as hub:
        recording = await lecture(hub, settled=False)
        segment = recording["attachments"][0]["id"]
        async with admin_client(hub) as client:
            page = await client.get("/")
            form = {**form_of(page, f"/captures/{recording['id']}/restrict"), "to": "local_only"}
            await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": segment,
                                                 "set": {"cloud_policy": {"from": "cloud_allowed", "to": "blocked"}}}], hub.core.hub_device)
            lost = await client.post(f"/captures/{recording['id']}/restrict", headers=ORIGIN, data=form)

        kept = await policy_of(hub, segment)

    assert lost.status_code == 409 and 'href="/conflicts"' in lost.text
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

