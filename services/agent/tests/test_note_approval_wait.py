"""#189: a lecture note waits for an input whose send is held for the user's approval, and goes on without one the user
skipped; an input held back by its policy or a setting ends as before (#8 decisions 3, 7 and 10). A synthetic PDF with
a text layer on two pages and none on two (MIXED), synthetic recordings and the fake provider only."""

import html

from fake_provider import FakeProvider
from lecture_harness import admin_client, form_of, lecture_hub, new_id
from pdf_files import pdf_bytes
from test_admin import ORIGIN
from test_allow_cloud import patched
from test_approvals_admin import approve_waiting
from test_page_ocr import MIXED, note_prompts, reading

from campuslife_hub import jobs, lectures, mutations, purge
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, OCR, TRANSCRIBE
from campuslife_hub.providers import Capability, Route
from campuslife_hub.purge import PurgeHooks

SPOKEN = ([(30_000, True)],)
"""One recording segment of 30 s: one piece to hear."""


async def waiting_inputs(hub):
    return [job for job in await hub.jobs() if job.job_type != NOTE and jobs.awaiting_approval(job)]


async def allow(hub, client, session):
    form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/allow-cloud")
    assert (await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)).status_code == 303
    await hub.settle()


async def test_a_note_waits_for_every_input_held_for_approval_and_is_planned_and_sent_once(tmp_path):
    """S3: with every send confirmed, approving the recording and the page reading one after the other plans one note,
    not one more each time an input is approved."""
    async with lecture_hub(tmp_path, answer=reading(), confirm_each_send=True) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.recording(session, segments=SPOKEN)
        await hub.settle()
        held = sorted(job.job_type for job in await waiting_inputs(hub))
        async with admin_client(hub) as client:
            planned = []
            for job_type in held:
                planned.append(len(await hub.jobs(NOTE)))
                await approve_waiting(hub, client, job_type)
            note_jobs = await hub.jobs(NOTE)
            assert held == [OCR, TRANSCRIBE] and (planned, len(note_jobs)) == ([0, 0], 1), [job.params for job in note_jobs]
            [note] = note_jobs
            await approve_waiting(hub, client, NOTE)
        notes = await hub.artifacts(LECTURE_NOTE)
        [done] = await hub.jobs(NOTE)
        left_out = await hub.left_out(done)

    assert jobs.awaiting_approval(note) and len(note.params["inputs"]) == 3
    assert (done.state, left_out) == (JobState.SUCCEEDED, (0, 0))
    assert len(note_prompts(hub)) == 1 and len(notes) == 1


