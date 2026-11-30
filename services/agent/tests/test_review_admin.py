"""The Inbox and Suggestion review in the local UI (#9 PR3), over the admin app as test_admin serves it: every form is
submitted as a browser would, Origin and all, and every write goes through the Mutation applier."""

import json
import re
import unicodedata
import uuid

import pytest
from html.parser import HTMLParser

from test_admin import ORIGIN, browser_origin, hub, log_in, source, submitted

from campuslife_hub import artifacts, inbox, jobs, mutations, purge, review_admin, store, suggestions
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.local_import import import_files
from campuslife_hub.store import Entity, EntityRef

HOMEWORK = "과제"
"""A Korean word, so NFC and NFD differ."""
TASK = {"kind": "task", "title": "Read chapter 3", "fields": {"progress": "inbox"}}
EVENT = {"kind": "event", "title": "Club fair", "starts_at": "2026-03-10T01:00:00.000Z", "fields": {"category": "club"}}
MUTATION_ID = re.compile(r'name="mutation_id" value="([0-9a-f-]{36})"')


def new_id():
    return str(uuid.uuid4())


async def imported(admin, tmp_path, name="handout.pdf", content=b"%PDF synthetic handout"):
    """A Capture the local import took in, and its one Attachment, named as the import form names a file: name need
    not be one the file system allows."""
    done = await import_files(admin.core, [source(tmp_path, f"{new_id()}.bin", content)], names=[name])
    attachment = await admin.core.db.read(
        lambda snap: snap.execute("SELECT data FROM attachments WHERE capture_id = ?", (done.capture_id,)).fetchone()[0])
    return done.capture_id, json.loads(attachment)


async def an_artifact(admin, capture_id, sha, pipeline="suggest-1"):
    content = (await admin.core.blobs.put_bytes(new_id().encode())).sha256
    spec = JobSpec("suggest", f"capture:{capture_id}", (sha,), {})
    job = await admin.core.db.write(lambda tx: jobs.enqueue(tx, spec, Pipeline(pipeline, "local", "m", "1")))
    return (await admin.core.db.write(lambda tx: artifacts.record(tx, job, "suggestions", content)))["id"]


async def proposed(admin, artifact_id, proposal=TASK, evidence=(), action="create_item"):
    return await admin.core.db.write(lambda tx: suggestions.propose(tx, artifact_id, action, proposal, list(evidence)))


async def grounds(admin, tmp_path):
    """An imported PDF and an Artifact made from it to propose from."""
    capture_id, attachment = await imported(admin, tmp_path)
    return capture_id, attachment, await an_artifact(admin, capture_id, attachment["blob_sha256"])


def page_at(sha, page=2):
    return {"v": 1, "kind": "pdf_page", "blob": sha, "page": page}


async def row(admin, entity, identifier):
    return await admin.core.db.read(lambda snap: store.get(snap, EntityRef(entity, identifier)))


async def items(admin):
    return await admin.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM items")])


async def test_every_page_links_to_the_inbox(tmp_path):
    async with hub(tmp_path) as (client, _):
        await log_in(client)
        page = await client.get("/")

    assert '<a href="/inbox">Inbox</a>' in page.text


async def test_the_inbox_shows_open_suggestions_with_their_evidence_and_the_unclassified_captures(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(attachment["blob_sha256"], 2)])
        dismissed = await proposed(admin, artifact_id, {**TASK, "title": "Already dismissed"})
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": dismissed["id"]}],
                              admin.core.hub_device)

        page = await client.get("/inbox")

    assert page.status_code == 200
    assert "Read chapter 3" in page.text and "Already dismissed" not in page.text
    assert "p.2" in page.text and f'href="/attachments/{attachment["id"]}/original"' in page.text
    assert f'href="/suggestions/{suggestion["id"]}"' in page.text
    assert f'id="capture-{capture_id}"' in page.text


async def test_what_a_suggestion_and_a_file_name_carry_is_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        await imported(admin, tmp_path, name="<img src=x onerror=alert(2)>.txt", content=b"other")
        suggestion = await proposed(admin, artifact_id, {**TASK, "title": "<script>alert(1)</script>", "body": '"><b>bold</b>'})

        listed = await client.get("/inbox")
        detail = await client.get(f"/suggestions/{suggestion['id']}")

    for page in (listed, detail):
        assert "<script>alert(1)</script>" not in page.text and "&lt;script&gt;alert(1)&lt;/script&gt;" in page.text
        assert "<img src=x" not in page.text
    assert '"><b>bold</b>' not in detail.text
    assert "&lt;img src=x onerror=alert(2)&gt;.txt" in listed.text


