"""What the local UI says of a carry_ink, and accepting one there (#17 decision 17)."""

import re

from handwriting_bench import Bench, add_device, adopt, new_id
from test_admin import ORIGIN, hub, log_in, submitted
from test_carry_ink import Editions, copy_of, suggestions_made_by_hand
from test_layer_purge import purged
from test_review_admin import MUTATION_ID, chosen_form, imported

from campuslife_hub import store
from campuslife_hub.store import Entity, EntityRef

__all__ = ["suggestions_made_by_hand"]

LEFT = "옛 판의 필기는 그대로 남습니다."
SHIFTED = "쪽 안에서 내용이 밀린 것은 알아차리지 못하므로"
THERE = "이미 필기가 있습니다"


async def desk(admin, tmp_path, old="week3.pdf", new="week3 (1).pdf"):
    held = [(await imported(admin, tmp_path, name, b"%PDF synthetic " + name.encode() + tag))[1] for name, tag in ((old, b"1"), (new, b"2"))]
    pads = [await add_device(admin.core.db) for _ in range(2)]
    return Editions(Bench(admin.core.db, admin.core.blobs), *(each["blob_sha256"] for each in held), *pads)


async def accepted(client, address):
    """The accept form of a Suggestion's page sent as drawn: the form and the answer."""
    form = {"mutation_id": MUTATION_ID.search((await client.get(address)).text)[1]}
    return form, (await submitted(client, address, f"{address}/accept", data=form))[1]


def words(page):
    return re.sub(r"<[^>]*>", "", page.text)


