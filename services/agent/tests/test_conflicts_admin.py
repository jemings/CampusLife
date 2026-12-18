"""The open ConflictRecords in the local UI (#18 PR6, decision 10), over the admin app as test_admin serves it: every
form is sent as a browser sends the page it drew, Origin and all, and every write goes through the Mutation applier.

Every text here is synthetic.
"""

import json
import unicodedata
import uuid

import pytest
from campuslife_contracts import text_hash
from test_admin import ORIGIN, hub, log_in
from test_review_admin import drawn, sent

from campuslife_hub import conflicts_admin, mutations, store
from campuslife_hub.store import Entity, EntityRef

NOTE = {"kind": "note", "title": "자료구조 정리", "fields": {}, "body": "트리"}
TASK = {"kind": "task", "title": "과제 제출", "fields": {"progress": "planned"}}


def new_id():
    return str(uuid.uuid4())


async def applied(admin, *batch):
    results = await mutations.apply(admin.core.db, list(batch), admin.core.hub_device)
    return [result["result"] for result in results]


async def an_item(admin, data=NOTE):
    item_id = new_id()
    assert await applied(admin, {"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": data}) == ["applied"]
    return item_id


async def row(admin, entity, identifier):
    return await admin.core.db.read(lambda snap: store.get(snap, EntityRef(entity, identifier)))


async def patched(admin, item_id, changes):
    mutation_id = new_id()
    await applied(admin, {"mutation_id": mutation_id, "op": "patch", "entity": "item", "id": item_id, "set": changes})
    return mutation_id


async def lost_body(admin, item_id, *, hub_text="이진 트리", lost_text="균형 트리"):
    """Two devices edit the body from the same text: the first wins, the second is kept in a record, whose id it returns."""
    was = (await row(admin, Entity.ITEM, item_id))["body"]
    await patched(admin, item_id, {"body": {"from_hash": text_hash(was), "to": hub_text}})
    return await patched(admin, item_id, {"body": {"from_hash": text_hash(was), "to": lost_text}})


async def resolve_sent(client, record_id, **typed):
    path = f"/conflicts/{record_id}"
    return await sent(client, path, f"{path}/resolve", **typed)


async def test_every_page_names_how_many_conflicts_are_open(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        assert '<a href="/conflicts">Conflicts</a>' in (await client.get("/")).text
        item_id = await an_item(admin)
        await lost_body(admin, item_id)

        assert '<a href="/conflicts">Conflicts (1)</a>' in (await client.get("/inbox")).text


async def test_the_list_shows_each_open_record_and_what_it_was_sent_to_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**NOTE, "title": "<b>정리</b>"})
        record_id = await lost_body(admin, item_id)
        listed = await client.get("/conflicts")

    assert f'<a href="/items/{item_id}">item “&lt;b&gt;정리&lt;/b&gt;”</a>' in listed.text
    assert f'href="/conflicts/{record_id}"' in listed.text and "<td>body</td>" in listed.text
    assert listed.headers["referrer-policy"] == "same-origin"


async def test_a_record_shows_what_the_hub_holds_beside_what_was_submitted_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id, hub_text="<i>이진</i> 트리", lost_text="균형 트리\n</textarea><script>")
        shown = await client.get(f"/conflicts/{record_id}")

    assert "<pre>&lt;i&gt;이진&lt;/i&gt; 트리</pre>" in shown.text
    assert "<pre>균형 트리\n&lt;/textarea&gt;&lt;script&gt;</pre>" in shown.text
    assert "<script>" not in shown.text


