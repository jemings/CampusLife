"""A course's default cloud_policy on the Hub Item form (#8 decision 32(b), D8): made cloud_allowed only with the box
이 과목은 녹음 처리 허용을 확인함 ticked, which the Hub records once in course_default_policy_saves; made stricter, the
answer says the files already kept are not changed and points to the Captures page. Synthetic courses."""

import uuid

import pytest
from test_admin import ORIGIN, hub, log_in
from test_item_form import edited, made
from test_review_admin import COURSE, TASK, an_item, drawn, grounds, items, proposed, row

from campuslife_hub import mutations
from campuslife_hub.store import Entity

CONFIRM = "이 과목은 녹음 처리 허용을 확인함"
NOT_APPLIED = "기존 자료에는 적용되지 않습니다(D8). Captures에서 막으세요"
ANOTHER_DEVICE = "set by another device, or before the Hub asked"
SENT_AGAIN = "이 화면은 이미 저장되었습니다. 아래는 그 저장의 결과이고, 이번에 보낸 값은 적용되지 않았습니다. 다른 값을 저장하려면 편집 화면을 새로 여세요"
CONFLICTS_PAGE = '<a href="/conflicts">Conflicts page</a>'
POLICY = "edit.fields.default_cloud_policy"


def a_course(policy):
    return {**COURSE, "fields": {"default_cloud_policy": policy}}


def told(answer):
    """What the Item page says before its own content: the save's lines (its forms draw fresh ids each time)."""
    return answer.text.split("</nav>", 1)[1].split("<form", 1)[0]


async def saves(admin):
    return await admin.core.db.read(lambda snap: snap.execute(
        "SELECT mutation_id, course_id, from_policy, to_policy, confirmed FROM course_default_policy_saves ORDER BY at, mutation_id").fetchall())


async def policy_of(admin, course_id):
    return (await row(admin, Entity.ITEM, course_id))["fields"].get("default_cloud_policy")


async def test_a_course_default_made_cloud_allowed_is_saved_only_with_the_box_ticked_and_recorded_once(tmp_path):
    """Decision 32(b): the Hub refuses cloud_allowed sent without the box, whatever the form; ticked, the confirmation is
    recorded once, however often the form is sent."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("local_only"))
        page = await client.get(f"/items/{course}/edit")
        form = {**drawn(page.text, f"/items/{course}/edit"), POLICY: "cloud_allowed"}
        refused = await client.post(f"/items/{course}/edit", data=form, headers=ORIGIN)
        kept, none_recorded = await policy_of(admin, course), await saves(admin)
        confirmed = await client.post(f"/items/{course}/edit", data={**form, "confirm_cloud": "yes"}, headers=ORIGIN)
        again = await client.post(f"/items/{course}/edit", data={**form, "confirm_cloud": "yes"}, headers=ORIGIN)
        shown = await client.get(confirmed.headers["location"])
        recorded, now = await saves(admin), await policy_of(admin, course)

    assert 'name="confirm_cloud"' in page.text and CONFIRM in page.text
    assert refused.status_code == 400 and kept == "local_only" and none_recorded == []
    assert confirmed.status_code == 303 and again.status_code == 303
    assert again.headers["location"] == confirmed.headers["location"] + "&again=1"
    assert now == "cloud_allowed"
    assert recorded == [(form["mutation_id"], course, "local_only", "cloud_allowed", 1)]
    assert CONFIRM in shown.text


async def test_a_new_course_made_cloud_allowed_needs_the_box_too(tmp_path):
    """Decision 32(b): a course made with cloud_allowed, typed or from a Suggestion, is the same choice."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, refused = await made(client, "course", **{"edit.title": "Synthetic course", POLICY: "cloud_allowed"})
        none_made = [item for item in await items(admin) if item["kind"] == "course"]
        _, confirmed = await made(client, "course", **{"edit.title": "Synthetic course", POLICY: "cloud_allowed", "confirm_cloud": "yes"})
        [course] = [item for item in await items(admin) if item["kind"] == "course"]
        recorded = await saves(admin)

    assert refused.status_code == 400 and none_made == []
    assert confirmed.status_code == 303 and course["fields"]["default_cloud_policy"] == "cloud_allowed"
    assert [(course_id, old, new, sure) for _, course_id, old, new, sure in recorded] == [(course["id"], None, "cloud_allowed", 1)]