async def test_accepting_from_the_inbox_makes_the_item_and_leads_to_it(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(attachment["blob_sha256"])])

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [suggestion], f"{suggestion['id']}:accept"))
        accepted = await row(admin, Entity.SUGGESTION, suggestion["id"])
        made = await client.get(f"/items/{accepted['created_item_id']}")

    assert answer.status_code == 200 and "applied" in answer.text
    assert accepted["state"] == "accepted"
    assert f'href="/items/{accepted["created_item_id"]}"' in answer.text
    assert "Read chapter 3" in made.text and "p.2" in made.text


async def chosen_form(client, chosen, decide):
    """The Inbox form as a browser sends it: each hidden field as rendered, the boxes ticked for chosen, and the
    button pressed."""
    page = await client.get("/inbox")
    hidden = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text))
    return {**hidden, "chosen": [suggestion["id"] for suggestion in chosen], "decide": decide}


async def test_a_batch_decides_each_chosen_suggestion_on_its_own_and_reports_each(tmp_path):
    """Not atomic: one that cannot be accepted any more does not hold back the others."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        first, second, third = [await proposed(admin, artifact_id, {**TASK, "title": title}) for title in ("One", "Two", "Three")]
        form = await chosen_form(client, [first, second, third], "chosen:accept")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": second["id"]}],
                              admin.core.hub_device)

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=form)
        states = [(await row(admin, Entity.SUGGESTION, each["id"]))["state"] for each in (first, second, third)]

    assert states == ["accepted", "dismissed", "accepted"]
    results = re.findall(r'<tr class="result-(\w+)"><td>([^<]+)</td>', answer.text)
    assert results == [("applied", "One"), ("conflict", "Two"), ("applied", "Three")]


async def test_dismissing_chosen_suggestions_makes_no_item(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        first, second = [await proposed(admin, artifact_id, {**TASK, "title": title}) for title in ("One", "Two")]

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [first, second], "chosen:dismiss"))

        assert [(await row(admin, Entity.SUGGESTION, each["id"]))["state"] for each in (first, second)] == ["dismissed", "dismissed"]
        assert await items(admin) == []
    assert answer.text.count('class="result-applied"') == 2


async def test_a_form_sent_twice_is_a_duplicate_the_second_time(tmp_path):
    """The mutation_id is fixed when the page is drawn, so a second press of the same form changes nothing."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        form = await chosen_form(client, [suggestion], f"{suggestion['id']}:accept")

        await client.post("/inbox/decide", data=form, headers=ORIGIN)
        again = await client.post("/inbox/decide", data=form, headers=ORIGIN)

        assert 'class="result-duplicate"' in again.text
        assert len(await items(admin)) == 1


async def test_edits_on_the_suggestion_page_are_normalized_and_written_with_the_accept(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**TASK, "body": "first line"})
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)
        mutation_id = MUTATION_ID.search(page.text).group(1)

        _, answer = await submitted(client, path, f"{path}/accept", data={
            "mutation_id": mutation_id,
            "edit.title": unicodedata.normalize("NFD", f"{HOMEWORK} 3"),
            "edit.body": "first line\r\nsecond line",
            "edit.fields.progress": "inbox",
        })
        [item] = await items(admin)

    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item['id']}"
    assert item["title"] == unicodedata.normalize("NFC", f"{HOMEWORK} 3")
    assert item["body"] == "first line\nsecond line"


