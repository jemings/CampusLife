"""The Costs page (#8 decision 26): a month's provider sends, in the display zone, added up by the rule the gateway
judges the budget by, by model, by session, for questions and for inputs since purged. Synthetic recordings, the fake
provider, sends of made-up keys."""

import re
import uuid
from datetime import UTC, datetime
from decimal import Decimal

import pytest
from fake_provider import PROMPT, T0
from lecture_harness import SEGMENT_0, SEGMENT_1, admin_client, lecture_hub, new_id

from campuslife_hub import audit, mutations
from campuslife_hub.audit import AuditEvent
from campuslife_hub.lectures import TRANSCRIBE
from campuslife_hub.providers import Capability, ProviderFailed
from campuslife_hub.providers import spending
from campuslife_hub.providers.gateway import Denied

MARCH_IN_SEOUL = "2026-02-28T15:00:00.000Z"


def sent_without_result(at: datetime, job_key: str, estimate: str) -> dict:
    return {"call_id": str(uuid.uuid4()), "job_key": job_key, "capability": "generate", "provider": "fake", "model": "fake-llm", "local": False,
            "inputs": [], "bytes": 1, "policy": "cloud_allowed", "confirmed": False, "budget_approved": False, "estimate_usd": estimate}


def row(page: str, label: str) -> tuple[int, Decimal]:
    found = re.search(rf"<tr><td>{re.escape(label)}</td><td>(\d+)</td><td>([0-9.]+)</td></tr>", page)
    assert found, (label, page)
    return int(found.group(1)), Decimal(found.group(2))


async def sends_of(hub):
    """Each provider send with its result, as (details, result details or None)."""
    entries = await hub.core.db.read(audit.entries)
    results = {entry.details["call_id"]: entry.details for entry in entries if entry.event is AuditEvent.PROVIDER_RESULT}
    return [(entry.details, results.get(entry.details["call_id"])) for entry in entries if entry.event is AuditEvent.PROVIDER_SEND]


def added(sends, keys) -> Decimal:
    return sum((spending.cost(sent, result) or Decimal(0) for sent, result in sends if sent["job_key"] in keys), Decimal(0))


