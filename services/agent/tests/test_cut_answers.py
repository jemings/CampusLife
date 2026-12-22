"""#228 decisions 8 to 13: what becomes of a provider's answer that is cut, empty or refused, or holds characters the
Hub cannot store, for each job that asks a model and for Ask and the period summary. The answers are HTTP responses of
the shapes the provider documents, read by its own adapter; nothing leaves this process."""

import json
import re
from dataclasses import replace
from decimal import Decimal

import pytest
from jpeg_files import camera_photo
from lecture_harness import SEGMENT_1, VISION, admin_client, answering, block, form_of, lecture_hub, new_id, suggestion
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN
from test_inbox_producer import NOTICE, classifying
from test_openai_provider import JSON, RecordingBackend
from test_summary_admin import WEEK, writing
from web_server import response

from campuslife_contracts import canonical_json, validate
from campuslife_hub import answers, artifacts, audit, evidence, jobs, lectures, mutations, qa, summaries
from campuslife_hub.audit import AuditEvent
from campuslife_hub.classify import CLASSIFICATION, CLASSIFY, CLASSIFY_MAX_OUTPUT_TOKENS
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import IMAGE_DESCRIPTION, LECTURE_NOTE, NOTE, OCR, OCR_TEXT, SEE, TRANSCRIBE, TRANSCRIPT
from campuslife_hub.providers import Capability, Cut, Image, Prompt, ProviderFailed, Reply, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.providers.openai import OpenAI
from campuslife_hub.providers.spending import spent

NOTE_JSON = json.dumps({"blocks": [block("paragraph", "본문", "B:1")], "suggestions": [suggestion("exam", "중간고사", "2026-04-20", None, "B:1")]}, ensure_ascii=False)
CLASSIFIED = json.dumps({"suggestions": [suggestion("event", "세미나", "2026-03-10", None, "B:1")]}, ensure_ascii=False)
USED = {"input_tokens": 12, "output_tokens": 3}


def message(*parts, status="completed") -> dict:
    return {"id": "msg_1", "type": "message", "role": "assistant", "status": status, "content": list(parts)}


def written(text) -> dict:
    return {"type": "output_text", "text": text, "annotations": []}


REFUSAL = {"type": "refusal", "refusal": "I'm sorry, but I can't assist with that request."}


def responded(*parts, status="completed", reason=None, error=None, said="completed") -> dict:
    return {
        "id": "resp_1", "object": "response", "status": status, "error": error, "incomplete_details": None if reason is None else {"reason": reason},
        "output": [message(*parts, status=said)] if parts else [], "usage": {**USED, "total_tokens": 15},
    }


ENDS = {
    "whole": lambda text: responded(written(text)),
    "cut with text": lambda text: responded(written(text), status="incomplete", reason="max_output_tokens", said="incomplete"),
    "cut without text": lambda _: responded(status="incomplete", reason="max_output_tokens"),
    "refused": lambda _: responded(REFUSAL),
    "refused after text": lambda text: responded(written(text), REFUSAL),
    "filtered with text": lambda text: responded(written(text), status="incomplete", reason="content_filter", said="incomplete"),
    "filtered without text": lambda _: responded(status="incomplete", reason="content_filter"),
    "message incomplete": lambda text: responded(written(text), said="incomplete"),
    "failed": lambda _: responded(status="failed", error={"code": "server_error", "message": "The model failed."}),
    "failed after text": lambda text: responded(written(text), status="failed", error={"code": "server_error", "message": "The model failed."}),
    "unknown reason": lambda _: responded(status="incomplete", reason="something_new"),
    "empty": lambda _: responded(written("")),
}
"""How a response ends, as a function of the text the model would have written."""
WHY = {"cut with text": "output limit", "cut without text": "output limit", "refused": "refused to answer", "refused after text": "refused to answer",
       "filtered with text": "content filter", "filtered without text": "content filter", "message incomplete": "did not finish", "failed after text": "did not finish"}
CUT_WITH_TEXT = ("cut with text", "refused after text", "filtered with text", "message incomplete", "failed after text")
ONCE_WITHOUT_TEXT = ("cut without text", "refused", "filtered without text")
RETRIED = ("failed", "unknown reason")


def over_http(hub, respond) -> None:
    """The hub's provider answers with what OpenAI's adapter reads off the HTTP response respond gives, as an object or
    its bytes, for a payload; None for a payload the harness's own answer is given to."""
    provider = hub.provider
    own = provider.call

    async def call(capability, model, payload, key):
        body = respond(payload)
        if body is None:
            return await own(capability, model, payload, key)
        provider.calls.append((capability, model, payload, key))
        sent = body if isinstance(body, bytes) else json.dumps(body).encode()
        return await OpenAI(network_backend=RecordingBackend(response(200, sent, JSON))).call(capability, model, payload, key)
    provider.call = call


async def results(hub, job_type) -> list[dict]:
    keys = {job.job_key for job in await hub.jobs(job_type)}
    entries = await hub.core.db.read(audit.entries)
    return [entry.details for entry in entries if entry.event is AuditEvent.PROVIDER_RESULT and entry.details["job_key"] in keys]


JOBS = {
    SEE: ("칠판에 적힌 글", IMAGE_DESCRIPTION, lambda payload: isinstance(payload, Image)),
    OCR: ("스캔한 쪽의 글", OCR_TEXT, lambda payload: isinstance(payload, Image)),
    NOTE: (NOTE_JSON, LECTURE_NOTE, lambda payload: isinstance(payload, Prompt)),
    CLASSIFY: (CLASSIFIED, CLASSIFICATION, lambda payload: isinstance(payload, Prompt)),
}


async def bring(hub, job_type) -> None:
    """What makes the Hub plan a job of the type."""
    if job_type == CLASSIFY:
        await hub.unfiled(NOTICE)
    elif job_type == SEE:
        await hub.photos(await hub.session(), camera_photo())
    elif job_type == OCR:
        await hub.document(await hub.session(), pdf_bytes([IMAGE]))
    else:
        await hub.document(await hub.session(), "강의 자료의 글".encode(), name="notes.txt", mime="text/plain")