async def test_an_edit_may_fill_in_what_the_suggestion_left_out(tmp_path):
    """#9 decision 3: a column or a field of the kind the model did not propose; a value that is not text is JSON."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT)
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        assert 'name="edit.fields.place_text"' in page.text and 'name="edit.body"' in page.text
        _, answer = await submitted(client, path, f"{path}/accept", data={
            "mutation_id": MUTATION_ID.search(page.text).group(1), "edit.fields.place_text": "Student hall", "edit.all_day": "false",
        })
        [item] = await items(admin)

    assert answer.status_code == 303
    assert item["fields"] == {"category": "club", "place_text": "Student hall"} and item["all_day"] is False


async def test_an_edit_the_item_cannot_take_is_shown_as_the_answer_and_the_suggestion_stays_open(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        _, answer = await submitted(client, path, f"{path}/accept", data={
            "mutation_id": MUTATION_ID.search(page.text).group(1), "edit.fields.progress": "someday",
        })

        assert answer.status_code == 409 and "rejected" in answer.text and "schema" in answer.text
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open"
        assert await items(admin) == []


async def test_a_patch_item_suggestion_is_edited_by_its_to_and_accepted(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        item_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                               "data": {**TASK, "due_at": "2026-03-16T14:59:00.000Z"}}], admin.core.hub_device)
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": {
            "due_at": {"from": "2026-03-16T14:59:00.000Z", "to": "2026-03-23T14:59:00.000Z"}}}, action="patch_item")
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        assert "now 2026-03-16 23:59 +09:00" in page.text and 'name="edit.title"' not in page.text
        _, answer = await sent(client, path, f"{path}/accept", **{"edit.due_at": "2026-03-30T23:59"})

        assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item_id}"
        assert (await row(admin, Entity.ITEM, item_id))["due_at"] == "2026-03-30T14:59:00.000Z"


async def test_a_decided_suggestion_page_says_how_it_was_decided_and_offers_no_form(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)

        page = await client.get(f"/suggestions/{suggestion['id']}")
        missing = await client.get(f"/suggestions/{new_id()}")

    assert "dismissed" in page.text and "<form" not in page.text.split("</nav>", 1)[1]
    assert missing.status_code == 404


async def test_the_item_page_adds_a_new_tag_reuses_one_by_name_and_removes_it(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": TASK}],
                              admin.core.hub_device)
        path = f"/items/{item_id}"

        page = await client.get(path)
        form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text.split('action="' + path + '/tags"', 1)[1]))
        _, added = await submitted(client, path, f"{path}/tags", data={**form, "name": unicodedata.normalize("NFD", HOMEWORK), "color": "#3366cc"})
        [tag] = await admin.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM tags")])
        other_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": other_id, "data": TASK}],
                              admin.core.hub_device)
        other = await client.get(f"/items/{other_id}")
        reused_form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', other.text.split(f'action="/items/{other_id}/tags"', 1)[1]))
        await submitted(client, f"/items/{other_id}", f"/items/{other_id}/tags", data={**reused_form, "name": HOMEWORK, "color": "#000000"})
        tags = await admin.core.db.read(lambda snap: snap.execute("SELECT count(*) FROM tags").fetchone()[0])
        shown = await client.get(path)
        remove = f"{path}/tags/{tag['id']}/remove"
        _, removed = await submitted(client, path, remove, data={"mutation_id": re.search(
            rf'action="{remove}"><input type="hidden" name="mutation_id" value="([0-9a-f-]+)"', shown.text).group(1)})
        relations = await admin.core.db.read(lambda snap: [row[0] for row in snap.execute("SELECT id FROM relations")])

    assert added.status_code == 303 and removed.status_code == 303
    assert tag["name"] == unicodedata.normalize("NFC", HOMEWORK) and tag["color"] == "#3366cc"
    assert tags == 1
    assert HOMEWORK in shown.text
    assert relations == [f"item:{other_id}|tagged|tag:{tag['id']}"]


async def test_an_item_in_the_trash_says_what_it_rests_on_stays_classified(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [{"v": 1, "kind": "document", "blob": (await imported_sha(admin, capture_id))}])
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)
        item_id = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["created_item_id"]
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "delete", "entity": "item", "id": item_id}], admin.core.hub_device)

        page = await client.get(f"/items/{item_id}")
        listed = await client.get("/inbox")

    assert "in the trash" in page.text and "stay out of the Inbox" in page.text
    assert f'id="capture-{capture_id}"' not in listed.text


async def imported_sha(admin, capture_id):
    return await admin.core.db.read(
        lambda snap: snap.execute("SELECT blob_sha256 FROM attachments WHERE capture_id = ?", (capture_id,)).fetchone()[0])


async def test_making_an_item_of_a_capture_takes_it_out_of_the_inbox(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        page = await client.get("/inbox")
        action = f"/captures/{capture_id}/item"
        form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text.split(f'action="{action}"', 1)[1].split("</form>", 1)[0]))

        _, answer = await submitted(client, "/inbox", action, data={**form, "kind": "note", "title": "Handout notes"})
        [item] = await items(admin)
        left = await admin.core.db.read(inbox.compute)

    assert answer.status_code == 303 and answer.headers["location"] == f"/items/{item['id']}"
    assert (item["kind"], item["title"]) == ("note", "Handout notes")
    assert left.captures == []


async def test_a_capture_whose_files_were_purged_comes_back_to_the_inbox_saying_so(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, TASK, [page_at(attachment["blob_sha256"])])
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": suggestion["id"]}],
                              admin.core.hub_device)
        assert f'id="capture-{capture_id}"' not in (await client.get("/inbox")).text

        await purge.purge_blob(admin.core.db, admin.core.blobs, attachment["blob_sha256"], hooks=admin.core.purge_hooks)
        page = await client.get("/inbox")

    assert f'id="capture-{capture_id}"' in page.text and "files were purged" in page.text


@pytest.mark.parametrize(("show", "suggestion_shown", "capture_shown"), [
    ("all", True, True), ("suggestions", True, False), ("captures", False, True), ("nonsense", True, True),
])
async def test_the_inbox_shows_one_part_or_both(tmp_path, show, suggestion_shown, capture_shown):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)

        page = await client.get("/inbox", params={"show": show})

    assert (f'href="/suggestions/{suggestion["id"]}"' in page.text, f'id="capture-{capture_id}"' in page.text) == (suggestion_shown, capture_shown)


@pytest.mark.parametrize(("path", "data"), [
    ("/inbox/decide", {"decide": "x:accept"}), ("/suggestions/{id}/accept", {"mutation_id": "not a uuid"}),
    ("/captures/{id}/item", {"kind": "note", "title": "t"}),
])
async def test_a_form_without_the_ids_its_page_gave_is_refused_with_nothing_written(tmp_path, path, data):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)

        answer = await client.post(path.format(id=suggestion["id"] if "suggestions" in path else capture_id), data=data, headers=ORIGIN)

        assert answer.status_code == 400
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open" and await items(admin) == []


async def test_a_form_posted_from_another_origin_is_refused(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        form = await chosen_form(client, [suggestion], f"{suggestion['id']}:accept")

        answer = await client.post("/inbox/decide", data=form, headers={"origin": "http://evil.invalid"})

        assert answer.status_code == 403
        assert (await row(admin, Entity.SUGGESTION, suggestion["id"]))["state"] == "open"


SHA = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae"


@pytest.mark.parametrize(("locator", "text"), [
    ({"v": 1, "kind": "pdf_page", "blob": SHA, "page": 2}, "p.2"),
    ({"v": 1, "kind": "pdf_page", "blob": SHA, "page": 2, "box": [0.1, 0.2, 0.3, 0.4]}, "p.2, part of the page"),
    ({"v": 1, "kind": "slide", "blob": SHA, "slide": 5, "shape": 3}, "slide 5, shape 3"),
    ({"v": 1, "kind": "doc_path", "blob": SHA, "heading_path": ["2", "Grading"], "block_index": 3}, "§ 2 › Grading ¶4"),
    ({"v": 1, "kind": "doc_path", "blob": SHA, "heading_path": [], "block_index": 0}, "¶1"),
    ({"v": 1, "kind": "sheet_range", "blob": SHA, "sheet": "Week 3", "a1": "B2:C4"}, "Week 3!B2:C4"),
    ({"v": 1, "kind": "sheet_range", "blob": SHA, "a1": "A1"}, "A1"),
    ({"v": 1, "kind": "media_time", "capture": "0f8fad5b-d9cb-469f-a165-70867728950e", "start_ms": 1930000, "end_ms": 1985000},
     "00:32:10–00:33:05"),
    ({"v": 1, "kind": "media_time", "capture": "0f8fad5b-d9cb-469f-a165-70867728950e", "start_ms": 3723000, "end_ms": 3723400}, "01:02:03"),
    ({"v": 1, "kind": "image_region", "blob": SHA, "box": [0, 0, 1, 1]}, "part of the image"),
    ({"v": 1, "kind": "web_snapshot", "blob": SHA, "url": "https://example.invalid/notice", "anchor": "apply"}, "https://example.invalid/notice#apply"),
    ({"v": 1, "kind": "document", "blob": SHA}, "the whole file"),
    ({"v": 2, "kind": "annotation", "blob": SHA}, "a place of kind annotation this Hub cannot show"),
])
def test_a_locator_reads_as_a_place_in_the_original(locator, text):
    """#9 decision 10: evidence is shown as text, with the original to download beside it."""
    assert review_admin.locator_text(locator) == text


