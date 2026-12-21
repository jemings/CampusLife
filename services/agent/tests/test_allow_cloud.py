"""이 녹음 클라우드 처리 허용 (#8 decisions 10 and 23): a recording or photo held back by its own cloud_policy is let go to
the cloud provider from its session's page, and what it held back runs again into a new note. Synthetic recordings
and photos, the fake provider."""

import uuid
from html import escape

from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, SEGMENT_0, SEGMENT_1, admin_client, answering, form_of, lecture_hub, new_id
from test_admin import ORIGIN
from test_lectures import tightened_once_the_note_is_planned

from campuslife_hub import artifacts, lectures, mutations, store
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, REPROCESS, SEE, TRANSCRIBE, plan_session
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.store import Entity, EntityRef
from fake_provider import FAKE, FakeProvider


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
        return [hub.registry.enqueue(tx, spec) for spec in plan_session(tx, hub.registry, session, takes=takes, blobs=hub.core.blobs)]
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

    assert "<button>클라우드 처리 허용</button>" in shown.text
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
    assert "allow-cloud" not in page and "<button>클라우드 처리 허용</button>" not in page and "still held back" not in page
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


# Fix 1 of the review of #160.

async def test_a_recording_no_provider_is_set_up_for_points_to_the_provider_settings_and_offers_no_cloud_permission(tmp_path):
    """Decision 23 by its intent: a job that waits for a setting is not held back by its policy, so loosening the policy
    is not offered; the setting is."""
    async with lecture_hub(tmp_path, routes=False) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            main = (await client.get(f"/lectures/{session}")).text.split("<main>")[1]

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert "<button>클라우드 처리 허용</button>" not in main and "allow-cloud" not in main
    assert 'href="/providers"' in main and "No provider is set for transcribe" in main


async def test_a_session_where_nothing_is_held_back_says_nothing_of_the_allow_list(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.allow(tx, FAKE, False))
        empty = await hub.session()
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{empty}")).text

    assert "Held back" not in page and "allow-list" not in page


