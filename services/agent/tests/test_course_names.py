"""The names of a course and of its lectures in a note's prompt (#228): they are of no file, so the course's own default
cloud_policy decides whether they go, an open conflict over it counting as the stricter value it asks for."""

import json

import pytest
from fake_provider import LLM, PRICES, FakeProvider, set_up
from lecture_harness import SEGMENT_1, STT, STT_PRICES, answering, block, lecture_hub, new_id
from test_summary_admin import asking, course_of, narrowed, patched

from campuslife_hub import jobs, lectures, store
from campuslife_hub.jobs import JobState, OutcomeCode, Pipeline
from campuslife_hub.providers import Capability, ProviderFailed, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.store import Entity, EntityRef

DEFAULT = "fields.default_cloud_policy"
PLAIN = {"blocks": [block("paragraph", "본문", "B:1")], "suggestions": []}
INSIDE = Route("inside", "small")
NAMED = "Course: 비밀 과목\nLecture: 비밀 강의\n\nBlocks:"
UNNAMED = "Lecture: 2026-03-02\n\nBlocks:"


async def secret_lecture(lecture, policy):
    """A lecture of a course whose default is policy, with a recording that may go."""
    course = await course_of(lecture, "비밀 과목", policy)
    session = await lecture.session(course, title="비밀 강의")
    await lecture.recording(session, segments=(SEGMENT_1,))
    return course, session


def on_the_note(lecture, monkeypatch, before):
    """Await before(n) as the n-th call of a note reaches the gateway, after the Hub looked and before the call is judged;
    the inputs of each such call."""
    generate, reached = lecture.gateway.generate, []

    async def late(inputs, prompt, **kwargs):
        reached.append(tuple(inputs))
        await before(len(reached))
        return await generate(inputs, prompt, **kwargs)
    monkeypatch.setattr(lecture.gateway, "generate", late)
    return reached


async def note_and_prompts(lecture):
    [note] = await lecture.jobs(lectures.NOTE)
    return note, [prompt.text for prompt in lecture.sent(Capability.GENERATE)]


@pytest.mark.parametrize("policy", [None, "local_only", "blocked"])
async def test_a_note_of_a_course_whose_default_keeps_its_names_in_is_written_under_the_lectures_date(tmp_path, policy):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        await secret_lecture(lecture, policy)
        await lecture.settle()
        note, [prompt] = await note_and_prompts(lecture)
        [sent] = await lecture.sends(Capability.GENERATE)
    assert note.state is JobState.SUCCEEDED
    assert prompt.startswith(UNNAMED) and "비밀" not in prompt and "Course:" not in prompt
    assert all(each.startswith("artifact:") for each in sent["inputs"])