@pytest.mark.parametrize(("method", "path"), [
    ("GET", "/inbox"), ("POST", "/inbox/decide"), ("GET", "/suggestions/x"), ("POST", "/suggestions/x/accept"), ("GET", "/items/x"),
    ("POST", "/items/x/tags"), ("POST", "/items/x/tags/y/remove"), ("POST", "/captures/x/item"),
])
async def test_a_review_page_without_a_session_is_refused(tmp_path, method, path):
    async with hub(tmp_path) as (client, _):
        answer = await client.request(method, path, headers=ORIGIN)

    assert answer.status_code == 401


async def test_an_edit_to_text_stays_text_though_it_reads_as_json(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        path = f"/suggestions/{suggestion['id']}"
        page = await client.get(path)

        await submitted(client, path, f"{path}/accept", data={"mutation_id": MUTATION_ID.search(page.text).group(1), "edit.title": "2026"})
        [item] = await items(admin)

    assert item["title"] == "2026"


@pytest.mark.parametrize("kind", ["task", "assignment", "club_meeting"])
async def test_an_item_of_a_capture_takes_only_a_kind_that_needs_no_field(tmp_path, kind):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        page = await client.get("/inbox")
        action = f"/captures/{capture_id}/item"
        form = dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]*)"', page.text.split(f'action="{action}"', 1)[1].split("</form>", 1)[0]))

        _, answer = await submitted(client, "/inbox", action, data={**form, "kind": kind, "title": "Handout"})

        assert answer.status_code == 400 and await items(admin) == []


