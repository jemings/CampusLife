"""#8 PR7b: the Inbox's files and links read by a model into Suggestions (decision 11), a link's citing its snapshot's
doc_path refs (decision 12), and accepting one filing the link. Synthetic files, a test web server and the fake
provider only."""

import json
import logging
from datetime import UTC, datetime

import pytest
from audio_files import wav
from fake_provider import FakeProvider
from lecture_harness import NOTE_REPLY, answering, lecture_hub, new_id, suggestion
from pdf_files import IMAGE, Page, pdf_bytes
from test_web_snapshots import URL, fetching, text_page
from web_server import web_server

from campuslife_contracts import validate
from campuslife_hub import capture_policy, inbox, ingest, mutations, store
from campuslife_hub.classify import CLASSIFICATION, CLASSIFY, INSTRUCTIONS
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import OCR, OCR_TEXT
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers import settings as provider_settings
from campuslife_hub.store import Entity, EntityRef

NOTICE = "장학금 신청 안내\n\n3월 16일 18시까지 신청서를 내세요.\n\n3월 10일 진로 세미나".encode()
"""Three paragraphs, so three blocks: B:1, B:2 and B:3 in the prompt."""
REPLY = {"suggestions": [
    suggestion("event", "진로 세미나", "2026-03-10", None, "B:3"),
    suggestion("announcement", "장학금 신청 안내", None, None, "B:1"),
    suggestion("opportunity", "장학금", "2026-03-16", "18:00", "B:2"),
    suggestion("deadline", "신청서 내기", "2026-03-16", "18:00", "B:2"),
]}
READ_OFF = "스캔한 쪽: 동아리 모집"
LOCAL = Route("local", "fake-local-llm")


def classifying(reply=REPLY, *, failing: int = 0):
    """The fake provider's answer: reply to a classification, the first failing calls of it raising as a provider error
    would; READ_OFF for a page image; everything else as answering() does."""
    calls = {"failed": 0}
    other = answering(NOTE_REPLY)

    def answer(capability, payload):
        if capability is Capability.SEE:
            return READ_OFF
        if capability is Capability.GENERATE and payload.instructions == INSTRUCTIONS:
            if calls["failed"] < failing:
                calls["failed"] += 1
                raise RuntimeError("the provider failed")
            return json.dumps(reply(payload) if callable(reply) else reply, ensure_ascii=False)
        return other(capability, payload)
    return answer


def classified(hub) -> list[str]:
    """The prompts of the classification calls the fake provider got, in order."""
    return [payload.text for payload in hub.sent(Capability.GENERATE) if payload.instructions == INSTRUCTIONS]


def blob_of(capture) -> str:
    return capture["attachments"][0]["blob_sha256"]