@pytest.mark.parametrize("end", ENDS)
@pytest.mark.parametrize("job_type", JOBS)
async def test_each_end_of_an_answer_is_kept_marked_failed_or_tried_again_as_the_table_says(tmp_path, job_type, end):
    text, artifact_type, mine = JOBS[job_type]
    async with lecture_hub(tmp_path, inbox=job_type == CLASSIFY) as hub:
        over_http(hub, lambda payload: ENDS[end](text) if mine(payload) else None)
        await bring(hub, job_type)
        await hub.settle(retries=6)
        [job] = await hub.jobs(job_type)
        made = await hub.artifacts(artifact_type)
        body = await hub.body(made[0]) if made else None
        sent, proposed, recorded = len(await results(hub, job_type)), await hub.suggestions(), await results(hub, job_type)

    reads = job_type in (SEE, OCR)
    if end in RETRIED:
        assert (job.state, sent, made) == (JobState.FAILED, 5, [])
        assert all("failed" in each for each in recorded)
        return
    assert sent == 1 and job.attempts == 1
    assert recorded[0]["usage"] == USED and recorded[0]["cost_usd"] is not None
    if end == "whole" or (reads and end == "empty"):
        assert (job.state, job.outcome_code) == (JobState.SUCCEEDED, None) and "warnings" not in body
    elif reads and end in CUT_WITH_TEXT:
        [kept] = body["blocks"]
        assert (job.state, job.outcome_code, kept["text"]) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, text)
        assert body["warnings"] == [{"code": "output_cut", "payload": {"count": 1, "blocks": [kept["id"]]}}]
        assert validate("artifact/body", body) == []
    else:
        assert (job.state, made, proposed) == (JobState.FAILED, [], [])
        assert WHY.get(end, "not JSON") in job.error
        if job_type == NOTE and end == "cut with text":
            assert str(lectures.NOTE_MAX_OUTPUT_TOKENS) in job.error


@pytest.mark.parametrize("cut", Cut)
@pytest.mark.parametrize("text", ["", "들리다 만 말"])
async def test_a_piece_of_a_recording_whose_answer_was_cut_fails_its_transcript_after_one_send(tmp_path, cut, text):
    """OpenAI's transcription answers do not say they were cut, so this is what another adapter's would meet."""
    async with lecture_hub(tmp_path, answer=lambda *_: Reply(text, USED, cut)) as hub:
        await hub.recording(await hub.session(), [SEGMENT_1])
        await hub.settle(retries=6)
        [job] = await hub.jobs(TRANSCRIBE)
        made = await hub.artifacts(TRANSCRIPT)
    assert (job.state, made, len(hub.sent(Capability.TRANSCRIBE))) == (JobState.FAILED, [], 1)
    assert answers.why_cut(cut) in job.error


# Pages: what was paid for is kept, and nothing is sent twice.

def pages(*ends):
    """Each page image sent is answered by the next of ends: a text, a (text, cut), or an exception raised."""
    left, other = list(ends), answering(json.loads(NOTE_JSON))

    def answer(capability, payload):
        if capability is not Capability.SEE:
            return other(capability, payload)
        end = left.pop(0)
        if isinstance(end, Exception):
            raise end
        return Reply(end[0], USED, end[1]) if isinstance(end, tuple) else end
    return answer


async def test_a_page_whose_answer_held_no_text_is_named_and_the_pages_beside_it_are_kept_after_one_send_each(tmp_path):
    async with lecture_hub(tmp_path, answer=pages("첫 쪽", ("", Cut.REFUSED), ("셋째 쪽은", Cut.OUTPUT_LIMIT))) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE, IMAGE, IMAGE]))
        await hub.settle(retries=2)
        [job], [read] = await hub.jobs(OCR), await hub.artifacts(OCR_TEXT)
        body = await hub.body(read)
        [note] = await hub.artifacts(LECTURE_NOTE)
        noted = await hub.body(note)
        [prompt] = hub.sent(Capability.GENERATE)
    first, third = body["blocks"]
    assert (job.state, job.outcome_code, len(hub.sent(Capability.SEE))) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, 3)
    assert [(each["text"], each["refs"][0]["page"]) for each in body["blocks"]] == [("첫 쪽", 1), ("셋째 쪽은", 3)]
    assert body["warnings"] == [{"code": "output_cut", "payload": {"count": 1, "blocks": [third["id"]]}}, {"code": "pages_unread", "payload": {"count": 1, "pages": [2], "reasons": ["refused"]}}]
    assert "첫 쪽\n" in prompt.text and prompt.text.endswith(f"셋째 쪽은{answers.CUT_IN_PROMPT}")
    assert noted["warnings"] == [{"code": "inputs_cut", "payload": {"count": 2}}]


async def test_a_reading_that_read_no_page_fails_and_names_one(tmp_path):
    async with lecture_hub(tmp_path, answer=pages(("", Cut.OUTPUT_LIMIT), ("", Cut.REFUSED))) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE, IMAGE]))
        await hub.settle(retries=2)
        [job] = await hub.jobs(OCR)
        made = await hub.artifacts(OCR_TEXT)
    assert (job.state, made, len(hub.sent(Capability.SEE))) == (JobState.FAILED, [], 2)
    assert f"({lectures.OCR_MAX_OUTPUT_TOKENS} tokens) without any text, on page 1 and 1 more" in job.error


async def test_an_attempt_after_a_failed_one_keeps_the_marks_of_the_pages_read_before_it(tmp_path):
    ends = ("첫 쪽은", Cut.OUTPUT_LIMIT), ("", Cut.REFUSED), RuntimeError("the provider failed"), "셋째 쪽"
    async with lecture_hub(tmp_path, answer=pages(*ends)) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE, IMAGE, IMAGE]))
        await hub.settle()
        [waiting] = await hub.jobs(OCR)
        await hub.settle(retries=1)
        [job], [read] = await hub.jobs(OCR), await hub.artifacts(OCR_TEXT)
        body = await hub.body(read)
    assert waiting.state is JobState.RETRY_WAIT and len(hub.sent(Capability.SEE)) == 4
    assert job.outcome_code is OutcomeCode.PARTIAL
    assert body["warnings"] == [{"code": "output_cut", "payload": {"count": 1, "blocks": [body["blocks"][0]["id"]]}}, {"code": "pages_unread", "payload": {"count": 1, "pages": [2], "reasons": ["refused"]}}]


