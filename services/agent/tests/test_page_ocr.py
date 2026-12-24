"""#8 PR6b: the pages of a session's PDF that have no text layer read by a model (decision 6), and a session's file let
go to the cloud from its page. Synthetic PDFs (pages drawn without a text object stand for scanned ones) and the fake
provider only."""

import dataclasses
import hashlib
import json
from datetime import UTC, datetime
from decimal import Decimal
from pathlib import Path

import pytest
from fake_provider import FakeProvider
from lecture_harness import NOTE_REPLY, VISION, admin_client, answering, form_of, lecture_hub, new_id, set_up_all
from pdf_files import IMAGE, Page, pdf_bytes
from test_admin import ORIGIN

from campuslife_hub import evidence, ingest, jobs, lectures, qa
from campuslife_hub.extract.running import Answer
from campuslife_hub.jobs import JobSpec, JobState, OutcomeCode
from campuslife_hub.lectures import LECTURE_NOTE, NOTE, OCR, OCR_TEXT
from campuslife_hub.local_import import import_files
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers.approvals import ApprovalKind, approve
from campuslife_hub.search.index import Query

PNG_SIGNATURE = b"\x89PNG\r\n\x1a\n"
TYPED = ["이진 트리의 정의", "삽입과 삭제"]
"""The text of the pages that have a text layer."""
READ = ["스캔한 쪽의 글 하나", "스캔한 쪽의 글 둘", "스캔한 쪽의 글 셋"]
"""What the fake model reads off each scanned page sent, in the order they are sent."""
MIXED = [Page(text=TYPED[0]), IMAGE, Page(text=TYPED[1]), IMAGE]
"""Pages 2 and 4 are scanned."""


def reading(texts=READ, *, failing_at: int | None = None):
    """The fake provider's answer: each page image sent is read as the next of texts, and the failing_at-th call of
    SEE (from 1) raises once, as a provider error would; everything else as answering() does."""
    calls = {"see": 0, "failed": False}
    other = answering(NOTE_REPLY)

    def answer(capability, payload):
        if capability is not Capability.SEE:
            return other(capability, payload)
        calls["see"] += 1
        if calls["see"] == failing_at and not calls["failed"]:
            calls["failed"] = True
            raise RuntimeError("the provider failed")
        return texts[(calls["see"] - 1 - (1 if calls["failed"] else 0)) % len(texts)]
    return answer


def note_prompts(hub) -> list[str]:
    return [payload.text for payload in hub.sent(Capability.GENERATE)]


def listed(prompt: str) -> list[str]:
    return [line.split(" ", 1)[1] for line in prompt.split("Blocks:\n\n", 1)[1].split("\n\n")]


def pdf_of(capture) -> str:
    return capture["attachments"][0]["blob_sha256"]