async def decide(hub, op, row):
    [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": op, "suggestion_id": row["id"]}], hub.core.hub_device)
    return result


async def relations_from(hub, item_id) -> list[dict]:
    rows = await hub.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM relations ORDER BY rowid")])
    return [row for row in rows if row["from"] == f"item:{item_id}"]


async def test_an_unfiled_file_once_read_is_classified_into_suggestions_resting_on_its_blocks(tmp_path):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        capture = await hub.unfiled(NOTICE)
        await hub.settle()
        [job] = await hub.jobs(CLASSIFY)
        [extraction] = await hub.artifacts("extraction")
        [made] = await hub.artifacts(CLASSIFICATION)
        rows = await hub.suggestions()
        sends = await hub.sends(Capability.GENERATE)
        [prompt] = classified(hub)

    sha = blob_of(capture)
    assert (job.state, job.subject_ref, job.inputs, job.params["extraction"]) == (JobState.SUCCEEDED, f"blob:{sha}", (sha,), extraction["id"])
    assert validate("artifact/artifact", made) == [] and (made["subject_ref"], made["input_hashes"], made["job_key"]) == (f"blob:{sha}", [sha], job.job_key)
    assert "[B:1] 장학금 신청 안내" in prompt and "[B:3] 3월 10일 진로 세미나" in prompt
    assert len(sends) == 1 and sends[0]["inputs"] == [f"artifact:{extraction['id']}"]
    assert [(row["proposed"]["kind"], row["proposed"]["title"], row["state"], row["source_artifact_id"]) for row in rows] == [
        ("event", "진로 세미나", "open", made["id"]), ("announcement", "장학금 신청 안내", "open", made["id"]),
        ("opportunity", "장학금", "open", made["id"]), ("task", "신청서 내기", "open", made["id"]),
    ]
    event, announcement, opportunity, task = (row["proposed"] for row in rows)
    assert (event["starts_at"], event["all_day"], event["fields"]) == ({"date": "2026-03-10", "tz": "Asia/Seoul"}, True, {})
    assert "due_at" not in announcement and "starts_at" not in announcement
    assert (opportunity["due_at"], opportunity["all_day"]) == ("2026-03-16T09:00:00.000Z", False)
    assert (task["due_at"], task["fields"]) == ("2026-03-16T09:00:00.000Z", {"progress": "inbox"})
    assert all([(ref["kind"], ref["blob"]) for ref in row["evidence"]] == [("doc_path", sha)] for row in rows)


async def test_a_file_about_a_lecture_is_not_classified(tmp_path):
    """Neither when it is read nor when another lecture Capture brings the same bytes again."""
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        session = await hub.session()
        await hub.document(session, NOTICE, name="notice.txt", mime="text/plain")
        await hub.settle()
        await hub.document(session, NOTICE, name="again.txt", mime="text/plain")
        await hub.settle()

        assert await hub.jobs(CLASSIFY) == [] and classified(hub) == []


async def test_bytes_already_read_are_classified_at_ingest_when_an_unfiled_capture_brings_them(tmp_path):
    """Nothing reads the bytes again, so no reading's end plans it: the ingest does (decision 11)."""
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        session = await hub.session()
        await hub.document(session, NOTICE, name="notice.txt", mime="text/plain")
        await hub.settle()
        unfiled = await hub.unfiled(NOTICE)
        await hub.settle()
        [job] = await hub.jobs(CLASSIFY)

    assert (job.state, job.subject_ref) == (JobState.SUCCEEDED, f"blob:{blob_of(unfiled)}")
    assert len(classified(hub)) == 1


@pytest.mark.parametrize("policy", ["local_only", "blocked"])
async def test_a_policy_that_holds_the_file_back_sends_nothing_and_leaves_its_classification_blocked(tmp_path, policy):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        await hub.unfiled(NOTICE, policy=policy)
        await hub.settle()
        [job] = await hub.jobs(CLASSIFY)

        assert (job.state, job.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
        assert hub.sent(Capability.GENERATE) == [] and await hub.suggestions() == []


async def test_loosening_the_file_from_the_captures_page_runs_its_classification_again(tmp_path):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        capture = await hub.unfiled(NOTICE, policy="local_only")
        await hub.settle()
        [held] = await hub.jobs(CLASSIFY)
        attachment = capture["attachments"][0]["id"]
        loosened = await capture_policy.loosen(hub.core, hub.gateway, capture["id"], {attachment: "local_only"}, "cloud_allowed", new_id(), now=datetime.now(UTC))
        await hub.settle()
        [job] = await hub.jobs(CLASSIFY)
        rows = await hub.suggestions()

    assert held.state is JobState.BLOCKED and held.id in loosened.retried
    assert (job.id, job.state) == (held.id, JobState.SUCCEEDED)
    assert len(classified(hub)) == 1 and len(rows) == 4


async def test_a_provider_error_is_retried_and_the_same_bytes_brought_again_are_not_sent_again(tmp_path):
    async with lecture_hub(tmp_path, answer=classifying(failing=1), inbox=True) as hub:
        await hub.unfiled(NOTICE)
        await hub.settle(retries=1)
        [job] = await hub.jobs(CLASSIFY)
        await hub.unfiled(NOTICE, name="again.txt")
        await hub.settle()
        again = await hub.jobs(CLASSIFY)
        made = await hub.artifacts(CLASSIFICATION)
        rows = await hub.suggestions()

    assert job.state is JobState.SUCCEEDED and job.attempts == 2
    assert again == [job] and len(made) == 1 and len(rows) == 4
    assert len(classified(hub)) == 2


async def test_a_dismissed_suggestion_is_not_opened_again_when_the_file_is_classified_again(tmp_path):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        capture = await hub.unfiled(NOTICE)
        await hub.settle()
        [event] = [row for row in await hub.suggestions() if row["proposed"]["kind"] == "event"]
        assert (await decide(hub, "suggestion.dismiss", event))["result"] == "applied"
        await hub.core.db.write(lambda tx: ingest.reprocess(tx, [capture["id"]]))
        await hub.settle()
        jobs = await hub.jobs(CLASSIFY)
        events = [row for row in await hub.suggestions() if row["proposed"]["kind"] == "event"]

    assert [job.state for job in jobs] == [JobState.SUCCEEDED, JobState.SUCCEEDED] and len(classified(hub)) == 2
    assert jobs[0].params["extraction"] != jobs[1].params["extraction"]
    assert [row["state"] for row in events] == ["dismissed"]


async def test_a_suggestion_citing_nothing_held_is_proposed_without_evidence_and_the_refusal_counted(tmp_path):
    reply = {"suggestions": [suggestion("event", "축제", "2026-05-01"), suggestion("announcement", "휴강 안내", None, None, "B:9", "B:1")]}
    async with lecture_hub(tmp_path, answer=classifying(reply), inbox=True) as hub:
        capture = await hub.unfiled(NOTICE)
        await hub.settle()
        [made] = await hub.artifacts(CLASSIFICATION)
        body = await hub.body(made)
        rows = await hub.suggestions()

    assert [(row["proposed"]["title"], len(row["evidence"])) for row in rows] == [("축제", 0), ("휴강 안내", 1)]
    assert rows[1]["evidence"][0]["blob"] == blob_of(capture)
    assert validate("artifact/body", body) == [] and body["warnings"] == [{"code": "citations_refused", "payload": {"count": 1}}]


@pytest.mark.parametrize("data, name, mime", [
    (bytes(range(256)) * 4, "data.bin", "application/octet-stream"),
    (wav([(2000, True)]), "memo.wav", "audio/wav"),
], ids=["no reader", "audio read as media_info only"])
async def test_a_file_with_nothing_read_off_it_is_not_classified(tmp_path, caplog, data, name, mime):
    """Nor does planning it fail: no end hook raises over it."""
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        await hub.unfiled(data, name=name, mime=mime)
        await hub.settle()

        assert await hub.jobs(CLASSIFY) == [] and classified(hub) == []
        assert [record.getMessage() for record in caplog.records if record.levelno >= logging.ERROR] == []


async def test_the_scanned_pages_of_an_unfiled_pdf_are_read_before_it_is_classified(tmp_path):
    async with lecture_hub(tmp_path, answer=classifying(), inbox=True) as hub:
        await hub.unfiled(pdf_bytes([Page(text="모집 안내"), IMAGE]), name="poster.pdf", mime="application/pdf")
        await hub.settle()
        [reading] = await hub.jobs(OCR)
        [read] = await hub.artifacts(OCR_TEXT)
        [extraction] = await hub.artifacts("extraction")
        [job] = await hub.jobs(CLASSIFY)
        sends = await hub.sends(Capability.GENERATE)
        [prompt] = classified(hub)

    assert reading.state is JobState.SUCCEEDED and (job.state, job.params.get("ocr")) == (JobState.SUCCEEDED, read["id"])
    assert "모집 안내" in prompt and READ_OFF in prompt
    assert sends[0]["inputs"] == [f"artifact:{extraction['id']}", f"artifact:{read['id']}"]


async def test_the_same_event_on_two_dates_from_two_files_is_a_pair(tmp_path):
    """The producer only proposes; the identity rules of 7a pair what it proposes (decision 10)."""
    def reply(payload):
        day = "2026-05-02" if "둘째" in payload.text else "2026-05-01"
        return {"suggestions": [suggestion("event", "봄 축제", day, None, "B:1")]}

    async with lecture_hub(tmp_path, answer=classifying(reply), inbox=True) as hub:
        await hub.unfiled("봄 축제 첫째 공지".encode(), name="one.txt")
        await hub.unfiled("봄 축제 둘째 공지".encode(), name="two.txt")
        await hub.settle()
        first, second = await hub.suggestions()

    assert (first["state"], second["state"]) == ("open", "open")
    assert (first["conflicts_with"], second["conflicts_with"]) == ([second["id"]], [first["id"]])


async def test_a_link_is_classified_from_its_snapshot_citing_its_doc_paths_and_accepting_files_the_link(tmp_path):
    """A link Capture has no Attachment, so its policy is D8's default (local_only): a local model takes it."""
    local = FakeProvider(name="local", local=True, answer=classifying())
    async with web_server({"/notice": text_page(NOTICE)}) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server), others=[local]) as hub:
            await hub.core.db.write(lambda tx: provider_settings.set_route(tx, Capability.GENERATE, LOCAL))
            capture = await hub.link(URL)
            await hub.settle()
            [snapshot] = await hub.artifacts("web_snapshot")
            [job] = await hub.jobs(CLASSIFY)
            rows = await hub.suggestions()
            before = await hub.core.db.read(inbox.compute)
            [event] = [row for row in rows if row["proposed"]["kind"] == "event"]
            result = await decide(hub, "suggestion.accept", event)
            after = await hub.core.db.read(inbox.compute)
            accepted = await hub.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.SUGGESTION, event["id"])))
            evidence = await relations_from(hub, accepted["created_item_id"])

    content = snapshot["content_blob"]
    assert (job.state, job.subject_ref, job.inputs) == (JobState.SUCCEEDED, f"blob:{content}", (content,))
    assert len(local.calls) == 1 and len(rows) == 4
    assert all([(ref["kind"], ref["blob"]) for ref in row["evidence"]] == [("doc_path", content)] for row in rows)
    assert result["result"] == "applied" and accepted["state"] == "accepted"
    assert capture["id"] in [each["id"] for each in before.captures]
    assert capture["id"] not in [each["id"] for each in after.captures]
    assert sorted((row["type"], row["to"], len(row.get("locators", []))) for row in evidence) == [
        ("evidence", f"blob:{content}", 1), ("evidence", f"capture:{capture['id']}", 0),
    ]


async def test_a_link_left_at_d8s_default_waits_blocked_for_a_cloud_model(tmp_path):
    async with web_server({"/notice": text_page(NOTICE)}) as server:
        async with lecture_hub(tmp_path, answer=classifying(), inbox=True, web=fetching(server)) as hub:
            await hub.link(URL)
            await hub.settle()
            [job] = await hub.jobs(CLASSIFY)

            assert (job.state, job.outcome_code) == (JobState.BLOCKED, OutcomeCode.POLICY_BLOCKED)
            assert hub.sent(Capability.GENERATE) == []