async def test_a_suggestion_says_which_it_conflicts_with_and_that_the_user_accepted_that_one(tmp_path):
    """#9 decision 9: the Hub does not choose between them; the page shows the pair."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        first = await proposed(admin, artifact_id, {**TASK, "title": "Due Monday"})
        second = await admin.core.db.write(lambda tx: suggestions.propose(
            tx, artifact_id, "create_item", {**TASK, "title": "Due Tuesday"}, [], conflicts_with=[first["id"]]))

        before = await client.get("/inbox")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "suggestion.accept", "suggestion_id": first["id"]}],
                              admin.core.hub_device)
        after = await client.get(f"/suggestions/{second['id']}")

    assert f'Conflicts with <a href="/suggestions/{first["id"]}">Due Monday</a></p>' in before.text
    assert f'Conflicts with <a href="/suggestions/{first["id"]}">Due Monday</a> You accepted it.' in after.text



class DrawnForm(HTMLParser):
    """The controls of the form posting to action, as a browser sends them unchanged (HTML, "constructing the entry
    list"): an input's value with CR and LF taken out, a textarea's text without the one LF that follows its start tag
    and with CRLF line ends, the first option of a select unless one is selected, a box only when it is ticked, and no
    button but the one pressed."""

    def __init__(self, action):
        super().__init__(convert_charrefs=True)
        self.action, self.inside, self.entries, self.textarea, self.select = action, False, {}, None, None

    def handle_starttag(self, tag, attrs):
        named = dict(attrs)
        if tag == "form":
            self.inside = named.get("action") == self.action
        elif not self.inside or "name" not in named:
            return
        elif tag == "input":
            kind = named.get("type", "text")
            if kind in ("checkbox", "radio") and "checked" not in named or kind in ("submit", "button", "reset", "image"):
                return
            value = named.get("value") or ""
            self.entries[named["name"]] = value if kind in ("hidden", "checkbox", "radio") else value.replace("\r", "").replace("\n", "")
        elif tag == "textarea":
            self.textarea = [named["name"], ""]
        elif tag == "select":
            self.select = named["name"]

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag, attrs)

    def handle_data(self, data):
        if self.textarea is not None:
            self.textarea[1] += data

    def handle_endtag(self, tag):
        if tag == "form":
            self.inside = False
        elif tag == "textarea" and self.textarea is not None:
            name, text = self.textarea
            text = text.removeprefix("\n").replace("\r\n", "\n").replace("\r", "\n").replace("\n", "\r\n")
            self.entries[name], self.textarea = text, None
        elif tag == "select":
            self.select = None


def drawn(text, action):
    form = DrawnForm(action)
    form.feed(text)
    assert form.entries, f"no form posts to {action}"
    return form.entries


async def sent(client, page_path, action, **typed):
    """The page at page_path and the answer to its form sent to action as a browser sends it, with what the user
    typed over the drawn values: typed["edit.x"] is a field's new text."""
    page = await client.get(page_path)
    return page, await client.post(action, data={**drawn(page.text, action), **typed}, headers={"origin": browser_origin(page, action)})


async def suggestion_sent(client, suggestion, **typed):
    path = f"/suggestions/{suggestion['id']}"
    return await sent(client, path, f"{path}/accept", **typed)


OPPORTUNITY = {"kind": "opportunity", "title": "Scholarship", "fields": {"eligibility_text": "Undergraduates\nGPA 3.0 or more"}}


@pytest.mark.parametrize("proposal", [
    TASK, EVENT, {**TASK, "body": "first\nsecond", "due_at": "2026-03-16T14:59:30.123Z"}, OPPORTUNITY,
])
async def test_accepting_the_form_as_drawn_writes_what_was_proposed(tmp_path, proposal):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, proposal)

        _, answer = await suggestion_sent(client, suggestion)
        [item] = await items(admin)

    assert answer.status_code == 303
    assert {key: item[key] for key in proposal} == proposal


