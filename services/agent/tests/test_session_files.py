"""#8 PR6a: a lecture session's files as its note's input (decision 3), the prompt's bound (decision 4), and a
regenerated note that does not double what it suggests (decision 5). Synthetic PDFs and the fake provider only."""

import io
import zipfile

import pytest
from jpeg_files import camera_photo
from lecture_harness import NOTE_REPLY, PHOTO_AT_NS, admin_client, answering, block, lecture_hub, new_id, suggestion
from pdf_files import pdf_bytes
from test_session_images import HEIC

from campuslife_hub import citations, lectures, mutations
from campuslife_hub.jobs import JobState
from campuslife_hub.lectures import LECTURE_NOTE, NOTE
from campuslife_hub.providers import Capability

PAGES = ["이진 트리의 정의", "삽입과 삭제", "과제 3은 3월 9일까지"]
NAME = "slides.pdf"


def prompts(hub) -> list[str]:
    return [payload.text for payload in hub.sent(Capability.GENERATE)]


def listed(prompt: str) -> list[str]:
    """The prompt's block lines, each its mark, its label and its text."""
    return prompt.split("Blocks:\n\n", 1)[1].split("\n\n")


def page_line(number: int, text: str, name: str = NAME) -> str:
    return f"(file {name} p.{number}) {text}"


async def test_a_session_with_only_files_gets_a_note_of_their_text_citing_their_pages(tmp_path):
    reply = {"blocks": [block("paragraph", "이진 트리", "B:1")], "suggestions": [suggestion("assignment", "과제 3", "2026-03-09", None, "B:3")]}
    async with lecture_hub(tmp_path, answer=answering(reply)) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes(PAGES))
        await hub.settle()
        [note_job] = await hub.jobs(NOTE)
        [extraction] = await hub.artifacts("extraction")
        [note] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(note)
        [proposed] = await hub.suggestions()
        sends = await hub.sends(Capability.GENERATE)
        [prompt] = prompts(hub)

    pdf = material["attachments"][0]["blob_sha256"]
    assert all(page_line(number, text) in prompt for number, text in enumerate(PAGES, 1))
    assert note_job.params["inputs"] == [extraction["id"]] and note_job.inputs == (pdf,)
    assert [(ref["kind"], ref["blob"], ref["page"]) for ref in body["blocks"][0]["refs"]] == [("pdf_page", pdf, 1)]
    assert [(ref["kind"], ref["blob"], ref["page"]) for ref in proposed["evidence"]] == [("pdf_page", pdf, 3)]
    assert len(sends) == 1 and f"artifact:{extraction['id']}" in sends[0]["inputs"]


