"""이 녹음 클라우드 처리 허용 (#8 decisions 10 and 23): a recording or photo held back by its own cloud_policy is let go to
the cloud provider from its session's page, and what it held back runs again into a new note. Synthetic recordings
and photos, the fake provider."""

import uuid

import pytest

from jpeg_files import camera_photo
from lecture_harness import PHOTO_AT_NS, SEGMENT_0, SEGMENT_1, admin_client, answering, form_of, lecture_hub, new_id
from test_admin import ORIGIN
from test_inbox_producer import classifying
from test_lectures import tightened_once_the_note_is_planned
from test_link_policy import filed_into

from campuslife_hub import artifacts, jobs, lectures, mutations, purge, store
from campuslife_hub.classify import CLASSIFY
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, REPROCESS, SEE, TRANSCRIBE, plan_session
from campuslife_hub.providers import Capability, Route
from campuslife_hub.purge import PurgeHooks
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
    return await lectures.allow_cloud(hub.core, hub.runner.context, session_of(capture), capture["id"], seen, seed or new_id())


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
        other = await hub.recording(session, segments=(SEGMENT_0,), policy="local_only")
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


async def test_the_note_of_what_is_let_go_takes_the_place_of_one_yet_to_be_written_without_it(tmp_path):
    """The photo held back, the note was asked for again; letting the photo go, the note of it all is the one (#233
    decision 16)."""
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
        await hub.settle()
        sent = len(hub.sent(Capability.GENERATE))

    assert writing.job.state is JobState.PENDING and done.retried == ()
    assert [(job.state, job.error) for job in notes if job.id == writing.job.id] == [(JobState.CANCELLED, jobs.SUPERSEDED)]
    assert done.regenerated == (notes[-1].id,) and notes[-1].state is JobState.PENDING and sent == 3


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


# #197: a lecture Capture's own cloud_policy is let go by the same form as its recordings, photos and files.

FILE_POLICIES = ("cloud_allowed", "local_only")
OWN_VALUES = ("local_only", "blocked")
EACH_CASE = [(file_policy, own) for file_policy in FILE_POLICIES for own in OWN_VALUES]
CHANGED_TO = {"local_only": "blocked", "blocked": "local_only"}


async def owned(hub, capture, old, new):
    """The Capture's own cloud_policy patched through the Mutation API, as a device or script does (#187)."""
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "capture", "id": capture["id"],
                                                    "set": {"cloud_policy": {"from": old, "to": new}}}], hub.core.hub_device)
    return result


async def capture_now(hub, capture):
    return await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.CAPTURE, capture["id"])))


async def capture_rev(hub, capture):
    return await hub.core.db.read(
        lambda snap: snap.execute("SELECT rev FROM sync_index WHERE entity = 'capture' AND id = ?", (capture["id"],)).fetchone()[0])


async def recorded_conflicts(hub):
    return await hub.core.db.read(lambda snap: [ref for (ref,) in snap.execute("SELECT json_extract(data, '$.entity_ref') FROM conflict_records ORDER BY id")])


def froms(form):
    """What the allow form patches: each id it names, with the policy the page showed."""
    return {name.removeprefix("from:"): value for name, value in form.items() if name.startswith("from:")}


def main_of(page):
    return page.text.split("<main>")[1]


async def own_valued_recording(hub, file_policy, own):
    """A session of one recording whose file is file_policy and whose Capture has own as its own value, settled."""
    session = await hub.session()
    recording = await hub.recording(session, segments=(SEGMENT_1,), policy=file_policy)
    assert (await owned(hub, recording, None, own))["result"] == "applied"
    await hub.settle()
    return session, recording


@pytest.mark.parametrize("file_policy", FILE_POLICIES)
async def test_a_recording_its_captures_own_value_holds_back_is_let_go_by_the_session_pages_form_and_noted(tmp_path, file_policy):
    """#197 decision 1: the Capture's own value is in the form beside its file (none when the file is cloud_allowed,
    case (a); the file too when it is local_only, case (b)); allowed, the recording is heard and its note written.
    Before, the page named the Capture's value and offered nothing that would let it go."""
    async with lecture_hub(tmp_path) as hub:
        session, recording = await own_valued_recording(hub, file_policy, "blocked")
        segment = recording["attachments"][0]
        before = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
            after = await client.get(f"/lectures/{session}")
        stored, file = await capture_now(hub, recording), await attachment(hub, segment["id"])
        heard, notes = await hub.jobs(TRANSCRIBE), await hub.jobs(NOTE)

    assert froms(form) == {recording["id"]: "blocked", **({segment["id"]: "local_only"} if file_policy == "local_only" else {})}
    assert "<small>Capture: blocked (명시값)</small>" in main_of(shown) and "no Hub page lets it go" not in shown.text
    assert sent.status_code == 303
    assert (stored["cloud_policy"], file["cloud_policy"]) == ("cloud_allowed", "cloud_allowed")
    assert before == [] and [job.state for job in heard] == [JobState.SUCCEEDED] and [job.state for job in notes] == [JobState.SUCCEEDED]
    assert "Held back" not in main_of(after)