async def test_text_of_several_lines_is_drawn_in_a_textarea_that_keeps_its_first_line(tmp_path):
    """An input's value loses its line ends in the browser, and the parser drops the LF right after <textarea>."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**OPPORTUNITY, "fields": {"eligibility_text": "\nAfter a blank line"}})

        page = await client.get(f"/suggestions/{suggestion['id']}")
        await suggestion_sent(client, suggestion)
        [item] = await items(admin)

    assert '<textarea name="edit.fields.eligibility_text"' in page.text
    assert item["fields"]["eligibility_text"] == "\nAfter a blank line"


@pytest.mark.parametrize(("proposal", "action", "emptied", "kept"), [
    ({**TASK, "body": "Pages 10-20"}, "create_item", "edit.body", ("body", "Pages 10-20")),
    ({**TASK, "due_at": "2026-03-16T14:59:00.000Z"}, "create_item", "edit.due_at", ("due_at", "2026-03-16T14:59:00.000Z")),
    (None, "patch_item", "edit.due_at", ("due_at", "2026-03-23T14:59:00.000Z")),
])
async def test_an_emptied_field_keeps_what_was_proposed(tmp_path, proposal, action, emptied, kept):
    """Orchestrator decision 2026-11-30: clearing a column is #10's Item editing, not an accept."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        if action == "patch_item":
            item_id = new_id()
            await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                                   "data": {**TASK, "due_at": "2026-03-16T14:59:00.000Z"}}], admin.core.hub_device)
            proposal = {"entity": "item", "id": item_id, "set": {"due_at": {"from": "2026-03-16T14:59:00.000Z", "to": "2026-03-23T14:59:00.000Z"}}}
        suggestion = await proposed(admin, artifact_id, proposal, action=action)

        _, answer = await suggestion_sent(client, suggestion, **{emptied: ""})
        [item] = await items(admin)

    assert answer.status_code == 303
    assert item[kept[0]] == kept[1]


async def test_a_time_is_shown_and_read_in_asia_seoul(tmp_path):
    """D11: an instant is kept in UTC and shown in Asia/Seoul; a field left as drawn keeps the instant to the millisecond."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        kept = await proposed(admin, artifact_id, {**TASK, "title": "Kept", "due_at": "2027-03-16T14:59:30.123Z"})
        typed = await proposed(admin, artifact_id, {**TASK, "title": "Typed", "due_at": "2027-03-10T05:00:00.000Z"})

        page = await client.get(f"/suggestions/{kept['id']}")
        await suggestion_sent(client, kept)
        await suggestion_sent(client, typed, **{"edit.due_at": "2027-03-16T23:59"})
        made = {item["title"]: item for item in await items(admin)}
        shown = await client.get(f"/items/{made['Kept']['id']}")

    assert '<input type="datetime-local" name="edit.due_at" value="2027-03-16T23:59">' in page.text and "+09:00" in page.text
    assert made["Kept"]["due_at"] == "2027-03-16T14:59:30.123Z"
    assert made["Typed"]["due_at"] == "2027-03-16T14:59:00.000Z"
    assert "<dt>due_at</dt><dd>2027-03-16 23:59 +09:00</dd>" in shown.text


@pytest.mark.parametrize(("typed", "written"), [
    ({"edit.title": "123"}, ("title", "123")),
    ({"edit.title": "null"}, ("title", "null")),
    ({"edit.fields.place_text": "301"}, ("fields", {"category": "club", "place_text": "301"})),
    ({"edit.fields.place_text": "true"}, ("fields", {"category": "club", "place_text": "true"})),
    ({"edit.body": "42"}, ("body", "42")),
    ({"edit.all_day": "false"}, ("all_day", False)),
])
async def test_a_field_the_contract_types_as_text_takes_what_is_typed_and_another_reads_json(tmp_path, typed, written):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT)

        _, answer = await suggestion_sent(client, suggestion, **typed)
        [item] = await items(admin)

    assert answer.status_code == 303 and item[written[0]] == written[1]


async def test_a_field_not_of_text_that_reads_as_no_json_is_sent_as_text_and_refused(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, EVENT)

        _, answer = await suggestion_sent(client, suggestion, **{"edit.all_day": "{bad"})

        assert answer.status_code == 409 and "schema" in answer.text and await items(admin) == []


async def test_a_patch_shows_each_key_as_the_item_has_it_now(tmp_path):
    """A text column's change carries a hash, not the old text, so the page reads the Item."""
    from campuslife_contracts import text_hash
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        item_id = new_id()
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id,
                                               "data": {**TASK, "body": "the <b>original</b> body"}}], admin.core.hub_device)
        suggestion = await proposed(admin, artifact_id, {"entity": "item", "id": item_id, "set": {
            "body": {"from_hash": text_hash("the <b>original</b> body"), "to": "new body"}}}, action="patch_item")

        page = await client.get(f"/suggestions/{suggestion['id']}")

    assert "now the &lt;b&gt;original&lt;/b&gt; body" in page.text


async def tag_form(client, item_id):
    page = await client.get(f"/items/{item_id}")
    return drawn(page.text, f"/items/{item_id}/tags")


async def an_item(admin, data=TASK):
    item_id = new_id()
    await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": data}],
                          admin.core.hub_device)
    return item_id