async def test_the_inbox_and_the_page_say_from_which_file_to_which_how_many_pages_and_what_is_not_noticed(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        for page in (2, 5, 9):
            await editions.write(page, page=page)
        erased = await editions.write(1, page=7)
        await editions.write(layer=erased, base=(1,), page=7)
        for page in (5, 6):
            await editions.write(page, page=page, on=editions.new)
        suggestion = await editions.propose()

        shown = [await client.get("/inbox"), await client.get(f"/suggestions/{suggestion['id']}")]

        for page in shown:
            said = words(page)
            assert "필기 이월: 옛 판 week3.pdf → 새 판 week3 (1).pdf" in said
            assert f"옛 판의 필기 3쪽을 새 판의 같은 쪽에 복사합니다. {LEFT}" in said
            assert f"그 가운데 1쪽은 새 판에 {THERE}. 그 필기는 바뀌지 않고, 두 필기가 함께 보입니다." in said
            assert SHIFTED in said and "수락한 뒤 옛 판에 쓰는 필기는 새 판으로 가지 않습니다" in said
            assert "Edit and accept" not in said and "A field left empty" not in said and "only dismiss" not in said
            assert "건너뜁니다" not in said
            for pdf, first in ((editions.old, 2), (editions.new, 5)):
                assert f'href="/handwriting/{pdf}/pages/{first}"' in page.text


async def test_ink_of_the_new_edition_on_other_pages_is_not_said_to_be_met(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        await editions.write(1)
        await editions.write(1, page=2, on=editions.new)
        await editions.propose()
        said = words(await client.get("/inbox"))
    assert "옛 판의 필기 1쪽" in said and THERE not in said


async def test_the_links_open_the_first_page_where_the_two_meet_and_the_first_page_that_was_carried(tmp_path):
    """Not the first page with ink on either edition."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        for page in (3, 4, 6):
            await editions.write(page, page=page)
        for page in (1, 4, 6):
            await editions.write(9, page=page, on=editions.new)
        suggestion = await editions.propose()
        address = f"/suggestions/{suggestion['id']}"
        shown = (await client.get(address)).text
        _, answer = await accepted(client, address)
        decided = (await client.get(address)).text

    assert f'<a href="/handwriting/{editions.old}/pages/3">필기 3쪽</a>' in shown
    assert f'그 가운데 2쪽은 <a href="/handwriting/{editions.new}/pages/4">새 판에 이미 필기가 있습니다</a>' in shown
    assert answer.headers["location"] == f"/handwriting/{editions.new}/pages/3"
    assert f'<a href="/handwriting/{editions.new}/pages/3">새 판의 필기 보기</a>' in decided


async def test_with_nothing_carried_the_answer_leads_to_the_inbox_though_the_new_edition_has_ink(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        await editions.write(1, on=editions.new)
        address = f"/suggestions/{(await editions.propose())['id']}"
        _, answer = await accepted(client, address)
        decided = (await client.get(address)).text
    assert answer.headers["location"] == "/inbox" and "새 판의 필기 보기" not in decided


async def purged_and_imported_again(admin, tmp_path, editions):
    await purged(editions.bench, editions.new)
    assert (await imported(admin, tmp_path, "week3 (1).pdf", b"%PDF synthetic week3 (1).pdf2"))[1]["blob_sha256"] == editions.new


async def test_the_card_counts_what_the_accept_copies_and_says_how_many_pages_it_skips(tmp_path):
    """The user purged the new edition, to be rid of the copies, and imported it again."""
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        for page in (1, 2):
            await editions.write(page, page=page)
        await editions.accept()
        await purged_and_imported_again(admin, tmp_path, editions)
        nothing = await editions.propose(pipeline="2")
        address = f"/suggestions/{nothing['id']}"
        before = words(await client.get(address))
        _, answer = await accepted(client, address)
        assert await editions.on(editions.new) == {}

        await editions.bench.db.write(lambda tx: store.write(tx, EntityRef(Entity.SUGGESTION, nothing["id"]), None))
        for page in (5, 7):
            await editions.write(page, page=page)
        some = await editions.propose(pipeline="3")
        after = words(await client.get(f"/suggestions/{some['id']}"))
        await editions.accept(some)
        copied = await editions.on(editions.new)

    skips = "전에 새 판에 복사했거나 새 판과 함께 지운 필기 2쪽은 건너뜁니다"
    assert "지금 새로 옮길 필기가 없습니다" in before and skips in before and "같은 쪽에 복사합니다" not in before
    assert answer.headers["location"] == "/inbox"
    assert "옛 판의 필기 2쪽을 새 판의 같은 쪽에 복사합니다" in after and skips in after
    assert sorted(page for page, *_ in copied.values()) == [5, 7]


HELD = "수락하면 새 판의 필기는 전부터 있던 것까지 옛 판의 정책도 따릅니다"


async def test_the_card_says_that_the_new_edition_is_held_by_the_old_one_wherever_an_accept_ties_them(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        bare = await editions.propose()
        on_page = f"/suggestions/{bare['id']}"
        said = [words(await client.get(on_page))]
        await editions.write(1)
        said += [words(await client.get(on_page)), words(await client.get("/inbox"))]
        await editions.accept(bare)
        await purged_and_imported_again(admin, tmp_path, editions)
        again = await editions.propose(pipeline="2")
        said.append(words(await client.get(f"/suggestions/{again['id']}")))
    assert "지금 새로 옮길 필기가 없습니다" in said[-1]
    assert [HELD in each for each in said] == [False, True, True, True]


async def test_the_link_leads_to_a_copy_another_device_went_on_in(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        layer = await editions.write(1, page=3)
        await editions.write(9, page=1, on=editions.new)
        address = f"/suggestions/{(await editions.propose())['id']}"
        await accepted(client, address)
        assert (await editions.bench.send(editions.user, adopt(copy_of(layer, editions.new), new_id())))[0]["result"] == "applied"
        decided = (await client.get(address)).text
    assert f'<a href="/handwriting/{editions.new}/pages/3">새 판의 필기 보기</a>' in decided


async def test_with_no_ink_left_the_page_says_that_an_accept_copies_nothing_and_ends_the_proposal(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        suggestion = await editions.propose()
        said = words(await client.get("/inbox"))
        address = f"/suggestions/{suggestion['id']}"
        _, answer = await accepted(client, address)
        again = await editions.propose(pipeline="2")

    assert "지금 옛 판에는 옮길 필기가 없습니다" in said and "이 제안은 다시 나오지 않습니다" in said and SHIFTED not in said
    assert (answer.status_code, answer.headers["location"]) == (303, "/inbox")
    assert again is None


async def test_accepting_from_the_inbox_copies_and_leads_to_the_new_edition(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        layer = await editions.write(1, page=4)
        suggestion = await editions.propose()

        _, answer = await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [suggestion], f"{suggestion['id']}:accept"))
        decided = await client.get(f"/suggestions/{suggestion['id']}")

        assert await editions.on(editions.new) == {copy_of(layer, editions.new): (4, {1}, editions.pad, None)}
    there = f'<a href="/handwriting/{editions.new}/pages/4">새 판의 필기 보기</a>'
    assert answer.status_code == 200 and "applied" in answer.text and there in answer.text
    assert there in decided.text and "Accept</button>" not in decided.text


async def test_accepting_on_its_page_leads_there_and_the_form_sent_again_says_so(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        await editions.write(1, page=4)
        suggestion = await editions.propose()
        address, there = f"/suggestions/{suggestion['id']}", f"/handwriting/{editions.new}/pages/4"

        form, answer = await accepted(client, address)
        copied = await editions.on(editions.new)
        again = await client.post(f"{address}/accept", headers=ORIGIN, data=form)

        assert (answer.status_code, answer.headers["location"]) == (303, there)
        assert "This form was sent before" in again.text and f'<a href="{there}">새 판의 필기 보기</a>' in again.text
        assert await editions.on(editions.new) == copied and len(copied) == 1


async def test_dismissing_copies_nothing(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path)
        await editions.write(1)
        suggestion = await editions.propose()
        await submitted(client, "/inbox", "/inbox/decide", data=await chosen_form(client, [suggestion], f"{suggestion['id']}:dismiss"))
        assert (await editions.state(suggestion), await editions.on(editions.new)) == ("dismissed", {})


async def test_a_file_name_is_escaped_in_what_a_carry_says(tmp_path):
    async with hub(tmp_path) as (client, admin):
        await log_in(client)
        editions = await desk(admin, tmp_path, old="<b>old</b>.pdf", new="<i>new</i>.pdf")
        await editions.write(1)
        suggestion = await editions.propose()
        for path in ("/inbox", f"/suggestions/{suggestion['id']}"):
            text = (await client.get(path)).text
            assert "&lt;b&gt;old&lt;/b&gt;.pdf" in text and "<b>old</b>" not in text and "<i>new</i>" not in text