async def test_the_names_go_with_a_note_where_the_default_allows_and_the_audit_log_holds_their_ids_alone(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, session = await secret_lecture(lecture, "cloud_allowed")
        await lecture.settle()
        _, [prompt] = await note_and_prompts(lecture)
        [sent] = await lecture.sends(Capability.GENERATE)
    assert prompt.startswith(NAMED)
    assert sent["inputs"][-2:] == [f"item:{course}", f"item:{session}"] and "비밀" not in json.dumps(sent, ensure_ascii=False)


@pytest.mark.parametrize("asked", ["blocked", "local_only", None])
async def test_an_open_conflict_that_asks_for_a_stricter_default_keeps_the_names_out_of_a_note(tmp_path, asked):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, _ = await secret_lecture(lecture, "cloud_allowed")
        await asking(lecture, course, "cloud_allowed", asked)
        await lecture.settle()
        note, [prompt] = await note_and_prompts(lecture)
    assert note.state is JobState.SUCCEEDED and prompt.startswith(UNNAMED) and "비밀" not in prompt


async def test_an_open_conflict_that_asks_for_a_looser_default_lets_no_name_go(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, _ = await secret_lecture(lecture, "local_only")
        await asking(lecture, course, "local_only", "cloud_allowed")
        await lecture.settle()
        _, [prompt] = await note_and_prompts(lecture)
    assert prompt.startswith(UNNAMED) and "비밀" not in prompt


async def test_a_default_narrowed_as_the_note_goes_keeps_the_names_in_and_the_note_is_written_without_them(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, _ = await secret_lecture(lecture, "cloud_allowed")

        async def narrow(call):
            if call == 1:
                await patched(lecture, course, {DEFAULT: {"from": "cloud_allowed", "to": "blocked"}})
        reached = on_the_note(lecture, monkeypatch, narrow)
        await lecture.settle()
        note, prompts = await note_and_prompts(lecture)
        sends = await lecture.sends(Capability.GENERATE)
    assert (note.state, note.attempts) == (JobState.SUCCEEDED, 1)
    assert [prompt.partition("\n\n")[0] for prompt in prompts] == ["Lecture: 2026-03-02"] and len(sends) == 1
    assert [f"item:{course}" in inputs for inputs in reached] == [True, False]


@pytest.mark.parametrize("names_too", [False, True])
async def test_a_file_narrowed_as_the_note_goes_blocks_it_whatever_its_names_may(tmp_path, monkeypatch, names_too):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, session = await secret_lecture(lecture, "cloud_allowed")

        async def narrow(call):
            if call == 1:
                await narrowed(lecture, session)
                if names_too:
                    await patched(lecture, course, {DEFAULT: {"from": "cloud_allowed", "to": "blocked"}})
        reached = on_the_note(lecture, monkeypatch, narrow)
        await lecture.settle()
        note, prompts = await note_and_prompts(lecture)
    assert (note.state, note.outcome_code, prompts) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED, [])
    assert len(reached) == 2


@pytest.mark.parametrize("gone", ["session moved", "session gone", "course gone"])
async def test_a_lecture_moved_to_a_blocked_course_or_gone_as_the_note_goes_keeps_its_name_in(tmp_path, monkeypatch, gone):
    """#228 decision 3 as amended: a title is judged by the course its lecture is in at the send."""
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, session = await secret_lecture(lecture, "cloud_allowed")
        shut = await course_of(lecture, "막은 과목", "blocked")

        async def change(call):
            if call == 1 and gone == "session moved":
                await patched(lecture, session, {"fields.course_id": {"from": course, "to": shut}})
            elif call == 1:
                item = session if gone == "session gone" else course
                await lecture.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.ITEM, item), None))
        reached = on_the_note(lecture, monkeypatch, change)
        await lecture.runner.run_due()
        _, prompts = await note_and_prompts(lecture)
        sends = await lecture.sends(Capability.GENERATE)
    assert [prompt.partition("\n\n")[0] for prompt in prompts] == ["Lecture: 2026-03-02"] and len(reached) == 2 and len(sends) == 1


async def test_a_default_loosened_again_right_after_the_names_were_turned_down_leaves_no_note_blocked(tmp_path, monkeypatch):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, _ = await secret_lecture(lecture, "cloud_allowed")
        generate, calls = lecture.gateway.generate, []

        async def flapping(inputs, prompt, **kwargs):
            calls.append(prompt)
            await patched(lecture, course, {DEFAULT: {"from": "cloud_allowed", "to": "blocked"}})
            made = await generate(inputs, prompt, **kwargs)
            await patched(lecture, course, {DEFAULT: {"from": "blocked", "to": "cloud_allowed"}})
            return made
        monkeypatch.setattr(lecture.gateway, "generate", flapping)
        await lecture.settle()
        note, prompts = await note_and_prompts(lecture)
    assert note.state is JobState.SUCCEEDED and len(calls) == 2
    assert [prompt.partition("\n\n")[0] for prompt in prompts] == ["Lecture: 2026-03-02"]


async def generate_goes_to(lecture, route):
    await lecture.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, route))