async def test_only_the_pages_without_a_text_layer_are_read_and_the_note_reads_them_after_the_files_text(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        [ocr_job] = await hub.jobs(OCR)
        [extraction] = await hub.artifacts("extraction")
        [read] = await hub.artifacts(OCR_TEXT)
        body = await hub.body(read)
        images = hub.sent(Capability.SEE)
        sends = await hub.sends(Capability.SEE)
        [note_job] = await hub.jobs(NOTE)
        [prompt] = note_prompts(hub)

    pdf = pdf_of(material)
    assert (ocr_job.subject_ref, ocr_job.inputs, ocr_job.params["pages"], ocr_job.state) == (f"blob:{pdf}", (pdf,), [2, 4], JobState.SUCCEEDED)
    assert [(image.media_type, image.data[:8]) for image in images] == [("image/png", PNG_SIGNATURE)] * 2
    assert [(send["inputs"], send["policy"]) for send in sends] == [([f"blob:{pdf}"], "cloud_allowed")] * 2
    assert (read["subject_ref"], read["input_hashes"]) == (f"blob:{pdf}", [pdf])
    assert [(block["block_type"], block["text"], block["refs"]) for block in body["blocks"]] == [
        ("page", READ[0], [{"v": 1, "kind": "pdf_page", "blob": pdf, "page": 2}]),
        ("page", READ[1], [{"v": 1, "kind": "pdf_page", "blob": pdf, "page": 4}]),
    ]
    assert note_job.params["inputs"] == [extraction["id"], read["id"]] and note_job.inputs == (pdf,)
    assert listed(prompt) == [f"(file slides.pdf p.1) {TYPED[0]}", f"(file slides.pdf p.3) {TYPED[1]}",
                              f"(file slides.pdf p.2) {READ[0]}", f"(file slides.pdf p.4) {READ[1]}"]


async def test_a_pdf_whose_every_page_has_a_text_layer_is_not_read_by_a_model(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([Page(text=TYPED[0]), Page(text=TYPED[1], image=True)]))
        await hub.settle()
        ocr_jobs = await hub.jobs(OCR)
        [note_job] = await hub.jobs(NOTE)

    assert ocr_jobs == [] and hub.sent(Capability.SEE) == []
    assert note_job.state is JobState.SUCCEEDED


async def test_a_scanned_file_that_is_not_about_a_session_is_not_read_by_a_model(tmp_path):
    """Decision 6: only a session note's input is read (a scanned PDF outside a session is not searched, the drawback
    the contract names)."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        scan = tmp_path / "scan.pdf"
        scan.write_bytes(pdf_bytes(MIXED))
        await import_files(hub.core, [scan], cloud_policy="cloud_allowed")
        sha = hashlib.sha256(scan.read_bytes()).hexdigest()
        await hub.settle()
        ocr_jobs = await hub.jobs(OCR)
        [extraction] = await hub.artifacts("extraction")

    assert extraction["subject_ref"] == f"blob:{sha}"
    assert ocr_jobs == [] and hub.sent(Capability.SEE) == []


@pytest.mark.parametrize("policy", ["blocked", "local_only"])
async def test_a_pdf_its_policy_keeps_from_the_provider_sends_nothing_and_its_job_says_so(tmp_path, policy):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy=policy)
        await hub.settle()
        [ocr_job] = await hub.jobs(OCR)
        sends = await hub.sends(Capability.SEE)

    assert (ocr_job.state, ocr_job.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert hub.provider.calls == [] and sends == []


async def test_past_the_page_bound_the_first_scanned_pages_are_read_and_the_job_ends_partial(tmp_path, monkeypatch):
    monkeypatch.setattr(lectures, "OCR_MAX_PAGES", 1)
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        [ocr_job] = await hub.jobs(OCR)
        [read] = await hub.artifacts(OCR_TEXT)
        body = await hub.body(read)

    assert (ocr_job.params["pages"], ocr_job.params["left_out"]) == ([2], 1)
    assert (ocr_job.state, ocr_job.outcome_code) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL)
    assert [block["refs"][0]["page"] for block in body["blocks"]] == [2] and len(hub.sent(Capability.SEE)) == 1


async def test_after_a_provider_error_and_a_budget_block_the_approval_sends_only_the_pages_not_read_yet(tmp_path):
    """Decision 6 (이어 받기) and the PR2 rule: a page read before a later one failed is not sent again, and the budget
    approval covers what the job sent so far and the pages left."""
    async with lecture_hub(tmp_path, answer=reading(failing_at=2)) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE, IMAGE, IMAGE]))
        await hub.settle()
        [failed_once] = await hub.jobs(OCR)
        await hub.core.db.write(lambda tx: set_up_all(tx, monthly_usd=Decimal("0")))
        await hub.settle(retries=1)
        [blocked] = await hub.jobs(OCR)
        await hub.core.db.write(lambda tx: approve(tx, blocked.job_key, ApprovalKind.BUDGET, Decimal(blocked.estimate["approve_usd"]), at=hub.clock()))
        await hub.core.db.write(lambda tx: jobs.retry(tx, blocked.id, now=hub.clock()))
        await hub.settle()
        [read_job] = await hub.jobs(OCR)
        [read] = await hub.artifacts(OCR_TEXT)
        body = await hub.body(read)
        sent = hub.sent(Capability.SEE)

    assert failed_once.state is JobState.RETRY_WAIT
    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.BUDGET_BLOCKED)
    assert blocked.estimate["units"]["images"] == 2
    assert read_job.state is JobState.SUCCEEDED
    assert len(sent) == 1 + 1 + 2
    # The page that failed goes after the one not sent yet (#233 decision 9).
    assert [(block["refs"][0]["page"], block["text"]) for block in body["blocks"]] == [(1, READ[0]), (2, READ[2]), (3, READ[1])]


async def test_a_pdf_the_child_cannot_render_fails_the_job_as_corrupt_and_sends_nothing(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        damaged = (await hub.core.blobs.put_bytes(b"%PDF-1.4\n" + b"\x00" * 64)).sha256
        whole = (await hub.core.blobs.put_bytes(pdf_bytes([IMAGE]))).sha256

        def queued(tx):
            return [hub.registry.enqueue(tx, JobSpec(OCR, f"blob:{sha}", (sha,), {"pages": pages, "route": None}))
                    for sha, pages in ((damaged, [1]), (whole, [2]))]
        await hub.core.db.write(queued)
        await hub.settle()
        ocr_jobs = await hub.jobs(OCR)

    assert [(job.state, job.outcome_code) for job in ocr_jobs] == [(JobState.FAILED, OutcomeCode.CORRUPT)] * 2
    assert hub.provider.calls == []


async def test_the_read_pages_are_found_by_search_quoted_on_their_page_and_given_to_a_question(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        scanned = await hub.core.search.query(hub.core.db, Query.parse("스캔한", limit=50))
        typed = await hub.core.search.query(hub.core.db, Query.parse("삽입과", limit=50))
        [read] = await hub.artifacts(OCR_TEXT)
        [extraction] = await hub.artifacts("extraction")
        pdf = pdf_of(material)
        page_2 = {"v": 1, "kind": "pdf_page", "blob": pdf, "page": 2}
        page_3 = {"v": 1, "kind": "pdf_page", "blob": pdf, "page": 3}
        quotes = await evidence.quotes(hub.core, [page_2, page_3])
        gathered, _ = await qa.gather(hub.core, scanned.hits + typed.hits, frozenset({"cloud_allowed"}))

    assert sorted((hit.source, hit.text, hit.artifact_type) for hit in scanned.hits) == sorted(
        [(f"blob:{pdf}", READ[0], OCR_TEXT), (f"blob:{pdf}", READ[1], OCR_TEXT)])
    assert [(hit.source, hit.text, hit.artifact_type) for hit in typed.hits] == [(f"blob:{pdf}", TYPED[1], "extraction")]
    assert quotes == {evidence.said(page_2): [evidence.Quote(READ[0])], evidence.said(page_3): [evidence.Quote(TYPED[1])]}
    assert sorted((each.artifact_id, each.block["text"]) for each in gathered) == sorted(
        [(read["id"], READ[0]), (read["id"], READ[1]), (extraction["id"], TYPED[1])])


async def test_a_session_file_held_back_by_its_policy_is_let_go_from_the_session_page_and_its_pages_read_again(tmp_path):
    """The PR6a review's row 11, given to 6b: the session's page offers 이 녹음 클라우드 처리 허용 for a file too; once it
    is allowed, its blocked page reading runs again and the note reads the file."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.recording(session, segments=([(30_000, True)],))
        await hub.settle()
        [blocked] = await hub.jobs(OCR)
        before = await hub.artifacts(LECTURE_NOTE)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            sent = await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        [read_job] = await hub.jobs(OCR)
        notes = await hub.artifacts(LECTURE_NOTE)
        [read] = await hub.artifacts(OCR_TEXT)
        [extraction] = await hub.artifacts("extraction")
        note_job = (await hub.jobs(NOTE))[-1]
        prompt = note_prompts(hub)[-1]

    attachment = material["attachments"][0]
    assert (blocked.state, blocked.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert len(before) == 1
    assert "1 recording, photo or file of a Capture is local_only" in shown.text
    assert (form["capture"], form[f"from:{attachment['id']}"]) == (material["id"], "local_only")
    assert sent.status_code == 303
    assert (read_job.id, read_job.state) == (blocked.id, JobState.SUCCEEDED)
    assert len(notes) == 2 and set(notes[-1]["input_hashes"]) >= {attachment["blob_sha256"]}
    assert f"(file slides.pdf p.2) {READ[0]}" in prompt and f"(file slides.pdf p.1) {TYPED[0]}" in prompt
    assert {extraction["id"], read["id"]} <= set(note_job.params["inputs"])


async def test_a_session_file_without_scanned_pages_is_let_go_too_and_its_text_joins_the_note(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes([Page(text=TYPED[0])]), policy="local_only")
        await hub.recording(session, segments=([(30_000, True)],))
        await hub.settle()
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        prompt = note_prompts(hub)[-1]
        ocr_jobs = await hub.jobs(OCR)

    assert form[f"from:{material['attachments'][0]['id']}"] == "local_only"
    assert ocr_jobs == [] and f"(file slides.pdf p.1) {TYPED[0]}" in prompt


async def test_the_session_page_names_a_file_whose_page_reading_waits_for_a_provider(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.core.db.write(lambda tx: lectures.provider_settings.set_route(tx, Capability.SEE, lectures.Route("missing", "m")))
        await hub.settle()
        [ocr_job] = await hub.jobs(OCR)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")

    assert (ocr_job.state, ocr_job.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert f"missing cannot be sent to for {Capability.SEE}" in shown.text



async def test_the_note_waits_for_a_files_page_reading_while_another_input_ends(tmp_path):
    """A recording's transcript ending while the page reading waits to try again plans no note yet: the note is
    written once, from the file's text, its read pages and the transcript."""
    async with lecture_hub(tmp_path, answer=reading(failing_at=1)) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        [waiting] = await hub.jobs(OCR)
        await hub.recording(session, segments=([(30_000, True)],))
        await hub.settle()
        notes_meanwhile = await hub.jobs(NOTE)
        await hub.settle(retries=1)
        [note_job] = await hub.jobs(NOTE)
        [read] = await hub.artifacts(OCR_TEXT)

    assert waiting.state is JobState.RETRY_WAIT and notes_meanwhile == []
    assert read["id"] in note_job.params["inputs"] and note_job.state is JobState.SUCCEEDED


# Fix 1 of the review of #181.

async def test_a_session_made_before_page_reading_reads_its_scan_on_다시_만들기_and_then_writes_the_note(tmp_path, monkeypatch):
    """Row 1: a session whose scanned PDF came while the Hub had no page reading (before PR6b, ocr_spec standing in for
    it) has no page reading job; 다시 만들기 starts it and says the inputs are being read, and once it ends the note
    is written from what it read."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        real = lectures.ocr_spec
        monkeypatch.setattr(lectures, "ocr_spec", lambda *args, **kwargs: None)
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.recording(session, segments=([(30_000, True)],))
        await hub.settle()
        monkeypatch.setattr(lectures, "ocr_spec", real)

        def again(tx):
            return lectures.regenerate(tx, hub.registry, session, new_id(), takes=hub.gateway.takes_in(tx, Capability.GENERATE), blobs=hub.core.blobs)

        first = await hub.core.db.write(again)
        started = await hub.jobs(OCR)
        await hub.settle()
        second = await hub.core.db.write(again)
        await hub.settle()
        [ocr_job] = await hub.jobs(OCR)
        [read] = await hub.artifacts(OCR_TEXT)
        note_job = (await hub.jobs(NOTE))[-1]

    assert isinstance(first, lectures.NotRegenerated) and "being read" in first.reason
    assert [job.state for job in started] == [JobState.PENDING]
    assert isinstance(second, lectures.Regenerated) and ocr_job.state is JobState.SUCCEEDED
    assert read["id"] in note_job.params["inputs"] and note_job.state is JobState.SUCCEEDED


async def test_다시_만들기_of_a_session_nothing_of_which_may_go_to_the_note_does_not_say_it_is_being_read(tmp_path):
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([Page(text=TYPED[0])]), policy="blocked")
        await hub.settle()
        done = await hub.core.db.write(lambda tx: lectures.regenerate(
            tx, hub.registry, session, new_id(), takes=hub.gateway.takes_in(tx, Capability.GENERATE), blobs=hub.core.blobs))

    assert isinstance(done, lectures.NotRegenerated) and "being read" not in done.reason


async def test_allowing_a_file_of_a_session_made_before_page_reading_reads_its_scan_and_writes_the_note_again(tmp_path, monkeypatch):
    """Row 1, the allow: the file let go has no page reading job to retry; allowing it starts one, and the note that
    follows reads the file."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        real = lectures.ocr_spec
        monkeypatch.setattr(lectures, "ocr_spec", lambda *args, **kwargs: None)
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.recording(session, segments=([(30_000, True)],))
        await hub.settle()
        monkeypatch.setattr(lectures, "ocr_spec", real)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")
            form = form_of(shown, f"/lectures/{session}/allow-cloud")
            await client.post(f"/lectures/{session}/allow-cloud", data=form, headers=ORIGIN)
        await hub.settle()
        [ocr_job] = await hub.jobs(OCR)
        [read] = await hub.artifacts(OCR_TEXT)
        note_job = (await hub.jobs(NOTE))[-1]

    assert ocr_job.state is JobState.SUCCEEDED
    assert read["id"] in note_job.params["inputs"] and note_job.state is JobState.SUCCEEDED


def hostile(write):
    """A run_child standing in for a child a hostile PDF took over: it answers that it drew every page asked for, and
    write(out, page) leaves whatever it likes where the page's PNG goes."""
    async def child(job, request, limits, work):
        out = Path(request["out"])
        out.mkdir(parents=True, exist_ok=True)
        for page in request["params"]["pages"]:
            write(out, page)
        return Answer({"status": "ok", "pages": request["params"]["pages"]}, False)
    return child


async def read_by(tmp_path, monkeypatch, child, pages=(IMAGE,)):
    monkeypatch.setattr(lectures, "run_child", child)
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(list(pages)))
        await hub.settle()
        [job] = await hub.jobs(OCR)
        return job, hub.sent(Capability.SEE)


SECRET = b"the contents of a file the child should never hand to the cloud"


async def test_a_page_image_the_child_left_as_a_link_fails_the_job_and_sends_nothing(tmp_path, monkeypatch):
    """Row 2, the reviewer's case: the Hub reads no file a link points to, as the rendition path refuses one."""
    secret = tmp_path / "secret.txt"
    secret.write_bytes(PNG_SIGNATURE + SECRET)
    job, sent = await read_by(tmp_path, monkeypatch, hostile(lambda out, page: (out / f"{page}.png").symlink_to(secret)))

    assert job.state is JobState.FAILED and sent == []


async def test_page_images_in_a_directory_the_child_left_as_a_link_fail_the_job_and_send_nothing(tmp_path, monkeypatch):
    elsewhere = tmp_path / "elsewhere"
    elsewhere.mkdir()

    async def child(job, request, limits, work):
        for page in request["params"]["pages"]:
            (elsewhere / f"{page}.png").write_bytes(PNG_SIGNATURE + SECRET)
        Path(request["out"]).parent.mkdir(parents=True, exist_ok=True)
        Path(request["out"]).symlink_to(elsewhere, target_is_directory=True)
        return Answer({"status": "ok", "pages": request["params"]["pages"]}, False)

    job, sent = await read_by(tmp_path, monkeypatch, child)

    assert job.state is JobState.FAILED and sent == []


async def test_a_page_image_that_is_not_a_png_fails_the_job_and_sends_nothing(tmp_path, monkeypatch):
    job, sent = await read_by(tmp_path, monkeypatch, hostile(lambda out, page: (out / f"{page}.png").write_bytes(SECRET)))

    assert job.state is JobState.FAILED and sent == []


async def test_a_page_image_that_is_a_directory_fails_the_job_and_sends_nothing(tmp_path, monkeypatch):
    job, sent = await read_by(tmp_path, monkeypatch, hostile(lambda out, page: (out / f"{page}.png").mkdir()))

    assert job.state is JobState.FAILED and sent == []


async def test_a_page_image_past_its_bound_fails_the_job_as_unsafe_and_sends_nothing(tmp_path, monkeypatch):
    monkeypatch.setattr(lectures, "OCR_PAGE_MAX_BYTES", 64)
    job, sent = await read_by(tmp_path, monkeypatch, hostile(lambda out, page: (out / f"{page}.png").write_bytes(PNG_SIGNATURE + bytes(57))))

    assert (job.state, job.outcome_code) == (JobState.FAILED, OutcomeCode.UNSAFE_INPUT) and sent == []


async def test_a_page_image_at_its_bound_is_sent(tmp_path, monkeypatch):
    monkeypatch.setattr(lectures, "OCR_PAGE_MAX_BYTES", 64)
    image = PNG_SIGNATURE + bytes(56)
    job, sent = await read_by(tmp_path, monkeypatch, hostile(lambda out, page: (out / f"{page}.png").write_bytes(image)))

    assert job.state is JobState.SUCCEEDED and [each.data for each in sent] == [image]


async def test_a_child_that_answers_other_pages_than_it_was_asked_for_fails_the_job_and_sends_nothing(tmp_path, monkeypatch):
    """Row 6 (M5): the pages the child says it drew are the pages asked for, or nothing it drew is read."""
    drawn = hostile(lambda out, page: (out / f"{page}.png").write_bytes(PNG_SIGNATURE))

    async def child(job, request, limits, work):
        answered = await drawn(job, request, limits, work)
        return Answer({**answered.result, "pages": answered.result["pages"][:-1]}, False)

    job, sent = await read_by(tmp_path, monkeypatch, child, pages=(IMAGE, IMAGE))

    assert job.state is JobState.FAILED and sent == []


async def test_a_pdf_past_the_input_bound_fails_as_unsafe_before_any_child_starts(tmp_path, monkeypatch):
    """Row 6 (M4): the Hub turns down a PDF past the page reading's input bound without starting a child."""
    started = []

    async def child(job, request, limits, work):
        started.append(request)
        raise AssertionError("no child is started for a PDF past the bound")

    monkeypatch.setattr(lectures, "OCR_LIMITS", dataclasses.replace(lectures.OCR_LIMITS, input_max_bytes=64))
    job, sent = await read_by(tmp_path, monkeypatch, child)

    assert (job.state, job.outcome_code) == (JobState.FAILED, OutcomeCode.UNSAFE_INPUT)
    assert started == [] and sent == []


async def test_a_page_kept_from_another_route_is_read_again_under_the_route_of_this_attempt(tmp_path):
    """Row 5 (M1), the reviewer's case: a page another model read is not reused."""
    async with lecture_hub(tmp_path, answer=reading(failing_at=2)) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes([IMAGE, IMAGE]))
        await hub.settle()
        [waiting] = await hub.jobs(OCR)
        work = hub.runner.context.work_dir(waiting) / lectures.READ_PAGES
        kept = json.loads((work / "1.json").read_text(encoding="utf-8"))
        (work / "1.json").write_text(json.dumps({**kept, "route": {"provider": "other", "model": "m"}}), encoding="utf-8")
        await hub.settle(retries=1)
        sent = hub.sent(Capability.SEE)

    assert waiting.state is JobState.RETRY_WAIT
    assert len(sent) == 2 + 2


async def test_a_reprocess_of_the_file_reads_its_pages_again(tmp_path):
    """Row 5 (M2a, M2b), the reviewer's case: the Reprocess of the file's Capture reaches its page reading too."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        await hub.core.db.write(lambda tx: ingest.reprocess(tx, [material["id"]]))
        await hub.settle()
        ocr_jobs = await hub.jobs(OCR)

    assert len(ocr_jobs) == 2 and all(job.state is JobState.SUCCEEDED for job in ocr_jobs)
    assert len(hub.sent(Capability.SEE)) == 2 * 2


async def test_a_page_reading_planned_before_a_route_was_set_goes_by_the_route_set_for_seeing(tmp_path):
    """Row 5 (M6): the fallback is the SEE route, not another capability's."""
    async with lecture_hub(tmp_path, answer=reading(), routes=False) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        [waiting] = await hub.jobs(OCR)
        await hub.core.db.write(set_up_all)
        await hub.core.db.write(lambda tx: jobs.retry(tx, waiting.id, now=datetime.now(UTC)))
        await hub.settle()
        [done] = await hub.jobs(OCR)
        models = {model for called, model, _, _ in hub.provider.calls if called is Capability.SEE}

    assert "route" not in waiting.params or waiting.params["route"] is None
    assert (waiting.state, waiting.outcome_code) == (JobState.BLOCKED, OutcomeCode.NOT_SET_UP)
    assert done.state is JobState.SUCCEEDED and models == {VISION.model}


async def test_the_page_reading_is_indexed_when_it_comes_after_the_extraction_was_indexed(tmp_path, monkeypatch):
    """Row 5 (M9), the reviewer's case: the Hub's follower indexes the file's text before its pages are read; the
    source's version covers every Artifact of it, so the page reading is indexed when it comes."""
    real = lectures.ocr_spec
    monkeypatch.setattr(lectures, "ocr_spec", lambda *args, **kwargs: None)
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        material = await hub.document(session, pdf_bytes(MIXED))
        await hub.settle()
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        before = await hub.core.search.query(hub.core.db, Query.parse("스캔한", limit=50))
        monkeypatch.setattr(lectures, "ocr_spec", real)
        await hub.core.db.write(lambda tx: hub.registry.enqueue(tx, real(tx, hub.core.blobs, pdf_of(material))))
        await hub.settle()
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        scanned = await hub.core.search.query(hub.core.db, Query.parse("스캔한", limit=50))

    assert len(before.hits) == 0 and len(scanned.hits) == 2


async def test_a_local_only_file_whose_page_reading_has_no_sendable_route_still_gets_the_allow_form(tmp_path):
    """Row 3, the reviewer's case: the file's typed text may go to the note's provider though no route sees its pages;
    the form is offered and the page reading is named as waiting for a provider."""
    async with lecture_hub(tmp_path, answer=reading()) as hub:
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.recording(session, segments=([(30_000, True)],))
        await hub.core.db.write(lambda tx: lectures.provider_settings.set_route(tx, Capability.SEE, lectures.Route("missing", "m")))
        await hub.settle()
        [note_job] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note_job)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")

    assert left_out == (1, 0)
    assert f"/lectures/{session}/allow-cloud" in shown.text
    assert f"missing cannot be sent to for {Capability.SEE}" in shown.text


async def test_a_local_only_scan_whose_note_is_written_on_this_computer_gets_the_allow_form_for_its_pages(tmp_path):
    """Row 3 (M8): the note's provider takes the file, but the cloud route that reads its pages does not."""
    async with lecture_hub(tmp_path, answer=reading(), others=[FakeProvider(name="local", local=True, answer=reading())]) as hub:
        await hub.core.db.write(lambda tx: lectures.provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        session = await hub.session()
        await hub.document(session, pdf_bytes(MIXED), policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(OCR)
        async with admin_client(hub) as client:
            shown = await client.get(f"/lectures/{session}")

    assert (held.state, held.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
    assert f"/lectures/{session}/allow-cloud" in shown.text


async def test_a_local_only_typed_file_whose_note_is_written_on_this_computer_gets_no_allow_form(tmp_path):
    """Row 6 (M7): nothing of a file without scanned pages goes to a cloud provider when the note's provider takes it."""
    async with lecture_hub(tmp_path, answer=reading(), others=[FakeProvider(name="local", local=True, answer=reading())]) as hub:
        await hub.core.db.write(lambda tx: lectures.provider_settings.set_route(tx, Capability.GENERATE, Route("local", "fake-local-llm")))
        session = await hub.session()
        await hub.document(session, pdf_bytes([Page(text=TYPED[0])]), policy="local_only")
        await hub.settle()
        [note_job] = await hub.jobs(NOTE)
        left_out = await hub.left_out(note_job)
        async with admin_client(hub) as client:
            main = (await client.get(f"/lectures/{session}")).text.split("<main>")[1]

    assert note_job.state is JobState.SUCCEEDED and left_out == (0, 0)
    assert "allow-cloud" not in main and "still held back" not in main