@pytest.mark.parametrize("job_type", [SEE, OCR])
async def test_a_job_stopped_after_it_recorded_a_cut_answer_ends_partial_when_it_runs_again(tmp_path, job_type):
    async with lecture_hub(tmp_path, answer=pages(("끝이 없는 글", Cut.OUTPUT_LIMIT))) as hub:
        await bring(hub, job_type)
        await hub.settle()
        await hub.core.db.write(lambda tx: tx.execute(
            "UPDATE processing_jobs SET state = 'pending', outcome_code = NULL, next_attempt_at = '2026-01-01T00:00:00.000Z' WHERE job_type = ?", (job_type,)))
        [stopped] = await hub.jobs(job_type)
        await hub.settle()
        [job] = await hub.jobs(job_type)
    assert stopped.outcome_code is None
    assert (job.state, job.outcome_code, len(hub.sent(Capability.SEE))) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, 1)


# Who reads a cut text says so.

async def cut_scan(hub):
    """A lecture's PDF of a typed page and two scanned ones, the first of which was cut."""
    session = await hub.session()
    await hub.document(session, pdf_bytes([Page(text="활자로 된 쪽"), IMAGE, IMAGE]))
    await hub.settle()
    await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
    return session


async def test_the_lecture_page_search_and_the_item_page_say_which_text_was_cut(tmp_path):
    async with lecture_hub(tmp_path, answer=pages(("스캔 첫째 쪽은", Cut.OUTPUT_LIMIT), "스캔 둘째 쪽")) as hub:
        session = await cut_scan(hub)
        [read] = await hub.artifacts(OCR_TEXT)
        cut, whole = (await hub.body(read))["blocks"]
        quotes = await evidence.quotes(hub.core, [*cut["refs"], *whole["refs"]])
        shown = await hub.core.db.read(lambda snap: evidence.html(snap, [*cut["refs"], *whole["refs"]], quotes))
        async with admin_client(hub) as client:
            lecture = await client.get(f"/lectures/{session}")
            found = await client.get("/search", params={"q": "스캔"})
    assert quotes == {evidence.said(cut["refs"][0]): [evidence.Quote("스캔 첫째 쪽은", True)], evidence.said(whole["refs"][0]): [evidence.Quote("스캔 둘째 쪽")]}
    assert shown.count(answers.CUT_SOURCE) == 1 and shown.index("첫째") < shown.index(answers.CUT_SOURCE) < shown.index("둘째")
    assert "잘린 입력 1개" in lecture.text
    rows = re.findall(r"<li><p>.*?</li>", found.text, re.S)
    assert {("첫째" in row, answers.CUT_SOURCE in row) for row in rows} == {(True, True), (False, False)}


async def test_ask_tells_the_model_and_the_user_which_source_was_cut(tmp_path):
    reader = pages(("스캔 첫째 쪽은", Cut.OUTPUT_LIMIT), "스캔 둘째 쪽")
    async with lecture_hub(tmp_path, answer=lambda capability, payload: "답[B:1] 그리고[B:2]" if capability is Capability.GENERATE and payload.schema is None else reader(capability, payload)) as hub:
        await cut_scan(hub)
        async with admin_client(hub) as client:
            answer = await asked(client, "스캔")
        prompt = hub.sent(Capability.GENERATE)[-1].text
    listed = prompt.partition("Blocks:\n\n")[2].split("\n\n")
    assert sorted(each.partition("] ")[2] for each in listed) == ["스캔 둘째 쪽", f"스캔 첫째 쪽은{answers.CUT_IN_PROMPT}"]
    alias = next(index for index, each in enumerate(listed, 1) if "첫째" in each)
    cited = dict(re.findall(r'<li id="cite-(\d)">(.*?)</li>', answer.text, re.S))
    assert {number for number, said in cited.items() if answers.CUT_SOURCE in said} == {str(alias)}


async def test_the_classification_of_a_cut_page_is_told_so_and_counts_it(tmp_path):
    other = classifying()
    async with lecture_hub(tmp_path, inbox=True, answer=lambda capability, payload: Reply("동아리 모집은", USED, Cut.OUTPUT_LIMIT) if capability is Capability.SEE else other(capability, payload)) as hub:
        await hub.unfiled(pdf_bytes([IMAGE]), name="scan.pdf", mime="application/pdf")
        await hub.settle()
        [prompt] = hub.sent(Capability.GENERATE)
        [made] = await hub.artifacts(CLASSIFICATION)
        body = await hub.body(made)
    assert prompt.text.endswith(f"동아리 모집은{answers.CUT_IN_PROMPT}")
    assert {"code": "inputs_cut", "payload": {"count": 1}} in body["warnings"]


async def test_a_summary_says_how_many_of_its_notes_rest_on_a_cut_input(tmp_path):
    other = writing("요약[B:1].")
    async with lecture_hub(tmp_path, answer=lambda capability, payload: Reply("칠판의 글은", USED, Cut.OUTPUT_LIMIT) if capability is Capability.SEE else other(capability, payload)) as hub:
        course = await hub.course()
        await hub.photos(await hub.session(course), camera_photo())
        await hub.document(await hub.session(course, title="4주차", date="2026-03-04"), "온전한 글".encode(), name="notes.txt", mime="text/plain")
        await hub.settle()
        async with admin_client(hub) as client:
            before = await client.get("/summary", params={"course": course, **WEEK})
            after = await client.post("/summary", headers=ORIGIN, data=form_of(before, "/summary"))
    assert "잘린 입력으로 쓴 노트 1개" in before.text and "잘린 입력으로 쓴 노트 1개" in after.text


async def test_a_body_made_before_the_marks_reads_as_whole():
    for body in ({"v": 1, "blocks": []}, {"v": 1, "blocks": [], "warnings": [{"code": "no_text_layer"}]}, {"v": 1, "blocks": [], "warnings": [{"code": "output_cut", "payload": {"blocks": 3}}]}):
        assert (answers.cut_blocks(body), answers.warned(body, answers.PAGES_UNREAD)) == (frozenset(), 0)