@pytest.mark.parametrize(("planned", "now", "goes"), [(LLM, INSIDE, False), (INSIDE, LLM, True)])
async def test_the_route_a_note_goes_to_decides_its_names_not_the_one_set_since(tmp_path, planned, now, goes):
    """A local_only default: its names go to a provider on this computer and to no other."""
    failed = []

    def once_failing(capability, payload):
        if capability is Capability.GENERATE and not failed:
            failed.append(payload)
            raise ProviderFailed("down")
        return answering(PLAIN)(capability, payload)
    inside = FakeProvider(name="inside", local=True, answer=once_failing)
    async with lecture_hub(tmp_path, answer=once_failing, others=(inside,)) as lecture:
        await generate_goes_to(lecture, planned)
        await secret_lecture(lecture, "local_only")
        await lecture.settle()
        await generate_goes_to(lecture, now)
        await lecture.settle(retries=1)
        note, outside = await note_and_prompts(lecture)
    prompts = outside if planned is LLM else [payload.text for _, _, payload, _ in inside.calls]
    assert note.state is JobState.SUCCEEDED and len(prompts) == 2 and len(outside) + len(inside.calls) == 2
    assert [prompt.startswith(NAMED if goes else UNNAMED) and ("비밀" in prompt) == goes for prompt in prompts] == [True, True]


@pytest.mark.parametrize(("policy", "heading"), [("cloud_allowed", NAMED), ("local_only", UNNAMED)])
async def test_a_note_planned_before_a_provider_was_set_is_judged_by_the_one_it_then_goes_to(tmp_path, policy, heading):
    async with lecture_hub(tmp_path, answer=answering(PLAIN), routes=False) as lecture:
        await lecture.core.db.write(lambda tx: set_up(tx, route=STT, capability=Capability.TRANSCRIBE, prices=STT_PRICES))
        await secret_lecture(lecture, policy)
        await lecture.settle()
        note, prompts = await note_and_prompts(lecture)
        assert (note.outcome_code, note.params["route"], prompts) == (OutcomeCode.NOT_SET_UP, None, [])
        await lecture.core.db.write(lambda tx: set_up(tx, prices=PRICES))
        await lecture.core.db.write(lambda tx: jobs.retry(tx, note.id, now=lecture.clock()))
        await lecture.settle()
        _, [prompt] = await note_and_prompts(lecture)
    assert prompt.startswith(heading)


async def test_a_course_the_hub_does_not_hold_has_no_name_that_may_go(tmp_path):
    inside = FakeProvider(name="inside", local=True)
    async with lecture_hub(tmp_path, others=(inside,)) as lecture:
        course = await course_of(lecture, "비밀 과목", None)
        goes = [await lecture.core.db.read(lambda snap: lecture.gateway.names_go(snap, [f"item:{each}"], INSIDE)) for each in (course, new_id())]
    assert goes == [True, False]


async def test_a_note_already_made_is_not_made_again_when_the_names_stop_going(tmp_path):
    async with lecture_hub(tmp_path, answer=answering(PLAIN)) as lecture:
        course, session = await secret_lecture(lecture, "cloud_allowed")
        await lecture.settle()
        [made] = await lecture.jobs(lectures.NOTE)
        await patched(lecture, course, {DEFAULT: {"from": "cloud_allowed", "to": "blocked"}})
        [spec] = [each for each in await lecture.plan(session) if each.job_type == lectures.NOTE]
        await lecture.core.db.write(lambda tx: lecture.registry.enqueue(tx, spec))
        await lecture.settle()
        note, prompts = await note_and_prompts(lecture)
    assert note.id == made.id and len(prompts) == 1
    assert sorted(made.params) == ["excluded", "inputs", "route", "session", "unprocessed"]
    assert lectures.NOTE_PIPELINE == Pipeline("lecture.note-2", prompt_version="lecture.note-2")