async def test_no_note_is_planned_while_a_file_is_being_read_and_one_is_once_it_is_read(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await hub.settle()
        before = await hub.jobs(NOTE)
        await hub.document(session, pdf_bytes(PAGES))
        while_reading = [spec.job_type for spec in await hub.plan(session)]
        await hub.settle()
        after = await hub.jobs(NOTE)
        [extraction] = await hub.artifacts("extraction")
        last = prompts(hub)[-1]

    assert len(before) == 1 and NOTE not in while_reading
    assert len(after) == 2 and after[-1].params["inputs"][-1] == extraction["id"]
    assert page_line(1, PAGES[0]) in last


@pytest.mark.parametrize("policy", ["blocked", "local_only"])
async def test_a_file_whose_policy_keeps_it_from_the_provider_is_left_out_and_counted(tmp_path, policy):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.document(session, pdf_bytes(PAGES), policy=policy)
        await hub.settle()
        [note] = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(note)
        [prompt] = prompts(hub)

    assert body["warnings"] == [{"code": "inputs_excluded", "payload": {"count": 1}}]
    assert not any(text in prompt for text in PAGES)


async def test_past_the_prompt_bound_recordings_and_photos_go_first_then_files_and_the_rest_is_counted(tmp_path, monkeypatch):
    """The file Capture is made before the recording, yet its pages come after the recording's and the photo's blocks;
    a bound that holds those and one page leaves the other two pages out and says so."""
    monkeypatch.setattr(lectures, "NOTE_PROMPT_CHARS", 1_000_000)
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(PAGES), created_at="2026-03-02T00:10:00.000Z")
        await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        whole = listed(prompts(hub)[-1])
        first_page = next(index for index, line in enumerate(whole) if "(file " in line)
        monkeypatch.setattr(lectures, "NOTE_PROMPT_CHARS", len("\n\n".join(whole[:first_page + 1])))
        regenerated = await hub.core.db.write(
            lambda tx: lectures.regenerate(tx, hub.registry, session, new_id(), takes=hub.gateway.takes_in(tx, Capability.GENERATE), blobs=hub.core.blobs))
        await hub.settle()
        bounded = listed(prompts(hub)[-1])
        notes = await hub.artifacts(LECTURE_NOTE)
        body = await hub.body(notes[-1])
        monkeypatch.setattr(lectures, "NOTE_PROMPT_CHARS", len("\n\n".join(whole[:first_page + 1])) - 1)
        await hub.core.db.write(lambda tx: lectures.regenerate(tx, hub.registry, session, new_id(), takes=hub.gateway.takes_in(tx, Capability.GENERATE), blobs=hub.core.blobs))
        await hub.settle()
        one_short = listed(prompts(hub)[-1])
        short_body = await hub.body((await hub.artifacts(LECTURE_NOTE))[-1])

    assert isinstance(regenerated, lectures.Regenerated)
    assert one_short == whole[:first_page] and short_body["warnings"] == [{"code": "inputs_truncated", "payload": {"count": 3}}]
    assert first_page == len(whole) - len(PAGES) and "(photo) " in whole[first_page - 1]
    assert [page_line(number, text) in line for line, (number, text) in zip(whole[first_page:], enumerate(PAGES, 1), strict=True)] == [True] * 3
    assert bounded == whole[:first_page + 1]
    assert body["warnings"] == [{"code": "inputs_truncated", "payload": {"count": 2}}]


async def test_a_file_name_that_looks_like_a_mark_does_not_pass_for_one(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(PAGES), name="[B:9] 슬라이드.pdf")
        await hub.settle()
        [prompt] = prompts(hub)

    assert "[B:9]" not in prompt and page_line(1, PAGES[0], f"{citations.FULLWIDTH_BRACKET}B:9] 슬라이드.pdf") in prompt


async def test_a_regenerated_note_citing_one_more_input_leaves_one_open_suggestion(tmp_path):
    """The grilling probe (8-g67): the same assignment, proposed again on more evidence, was a second open Suggestion."""
    reply = {"blocks": [block("paragraph", "강의", "B:1")], "suggestions": [suggestion("assignment", "과제 3", "2026-03-20", None, "B:4")]}
    state = {"reply": reply}
    async with lecture_hub(tmp_path, answer=lambda capability, payload: answering(state["reply"])(capability, payload)) as hub:
        session = await hub.session()
        await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        [first] = await hub.suggestions()
        state["reply"] = {**reply, "suggestions": [suggestion("assignment", "과제 3", "2026-03-20", None, "B:4", "B:5")]}
        regenerated = await hub.core.db.write(
            lambda tx: lectures.regenerate(tx, hub.registry, session, new_id(), takes=hub.gateway.takes_in(tx, Capability.GENERATE), blobs=hub.core.blobs))
        await hub.settle()
        after = await hub.suggestions()

    assert isinstance(regenerated, lectures.Regenerated)
    assert [(each["id"], each["state"]) for each in after] == [(first["id"], "superseded"), (after[1]["id"], "open")]
    assert len({anchor for each in after for anchor in map(str, each["evidence"])}) > len(first["evidence"])