async def test_keeping_the_hubs_values_closes_the_record_and_writes_nothing_else(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        before = await row(admin, Entity.ITEM, item_id)
        _, answer = await resolve_sent(client, record_id)

        record = await row(admin, Entity.CONFLICT_RECORD, record_id)
        assert answer.status_code == 303 and answer.headers["location"] == "/conflicts"
        assert "set" not in record and record["resolved"]["mutation_id"]
        assert await row(admin, Entity.ITEM, item_id) == before
        assert "No open conflicts." in (await client.get("/conflicts")).text
        shown = await client.get(f"/conflicts/{record_id}")
        assert "Resolved " in shown.text and "<form" not in shown.text.split("</nav>", 1)[1]


async def test_taking_the_submitted_body_writes_it_and_closes_the_record(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        _, answer = await resolve_sent(client, record_id, **{"choice.body": "submitted"})

        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "균형 트리"
        assert "resolved" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def test_a_body_written_anew_is_kept_with_lf_line_ends_in_nfc(tmp_path):
    """E5: a textarea sends CRLF, and what the user types may be NFD."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        typed = unicodedata.normalize("NFD", "이진 트리\r\n균형 트리")
        _, answer = await resolve_sent(client, record_id, **{"choice.body": "written", "text.body": typed})

        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "이진 트리\n균형 트리"


async def test_the_drawn_textarea_sent_as_it_is_takes_the_submitted_text_though_a_browser_sends_crlf(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id, lost_text="균형\n트리")
        page, answer = await resolve_sent(client, record_id, **{"choice.body": "written"})

        assert drawn(page.text, f"/conflicts/{record_id}/resolve")["text.body"] == "균형\r\n트리"
        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "균형\n트리"


async def test_a_value_that_changed_after_the_page_was_drawn_is_kept_in_a_record_of_its_own(tmp_path):
    """Decision 10: each from_hash is the one the page showed, so a later edit is not overwritten (no LWW)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        path = f"/conflicts/{record_id}"
        page = await client.get(path)
        await patched(admin, item_id, {"body": {"from_hash": text_hash("이진 트리"), "to": "그래프"}})
        form = {**drawn(page.text, f"{path}/resolve"), "choice.body": "submitted"}
        answer = await client.post(f"{path}/resolve", data=form, headers=ORIGIN)

        resolve_id = form["mutation_id"]
        assert answer.status_code == 200 and f'href="/conflicts/{resolve_id}"' in answer.text
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "그래프"
        assert "resolved" in await row(admin, Entity.CONFLICT_RECORD, record_id)
        assert (await row(admin, Entity.CONFLICT_RECORD, resolve_id))["set"]["body"]["to"] == "균형 트리"


async def test_dates_that_go_together_are_one_choice_and_resolve_together(tmp_path):
    """E4: all_day, starts_at and due_at are kept together, so taking them is one choice and the resolve applies."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, {**TASK, "due_at": "2026-03-16T14:59:00.000Z"})
        await patched(admin, item_id, {"due_at": {"from": "2026-03-16T14:59:00.000Z", "to": "2026-03-17T14:59:00.000Z"}})
        day = {"date": "2026-03-20", "tz": "Asia/Seoul"}
        record_id = await patched(admin, item_id, {
            "all_day": {"from": None, "to": True}, "due_at": {"from": "2026-03-16T14:59:00.000Z", "to": day},
        })
        assert set((await row(admin, Entity.CONFLICT_RECORD, record_id))["set"]) == {"all_day", "due_at"}
        page, answer = await resolve_sent(client, record_id, **{"choice.all_day": "submitted"})

        assert "all_day, due_at go together." in page.text and 'name="choice.due_at"' not in page.text
        assert answer.status_code == 303
        task = await row(admin, Entity.ITEM, item_id)
        assert (task["all_day"], task["due_at"]) == (True, day)


async def test_taking_a_value_for_an_item_in_the_trash_restores_it_in_the_same_batch(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        assert await applied(admin, {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id}) == ["applied"]
        record_id = await patched(admin, item_id, {"body": {"from_hash": text_hash("트리"), "to": "균형 트리"}})
        page, answer = await resolve_sent(client, record_id, **{"choice.body": "submitted"})

        assert "The Item is in the trash." in page.text
        assert answer.status_code == 303
        item = await row(admin, Entity.ITEM, item_id)
        assert "deleted_at" not in item and item["body"] == "균형 트리"


async def test_keeping_every_hub_value_for_an_item_in_the_trash_leaves_it_there(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        await applied(admin, {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id})
        record_id = await patched(admin, item_id, {"body": {"from_hash": text_hash("트리"), "to": "균형 트리"}})
        _, answer = await resolve_sent(client, record_id)

        assert answer.status_code == 303
        assert "deleted_at" in await row(admin, Entity.ITEM, item_id)
        assert "resolved" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def test_a_record_whose_target_is_gone_can_only_be_closed(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        tag_id = new_id()
        record_id = await new_tag_record(admin, tag_id)
        page, answer = await resolve_sent(client, record_id)

        assert "Close without them" in page.text and "choice." not in page.text
        assert answer.status_code == 303
        assert "resolved" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def new_tag_record(admin, tag_id):
    """A patch of a Tag the Hub never had: rejected as deleted, its values kept in a record."""
    mutation_id = new_id()
    [result] = await mutations.apply(admin.core.db, [
        {"mutation_id": mutation_id, "op": "patch", "entity": "tag", "id": tag_id, "set": {"name": {"from": "과제", "to": "숙제"}}},
    ], admin.core.hub_device)
    assert result["conflict_record_ids"] == [mutation_id]
    return mutation_id


@pytest.mark.parametrize(("second", "result", "new_record"), [("균형 트리", "applied", False), ("해시 표", "conflict", True)])
async def test_two_pages_of_one_record_resolve_it_once_and_lose_nothing(tmp_path, second, result, new_record):
    """Decisions 2 and 3: the first resolution closes the record; the second's set is a compare-and-set from the value
    its page showed, so the same choice converges and another is kept in a record of its own."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        path, action = f"/conflicts/{record_id}", f"/conflicts/{record_id}/resolve"
        first_page, second_page = await client.get(path), await client.get(path)
        origin = ORIGIN
        first = await client.post(action, data={**drawn(first_page.text, action), "choice.body": "submitted"}, headers=origin)
        form = {**drawn(second_page.text, action), "choice.body": "written", "text.body": second}
        later = await client.post(action, data=form, headers=origin)

        assert first.status_code == later.status_code == 303 if result == "applied" else (first.status_code, later.status_code) == (303, 200)
        record = await row(admin, Entity.CONFLICT_RECORD, record_id)
        assert record["resolved"]["mutation_id"] == drawn(first_page.text, action)["mutation_id"]
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "균형 트리"
        kept = await row(admin, Entity.CONFLICT_RECORD, form["mutation_id"])
        assert (kept is not None and kept["set"]["body"]["to"] == second) is new_record


async def test_a_form_sent_twice_writes_once_and_says_so(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        action = f"/conflicts/{record_id}/resolve"
        page = await client.get(f"/conflicts/{record_id}")
        form, origin = {**drawn(page.text, action), "choice.body": "submitted"}, ORIGIN
        assert (await client.post(action, data=form, headers=origin)).status_code == 303
        await patched(admin, item_id, {"body": {"from_hash": text_hash("균형 트리"), "to": "그래프"}})
        again = await client.post(action, data=form, headers=origin)

        assert again.status_code == 200 and "This form was sent before" in again.text
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "그래프"


@pytest.mark.parametrize("broken", [
    {"mutation_id": "not-a-uuid"}, {"restore_mutation_id": "x"}, {"choice.body": "both"}, {"from_hash.body": None, "from.body": "{"},
    {"to.body": "{"}, {"choice.body": "written", "text.body": None},
])
async def test_a_form_its_page_did_not_draw_is_refused_and_writes_nothing(tmp_path, broken):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        action = f"/conflicts/{record_id}/resolve"
        page = await client.get(f"/conflicts/{record_id}")
        form = {**drawn(page.text, action), "choice.body": "submitted", **broken}
        answer = await client.post(action, data={name: value for name, value in form.items() if value is not None},
                                   headers=ORIGIN)

        assert answer.status_code == 400
        assert "set" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def test_a_record_that_is_not_there_is_not_found(tmp_path):
    async with hub(tmp_path) as (client, _):
        await log_in(client)
        missing = new_id()
        assert (await client.get(f"/conflicts/{missing}")).status_code == 404
        answer = await client.post(f"/conflicts/{missing}/resolve", data={"mutation_id": new_id()}, headers=ORIGIN)
        assert answer.status_code == 404


@pytest.mark.parametrize(("method", "path"), [("GET", "/conflicts"), ("GET", "/conflicts/x"), ("POST", "/conflicts/x/resolve")])
async def test_the_conflict_pages_need_a_session(tmp_path, method, path):
    async with hub(tmp_path) as (client, _):
        assert (await client.request(method, path)).status_code == 401


async def test_a_resolve_from_another_origin_or_without_one_is_refused(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        action = f"/conflicts/{record_id}/resolve"
        form = drawn((await client.get(f"/conflicts/{record_id}")).text, action)
        assert (await client.post(action, data=form)).status_code == 403
        assert (await client.post(action, data=form, headers={"origin": "http://evil.test"})).status_code == 403
        assert "set" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def test_resolving_audits_the_hubs_own_device(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id)
        await resolve_sent(client, record_id)
        audited = await admin.core.db.read(lambda snap: snap.execute(
            "SELECT subject, details_json FROM audit_log WHERE event = 'conflict_resolved'").fetchall())

    assert [(subject, json.loads(details)["conflict_record_id"]) for subject, details in audited] == [(admin.core.hub_device, record_id)]


async def test_writing_anew_the_drawn_text_keeps_a_leading_line_end(tmp_path):
    """The HTML parser drops the one LF right after <textarea>, so the page draws one more for it."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        record_id = await lost_body(admin, item_id, lost_text="\n균형 트리")
        _, answer = await resolve_sent(client, record_id, **{"choice.body": "written"})

        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "\n균형 트리"


async def test_a_scalar_is_only_chosen_and_cannot_be_written_anew(tmp_path):
    """E5: only an x-text column offers a textarea; a form that writes a scalar anew is not one the page drew."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, TASK)
        await patched(admin, item_id, {"title": {"from": "과제 제출", "to": "과제 1 제출"}})
        record_id = await patched(admin, item_id, {"title": {"from": "과제 제출", "to": "과제 2 제출"}})
        action = f"/conflicts/{record_id}/resolve"
        page = await client.get(f"/conflicts/{record_id}")
        form = {**drawn(page.text, action), "choice.title": "written", "text.title": "과제 3 제출"}
        answer = await client.post(action, data=form, headers=ORIGIN)

        assert "<textarea" not in page.text and 'value="written"' not in page.text
        assert answer.status_code == 400
        assert (await row(admin, Entity.ITEM, item_id))["title"] == "과제 1 제출"


async def test_taking_a_body_the_hub_does_not_hold_compares_against_none(tmp_path):
    """The page sends an absent body's from_hash empty, read as null (A3)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin, TASK)
        await patched(admin, item_id, {"body": {"from_hash": None, "to": "가"}})
        await patched(admin, item_id, {"body": {"from_hash": text_hash("가"), "to": None}})
        record_id = await patched(admin, item_id, {"body": {"from_hash": text_hash("가"), "to": "나"}})
        page, answer = await resolve_sent(client, record_id, **{"choice.body": "submitted"})

        assert drawn(page.text, f"/conflicts/{record_id}/resolve")["from_hash.body"] == ""
        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "나"


async def trashed_task_record(admin):
    """An Item in the trash and a record of all_day alone, which the Item cannot take without its dates."""
    item_id = await an_item(admin, {**TASK, "due_at": "2026-03-16T14:59:00.000Z"})
    await applied(admin, {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id})
    return item_id, await patched(admin, item_id, {"all_day": {"from": None, "to": True}})


async def test_values_the_applier_would_refuse_for_an_item_in_the_trash_write_nothing(tmp_path):
    """Restore and resolve are written one by one, so values the schema check refuses are refused before the restore."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id, record_id = await trashed_task_record(admin)
        _, answer = await resolve_sent(client, record_id, **{"choice.all_day": "submitted"})

        assert answer.status_code == 409 and "stays in the trash" in answer.text
        assert "deleted_at" in await row(admin, Entity.ITEM, item_id)
        assert "set" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def test_a_resolve_refused_after_the_restore_says_the_item_left_the_trash_without_the_values(tmp_path, monkeypatch):
    """What the check before the restore cannot see, as a change in between, is stood in for by a check that passes."""
    monkeypatch.setattr(conflicts_admin, "_could_take", lambda *_: True)
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id, record_id = await trashed_task_record(admin)
        _, answer = await resolve_sent(client, record_id, **{"choice.all_day": "submitted"})

        assert answer.status_code == 409 and "taken out of the trash, but the values could not be written" in answer.text
        assert "deleted_at" not in await row(admin, Entity.ITEM, item_id)
        assert "set" in await row(admin, Entity.CONFLICT_RECORD, record_id)


async def test_the_list_shows_the_record_changed_last_first(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        older = await lost_body(admin, await an_item(admin))
        newer = await lost_body(admin, await an_item(admin))
        text = (await client.get("/conflicts")).text

    assert text.index(f"/conflicts/{newer}") < text.index(f"/conflicts/{older}")


@pytest.mark.parametrize(("records", "more"), [(2, False), (3, True)])
async def test_the_list_says_when_it_shows_only_the_records_changed_last(tmp_path, monkeypatch, records, more):
    monkeypatch.setattr(conflicts_admin, "CONFLICT_ROWS", 2)
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        made = [await lost_body(admin, await an_item(admin)) for _ in range(records)]
        text = (await client.get("/conflicts")).text

    assert [record_id for record_id in made if f"/conflicts/{record_id}" in text] == made[-2:]
    assert ("The 2 changed last are shown" in text) is more


async def test_an_item_restored_since_the_page_was_drawn_is_not_restored_again(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        await applied(admin, {"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id})
        record_id = await patched(admin, item_id, {"body": {"from_hash": text_hash("트리"), "to": "균형 트리"}})
        action = f"/conflicts/{record_id}/resolve"
        form = {**drawn((await client.get(f"/conflicts/{record_id}")).text, action), "choice.body": "submitted"}
        await applied(admin, {"mutation_id": new_id(), "op": "restore", "entity": "item", "id": item_id})
        answer = await client.post(action, data=form, headers=ORIGIN)

        assert answer.status_code == 303
        assert (await row(admin, Entity.ITEM, item_id))["body"] == "균형 트리"
        assert await admin.core.db.read(lambda snap: mutations.first_result(snap, form["restore_mutation_id"])) is None


async def test_a_record_of_a_links_cloud_policy_is_named_by_its_url_and_resolves_from_its_page(tmp_path):
    """#187 decision 3: a Capture's cloud_policy lost to another device's waits here like any other value."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "share"}, "links": [], "attachments": [],
                   "url": "http://school.test/<notice>"}
        patch = {"op": "patch", "entity": "capture", "id": capture["id"]}
        record_id = new_id()
        assert await applied(admin, {"mutation_id": new_id(), "op": "capture.commit", "capture": capture},
                             {**patch, "mutation_id": new_id(), "set": {"cloud_policy": {"from": None, "to": "cloud_allowed"}}},
                             {**patch, "mutation_id": record_id, "set": {"cloud_policy": {"from": None, "to": "blocked"}}}) == ["applied", "applied", "conflict"]
        listed = await client.get("/conflicts")
        _, resolved = await resolve_sent(client, record_id, **{"choice.cloud_policy": "submitted"})
        stored = await row(admin, Entity.CAPTURE, capture["id"])
        record = await row(admin, Entity.CONFLICT_RECORD, record_id)

    assert "capture “http://school.test/&lt;notice&gt;”" in listed.text
    assert resolved.status_code == 303 and stored["cloud_policy"] == "blocked" and "resolved" in record
