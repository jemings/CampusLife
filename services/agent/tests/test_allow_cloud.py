"""이 녹음 클라우드 처리 허용 (#8 decisions 10 and 23): a recording or photo held back by its own cloud_policy is let go to
the cloud provider from its session's page, and what it held back runs again into a new note. Synthetic recordings
and photos, the fake provider."""

import uuid

from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, SEGMENT_1, admin_client, form_of, lecture_hub, new_id
from test_admin import ORIGIN
from test_lectures import tightened_once_the_note_is_planned

from campuslife_hub import artifacts, lectures, mutations, store
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, REPROCESS, SEE, TRANSCRIBE, plan_session
from campuslife_hub.providers import Capability
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.store import Entity, EntityRef
from fake_provider import FAKE


def patch(attachment_id, old, new):
    return {"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "attachment", "id": attachment_id,
            "set": {"cloud_policy": {"from": old, "to": new}}}


async def patched(hub, attachment_id, old, new):
    [result] = await mutations.apply(hub.core.db, [patch(attachment_id, old, new)], hub.core.hub_device)
    return result


def session_of(capture) -> str:
    return capture["links"][0]["to"].removeprefix("item:")


async def current_note(hub, session):
    return await hub.core.db.read(lambda snap: artifacts.current(snap, f"item:{session}", LECTURE_NOTE))


async def replanned(hub, session):
    """What a session's end hook plans, queued: lectures._plan_again for one session."""
    def run(tx):
        takes = hub.gateway.takes_in(tx, Capability.GENERATE)
        return [hub.registry.enqueue(tx, spec) for spec in plan_session(tx, hub.registry, session, takes=takes)]
    return await hub.core.db.write(run)


async def allowed(hub, capture, seen, seed=None):
    return await lectures.allow_cloud(hub.core, hub.runner.context, capture["id"], seen, seed or new_id())


async def attachment(hub, attachment_id):
    return await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ATTACHMENT, attachment_id)))


async def test_a_note_blocked_when_a_photo_became_local_only_is_the_note_written_once_the_photo_is_allowed(tmp_path):
    """Fact A of the PR4 contract: planning again lands on the blocked note's own job_key, so that job is retried; no
    other note job is started beside it."""
    async with lecture_hub(tmp_path) as hub:
        recording = await tightened_once_the_note_is_planned(hub)
        session, photo = session_of(recording), recording["attachments"][1]["id"]
        blocked, without_photo = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        notes = await hub.jobs(NOTE)
        note = await current_note(hub, session)
        body = await hub.body(note)
        policy = (await attachment(hub, photo))["cloud_policy"]

    assert "이 녹음 클라우드 처리 허용" in shown.text
    assert (form["capture"], form[f"from:{photo}"]) == (recording["id"], "local_only")
    assert f"from:{recording['attachments'][0]['id']}" not in form
    assert sent.status_code == 303 and policy == "cloud_allowed"
    assert [(job.id, job.state) for job in notes] == [(blocked.id, JobState.SUCCEEDED), (without_photo.id, JobState.SUCCEEDED)]
    assert note["job_key"] == blocked.job_key
    assert all(warning["code"] != "inputs_excluded" for warning in body.get("warnings", []))