@pytest.mark.parametrize(("file_policy", "own"), EACH_CASE)
async def test_the_form_of_a_captures_own_value_sent_twice_lets_it_go_once(tmp_path, file_policy, own):
    async with lecture_hub(tmp_path) as hub:
        session, recording = await own_valued_recording(hub, file_policy, own)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            first = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
            rev, heard, notes = await capture_rev(hub, recording), await hub.jobs(TRANSCRIBE), await hub.jobs(NOTE)
            again = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
        after = (await capture_rev(hub, recording), await hub.jobs(TRANSCRIBE), await hub.jobs(NOTE))
        stored = await capture_now(hub, recording)
        records = await recorded_conflicts(hub)

    assert froms(form)[recording["id"]] == own
    assert (first.status_code, again.status_code) == (303, 303)
    assert stored["cloud_policy"] == "cloud_allowed" and records == []
    assert [job.state for job in heard] == [JobState.SUCCEEDED] and [job.state for job in notes] == [JobState.SUCCEEDED]
    assert after == (rev, heard, notes)


@pytest.mark.parametrize(("file_policy", "own"), EACH_CASE)
async def test_a_form_drawn_before_the_captures_own_value_was_removed_is_refused_and_changes_nothing(tmp_path, file_policy, own):
    """#197 decision 1: the Capture is patched only while it has a value of its own; the form names what is gone, so it
    is refused whole and the page is to be drawn again, its file left as it is too."""
    async with lecture_hub(tmp_path) as hub:
        session, recording = await own_valued_recording(hub, file_policy, own)
        [held] = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            assert (await owned(hub, recording, own, None))["result"] == "applied"
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        stored, file = await capture_now(hub, recording), await attachment(hub, recording["attachments"][0]["id"])
        [still] = await hub.jobs(TRANSCRIBE)

    assert sent.status_code == 400 and "drawn again" in sent.text
    assert (stored.get("cloud_policy"), file["cloud_policy"]) == (None, file_policy)
    assert (still.id, still.state, still.outcome_code) == (held.id, JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)


@pytest.mark.parametrize(("file_policy", "own"), EACH_CASE)
async def test_a_form_drawn_before_the_captures_own_value_changed_is_a_conflict_named_apart_from_the_files(tmp_path, file_policy, own):
    """D18: the form's from is the value the page showed; another value set since wins, the patch is kept in a
    ConflictRecord, nothing is retried, and the answer names the Capture's value, not a file."""
    async with lecture_hub(tmp_path) as hub:
        session, recording = await own_valued_recording(hub, file_policy, own)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            assert (await owned(hub, recording, own, CHANGED_TO[own]))["result"] == "applied"
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
        stored = await capture_now(hub, recording)
        records = await recorded_conflicts(hub)
        [still] = await hub.jobs(TRANSCRIBE)
        notes = await hub.jobs(NOTE)

    assert sent.status_code == 409 and 'href="/conflicts"' in main_of(sent)
    assert "1 Capture&#x27;s own cloud_policy was changed since the page was drawn" in main_of(sent)
    assert "recording, photo or file" not in main_of(sent)
    assert stored["cloud_policy"] == CHANGED_TO[own] and records == [f"capture:{recording['id']}"]
    assert (still.state, still.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED) and notes == []


async def photos_held_by_their_captures_own_value(hub):
    """A session of a recording and a camera Capture's photo, run until its note is planned; then the photo's Capture
    is given local_only as its own value and every job run (fact A with the Capture's value)."""
    session = await hub.session()
    await hub.recording(session, segments=(SEGMENT_1,))
    camera = await hub.photos(session, camera_photo())
    while not await hub.jobs(NOTE):
        assert await hub.runner.run_one() is not None
    assert (await owned(hub, camera, None, "local_only"))["result"] == "applied"
    await hub.settle()
    return session, camera