async def test_a_course_default_made_stricter_says_the_files_kept_are_not_changed(tmp_path):
    """Decision 32(b): the answer, rebuilt from the save's record, says the default does not reach the files already
    kept and points to the Captures page; reloaded or sent again, it says the same."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        page, saved = await edited(client, course, **{POLICY: "local_only"})
        shown = await client.get(saved.headers["location"])
        reloaded = await client.get(saved.headers["location"])
        again = await client.post(f"/items/{course}/edit", data={**drawn(page.text, f"/items/{course}/edit"), POLICY: "local_only"}, headers=ORIGIN)
        now = await policy_of(admin, course)

    assert saved.status_code == 303 and now == "local_only"
    assert NOT_APPLIED in told(shown) and '<a href="/">Captures</a>' in told(shown)
    assert told(reloaded) == told(shown) and SENT_AGAIN not in told(shown)
    assert again.status_code == 303 and again.headers["location"] == saved.headers["location"] + "&again=1"


async def test_a_course_default_loosened_short_of_cloud_allowed_needs_no_box_and_says_nothing_of_captures(tmp_path):
    """Decision 32(b): blocked to local_only is no cloud permission and no tightening."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("blocked"))
        _, saved = await edited(client, course, **{POLICY: "local_only"})
        shown = await client.get(saved.headers["location"])
        now = await policy_of(admin, course)

    assert saved.status_code == 303 and now == "local_only"
    assert NOT_APPLIED not in shown.text


async def test_another_field_of_a_cloud_allowed_course_is_edited_without_the_box(tmp_path):
    """Decision 32(b): the box is asked when the default becomes cloud_allowed, not while it stays so."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        _, saved = await edited(client, course, **{"edit.title": "Renamed course"})
        title, recorded = (await row(admin, Entity.ITEM, course))["title"], await saves(admin)

    assert saved.status_code == 303 and title == "Renamed course" and recorded == []


async def course_saves(admin):
    return [(course_id, old, new, sure) for _, course_id, old, new, sure in await saves(admin)]


async def test_the_same_edit_page_sent_again_with_another_choice_says_the_first_save_stands(tmp_path):
    """Fix 1 item 4: the edit page keeps one id (#10); sent again, the answer is the first save's, and says this send
    was not applied."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        page, saved = await edited(client, course, **{POLICY: "local_only"})
        form = drawn(page.text, f"/items/{course}/edit")
        again = await client.post(f"/items/{course}/edit", data={**form, POLICY: "blocked"}, headers=ORIGIN)
        shown = await client.get(again.headers["location"])
        first = await client.get(saved.headers["location"])
        now = await policy_of(admin, course)

    assert now == "local_only"
    assert again.status_code == 303 and SENT_AGAIN in told(shown) and "local_only" in told(shown)
    assert SENT_AGAIN not in told(first)


async def test_a_course_default_save_that_lost_its_compare_and_set_points_to_the_conflicts_page(tmp_path):
    """Fix 1 item 7 (m10): the default changed since the page was drawn; the save is kept as a conflict."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("local_only"))
        page = await client.get(f"/items/{course}/edit")
        await mutations.apply(admin.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "item", "id": course,
                                               "set": {"fields.default_cloud_policy": {"from": "local_only", "to": "blocked"}}}], admin.core.hub_device)
        saved = await client.post(f"/items/{course}/edit", headers=ORIGIN,
                                  data={**drawn(page.text, f"/items/{course}/edit"), POLICY: "cloud_allowed", "confirm_cloud": "yes"})
        shown = await client.get(saved.headers["location"])
        now = await policy_of(admin, course)

    assert now == "blocked"
    assert CONFLICTS_PAGE in told(shown) and "Saved:" not in told(shown)


async def accept_page(client, suggestion):
    path = f"/suggestions/{suggestion['id']}"
    page = await client.get(path)
    return page, drawn(page.text, f"{path}/accept")


async def test_a_suggested_course_made_cloud_allowed_needs_the_box(tmp_path):
    """Fix 1 item 1: accepting a Suggestion that makes a course cloud_allowed is the same choice as typing it."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, a_course("cloud_allowed"))
        page, form = await accept_page(client, suggestion)
        refused = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data=form)
        none_made = [item for item in await items(admin) if item["kind"] == "course"]
        accepted = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data={**form, "confirm_cloud": "yes"})
        [course] = [item for item in await items(admin) if item["kind"] == "course"]
        shown = await client.get(f"/items/{course['id']}")
        recorded = await course_saves(admin)

    assert 'name="confirm_cloud"' in page.text
    assert refused.status_code == 400 and none_made == []
    assert accepted.status_code == 303 and course["fields"]["default_cloud_policy"] == "cloud_allowed"
    assert recorded == [(course["id"], None, "cloud_allowed", 1)]
    assert CONFIRM in shown.text and ANOTHER_DEVICE not in shown.text