# Ask and the period summary.

async def asked(client, question, **more):
    form = form_of(await client.get("/ask"), "/ask")
    return await client.post("/ask", headers=ORIGIN, data={**form, "q": question, **more})


async def material(hub) -> None:
    await hub.document(await hub.session(), "삽입은 상수 시간입니다".encode(), name="notes.txt", mime="text/plain")
    await hub.settle()
    await hub.core.search.catch_up(hub.core.db, hub.core.blobs)


NO_TEXT = {"cut without text": Cut.OUTPUT_LIMIT, "filtered without text": Cut.CONTENT_FILTER, "refused": Cut.REFUSED, "empty": None}
SAID = {"cut with text": Cut.OUTPUT_LIMIT, "filtered with text": Cut.CONTENT_FILTER, "refused after text": Cut.REFUSED,
        "message incomplete": Cut.UNFINISHED, "failed after text": Cut.UNFINISHED}


@pytest.mark.parametrize("end", ENDS)
async def test_each_end_of_an_answer_to_a_question_is_sent_once_and_said(tmp_path, end):
    async with lecture_hub(tmp_path) as hub:
        await material(hub)
        over_http(hub, lambda payload: ENDS[end]("상수 시간입니다[B:1].") if payload.schema is None else None)
        async with admin_client(hub) as client:
            answer = await asked(client, "삽입은", words="삽입은")
            sent = [each for each in hub.sent(Capability.GENERATE) if each.schema is None]
            anew = re.search(r'<a href="(/ask\?[^"]*)">Ask again</a>', answer.text)
            opened = await client.get(anew.group(1).replace("&amp;", "&")) if anew else None
            again = [each for each in hub.sent(Capability.GENERATE) if each.schema is None]
    assert len(sent) == len(again) == 1
    if end in RETRIED:
        assert answer.status_code == 502 and "gave no answer" in answer.text and form_of(answer, "/ask")["q"] == "삽입은" and anew is None
        return
    assert 'action="/ask"' not in answer.text
    if end == "whole":
        assert answer.status_code == 200 and "잘린" not in answer.text and anew is None
        return
    assert 'value="삽입은"' in opened.text and form_of(opened, "/ask")["nonce"] != ""
    if end in NO_TEXT:
        assert answer.status_code == 502 and qa.NO_TEXT[NO_TEXT[end]] in answer.text and 'action="/ask/note"' not in answer.text
    else:
        assert answer.status_code == 200 and qa.CUT[SAID[end]] in answer.text and "상수 시간입니다" in answer.text