async def test_skipping_the_page_reading_held_for_approval_plans_the_note_from_the_rest_at_once(tmp_path):
    """S3b: the user approves the recording and skips the page reading; the skip ends the input, and its end plans the
    note without the pages (#189 decision 3)."""
    async with lecture_hub(tmp_path, answer=reading(), confirm_each_send=True) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.recording(session, segments=SPOKEN)
        await hub.settle()
        async with admin_client(hub) as client:
            await approve_waiting(hub, client, TRANSCRIBE)
            before = await hub.jobs(NOTE)
            [ocr] = await hub.jobs(OCR)
            sent = await client.post(f"/approvals/{ocr.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)
            [planned] = await hub.jobs(NOTE)
            await hub.settle()
            [note] = await hub.jobs(NOTE)
            await approve_waiting(hub, client, NOTE)
        [done] = await hub.jobs(NOTE)
        left_out = await hub.left_out(done)

    assert before == [] and sent.status_code == 303 and planned.state is JobState.PENDING
    assert jobs.awaiting_approval(note) and len(note.params["inputs"]) == 2 and left_out == (0, 1)
    assert done.state is JobState.SUCCEEDED and hub.sent(Capability.SEE) == [] and len(note_prompts(hub)) == 1


async def note_state(hub):
    """Each note's (excluded, unprocessed, number of inputs), every note job having written one, and how many there are."""
    return [(*await hub.left_out(job), len(job.params["inputs"])) for job in await hub.jobs(NOTE)], len(await hub.artifacts(LECTURE_NOTE))


async def test_a_file_held_back_by_its_policy_is_left_out_of_the_note_until_it_is_allowed_once(tmp_path):
    """S1 (#8 decisions 3, 7 and 10, unchanged): a policy_blocked input has ended; the note before the allow counts it
    out, and the allow writes one more note, one more call."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.recording(session, segments=SPOKEN)
        await hub.settle()
        before = await note_state(hub)
        async with admin_client(hub) as client:
            await allow(hub, client, session)
        after = await note_state(hub)

    assert before == ([(1, 0, 1)], 1)
    assert after == ([(1, 0, 1), (0, 0, 3)], 2) and len(note_prompts(hub)) == 2


async def test_a_session_of_one_held_back_file_gets_its_note_once_it_is_allowed(tmp_path):
    """S1b: nothing to write before the allow, one call after it."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.settle()
        before = await note_state(hub)
        async with admin_client(hub) as client:
            await allow(hub, client, session)
        after = await note_state(hub)

    assert before == ([], 0) and after == ([(0, 0, 2)], 1) and len(note_prompts(hub)) == 1


async def test_a_note_written_on_this_computer_reads_the_file_before_its_pages_are_allowed_and_again_after(tmp_path):
    """S2 (kept as it is, #189 decision 2): the note's local provider takes the local_only file, whose pages the cloud
    route may not read; the note does not wait for that, and the allow writes a second note, at no cloud cost."""
    local = FakeProvider(name="local", local=True, answer=reading())
    async with lecture_hub(tmp_path, answer=reading(), others=[local]) as hub:
        await hub.core.db.write(lambda tx: lectures.provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.settle()
        before = await note_state(hub)
        [ocr] = await hub.jobs(OCR)
        async with admin_client(hub) as client:
            await allow(hub, client, session)
        after = await note_state(hub)

    assert (ocr.state, ocr.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert before == ([(0, 1, 1)], 1) and after == ([(0, 1, 1), (0, 0, 2)], 2)
    assert len([call for call in local.calls if call[0] is Capability.GENERATE]) == 2 and hub.sent(Capability.GENERATE) == []


async def test_a_page_reading_with_no_provider_set_up_does_not_hold_the_note_back(tmp_path):
    """S4: not_set_up has ended (#189 decision 2); waiting would leave the session without a note until the user sets a
    route."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        await hub.core.db.write(lambda tx: lectures.provider_settings.set_route(tx, Capability.SEE, Route("missing", "m")))
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.recording(session, segments=SPOKEN)
        await hub.settle()
        [ocr] = await hub.jobs(OCR)
        state = await note_state(hub)

    assert (ocr.state, ocr.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert state == ([(0, 1, 2)], 1) and len(note_prompts(hub)) == 1


async def test_an_input_held_for_approval_whose_policy_then_keeps_it_from_the_note_is_counted_out_not_waited_for(tmp_path):
    """#189 decision 4: the policy is looked at before the approval; an input the note may not take is excluded
    whatever its job waits for, so tightening its policy does not hold the note back for an approval that will never
    matter to it."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        await hub.recording(session, segments=SPOKEN)
        tightened = await hub.recording(session, segments=([(40_000, True)],))
        await hub.settle()
        attachment = tightened["attachments"][0]
        [kept] = [job for job in await hub.jobs(TRANSCRIBE) if job.inputs != (attachment["blob_sha256"],)]
        async with admin_client(hub) as client:
            form = form_of(await client.get("/approvals"), f"/approvals/{kept.id}")
            assert (await client.post(f"/approvals/{kept.id}", data=form, headers=ORIGIN)).status_code == 303
        await hub.settle()
        [waiting] = [job for job in await hub.jobs(TRANSCRIBE) if job.inputs == (attachment["blob_sha256"],)]
        before = await hub.plan(session)
        assert (await patched(hub, attachment["id"], "cloud_allowed", "local_only"))["result"] == "applied"
        [note] = await hub.plan(session)

    assert jobs.awaiting_approval(waiting) and before == []
    assert note.job_type == NOTE and len(note.params["inputs"]) == 1


async def one_heard_one_held(hub):
    """A session of two recordings, every send confirmed: the first approved and heard, the second held for approval."""
    session = await hub.session()
    heard = await hub.recording(session, segments=SPOKEN)
    await hub.recording(session, segments=([(40_000, True)],))
    await hub.settle()
    [first] = [job for job in await hub.jobs(TRANSCRIBE) if job.inputs == (heard["attachments"][0]["blob_sha256"],)]
    async with admin_client(hub) as client:
        form = form_of(await client.get("/approvals"), f"/approvals/{first.id}")
        assert (await client.post(f"/approvals/{first.id}", data=form, headers=ORIGIN)).status_code == 303
    await hub.settle()
    return session


async def test_the_session_page_counts_the_inputs_the_note_waits_to_have_approved(tmp_path):
    """#189 decision 6: the note is not planned while an input waits for an approval, and the page says how many wait
    and where to approve or skip them."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await one_heard_one_held(hub)
        async with admin_client(hub) as client:
            waiting = await client.get(f"/lectures/{session}")
            [held] = await waiting_inputs(hub)
            await client.post(f"/approvals/{held.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)
            await hub.settle()
            planned = await client.get(f"/lectures/{session}")
        notes = await hub.jobs(NOTE)

    main = waiting.text.split("<main>")[1]
    assert "승인을 기다리는 입력 1개" in main and 'href="/approvals"' in main
    assert "승인을 기다리는 입력" not in planned.text and len(notes) == 1


async def test_regenerating_while_an_input_waits_for_approval_says_it_is_still_being_read(tmp_path):
    """다시 만들기 answers as plan_session plans (#189 decision 1): an input held for approval is still being read,
    not something the note's provider may not take."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await one_heard_one_held(hub)
        async with admin_client(hub) as client:
            sent = await client.post(f"/lectures/{session}/regenerate", data={"nonce": new_id()}, headers=ORIGIN)
        notes = await hub.jobs(NOTE)

    assert "still being read" in sent.text and "Approvals page" in sent.text and notes == []


# Fix 1 of the review of #192.

async def test_purging_the_input_the_note_waits_for_plans_the_note_from_the_rest(tmp_path):
    """A purge releases the job held for approval, which ends it as an approval or a skip would: its end hooks run
    (owed to the runner's next pass, the Attachments and their links being gone), and the note is planned."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await one_heard_one_held(hub)
        [held] = await waiting_inputs(hub)
        before = await hub.jobs(NOTE)
        await purge.purge_blob(hub.core.db, hub.core.blobs, held.inputs[0], hooks=PurgeHooks())
        await hub.settle()
        [note] = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")

    assert before == [] and jobs.awaiting_approval(note) and len(note.params["inputs"]) == 1
    main = shown.text.split("<main>")[1]
    assert "No note is planned yet" not in main and "The note job is blocked" in main


async def test_regenerating_when_the_only_input_left_the_notes_policy_while_held_says_nothing_may_go(tmp_path):
    """#189 decision 4 in 다시 만들기 too: an input the note's provider may not take holds nothing back, whatever its
    job waits for, so the answer is the one for an excluded input, not "still being read"."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await hub.session()
        held = await hub.recording(session, segments=SPOKEN)
        await hub.settle()
        assert (await patched(hub, held["attachments"][0]["id"], "cloud_allowed", "local_only"))["result"] == "applied"
        async with admin_client(hub) as client:
            sent = await client.post(f"/lectures/{session}/regenerate", data={"nonce": new_id()}, headers=ORIGIN)

    said = html.unescape(sent.text)
    assert sent.status_code == 409 and "may go to the note's provider" in said and "still being read" not in said


async def test_a_note_nothing_holds_back_any_more_can_be_written_from_the_session_page_once(tmp_path):
    """The policy of the input held for approval was tightened, which plans nothing (the applier plans no session):
    the page offers 다시 만들기 rather than a dead end, the note it writes leaves the input out, and the input's job
    ending later plans no second note."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await one_heard_one_held(hub)
        [held] = await waiting_inputs(hub)
        attachment = await hub.core.db.read(lambda snap: snap.execute("SELECT id FROM attachments WHERE blob_sha256 = ?", (held.inputs[0],)).fetchone()[0])
        assert (await patched(hub, attachment, "cloud_allowed", "local_only"))["result"] == "applied"
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/regenerate")
            sent = await client.post(f"/lectures/{session}/regenerate", data=form, headers=ORIGIN)
            await hub.settle()
            [written] = await hub.jobs(NOTE)
            await client.post(f"/approvals/{held.id}/skip", data={"approval": "confirmation"}, headers=ORIGIN)
            await hub.settle()
            await approve_waiting(hub, client, NOTE)
        notes = await hub.jobs(NOTE)
        left_out = await hub.left_out(written)

    assert "승인을 기다리는 입력" not in shown.text and sent.status_code == 303
    assert (left_out, len(written.params["inputs"])) == ((1, 0), 1)
    assert [note.id for note in notes] == [written.id]


async def test_a_session_whose_held_recording_moved_to_another_session_can_have_its_note_written(tmp_path):
    """Moving a Capture is a relation Mutation, and the applier plans no session: the session it left offers
    다시 만들기 for the note of what it still has."""
    async with lecture_hub(tmp_path, confirm_each_send=True) as hub:
        session = await one_heard_one_held(hub)
        other = await hub.session(title="4주차", date="2026-03-09")
        [held] = await waiting_inputs(hub)
        attachment = await hub.core.db.read(lambda snap: snap.execute("SELECT id FROM attachments WHERE blob_sha256 = ?", (held.inputs[0],)).fetchone()[0])
        source = f"attachment:{attachment}"
        moved = await mutations.apply(hub.core.db, [
            {"mutation_id": new_id(), "op": "delete", "entity": "relation", "id": f"{source}|about|item:{session}"},
            {"mutation_id": new_id(), "op": "create", "entity": "relation", "id": f"{source}|about|item:{other}",
             "data": {"from": source, "type": "about", "to": f"item:{other}"}},
        ], hub.core.hub_device)
        await hub.settle()
        before = await hub.jobs(NOTE)
        async with admin_client(hub) as client:
            form = form_of(await client.get(f"/lectures/{session}"), f"/lectures/{session}/regenerate")
            sent = await client.post(f"/lectures/{session}/regenerate", data=form, headers=ORIGIN)
        [note] = await hub.jobs(NOTE)

    assert [result["result"] for result in moved] == ["applied", "applied"] and before == []
    assert sent.status_code == 303 and note.params["session"] == session and len(note.params["inputs"]) == 1


async def test_a_page_reading_held_for_approval_whose_file_left_the_notes_policy_is_not_waited_for(tmp_path):
    """#189 decision 4 on the file branch (the page reading): the reviewer's c9."""
    async with lecture_hub(tmp_path, answer=reading(), confirm_each_send=True) as hub:
        session = await hub.session()
        capture = await hub.document(session, pdf_bytes(MIXED))
        await hub.recording(session, segments=SPOKEN)
        await hub.settle()
        async with admin_client(hub) as client:
            await approve_waiting(hub, client, TRANSCRIBE)
        [ocr] = await hub.jobs(OCR)
        before = [spec for spec in await hub.plan(session) if spec.job_type == NOTE]
        assert (await patched(hub, capture["attachments"][0]["id"], "cloud_allowed", "local_only"))["result"] == "applied"
        after = [spec for spec in await hub.plan(session) if spec.job_type == NOTE]

    assert jobs.awaiting_approval(ocr) and before == []
    assert len(after) == 1 and len(after[0].params["inputs"]) == 1