async def test_a_note_blocked_when_a_photos_capture_was_given_local_only_is_written_once_its_value_is_allowed(tmp_path):
    """Fact A with the Capture's own value (#197 decision 3): letting the Capture go retries the note job it blocked,
    whose job_key planning again lands on; no other note job is started for it."""
    async with lecture_hub(tmp_path) as hub:
        session, camera = await photos_held_by_their_captures_own_value(hub)
        blocked, *others = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        notes = await hub.jobs(NOTE)
        note = await current_note(hub, session)
        body = await hub.body(note)

    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert froms(form) == {camera["id"]: "local_only"} and sent.status_code == 303
    assert [(job.id, job.state) for job in notes] == [(blocked.id, JobState.SUCCEEDED), *((job.id, JobState.SUCCEEDED) for job in others)]
    assert note["job_key"] == blocked.job_key
    assert all(warning["code"] != "inputs_excluded" for warning in body.get("warnings", []))


async def test_a_note_that_left_out_a_photo_its_captures_value_held_is_written_again_with_it_once_the_value_is_allowed(tmp_path):
    """Fact B with the Capture's own value: planning again converges on the first note's job, so the note is planned
    again under a nonce and the new note, with the photo, is the current one."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        camera = await hub.photos(session, camera_photo())
        await hub.settle()
        assert (await owned(hub, camera, None, "local_only"))["result"] == "applied"
        await replanned(hub, session)
        await hub.settle()
        first, without_photo = await hub.jobs(NOTE)
        done = await allowed(hub, camera, {camera["id"]: "local_only"})
        await hub.settle()
        notes = await hub.jobs(NOTE)
        note = await current_note(hub, session)
        body = await hub.body(note)

    assert [result["result"] for result in done.results] == ["applied"]
    assert done.retried == () and len(done.regenerated) == 1
    assert [job.id for job in notes[:2]] == [first.id, without_photo.id] and len(notes) == 3
    again = notes[2]
    assert (again.id, again.state, note["job_key"]) == (done.regenerated[0], JobState.SUCCEEDED, again.job_key)
    assert all(warning["code"] != "inputs_excluded" for warning in body.get("warnings", []))


async def test_two_captures_of_a_session_holding_the_same_recording_are_let_go_by_one_form(tmp_path):
    """#197 decision 5: the session reads the bytes once, so the page offers the files of every Capture of the session
    holding them in one form; before, it offered the first Capture's only, and then said another Capture held them."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        first = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        second = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        await hub.settle()
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
            after = await client.get(f"/lectures/{session}")
        policies = [(await attachment(hub, each["attachments"][0]["id"]))["cloud_policy"] for each in (first, second)]
        heard, notes = await hub.jobs(TRANSCRIBE), await hub.jobs(NOTE)

    assert froms(form) == {first["attachments"][0]["id"]: "local_only", second["attachments"][0]["id"]: "local_only"}
    assert sent.status_code == 303 and policies == ["cloud_allowed", "cloud_allowed"]
    assert heard and {job.state for job in heard} == {JobState.SUCCEEDED} and [job.state for job in notes] == [JobState.SUCCEEDED]
    assert "Held back" not in main_of(after)


async def test_the_own_value_of_another_capture_of_the_session_holding_the_same_recording_is_let_go_by_the_same_form(tmp_path):
    """#197 decision 5 with decision 1: what the second Capture's own value holds is in the first Capture's form."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        first = await hub.recording(session, segments=(SEGMENT_1,), policy="local_only")
        second = await hub.recording(session, segments=(SEGMENT_1,))
        assert (await owned(hub, second, None, "blocked"))["result"] == "applied"
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
        stored = await capture_now(hub, second)
        heard, notes = await hub.jobs(TRANSCRIBE), await hub.jobs(NOTE)

    assert froms(form) == {first["attachments"][0]["id"]: "local_only", second["id"]: "blocked"}
    assert "<small>Capture: blocked (명시값)</small>" in main_of(shown)
    assert sent.status_code == 303 and stored["cloud_policy"] == "cloud_allowed"
    assert heard and {job.state for job in heard} == {JobState.SUCCEEDED} and [job.state for job in notes] == [JobState.SUCCEEDED]


# Fix 1 of the review of #197.

async def test_a_captures_own_value_let_go_runs_again_each_of_its_recordings_and_the_note(tmp_path):
    """#197 decision 3: a Capture's value is in the minimum over every input of it, so letting it go retries the held
    jobs of each of its segments, not only the first's, and the note is written from both."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        recording = await hub.recording(session, segments=(SEGMENT_0, SEGMENT_1))
        assert (await owned(hub, recording, None, "blocked"))["result"] == "applied"
        await hub.settle()
        held = await hub.jobs(TRANSCRIBE)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
        heard, notes = await hub.jobs(TRANSCRIBE), await hub.jobs(NOTE)

    assert froms(form) == {recording["id"]: "blocked"} and sent.status_code == 303
    assert len(held) == 2 and {(job.state, job.outcome_code) for job in held} == {(JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)}
    assert [(job.id, job.state) for job in heard] == [(job.id, JobState.SUCCEEDED) for job in held]
    assert [job.state for job in notes] == [JobState.SUCCEEDED]