async def test_a_cut_answer_asked_again_is_confirmed_as_a_first_question_is(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        await material(hub)
        over_http(hub, lambda payload: ENDS["cut with text"]("상수[B:1]") if payload.schema is None else None)
        async with admin_client(hub) as client:
            await hub.core.db.write(lambda tx: provider_settings.set_confirm_each_send(tx, True))
            confirm = await asked(client, "삽입은")
            answer = await client.post("/ask/approve", headers=ORIGIN, data=form_of(confirm, "/ask/approve"))
            opened = await client.get(re.search(r'<a href="(/ask\?[^"]*)">Ask again</a>', answer.text).group(1).replace("&amp;", "&"))
            again = await client.post("/ask", headers=ORIGIN, data={**form_of(opened, "/ask"), "q": "삽입은"})
    assert "Approve the send" in confirm.text and qa.CUT[Cut.OUTPUT_LIMIT] in answer.text
    assert "Approve the send" in again.text and len([each for each in hub.sent(Capability.GENERATE) if each.schema is None]) == 1


@pytest.mark.parametrize("end", ENDS)
async def test_each_end_of_a_summary_is_sent_once_and_said(tmp_path, end):
    async with lecture_hub(tmp_path) as hub:
        course = await hub.course()
        await hub.document(await hub.session(course), "강의 자료의 글".encode(), name="notes.txt", mime="text/plain")
        hub.provider.answer = answering(json.loads(NOTE_JSON))
        await hub.settle()
        over_http(hub, lambda payload: ENDS[end]("요약[B:1].") if payload.schema is None else None)
        async with admin_client(hub) as client:
            page = await client.get("/summary", params={"course": course, **WEEK})
            answer = await client.post("/summary", headers=ORIGIN, data=form_of(page, "/summary"))
            twice = await client.post("/summary", headers=ORIGIN, data=form_of(page, "/summary"))
    assert len([each for each in hub.sent(Capability.GENERATE) if each.schema is None]) == 1 and twice.status_code == 409
    if end in RETRIED:
        assert answer.status_code == 502 and "openai answered with no text" in answer.text
    elif end in NO_TEXT:
        assert answer.status_code == 502 and qa.NO_TEXT[NO_TEXT[end]] in answer.text
    else:
        assert answer.status_code == 200 and ("잘린 답" in answer.text) == (end != "whole")
        assert end == "whole" or qa.CUT[SAID[end]] in answer.text


# Characters.

BAD = "앞\0가운데\ud800뒤"
KEPT = "앞\ufffd가운데\ufffd뒤"


def bytes_of(text: str, how: str) -> bytes:
    """The response holding text, its characters written as JSON escapes or as they are."""
    if how == "escaped":
        return json.dumps(responded(written(text))).encode()
    return re.sub(r"(?<!\\)\\u0000", "\0", json.dumps(responded(written(text)), ensure_ascii=False)).encode("utf-8", "surrogatepass")


@pytest.mark.parametrize("how", ["escaped", "raw"])
@pytest.mark.parametrize("job_type", JOBS)
@pytest.mark.parametrize("inner", ["escaped", "raw"])
async def test_an_answer_with_characters_the_hub_cannot_store_is_kept_with_them_replaced(tmp_path, job_type, how, inner):
    text, artifact_type, mine = JOBS[job_type]
    if job_type in (NOTE, CLASSIFY):
        named = json.loads(text.replace("중간고사", "제목").replace("세미나", "제목").replace("본문", "제목"))
        text = json.dumps(named, ensure_ascii=False).replace("제목", json.dumps(BAD)[1:-1] if inner == "escaped" else BAD)
    elif inner == "raw":
        text = BAD
    else:
        text = f"{BAD} 끝"
    async with lecture_hub(tmp_path, inbox=job_type == CLASSIFY) as hub:
        over_http(hub, lambda payload: bytes_of(text, how) if mine(payload) else None)
        await bring(hub, job_type)
        await hub.settle(retries=6)
        [job], [made] = await hub.jobs(job_type), await hub.artifacts(artifact_type)
        body, proposed = await hub.body(made), await hub.suggestions()
        sent = len(await results(hub, job_type))
    assert (job.state, sent) == (JobState.SUCCEEDED, 1)
    assert all(each["text"].startswith(KEPT) for each in body["blocks"]) and (body["blocks"] or job_type == CLASSIFY)
    if job_type in (NOTE, CLASSIFY):
        assert [each["proposed"]["title"] for each in proposed] == [KEPT]


async def test_a_transcript_with_characters_the_hub_cannot_store_is_kept_with_them_replaced(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        over_http(hub, lambda payload: json.dumps({"text": BAD}).encode() if not isinstance(payload, Prompt) else None)
        await hub.recording(await hub.session(), [SEGMENT_1])
        await hub.settle(retries=6)
        [job], [made] = await hub.jobs(TRANSCRIBE), await hub.artifacts(TRANSCRIPT)
        body = await hub.body(made)
    assert job.state is JobState.SUCCEEDED and {each["text"] for each in body["blocks"]} == {KEPT}
    assert len(hub.sent(Capability.TRANSCRIBE)) == 2


@pytest.mark.parametrize("how", ["escaped", "raw"])
async def test_an_answer_and_its_note_hold_no_character_the_hub_cannot_store(tmp_path, how):
    async with lecture_hub(tmp_path) as hub:
        await material(hub)
        over_http(hub, lambda payload: bytes_of(f"{BAD}[B:1]", how) if payload.schema is None else None)
        async with admin_client(hub) as client:
            answer = await asked(client, "삽입은")
            saved = await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note"))
        [note] = [item for item in await hub.items() if item["kind"] == "note"]
    assert answer.status_code == 200 and KEPT in answer.text
    assert saved.status_code == 303 and note["body"] == f"{KEPT}[^1]"


def test_a_pair_of_surrogates_and_other_characters_are_left_alone():
    assert answers.storable("한글 \U0001f600\n\t") == "한글 \U0001f600\n\t"


async def test_an_answer_that_does_not_say_what_it_used_is_counted_at_its_estimate(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        over_http(hub, lambda payload: {**responded(REFUSAL), "usage": None} if isinstance(payload, Image) else None)
        await bring(hub, SEE)
        await hub.settle()
        [job], [result] = await hub.jobs(SEE), await results(hub, SEE)
        [send] = await hub.sends(Capability.SEE)
        cost = await hub.core.db.read(lambda snap: spent(snap, job_key=job.job_key))
    assert result["cost_usd"] is None and str(cost) == send["estimate_usd"]


# Reading again the pages that ended without text (decision 10 as amended).

READ_PAGES = re.compile(r'action="(/blobs/[0-9a-f]{64}/read-pages)"')


def latest(found):
    return found[-1]


async def scanned(hub, where: str, ends: int = 3):
    """A PDF of that many scanned pages, about a lecture or in the Inbox, read; and the page that shows it."""
    data = pdf_bytes([IMAGE] * ends)
    if where == "lecture":
        session = await hub.session()
        await hub.document(session, data)
        shown = f"/lectures/{session}"
    else:
        await hub.unfiled(data, name="scan.pdf", mime="application/pdf")
        shown = "/"
    await hub.settle(retries=2)
    return shown


def reader(*ends):
    """pages(*ends) whose other answers are a note's, or a classification's for its schema."""
    see, note, classification = pages(*ends), answering(json.loads(NOTE_JSON)), classifying()

    def answer(capability, payload):
        if capability is Capability.SEE:
            return see(capability, payload)
        return (note if payload.schema is lectures.NOTE_SCHEMA or payload.schema is None else classification)(capability, payload)
    return answer


async def read_again(client, page):
    return await client.post(READ_PAGES.search(page.text).group(1), headers=ORIGIN, data=form_of(page, READ_PAGES.search(page.text).group(1)))


@pytest.mark.parametrize("where", ["lecture", "inbox"])
async def test_the_pages_not_read_are_named_and_read_again_alone_beside_the_ones_read_before(tmp_path, where):
    ends = ("첫 쪽은", Cut.OUTPUT_LIMIT), ("", Cut.REFUSED), ("", Cut.CONTENT_FILTER), "둘째 쪽", ("", Cut.OUTPUT_LIMIT)
    writes, kind = (NOTE, LECTURE_NOTE) if where == "lecture" else (CLASSIFY, CLASSIFICATION)
    async with lecture_hub(tmp_path, answer=reader(*ends), inbox=True) as hub:
        shown_on = await scanned(hub, where)
        [first] = await hub.artifacts(OCR_TEXT)
        async with admin_client(hub) as client:
            page, listed = await client.get(shown_on), await client.get("/jobs")
            went = await read_again(client, page)
            waiting = await client.get(shown_on)
            twice = await read_again(client, page)
            await hub.settle(retries=2)
            late = await read_again(client, page)
            after = await client.get(shown_on)
            await hub.settle(retries=2)
            await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
            found = await client.get("/search", params={"q": "둘째"})
        _, again = await hub.artifacts(OCR_TEXT)
        old, body = await hub.body(first), await hub.body(again)
        readings, written, made = await hub.jobs(OCR), await hub.jobs(writes), await hub.artifacts(kind)
        sees, prompts = hub.sent(Capability.SEE), hub.sent(Capability.GENERATE)

    for each in (page, listed):
        assert "못 읽은 쪽 2개: 2 (the provider refused to answer); 3 (the provider&#x27;s content filter stopped its answer)" in each.text
    assert went.status_code == twice.status_code == 303 and late.status_code == 409 and "Nothing is sent" in late.text
    assert "being read again" in waiting.text and READ_PAGES.search(waiting.text) is None
    assert len(sees) == 5 and [job.params["pages"] for job in readings] == [[1, 2, 3], [2, 3]]
    assert [(job.state, job.outcome_code) for job in readings] == [(JobState.SUCCEEDED, OutcomeCode.PARTIAL)] * 2
    assert body["blocks"][0] == old["blocks"][0] and [(each["text"], each["refs"][0]["page"]) for each in body["blocks"]] == [("첫 쪽은", 1), ("둘째 쪽", 2)]
    assert validate("artifact/body", body) == [] and len({each["id"] for each in body["blocks"]}) == 2
    assert answers.cut_blocks(body) == {old["blocks"][0]["id"]} and answers.unread_pages(body) == {3: Cut.OUTPUT_LIMIT}
    assert "못 읽은 쪽 1개: 3 (the provider&#x27;s answer reached its output limit" in after.text and READ_PAGES.search(after.text)
    assert "둘째" in found.text and "Nothing found" not in found.text
    assert len(written) == len(made) == 2 and "둘째 쪽" not in prompts[0].text and "둘째 쪽" in prompts[-1].text


@pytest.mark.parametrize("ends", [(("", Cut.REFUSED),), (RuntimeError("no answer"),) * 5])
async def test_a_reading_again_that_reads_nothing_leaves_the_pages_and_what_was_made_of_them_and_can_be_tried_again(tmp_path, ends):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", ("", Cut.REFUSED), *ends, "둘째 쪽"), inbox=True) as hub:
        shown_on = await scanned(hub, "inbox", 2)
        made = await hub.artifacts()
        async with admin_client(hub) as client:
            page = await client.get(shown_on)
            await read_again(client, page)
            await hub.settle(retries=6)
            failed, unchanged = latest(await hub.jobs(OCR)), await hub.artifacts()
            late = await read_again(client, page)
            page = await client.get(shown_on)
            await read_again(client, page)
            await hub.settle(retries=2)
        read = latest(await hub.artifacts(OCR_TEXT))
        body = await hub.body(read)
    assert failed.state is JobState.FAILED and unchanged == made and late.status_code == 409
    assert "The last try failed" in page.text and ("the pages read before stay as they are" in failed.error) == (len(ends) == 1)
    assert [each["text"] for each in body["blocks"]] == ["첫 쪽", "둘째 쪽"] and "warnings" not in body
    assert len(hub.sent(Capability.SEE)) == 3 + len(ends)


@pytest.mark.parametrize("decision", ["approved", "skipped"])
async def test_reading_the_pages_again_is_confirmed_for_those_pages_and_a_skip_keeps_what_was_read(tmp_path, decision):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", ("", Cut.REFUSED), "둘째 쪽"), inbox=True) as hub:
        shown_on = await scanned(hub, "inbox", 2)
        [first] = await hub.artifacts(OCR_TEXT)
        await hub.core.db.write(lambda tx: provider_settings.set_confirm_each_send(tx, True))
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown_on))
            await hub.settle()
            blocked, sent = latest(await hub.jobs(OCR)), len(hub.sent(Capability.SEE))
            waiting, approvals = await client.get(shown_on), await client.get("/approvals")
            action = f"/approvals/{blocked.id}" + ("/skip" if decision == "skipped" else "")
            await client.post(action, headers=ORIGIN, data=form_of(approvals, action))
            await hub.settle()
            after = await client.get(shown_on)
        current = await hub.core.db.read(lambda snap: artifacts.current(snap, first["subject_ref"], OCR_TEXT))
    assert blocked.outcome_code is OutcomeCode.CONFIRMATION_REQUIRED and sent == 2 and blocked.params["pages"] == [2]
    assert "waits for your approval" in waiting.text and READ_PAGES.search(waiting.text) is None
    assert (current["id"] == first["id"]) == (decision == "skipped") == (READ_PAGES.search(after.text) is not None)
    assert len(hub.sent(Capability.SEE)) == (2 if decision == "skipped" else 3)


async def test_reading_the_pages_again_goes_by_the_policy_and_the_route_set_now(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", ("", Cut.REFUSED), "둘째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox", 2)
        [first] = await hub.artifacts(OCR_TEXT)
        [capture] = await hub.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM attachments")])

        async def policy(before, to):
            await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "patch", "entity": "attachment", "id": capture["id"],
                                                 "set": {"cloud_policy": {"from": before, "to": to}}}], hub.core.hub_device)
        await policy("cloud_allowed", "local_only")
        async with admin_client(hub) as client:
            await read_again(client, await client.get("/"))
            await hub.settle()
            held, sent = latest(await hub.jobs(OCR)), len(hub.sent(Capability.SEE))
            await policy("local_only", "cloud_allowed")

            def another_model(tx):
                route = Route(VISION.provider, "another-model")
                provider_settings.set_route(tx, Capability.SEE, route)
                for unit in ("input_tokens", "output_tokens", "images"):
                    provider_settings.set_price(tx, route, unit, Decimal("0.000001"))
            await hub.core.db.write(another_model)
            await read_again(client, await client.get("/"))
            await hub.settle()
            retried = await client.post(f"/jobs/{held.id}/retry", headers=ORIGIN)
            await hub.settle()
        current = await hub.core.db.read(lambda snap: artifacts.current(snap, first["subject_ref"], OCR_TEXT))
        old = next(job for job in await hub.jobs(OCR) if job.id == held.id)
    assert (held.outcome_code, sent) == (OutcomeCode.POLICY_BLOCKED, 2)
    assert current["model"] == "another-model" and len(hub.sent(Capability.SEE)) == 3
    assert (old.state, old.error, retried.status_code) == (JobState.CANCELLED, jobs.SUPERSEDED, 409)