async def test_a_suggested_patch_making_a_course_cloud_allowed_needs_the_box(tmp_path):
    """Fix 1 item 1: the same for a patch_item Suggestion."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        course = await an_item(admin, a_course("local_only"))
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": course, "set": {
            "fields.default_cloud_policy": {"from": "local_only", "to": "cloud_allowed"}}}, action="patch_item")
        page, form = await accept_page(client, suggestion)
        refused = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data=form)
        kept = await policy_of(admin, course)
        accepted = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data={**form, "confirm_cloud": "yes"})
        shown = await client.get(f"/items/{course}")
        now, recorded = await policy_of(admin, course), await course_saves(admin)

    assert 'name="confirm_cloud"' in page.text
    assert refused.status_code == 400 and kept == "local_only"
    assert accepted.status_code == 303 and now == "cloud_allowed"
    assert recorded == [(course, "local_only", "cloud_allowed", 1)]
    assert CONFIRM in shown.text and ANOTHER_DEVICE not in shown.text


async def test_a_bulk_accept_leaves_a_suggestion_making_a_course_cloud_allowed_to_its_page(tmp_path):
    """Fix 1 item 1: the Inbox's accept of several does not take the box for any; the others are decided."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        cloud = await proposed(admin, artifact_id, a_course("cloud_allowed"))
        task = await proposed(admin, artifact_id, TASK)
        decided = await client.post("/inbox/decide", headers=ORIGIN, data={
            "decide": "chosen:accept", "chosen": [cloud["id"], task["id"]],
            f"mutation_id.{cloud['id']}.accept": str(uuid.uuid4()), f"mutation_id.{task['id']}.accept": str(uuid.uuid4())})
        kinds = sorted(item["kind"] for item in await items(admin))
        recorded = await saves(admin)

    assert decided.status_code == 200
    assert kinds == ["task"] and recorded == []
    assert f'href="/suggestions/{cloud["id"]}"' in decided.text and CONFIRM in decided.text


async def test_taking_a_conflicts_cloud_allowed_course_default_needs_the_box(tmp_path):
    """Fix 1 item 1: a ConflictRecord's submitted cloud_allowed, taken on the Conflicts page, is the same choice."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("local_only"))
        await mutations.apply(admin.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "item", "id": course,
                                               "set": {"fields.default_cloud_policy": {"from": "blocked", "to": "cloud_allowed"}}}], admin.core.hub_device)
        [(record,)] = await admin.core.db.read(lambda snap: snap.execute("SELECT id FROM conflict_records").fetchall())
        page = await client.get(f"/conflicts/{record}")
        form = {**drawn(page.text, f"/conflicts/{record}/resolve"), f"choice.{POLICY.removeprefix('edit.')}": "submitted"}
        refused = await client.post(f"/conflicts/{record}/resolve", headers=ORIGIN, data=form)
        kept = await policy_of(admin, course)
        taken = await client.post(f"/conflicts/{record}/resolve", headers=ORIGIN, data={**form, "confirm_cloud": "yes"})
        shown = await client.get(f"/items/{course}")
        now, recorded = await policy_of(admin, course), await course_saves(admin)

    assert 'name="confirm_cloud"' in page.text
    assert refused.status_code == 400 and kept == "local_only"
    assert taken.status_code in (200, 303) and now == "cloud_allowed"
    assert recorded == [(course, "local_only", "cloud_allowed", 1)]
    assert CONFIRM in shown.text and ANOTHER_DEVICE not in shown.text


@pytest.mark.parametrize("way", ["create", "patch"])
async def test_an_accept_form_that_can_set_a_course_default_draws_the_box_whatever_it_proposes(tmp_path, way):
    """Fix 2 item 1: the accept form draws the default's control, so the user may pick cloud_allowed there whatever the
    Suggestion proposes; without the box on the page that choice is a dead end (400, and Back draws the same page)."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        if way == "create":
            suggestion = await proposed(admin, artifact_id, a_course("local_only"))
        else:
            course = await an_item(admin, a_course("blocked"))
            suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": course, "set": {
                "fields.default_cloud_policy": {"from": "blocked", "to": "local_only"}}}, action="patch_item")
        page, form = await accept_page(client, suggestion)
        accepted = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN,
                                     data={**form, POLICY: "cloud_allowed", "confirm_cloud": "yes"})
        [made_course] = [item for item in await items(admin) if item["kind"] == "course"]
        recorded = await course_saves(admin)

    assert POLICY in form and 'name="confirm_cloud"' in page.text
    assert accepted.status_code == 303 and made_course["fields"]["default_cloud_policy"] == "cloud_allowed"
    assert recorded == [(made_course["id"], None if way == "create" else "blocked", "cloud_allowed", 1)]