async def test_a_photo_held_back_by_its_policy_is_seen_once_it_is_allowed(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        camera = await hub.photos(session, camera_photo(), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(SEE)
        done = await allowed(hub, camera, {camera["attachments"][0]["id"]: "local_only"})
        await hub.settle()
        [seen] = await hub.jobs(SEE)

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert done.retried == (held.id,) and (seen.id, seen.state) == (held.id, JobState.SUCCEEDED)


async def test_a_job_waiting_for_a_confirmation_is_not_let_go_by_a_cloud_permission(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET outcome_code = 'confirmation_required' WHERE id = ?", (held.id,)))
        done = await allowed(hub, recording, {recording["attachments"][0]["id"]: "local_only"})
        [still] = await hub.jobs(TRANSCRIBE)

    assert done.retried == ()
    assert (still.state, still.outcome_code) == (JobState.BLOCKED, OutcomeCode.CONFIRMATION_REQUIRED)


async def test_a_recording_heard_on_this_computer_but_kept_from_the_cloud_note_offers_the_permission(tmp_path):
    def answer(capability, payload):
        return f"연결리스트 {payload.duration_ms} ms" if capability is Capability.TRANSCRIBE else answering()(capability, payload)

    local = Route("local", "fake-local-stt")
    async with lecture_hub(tmp_path, answer=answer, others=[FakeProvider(name="local", local=True, answer=answer)], stt=local) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.recording(session, segments=(SEGMENT_0,), policy="local_only")
        await hub.settle()
        heard = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert {job.state for job in heard} == {JobState.SUCCEEDED}
    assert "<button>클라우드 처리 허용</button>" in page


async def test_a_recording_the_cloud_speech_recognizer_may_not_take_offers_the_permission_though_the_note_is_local(tmp_path):
    async with lecture_hub(tmp_path, others=[FakeProvider(name="local", local=True, answer=answering())]) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert "<button>클라우드 처리 허용</button>" in page


async def test_a_file_another_capture_holds_stricter_stays_blocked_and_says_so(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        done = await allowed(hub, recording, {recording["attachments"][0]["id"]: "local_only"})

    assert [sha for sha, _ in done.still_blocked] == [recording["attachments"][0]["blob_sha256"]] and done.retried == ()
    assert done.still_blocked[0][1] == "another Capture holds the same file as local_only"


async def test_no_note_is_planned_again_beside_a_note_job_still_being_written(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_1,), photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        photo = recording["attachments"][1]["id"]
        assert (await patched(hub, photo, "cloud_allowed", "local_only"))["result"] == "applied"
        await replanned(hub, session)
        await hub.settle()

        def regenerate(tx):
            return lectures.regenerate(tx, hub.registry, session, new_id(), takes=hub.gateway.takes_in(tx, Capability.GENERATE), blobs=hub.core.blobs)

        writing = await hub.core.db.write(regenerate)
        done = await allowed(hub, recording, {photo: "local_only"})
        notes = await hub.jobs(NOTE)

    assert writing.job.state is JobState.PENDING
    assert (done.retried, done.regenerated) == ((), ()) and len(notes) == 3


async def test_a_note_of_a_file_still_held_stricter_is_not_retried(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        recording = await tightened_once_the_note_is_planned(hub)
        photo = recording["attachments"][1]["id"]
        blocked, _ = await hub.jobs(NOTE)
        assert (await patched(hub, photo, "cloud_allowed", "blocked"))["result"] == "conflict"
        done = await allowed(hub, recording, {photo: "local_only"})
        notes = await hub.jobs(NOTE)

    assert done.still_blocked and done.retried == ()
    assert notes[0].id == blocked.id and notes[0].state is JobState.BLOCKED


async def test_an_allow_form_posted_to_another_sessions_page_is_not_found_and_changes_nothing(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session, other = await hub.session(), await hub.session(title="4주차")
        recording = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{other}/allow-cloud", data=form, headers=ORIGIN)
        policy = (await attachment(hub, recording["attachments"][0]["id"]))["cloud_policy"]

    assert sent.status_code == 404 and policy == "local_only"


async def test_an_allow_wakes_the_runner_to_run_what_it_let_go(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        woken = []
        monkeypatch.setattr(hub.runner, "wake", lambda: woken.append(1))
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)

    assert sent.status_code == 303 and woken == [1]



# Fix 2 of the review of #160.

async def test_a_recording_whose_routed_provider_has_no_adapter_points_to_the_provider_settings_and_offers_no_cloud_permission(tmp_path):
    """Decision 23 by its intent: the job waits for an adapter (not_set_up), not for its policy, so loosening the
    policy is not offered."""
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.TRANSCRIBE, Route("ghost", "ghost-stt")))
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            main = (await client.get(f"/lectures/{session}")).text.split("<main>")[1]

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert "ghost cannot be sent to for transcribe: its adapter or key is missing" in main
    assert "<button>클라우드 처리 허용</button>" not in main and "allow-cloud" not in main


async def test_a_note_waiting_for_a_provider_points_to_the_provider_settings(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, None))
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        heard = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            main = (await client.get(f"/lectures/{session}")).text.split("<main>")[1]

    assert {job.state for job in heard} == {JobState.SUCCEEDED}
    assert [(job.state, job.outcome_code) for job in notes] == [(JobState.BLOCKED, OutcomeCode.NOT_SET_UP)]
    assert "No provider is set for generate" in main and "<button>클라우드 처리 허용</button>" not in main


async def test_a_recording_its_captures_own_value_holds_back_says_so_on_the_session_page_and_when_allowed(tmp_path):
    """#195 decision 2: the Capture's own cloud_policy (set through the API, #187 decision 2) is named as the reason, on
    the session's page and in still_blocked, and no Hub page lets it go yet (#197)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        shown = await hub.recording(session, segments=(SEGMENT_0,))
        allowing = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        for capture in (shown, allowing):
            [result] = await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "capture", "id": capture["id"],
                                                            "set": {"cloud_policy": {"from": None, "to": "blocked"}}}], hub.core.hub_device)
            assert result["result"] == "applied"
        await hub.settle()
        async with admin_client(hub) as client:
            page = (await client.get(f"/lectures/{session}")).text
        done = await allowed(hub, allowing, {allowing["attachments"][0]["id"]: "local_only"})

    said = "this Capture's own cloud_policy is blocked (set through the API); no Hub page lets it go yet (#197)"
    assert f"is still held back: {escape(said)}." in page
    assert done.still_blocked == ((allowing["attachments"][0]["blob_sha256"], said),) and done.retried == ()