async def test_reading_the_pages_again_tries_a_blocked_reading_of_them_again_rather_than_starting_another(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", ("", Cut.REFUSED), "둘째 쪽"), inbox=True) as hub:
        await scanned(hub, "inbox", 2)
        await hub.core.db.write(lambda tx: provider_settings.allow(tx, VISION.provider, False))
        async with admin_client(hub) as client:
            for _ in range(2):
                await read_again(client, await client.get("/"))
                await hub.settle()
            blocked, sent = await hub.jobs(OCR), len(hub.sent(Capability.SEE))
            await hub.core.db.write(lambda tx: provider_settings.allow(tx, VISION.provider, True))
            await read_again(client, await client.get("/"))
            await hub.settle()
        after = await hub.jobs(OCR)
    assert [job.state for job in blocked] == [JobState.SUCCEEDED, JobState.BLOCKED] and sent == 2
    assert [(job.id, job.state) for job in after] == [(job.id, JobState.SUCCEEDED) for job in blocked] and len(hub.sent(Capability.SEE)) == 3


@pytest.mark.parametrize("when", ["while they are read", "as they are recorded"])
async def test_what_is_read_again_is_added_to_the_reading_that_is_current_when_it_is_recorded(tmp_path, monkeypatch, when):
    """A Reprocess that ends while the pages are read again, up to the very recording: neither's text is lost."""
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", ("", Cut.REFUSED), ("", Cut.REFUSED), "둘째 쪽", "셋째 쪽")) as hub:
        shown_on = await scanned(hub, "lecture")
        [first] = await hub.artifacts(OCR_TEXT)
        call, reading_now, sent, looked = hub.provider.call, lectures._reading_now, 0, 0

        async def reprocessed():
            [read] = (await hub.body(first))["blocks"]
            third = {**read, "id": "a" * 64, "text": "먼저 읽은 셋째 쪽", "refs": [{**read["refs"][0], "page": 3}]}
            blob = await hub.core.blobs.put_bytes(canonical_json(
                {"v": 1, "blocks": [{**read, "text": "다시 읽은 첫 쪽"}, third], "warnings": answers.cut_warnings([], {2: Cut.REFUSED, 4: Cut.OUTPUT_LIMIT})}))
            job = latest(await hub.jobs(OCR))
            await hub.core.db.write(lambda tx: artifacts.record(tx, replace(job, job_key="b" * 64), OCR_TEXT, blob.sha256))

        async def overtaken(capability, model, payload, key):
            nonlocal sent
            reply = await call(capability, model, payload, key)
            sent += 1
            if sent == 2:
                await reprocessed()
            return reply

        async def overtaken_after_a_look(context, subject_ref):
            nonlocal looked
            seen = await reading_now(context, subject_ref)
            looked += 1
            if looked == 2:
                await reprocessed()
            return seen

        if when == "while they are read":
            hub.provider.call = overtaken
        else:
            monkeypatch.setattr(lectures, "_reading_now", overtaken_after_a_look)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown_on))
            await hub.settle()
        body = await hub.body(latest(await hub.artifacts(OCR_TEXT)))
    assert [each["text"] for each in body["blocks"]] == ["다시 읽은 첫 쪽", "둘째 쪽", "먼저 읽은 셋째 쪽"]
    assert answers.unread_pages(body) == {4: Cut.OUTPUT_LIMIT}