async def test_a_months_costs_add_up_as_the_gateway_counts_them_by_model_session_question_and_purged_input(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session(title="3주차")
        recording = await hub.recording(session, segments=(SEGMENT_0, SEGMENT_1))
        await hub.settle()
        segment = f"attachment:{recording['attachments'][0]['id']}"
        await hub.gateway.generate([segment], PROMPT, job_key="qa:asked")
        hub.provider.fail = ProviderFailed("no answer this time")
        with pytest.raises(ProviderFailed):
            await hub.gateway.generate([segment], PROMPT, job_key="qa:failed")
        hub.provider.fail = None
        await hub.core.db.write(lambda tx: audit.record(tx, AuditEvent.PROVIDER_SEND, at=T0, details=sent_without_result(T0, "qa:lost", "0.5")))
        first_night = datetime(2026, 2, 28, 16, 0, tzinfo=UTC)
        await hub.core.db.write(lambda tx: audit.record(tx, AuditEvent.PROVIDER_SEND, at=first_night, details=sent_without_result(first_night, "qa:early", "0.25")))
        purged, kept = await hub.jobs(TRANSCRIBE)
        await hub.core.db.write(lambda tx: tx.execute("UPDATE processing_jobs SET job_key = 'released:' || id WHERE id = ?", (purged.id,)))
        judged = await hub.gateway.judge(Capability.GENERATE, [segment], [PROMPT], job_key="qa:next")
        april = datetime(2026, 4, 1, 0, 0, tzinfo=UTC)
        await hub.core.db.write(lambda tx: audit.record(tx, AuditEvent.PROVIDER_SEND, at=april, details=sent_without_result(april, "qa:april", "7")))
        april_midnight = datetime(2026, 3, 31, 15, 0, tzinfo=UTC)
        await hub.core.db.write(lambda tx: audit.record(tx, AuditEvent.PROVIDER_SEND, at=april_midnight, details=sent_without_result(april_midnight, "qa:midnight", "2")))
        sends = await sends_of(hub)
        note_keys = {job.job_key for job in await hub.jobs() if job.subject_ref == f"item:{session}"}
        async with admin_client(hub) as client:
            march = (await client.get("/costs?month=2026-03")).text
            april_page = (await client.get("/costs?month=2026-04")).text
            bad = await client.get("/costs?month=2026-13")

    estimate = judged.estimate if isinstance(judged, Denied) else judged
    assert f"Total: {estimate.month_spent_usd} USD" in march
    assert row(march, "Questions") == (4, added(sends, {"qa:asked", "qa:failed", "qa:lost", "qa:early"}))
    assert row(march, "Questions")[1] > Decimal("0.75")
    assert row(march, "Inputs since purged") == (len([1 for sent, _ in sends if sent["job_key"] == purged.job_key]), added(sends, {purged.job_key}))
    assert row(march, "3주차 · 자료구조")[1] == added(sends, {kept.job_key} | note_keys)
    assert row(march, "fake fake-stt")[1] == added(sends, {purged.job_key, kept.job_key})
    assert "ProviderFailed" in march and "qa:april" not in march and "qa:midnight" not in march
    assert "Total: 9 USD" in april_page and "qa:midnight" in april_page
    assert bad.status_code == 400


async def test_a_months_sends_are_read_through_the_time_index_not_by_scanning_the_audit_log(tmp_path):
    from test_provider_gateway import Planned

    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()

        def plans(tx):
            planned = Planned(tx)
            return spending.sends_between(planned, MARCH_IN_SEOUL, "2026-03-31T15:00:00.000Z"), planned.plans

        sends, plans = await hub.core.db.write(plans)

    assert sends
    steps = [step for plan in plans for step in plan]
    assert steps and not [step for step in steps if step.startswith("SCAN")], steps



async def test_two_sessions_of_one_title_in_two_courses_are_two_rows_named_by_their_course(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        first = await hub.session(await hub.course("자료구조"), title="3주차")
        second = await hub.session(await hub.course("운영체제"), title="3주차")
        await hub.recording(first, segments=(SEGMENT_0,))
        await hub.recording(second, segments=(SEGMENT_1,))
        await hub.settle()
        sends = await sends_of(hub)
        async with admin_client(hub) as client:
            page = (await client.get("/costs?month=2026-03")).text

    one, other = row(page, "3주차 · 자료구조"), row(page, "3주차 · 운영체제")
    assert one[0] > 0 and other[0] > 0
    assert one[0] + other[0] == len(sends) and one[1] + other[1] == added(sends, {sent["job_key"] for sent, _ in sends})


@pytest.mark.parametrize("month", ["0000-01", "0001-01", "9999-12", "2026-00"])
async def test_a_month_the_display_zone_cannot_hold_is_refused(tmp_path, month):
    """0001-01 starts at 0000-12-31T15:00 in UTC and 9999-12 ends in the year 10000, which datetime cannot hold."""
    async with lecture_hub(tmp_path) as hub:
        async with admin_client(hub) as client:
            response = await client.get(f"/costs?month={month}")

    assert response.status_code == 400


@pytest.mark.parametrize(("month", "beyond"), [("0001-02", "0001-01"), ("9999-11", "9999-12")])
async def test_the_first_and_last_months_whose_range_converts_are_shown_and_link_no_further(tmp_path, month, beyond):
    async with lecture_hub(tmp_path) as hub:
        async with admin_client(hub) as client:
            response = await client.get(f"/costs?month={month}")

    assert response.status_code == 200 and "No sends this month." in response.text
    assert f"month={beyond}" not in response.text


async def test_sessions_alike_by_title_and_course_are_told_apart_by_their_date_then_their_id(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        course = await hub.course()
        first = await hub.session(course)
        second, third = await hub.session(course, date="2026-03-09"), await hub.session(course, date="2026-03-09")
        for session, segment in ((first, SEGMENT_0), (second, SEGMENT_1), (third, SEGMENT_0)):
            await hub.recording(session, segments=(segment,))
        await hub.settle()
        async with admin_client(hub) as client:
            page = (await client.get("/costs?month=2026-03")).text

    assert row(page, "3주차 · 자료구조 · 2026-03-02")[0] > 0
    assert row(page, f"3주차 · 자료구조 · 2026-03-09 · {second[:8]}")[0] > 0
    assert row(page, f"3주차 · 자료구조 · 2026-03-09 · {third[:8]}")[0] > 0


async def test_a_session_in_the_trash_keeps_its_costs_under_a_name_that_says_so(tmp_path):
    async with lecture_hub(tmp_path) as hub:
        session = await hub.session()
        await hub.recording(session, segments=(SEGMENT_1,))
        await hub.settle()
        [result] = await mutations.apply(hub.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": session}], hub.core.hub_device)
        assert result["result"] == "applied", result
        sends = await sends_of(hub)
        async with admin_client(hub) as client:
            page = (await client.get("/costs?month=2026-03")).text

    assert row(page, "3주차 (in the trash)") == (len(sends), added(sends, {sent["job_key"] for sent, _ in sends}))