async def counts(admin):
    def counted(snap):
        tables = [name for (name,) in snap.execute("SELECT name FROM sqlite_master WHERE type = 'table'")]
        return {table: snap.execute(f'SELECT count(*) FROM "{table}"').fetchone()[0] for table in tables}
    return await admin.core.db.read(counted)


async def test_a_form_sent_again_with_other_values_says_it_was_sent_and_changes_nothing(tmp_path):
    """The back button gives the page with the ids it drew; what the second send says is not written."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        item_id = await an_item(admin)
        tags = await tag_form(client, item_id)
        capture = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        accept = drawn((await client.get(f"/suggestions/{suggestion['id']}")).text, f"/suggestions/{suggestion['id']}/accept")

        answers = []
        for action, form, first, second in [
            (f"/items/{item_id}/tags", tags, {"name": "alpha", "color": "#000000"}, {"name": "beta", "color": "#000000"}),
            (f"/captures/{capture_id}/item", capture, {"kind": "note", "title": "first"}, {"kind": "event", "title": "second"}),
            (f"/suggestions/{suggestion['id']}/accept", accept, {}, {"edit.title": "Other title"}),
        ]:
            await client.post(action, data={**form, **first}, headers=ORIGIN)
            answers.append(await client.post(action, data={**form, **second}, headers=ORIGIN))
        names = await admin.core.db.read(lambda snap: [json.loads(data)["name"] for (data,) in snap.execute("SELECT data FROM tags")])
        titles = sorted(item["title"] for item in await items(admin))
        created = (await row(admin, Entity.SUGGESTION, suggestion["id"]))["created_item_id"]

    assert [answer.status_code for answer in answers] == [200, 200, 200]
    assert all("sent before" in answer.text for answer in answers)
    assert f'href="/items/{created}"' in answers[2].text
    assert names == ["alpha"] and titles == ["Read chapter 3", "Read chapter 3", "first"]


@pytest.mark.parametrize(("item_part", "tag_part", "status"), [
    ("nope", "{tag}", 400), ("{item}", "nope", 400), ("{item}", "{other}", 404),
])
async def test_removing_a_tag_the_item_does_not_have_is_refused_with_nothing_written(tmp_path, item_part, tag_part, status):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        await sent(client, f"/items/{item_id}", f"/items/{item_id}/tags", name="exam", color="#000000")
        [tag_id] = await admin.core.db.read(lambda snap: [identifier for (identifier,) in snap.execute("SELECT id FROM tags")])
        before = await counts(admin)

        path = f"/items/{item_part}/tags/{tag_part}/remove".format(item=item_id, tag=tag_id, other=new_id())
        answer = await client.post(path, data={"mutation_id": new_id()}, headers=ORIGIN)
        bad_id = await client.post(f"/items/{item_id}/tags/{tag_id}/remove", data={"mutation_id": "x"}, headers=ORIGIN)

        assert (answer.status_code, bad_id.status_code) == (status, 400)
        assert await counts(admin) == before


async def test_a_tag_form_needs_its_ids_a_name_and_a_color(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)
        form = await tag_form(client, item_id)
        before = await counts(admin)

        answers = [await client.post(f"/items/{item_id}/tags", data=data, headers=ORIGIN) for data in (
            {**form, "tag_id": "x", "name": "exam", "color": "#000000"},
            {**form, "name": "exam", "color": "red"},
            {**form, "name": "   ", "color": "#000000"},
        )]

        assert [answer.status_code for answer in answers] == [400, 400, 400]
        assert await counts(admin) == before


async def test_a_tag_name_is_stripped_kept_nfc_and_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        item_id = await an_item(admin)

        await sent(client, f"/items/{item_id}", f"/items/{item_id}/tags", name="  <b>exam</b>  ", color="#000000")
        [tag] = await admin.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM tags")])
        page = await client.get(f"/items/{item_id}")

    assert tag["name"] == "<b>exam</b>"
    assert "&lt;b&gt;exam&lt;/b&gt;" in page.text and "<b>exam</b>" not in page.text


async def test_an_item_of_a_capture_takes_a_stripped_nfc_title(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)

        await sent(client, "/inbox", f"/captures/{capture_id}/item", kind="note", title=f"  {unicodedata.normalize('NFD', HOMEWORK)}  ")
        [item] = await items(admin)

    assert item["title"] == HOMEWORK


async def test_an_item_of_a_capture_the_hub_does_not_have_is_not_found(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        form = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        before = await counts(admin)

        answer = await client.post(f"/captures/{new_id()}/item", data={**form, "kind": "note", "title": "t"}, headers=ORIGIN)

        assert answer.status_code == 404 and await counts(admin) == before


async def test_a_batch_the_applier_refuses_shows_each_answer(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, _ = await imported(admin, tmp_path)
        form = drawn((await client.get("/inbox")).text, f"/captures/{capture_id}/item")
        await mutations.apply(admin.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": form["item_id"],
                                               "data": {**TASK, "title": "Taken"}}], admin.core.hub_device)

        answer = await client.post(f"/captures/{capture_id}/item", data={**form, "kind": "note", "title": "Mine"}, headers=ORIGIN)

        assert answer.status_code == 409 and "Not done" in answer.text
        assert [item["title"] for item in await items(admin)] == ["Taken"]


MARKUP = "<i>x</i>"
SHEET = "<img src=x onerror=1>"
"""Markup a sheet name may carry: it may not hold a slash."""


async def test_what_a_capture_an_item_a_locator_and_a_conflicting_pair_carry_is_escaped(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        capture_id, attachment, artifact_id = await grounds(admin, tmp_path)
        capture = await row(admin, Entity.CAPTURE, capture_id)
        await admin.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.CAPTURE, capture_id),
                                                         {**capture, "url": f"https://example.invalid/{MARKUP}", "user_note": MARKUP}))
        sha = attachment["blob_sha256"]
        first = await proposed(admin, artifact_id, {**TASK, "title": f"first {MARKUP}"}, [
            {"v": 1, "kind": "doc_path", "blob": sha, "heading_path": [MARKUP], "block_index": 0},
            {"v": 1, "kind": "sheet_range", "blob": sha, "sheet": SHEET, "a1": "A1"},
        ])
        await admin.core.db.write(lambda tx: suggestions.propose(
            tx, artifact_id, "create_item", {**TASK, "title": "second"}, [], conflicts_with=[first["id"]]))
        item_id = await an_item(admin, {**EVENT, "body": MARKUP, "fields": {"category": "club", "place_text": MARKUP}})

        pages = [await client.get("/inbox"), await client.get(f"/items/{item_id}")]
        _, decided = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [first], "chosen:accept"))
        pages.append(decided)

    for page in pages:
        assert MARKUP not in page.text and SHEET not in page.text
    assert pages[0].text.count("&lt;i&gt;x&lt;/i&gt;") == 5 and "&lt;img src=x onerror=1&gt;!A1" in pages[0].text
    assert pages[1].text.count("&lt;i&gt;x&lt;/i&gt;") == 2
    assert "first &lt;i&gt;x&lt;/i&gt;" in decided.text


async def test_the_inbox_draws_two_hundred_of_each_part_and_says_how_many_more(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        await admin.core.db.write(lambda tx: [suggestions.propose(tx, artifact_id, "create_item", {**TASK, "title": f"Task {n}"}, [])
                                              for n in range(review_admin.INBOX_ROWS + 1)])

        page = await client.get("/inbox", params={"show": "suggestions"})

    assert page.text.count('name="chosen"') == review_admin.INBOX_ROWS
    assert "1 more" in page.text


async def test_a_suggestion_of_an_action_this_hub_does_not_know_can_only_be_dismissed(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id)
        newer = {**suggestion, "action": "split_item"}
        await admin.core.db.write(lambda tx: store.write(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]), newer))

        page = await client.get("/inbox")

    assert f'value="{suggestion["id"]}:dismiss"' in page.text and f'value="{suggestion["id"]}:accept"' not in page.text
    assert "this Hub can only dismiss it" in page.text


@pytest.mark.parametrize(("kind", "key", "text"), [
    ("event", "title", True), ("event", "body", True), ("event", "all_day", False), ("event", "due_at", False),
    ("event", "fields.place_text", True), ("event", "fields.url", True), ("event", "fields.category", True),
    ("event", "fields.organization_id", True), ("course", "fields.credits", False), ("course", "fields.schedule_slots", False),
    ("task", "fields.progress", True), ("task", "fields.reminders", False), ("event", "place_text", False), (None, "fields.url", False),
])
def test_a_key_is_text_as_the_contract_types_it_through_its_references(kind, key, text):
    assert review_admin.text_keys(kind)(key) is text


async def test_an_all_day_date_is_edited_as_its_json_not_as_a_time(tmp_path):
    """E13: with all_day the date columns are local_dates, which a datetime-local field cannot hold."""
    due = {"date": "2027-03-16", "tz": "Asia/Seoul"}
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        _, _, artifact_id = await grounds(admin, tmp_path)
        suggestion = await proposed(admin, artifact_id, {**TASK, "all_day": True, "due_at": due})

        page = await client.get(f"/suggestions/{suggestion['id']}")
        await suggestion_sent(client, suggestion)
        [item] = await items(admin)

    assert '<input name="edit.due_at" value="{&quot;date&quot;: &quot;2027-03-16&quot;, &quot;tz&quot;: &quot;Asia/Seoul&quot;}">' in page.text
    assert item["due_at"] == due