async def test_an_answer_saved_from_the_reading_before_still_opens_after_the_pages_are_read_again(tmp_path):
    see = reader("첫 쪽의 삽입", ("", Cut.REFUSED), "둘째 쪽")
    async with lecture_hub(tmp_path, answer=lambda capability, payload: "답[B:1]" if capability is Capability.GENERATE and payload.schema is None else see(capability, payload)) as hub:
        shown_on = await scanned(hub, "lecture", 2)
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        async with admin_client(hub) as client:
            answer = await asked(client, "삽입")
            await read_again(client, await client.get(shown_on))
            await hub.settle()
            saved = await client.post("/ask/note", headers=ORIGIN, data=form_of(answer, "/ask/note"))
            opened = await client.get(saved.headers["location"])
        [first, _] = await hub.artifacts(OCR_TEXT)
        assert (await hub.body(first))["blocks"][0]["text"] == "첫 쪽의 삽입"
    assert opened.status_code == 200 and "첫 쪽의 삽입" in opened.text


async def test_a_blank_page_is_read_and_only_the_refused_ones_are_read_again(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("", ("", Cut.REFUSED), "", "둘째 쪽")) as hub:
        shown_on = await scanned(hub, "lecture")
        [job], [read] = await hub.jobs(OCR), await hub.artifacts(OCR_TEXT)
        body = await hub.body(read)
        async with admin_client(hub) as client:
            await read_again(client, await client.get(shown_on))
            await hub.settle()
            after = await client.get(shown_on)
        now = await hub.body(latest(await hub.artifacts(OCR_TEXT)))
    assert (job.state, job.outcome_code, body["blocks"]) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL, [])
    assert answers.unread_pages(body) == {2: Cut.REFUSED}
    assert [each["text"] for each in now["blocks"]] == ["둘째 쪽"] and "못 읽은 쪽" not in after.text and len(hub.sent(Capability.SEE)) == 4


async def test_a_body_whose_unread_pages_name_no_known_reason_names_none():
    for payload in ({"count": 1, "pages": [2]}, {"count": 1, "pages": [2], "reasons": ["later"]}, {"count": 1, "pages": 2, "reasons": 3}):
        assert answers.unread_pages({"v": 1, "blocks": [], "warnings": [{"code": "pages_unread", "payload": payload}]}) == {}


# The rules the review found no test for.

async def test_a_note_a_summary_has_no_room_for_is_not_counted_among_those_that_rest_on_a_cut_input(tmp_path, monkeypatch):
    other = writing("요약[B:1].")
    async with lecture_hub(tmp_path, answer=lambda capability, payload: Reply("칠판의 글은", USED, Cut.OUTPUT_LIMIT) if capability is Capability.SEE else other(capability, payload)) as hub:
        course = await hub.course()
        await hub.document(await hub.session(course), "온전한 글".encode(), name="notes.txt", mime="text/plain")
        await hub.photos(await hub.session(course, title="4주차", date="2026-03-04"), camera_photo())
        await hub.settle()
        async with admin_client(hub) as client:
            whole = await client.get("/summary", params={"course": course, **WEEK})
            for bound in range(20, 2000, 20):
                monkeypatch.setattr(summaries, "SUMMARY_PROMPT_CHARS", bound)
                short = await client.get("/summary", params={"course": course, **WEEK})
                if 'action="/summary"' in short.text:
                    break
    assert "잘린 입력으로 쓴 노트 1개" in whole.text and 'action="/summary"' in short.text and "잘린 입력으로 쓴 노트" not in short.text