async def test_an_accept_edited_to_cloud_allowed_without_the_box_writes_nothing(tmp_path):
    """Fix 2 item 2: the accept is judged by the values the form sent, not by what the Suggestion proposes."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, a_course("local_only"))
        _, form = await accept_page(client, suggestion)
        answer = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data={**form, POLICY: "cloud_allowed"})
        courses = [item for item in await items(admin) if item["kind"] == "course"]
        recorded = await saves(admin)

    assert answer.status_code == 400 and courses == [] and recorded == []


async def test_a_ticked_box_with_a_default_short_of_cloud_allowed_is_no_confirmation(tmp_path):
    """Fix 2 item 1: the box drawn on every such accept form confirms only a cloud_allowed default."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, a_course("blocked"))
        _, form = await accept_page(client, suggestion)
        accepted = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data={**form, "confirm_cloud": "yes"})
        recorded = await course_saves(admin)

    assert accepted.status_code == 303
    assert [(old, new, sure) for _, old, new, sure in recorded] == [(None, "blocked", 0)]


async def test_a_suggestion_that_makes_a_course_default_stricter_says_the_files_kept_are_not_changed(tmp_path):
    """Fix 2 item 4: decision 32(b)'s warning follows a stricter default whichever Hub page saved it."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        course = await an_item(admin, a_course("cloud_allowed"))
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": course, "set": {
            "fields.default_cloud_policy": {"from": "cloud_allowed", "to": "local_only"}}}, action="patch_item")
        _, form = await accept_page(client, suggestion)
        accepted = await client.post(f"/suggestions/{suggestion['id']}/accept", headers=ORIGIN, data=form)
        shown = await client.get(accepted.headers["location"])
        now, recorded = await policy_of(admin, course), await course_saves(admin)

    assert now == "local_only" and recorded == [(course, "cloud_allowed", "local_only", 0)]
    assert accepted.status_code == 303 and NOT_APPLIED in told(shown)


async def test_a_conflict_taken_that_makes_a_course_default_stricter_says_the_files_kept_are_not_changed(tmp_path):
    """Fix 2 item 4: the same for a conflict taken on the Conflicts page."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        await mutations.apply(admin.core.db, [{"mutation_id": str(uuid.uuid4()), "op": "patch", "entity": "item", "id": course,
                                               "set": {"fields.default_cloud_policy": {"from": "local_only", "to": "blocked"}}}], admin.core.hub_device)
        [(record,)] = await admin.core.db.read(lambda snap: snap.execute("SELECT id FROM conflict_records").fetchall())
        page = await client.get(f"/conflicts/{record}")
        form = {**drawn(page.text, f"/conflicts/{record}/resolve"), f"choice.{POLICY.removeprefix('edit.')}": "submitted"}
        taken = await client.post(f"/conflicts/{record}/resolve", headers=ORIGIN, data=form)
        shown = taken if taken.status_code == 200 else await client.get(taken.headers["location"])
        now, recorded = await policy_of(admin, course), await course_saves(admin)

    assert now == "blocked" and recorded == [(course, "cloud_allowed", "blocked", 0)]
    assert NOT_APPLIED in told(shown)


async def test_a_bulk_dismiss_of_a_suggestion_making_a_course_cloud_allowed_is_applied(tmp_path):
    """Fix 2 item 6: only an accept of such a Suggestion needs its page; dismissing it needs no box."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        cloud = await proposed(admin, artifact_id, a_course("cloud_allowed"))
        decided = await client.post("/inbox/decide", headers=ORIGIN, data={
            "decide": "chosen:dismiss", "chosen": [cloud["id"]], f"mutation_id.{cloud['id']}.dismiss": str(uuid.uuid4())})
        state = (await row(admin, Entity.SUGGESTION, cloud["id"]))["state"]

    assert decided.status_code in (200, 303) and state == "dismissed"


async def test_a_save_shown_on_another_courses_page_says_nothing_of_it(tmp_path):
    """Fix 2 item 6: ?saved= names one course's save; another course's page shows neither it nor sent-again."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("cloud_allowed"))
        other = await an_item(admin, a_course("local_only"))
        _, saved = await edited(client, course, **{POLICY: "local_only"})
        query = saved.headers["location"].split("?", 1)[1]
        own = await client.get(f"/items/{course}?{query}&again=1")
        elsewhere = await client.get(f"/items/{other}?{query}&again=1")

    assert "Saved:" in told(own) and SENT_AGAIN in told(own)
    assert "Saved:" not in told(elsewhere) and SENT_AGAIN not in told(elsewhere) and NOT_APPLIED not in told(elsewhere)


async def test_the_box_says_the_names_and_the_links_of_the_course_go_too(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        course = await an_item(admin, a_course("local_only"))
        page = await client.get(f"/items/{course}/edit")
    said = page.text.partition('name="confirm_cloud"')[2].partition("</small>")[0]
    assert "names of the course and of its lectures" in said and "links of the course without a cloud_policy of their own" in said