SEGMENT_2 = [(30_000, True)]


async def test_captures_tied_by_the_same_bytes_through_others_are_let_go_by_one_form(tmp_path):
    """#197 decision 5: a chain A-B-C-D, each sharing bytes with the next only, is one Release, so the page draws one
    form for the four, which lets every file go. A chain of four, since no Capture of it reaches every other in one
    step, whichever the session's order puts first."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        chain = [await hub.recording(session, segments=segments, policy="local_only")
                 for segments in ((SEGMENT_0,), (SEGMENT_0, SEGMENT_1), (SEGMENT_1, SEGMENT_2), (SEGMENT_2,))]
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
            await hub.settle()
            after = await client.get(f"/lectures/{session}")
        files = [each["id"] for capture in chain for each in capture["attachments"]]
        policies = [(await attachment(hub, each))["cloud_policy"] for each in files]

    assert main_of(shown).count(f'action="/lectures/{session}/allow-cloud"') == 1
    assert froms(form) == dict.fromkeys(files, "local_only")
    assert sent.status_code == 303 and policies == ["cloud_allowed"] * len(files)
    assert "Held back" not in main_of(after)


async def test_a_file_of_another_capture_of_the_release_still_held_by_that_captures_value_says_it_is_its_own(tmp_path):
    """still_blocked's reason is seen from the Capture holding the file, not the one the form names: the second
    Capture's file let go is still held by the second Capture's own value, which is that file's Capture's value."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        first = await hub.recording(session, segments=(SEGMENT_0,), policy="local_only")
        second = await hub.recording(session, segments=(SEGMENT_0, SEGMENT_1), policy="local_only")
        assert (await owned(hub, second, None, "blocked"))["result"] == "applied"
        await hub.settle()
        only_second = second["attachments"][1]
        done = await allowed(hub, first, {only_second["id"]: "local_only"})

    assert [result["result"] for result in done.results] == ["applied"] and done.retried == ()
    assert done.still_blocked == ((only_second["blob_sha256"], "this Capture's own cloud_policy is blocked (set through the API)"),)


# #203 decision 4: a job retried is no stand-in for a note coming.

async def test_a_file_held_back_in_the_inbox_and_filed_into_a_lecture_is_noted_once_its_session_lets_it_go(tmp_path):
    """The file's classify.inbox, held back in the Inbox, runs again and ends FAILED by design (the Capture is filed),
    which plans no note: the allow plans it itself, as a retried job no longer stands in for one."""
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        session = await hub.session(await hub.course())
        capture = await hub.unfiled("강의 자료 첫째 줄\n\n둘째 단락".encode(), name="slides.txt", policy="blocked")
        await hub.settle()
        [held] = await hub.jobs(CLASSIFY)
        await filed_into(hub, capture, session)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            posted = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        [classified] = await hub.jobs(CLASSIFY)
        notes = await hub.jobs(NOTE)

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert froms(form) == {capture["attachments"][0]["id"]: "blocked"} and posted.status_code == 303
    assert (classified.id, classified.state) == (held.id, JobState.FAILED)
    assert [job.state for job in notes] == [JobState.SUCCEEDED]


async def test_a_note_job_released_by_a_purge_does_not_keep_the_allow_from_planning_the_note(tmp_path):
    """#203 decision 4: a note job blocked by a photo made local_only stays BLOCKED once the photo is purged, under a
    released: key; it writes no note, so a file let go from the session page later still gets the note planned."""
    async with lecture_hub(tmp_path) as hub:
        recording = await tightened_once_the_note_is_planned(hub)
        session = session_of(recording)
        await purge.purge_blob(hub.core.db, hub.core.blobs, recording["attachments"][1]["blob_sha256"], hooks=PurgeHooks())
        await hub.settle()
        await hub.document(session, "파일 본문 첫 줄\n\n둘째 단락".encode(), name="f.txt", mime="text/plain", policy="local_only")
        await hub.settle()
        stale, *_ = await hub.jobs(NOTE)
        before = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
            posted = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        notes = await hub.jobs(NOTE)
        planned = notes[-1]
        left_out = await hub.left_out(planned)

    assert (stale.state, jobs.is_released(stale)) == (JobState.BLOCKED, True)
    assert posted.status_code == 303 and len(notes) == len(before) + 1
    assert (planned.state, left_out, jobs.is_released(planned)) == (JobState.SUCCEEDED, (0, 0), False)