async def test_a_note_that_left_a_photo_out_is_written_again_with_it_once_the_photo_is_allowed(tmp_path):
    """Fact B: planning again converges on the first note's job, which succeeded long ago, so the note is planned
    again under a nonce, and the new note is the current one."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        photo = recording["attachments"][1]["id"]
        assert (await patched(hub, photo, "cloud_allowed", "local_only"))["result"] == "applied"
        await replanned(hub, session)
        await hub.settle()
        first, without_photo = await hub.jobs(NOTE)
        done = await allowed(hub, recording, {photo: "local_only"})
        await hub.settle()
        notes = await hub.jobs(NOTE)
        note = await current_note(hub, session)
        body = await hub.body(note)

    assert done.retried == () and len(done.regenerated) == 1
    assert [job.id for job in notes[:2]] == [first.id, without_photo.id] and len(notes) == 3
    again = notes[2]
    assert (again.id, again.state, note["job_key"]) == (done.regenerated[0], JobState.SUCCEEDED, again.job_key)
    assert REPROCESS in again.params and again.params["inputs"] == first.params["inputs"]
    assert all(warning["code"] != "inputs_excluded" for warning in body.get("warnings", []))


async def test_a_recording_held_back_by_its_policy_is_heard_and_noted_once_it_is_allowed_and_the_same_form_again_changes_nothing(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        segment = recording["attachments"][0]["id"]
        seed = new_id()
        done = await allowed(hub, recording, {segment: "local_only"}, seed)
        await hub.settle()
        again = await allowed(hub, recording, {segment: "local_only"}, seed)
        [heard] = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert [result["result"] for result in done.results] == ["applied"] and done.retried == (held.id,)
    assert [result["result"] for result in again.results] == ["duplicate"] and (again.retried, again.regenerated) == ((), ())
    assert (heard.id, heard.state) == (held.id, JobState.SUCCEEDED)
    assert [note.state for note in notes] == [JobState.SUCCEEDED]


async def test_a_policy_changed_since_the_page_was_drawn_is_a_conflict_and_nothing_is_retried(tmp_path):
    """D18: the form's from is what the page showed; a later change wins the compare-and-set, and the Hub retries
    nothing on a patch it did not apply, sending the user to Conflicts."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        segment = recording["attachments"][0]["id"]
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            assert (await patched(hub, segment, "local_only", "blocked"))["result"] == "applied"
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        done = await allowed(hub, recording, {segment: "local_only"})
        [held] = await hub.jobs(TRANSCRIBE)

    assert sent.status_code == 409 and 'href="/conflicts"' in sent.text.split("<main>")[1]
    assert [result["result"] for result in done.results] == ["conflict"]
    assert (done.retried, done.regenerated, done.still_blocked) == ((), (), ())
    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)


async def test_a_stricter_policy_an_open_conflict_asks_for_keeps_the_recording_blocked_and_says_so(tmp_path):
    """#18 decision 11: while an open record asks for blocked, the provider call takes it; the recording stays held
    back, the Hub says why, and offers no button that would not help."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        segment = recording["attachments"][0]
        assert (await patched(hub, segment["id"], "cloud_allowed", "blocked"))["result"] == "conflict"
        done = await allowed(hub, recording, {segment["id"]: "local_only"})
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert [result["result"] for result in done.results] == ["applied"]
    assert [sha for sha, _ in done.still_blocked] == [segment["blob_sha256"]] and done.retried == ()
    assert "conflict" in done.still_blocked[0][1]
    assert held.state is JobState.BLOCKED
    assert f'action="/lectures/{session}/allow-cloud"' not in page and "still held back" in page


async def test_a_recording_held_back_by_the_allow_list_has_no_button_and_points_to_the_provider_settings(tmp_path):
    """A cloud_allowed recording whose provider is not on the allow-list: a cloud permission would not help it."""
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        held = [job for job in await hub.jobs() if job.job_type in (TRANSCRIBE, SEE)]
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert {(job.job_type, job.state, job.outcome_code) for job in held} == {
        (TRANSCRIBE, JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED), (SEE, JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)}
    assert "allow-cloud" not in page and "이 녹음 클라우드 처리 허용" not in page and "still held back" not in page
    assert 'href="/providers"' in page.split("<main>")[1] and "allow-list" in page


async def test_a_form_that_names_another_captures_attachment_or_no_policy_is_refused_and_changes_nothing(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        other = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        segment, foreign = recording["attachments"][0]["id"], other["attachments"][0]["id"]
        forms = [
            {"capture": recording["id"], "seed": new_id(), f"from:{foreign}": "local_only"},
            {"capture": recording["id"], "seed": new_id(), f"from:{segment}": "cloud_allowed"},
            {"capture": recording["id"], "seed": "not a seed", f"from:{segment}": "local_only"},
            {"capture": recording["id"], "seed": new_id()},
        ]
        async with admin_client(hub) as client:
            sent = [await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN) for form in forms]
        policies = [(await attachment(hub, each))["cloud_policy"] for each in (segment, foreign)]

    assert [response.status_code for response in sent] == [400, 400, 400, 400]
    assert policies == ["local_only", "local_only"]