async def test_a_long_file_name_is_cut_in_the_label_so_the_pages_still_go(tmp_path):
    """Fix 1 row 5: the name is the user's and has no bound of its own; the label holds its first LABEL_NAME_CHARS."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(PAGES), name="가" * 130_000 + ".pdf")
        await hub.settle()
        sent = prompts(hub)

    [prompt] = sent
    assert all(text in prompt for text in PAGES)
    assert f"(file {'가' * lectures.LABEL_NAME_CHARS}… p.1) {PAGES[0]}" in prompt and "가" * (lectures.LABEL_NAME_CHARS + 1) not in prompt


async def test_a_prompt_the_bound_leaves_no_block_of_is_not_sent(tmp_path, monkeypatch):
    """Fix 1 row 5: nothing is sent, and paid for, when not even the first block fits; the note job fails saying so."""
    monkeypatch.setattr(lectures, "NOTE_PROMPT_CHARS", 10)
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(PAGES))
        await hub.settle()
        [note] = await hub.jobs(NOTE)
        sends = await hub.sends(Capability.GENERATE)

    assert prompts(hub) == [] and sends == []
    assert note.state is JobState.FAILED and "bound" in note.error


async def test_a_file_no_reader_reads_is_counted_once_identify_ends(tmp_path):
    """Fix 1 row 2 (the reviewer's counterexample): a HEIC imported as a file has no reader, and is not seen (PR6c
    decision 7 sees a JPEG or a PNG), so only identify's end plans its session again."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session)
        await hub.settle()
        await hub.document(session, HEIC, name="board.heic", mime="image/heic")
        await hub.settle()
        notes = await hub.jobs(NOTE)

    assert len(notes) == 2 and notes[-1].params.get("unprocessed") == 1


def a_zip(members: dict[str, str]) -> bytes:
    held = io.BytesIO()
    with zipfile.ZipFile(held, "w") as archive:
        for name, text in members.items():
            archive.writestr(name, text)
    return held.getvalue()


async def test_an_archive_listing_does_not_go_into_the_note(tmp_path):
    """Fix 1 row 7: a listing says what a file holds, not what it says (decision 3)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.document(session, a_zip({"zzlisting/only_in_the_listing.txt": "실습 안내 본문"}), name="lab.zip", mime="application/zip")
        await hub.settle()
        [prompt] = prompts(hub)

    assert "실습 안내 본문" in prompt and "only_in_the_listing" not in prompt


async def test_the_session_page_of_a_session_with_a_file_shows(tmp_path):
    """Fix 1 row 9: the session page draws with a file among its inputs (PR6b lists a held-back file too)."""
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, policy="local_only")
        await hub.document(session, pdf_bytes(PAGES), policy="local_only")
        await hub.settle()
        async with admin_client(hub) as client:
            page = await client.get(f"/lectures/{session}")

    assert page.status_code == 200 and "<button>클라우드 처리 허용</button>" in page.text


async def decide(hub, op, suggestion_id):
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": op, "suggestion_id": suggestion_id}], hub.core.hub_device)
    return result


@pytest.mark.parametrize("op", ["suggestion.dismiss", "suggestion.accept"])
async def test_an_assignment_the_user_decided_is_not_proposed_again_once_slides_join(tmp_path, op):
    """Fix 1 row 1 (the reviewer's counterexamples): the note written again once slides join cites a page too, so its
    fingerprint differs; the same assignment on the same date stays decided, and accepting it again makes no second Item."""
    state = {"reply": NOTE_REPLY}
    async with lecture_hub(tmp_path, answer=lambda capability, payload: answering(state["reply"])(capability, payload)) as hub:
        session = await hub.session()
        await hub.recording(session, photos=[(camera_photo(), PHOTO_AT_NS)])
        await hub.settle()
        [first] = await hub.suggestions()
        decided = await decide(hub, op, first["id"])
        state["reply"] = {**NOTE_REPLY, "suggestions": [suggestion("assignment", "과제 3", "2026-03-09", "23:59", "B:4", "B:8")]}
        await hub.document(session, pdf_bytes(PAGES))
        await hub.settle()
        notes = await hub.artifacts(LECTURE_NOTE)
        after = await hub.suggestions()
        assignments = [item for item in await hub.items() if item.get("kind") == "assignment"]

    assert decided["result"] == "applied" and len(notes) == 2
    assert [(row["id"], row["state"]) for row in after] == [(first["id"], "accepted" if op == "suggestion.accept" else "dismissed")]
    assert len(assignments) == (1 if op == "suggestion.accept" else 0)