@pytest.mark.parametrize(("job_type", "limit"), [(SEE, lectures.SEE_MAX_OUTPUT_TOKENS), (CLASSIFY, CLASSIFY_MAX_OUTPUT_TOKENS)])
async def test_a_job_that_fails_at_the_output_limit_names_it(tmp_path, job_type, limit):
    mine = JOBS[job_type][2]
    async with lecture_hub(tmp_path, inbox=job_type == CLASSIFY) as hub:
        over_http(hub, lambda payload: ENDS["cut without text"]("") if mine(payload) else None)
        await bring(hub, job_type)
        await hub.settle()
        [job] = await hub.jobs(job_type)
    assert f"({limit} tokens)" in job.error


async def test_a_reading_with_an_unread_page_and_no_cut_one_ends_partial_and_the_classification_counts_it(tmp_path):
    async with lecture_hub(tmp_path, answer=reader("첫 쪽", ("", Cut.REFUSED)), inbox=True) as hub:
        await scanned(hub, "inbox", 2)
        [job], [made] = await hub.jobs(OCR), await hub.artifacts(CLASSIFICATION)
        body = await hub.body(made)
    assert job.outcome_code is OutcomeCode.PARTIAL
    assert {"code": "inputs_cut", "payload": {"count": 1}} in body["warnings"]


async def test_a_cut_page_a_note_had_no_room_for_is_not_counted_among_its_cut_inputs(tmp_path, monkeypatch):
    long = "가" * 3000
    monkeypatch.setattr(lectures, "NOTE_PROMPT_CHARS", 4000)
    async with lecture_hub(tmp_path, answer=reader((long, Cut.OUTPUT_LIMIT), (long, Cut.OUTPUT_LIMIT))) as hub:
        await scanned(hub, "lecture", 2)
        [note] = await hub.artifacts(LECTURE_NOTE)
        warnings = {each["code"]: each["payload"]["count"] for each in (await hub.body(note))["warnings"]}
    assert (warnings["inputs_cut"], warnings["inputs_truncated"]) == (1, 1)


async def test_asking_again_keeps_the_filters_and_an_answer_of_blanks_holds_no_text(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        course = await hub.course()
        await hub.document(await hub.session(course), "삽입은 상수 시간입니다".encode(), name="notes.txt", mime="text/plain")
        await hub.settle()
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        over_http(hub, lambda payload: responded(written(" \n ")) if payload.schema is None else None)
        async with admin_client(hub) as client:
            answer = await asked(client, "삽입은", course=course)
    assert answer.status_code == 502 and qa.NO_TEXT[None] in answer.text
    assert f"course={course}" in re.search(r'<a href="(/ask\?[^"]*)">Ask again</a>', answer.text).group(1)


async def test_a_quizs_choices_hold_no_character_the_hub_cannot_store(tmp_path):
    quiz = json.dumps({"blocks": [block("quiz", "무엇일까요", "B:1", choices=[BAD, "나"], answer=0, explanation=BAD)], "suggestions": []})
    async with lecture_hub(tmp_path) as hub:
        over_http(hub, lambda payload: responded(written(quiz)) if isinstance(payload, Prompt) else None)
        await bring(hub, NOTE)
        await hub.settle()
        [note] = await hub.artifacts(LECTURE_NOTE)
        [made] = (await hub.body(note))["blocks"]
    assert made["payload"]["choices"] == [KEPT, "나"] and made["payload"]["explanation"] == KEPT


async def test_a_citation_and_a_search_result_of_a_note_written_from_a_cut_input_say_so(tmp_path):
    see = reader(("칠판의 글은", Cut.OUTPUT_LIMIT))
    async with lecture_hub(tmp_path, answer=lambda capability, payload: "답[B:1]" if capability is Capability.GENERATE and payload.schema is None else see(capability, payload)) as hub:
        await scanned(hub, "lecture", 1)
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        async with admin_client(hub) as client:
            found, answer = await client.get("/search", params={"q": "본문"}), await asked(client, "본문")
    assert answers.RESTS_ON_CUT in found.text and answers.RESTS_ON_CUT in answer.text


@pytest.mark.parametrize("where", ["code", "type"])
async def test_a_providers_error_with_characters_the_hub_cannot_store_ends_the_job(tmp_path, where):
    async with lecture_hub(tmp_path) as hub:
        async def call(*_):
            body = json.dumps({"error": {"message": BAD, "type": "invalid_request_error", "code": "bad", where: BAD}}).encode()
            return await OpenAI(network_backend=RecordingBackend(response(400, body, JSON))).call(Capability.SEE, "gpt-test", Image(b"", "image/png", "", 1), "k")
        hub.provider.call = call
        await bring(hub, SEE)
        await hub.settle(retries=6)
        [job] = await hub.jobs(SEE)
    assert job.state is JobState.FAILED and KEPT in job.error


async def test_an_error_no_adapter_cleaned_is_recorded_with_its_characters_replaced(tmp_path):
    async with lecture_hub(tmp_path, answer=pages(*[ProviderFailed(BAD)] * 5)) as hub:
        await bring(hub, SEE)
        await hub.settle(retries=6)
        [job] = await hub.jobs(SEE)
    assert job.state is JobState.FAILED and KEPT in job.error


async def test_the_costs_page_shows_the_estimate_a_send_without_usage_counts_for_as_one(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        over_http(hub, lambda payload: {**responded(REFUSAL), "usage": None} if isinstance(payload, Image) else None)
        await bring(hub, SEE)
        await hub.settle()
        [send] = await hub.sends(Capability.SEE)
        async with admin_client(hub) as client:
            [month] = await hub.core.db.read(lambda snap: [at[:7] for (at,) in snap.execute("SELECT at FROM audit_log WHERE event = 'provider_send'")])
            page = await client.get("/costs", params={"month": month})
    assert f"<td>{send['estimate_usd']} (estimate)</td>" in page.text and "does not say what it used" in page.text
