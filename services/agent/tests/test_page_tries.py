"""#233 decision 9: how often a page reading sends pages that fail. The bound holds whatever pages are bad and whenever
the provider goes down, and no readable page stays unread behind bad ones. Each page's image names its page to the fake
provider; synthetic PDFs, nothing leaves this process."""

import collections
import re

import pytest
from lecture_harness import admin_client, answering, lecture_hub
from pdf_files import IMAGE, pdf_bytes
from test_admin import ORIGIN
from test_cut_answers import latest, read_again

from campuslife_hub import answers, artifacts, jobs, lectures
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.lectures import OCR, OCR_TEXT
from campuslife_hub.providers import Capability, Cut, Reply

MOST_FAILED = jobs.MAX_ATTEMPTS + 1
"""One at each try but the last, which stops at two in a row."""


class Pages:
    """A provider for which the pages of bad always fail, those of refused are refused, and all fail once it is down."""

    def __init__(self, monkeypatch, bad=(), refused=(), down_after=None):
        self.bad, self.refused, self.down_after = set(bad), set(refused), down_after
        self.sent, self.failed = [], []
        drawn, self.other = lectures._page_image, answering()

        def named(work, page):
            image = drawn(work, page)
            return image + f"#{page}".encode() if isinstance(image, bytes) else image
        monkeypatch.setattr(lectures, "_page_image", named)

    def __call__(self, capability, payload):
        if capability is not Capability.SEE:
            return self.other(capability, payload)
        page = int(re.search(rb"#(\d+)$", payload.data).group(1))
        self.sent.append(page)
        if page in self.bad or self.down_after is not None and len(self.sent) > self.down_after:
            self.failed.append(page)
            raise RuntimeError("down")
        return Reply("", {}, Cut.REFUSED) if page in self.refused else f"{page}쪽의 글"

    def since(self, mark):
        return self.sent[mark:]


async def read(hub, count):
    session = await hub.session()
    await hub.document(session, pdf_bytes([IMAGE] * count))
    await hub.settle(retries=6)
    return f"/lectures/{session}"


async def reading(hub):
    """The pages with text and the unread ones with why, as the current page reading holds them; None without one."""
    made = await hub.artifacts(OCR_TEXT)
    if not made:
        return None
    body = await hub.body(await hub.core.db.read(lambda snap: artifacts.current(snap, made[0]["subject_ref"], OCR_TEXT)))
    assert [block["refs"][0]["page"] for block in body["blocks"]] == sorted(block["refs"][0]["page"] for block in body["blocks"])
    return [block["refs"][0]["page"] for block in body["blocks"]], answers.unread_pages(body)


@pytest.mark.parametrize("answered", [0, 1, 50, 98, 99])
async def test_a_provider_that_goes_down_gets_no_more_failed_sends_than_the_bound(tmp_path, monkeypatch, answered):
    provider = Pages(monkeypatch, down_after=answered)
    async with lecture_hub(tmp_path, answer=provider) as hub:
        shown = await read(hub, 100)
        [job], found = await hub.jobs(OCR), await reading(hub)
        first = len(provider.failed)
        assert first <= MOST_FAILED and collections.Counter(provider.sent[:answered]) == collections.Counter(range(1, answered + 1))
        if answered == 0:
            assert (job.state, found) == (JobState.FAILED, None)
            return
        text, unread = found
        assert (job.state, job.outcome_code) == (JobState.SUCCEEDED, OutcomeCode.PARTIAL)
        assert text == list(range(1, answered + 1)) and list(unread) == list(range(answered + 1, 101))
        assert {page for page, why in unread.items() if why == answers.TRIES_RAN_OUT} == set(provider.failed)
        assert {page for page, why in unread.items() if why == answers.NOT_SENT} == set(range(answered + 1, 101)) - set(provider.failed)
        async with admin_client(hub) as client:
            for press in (1, 2):
                await read_again(client, await client.get(shown))
                await hub.settle(retries=6)
                assert len(provider.failed) <= first + press * MOST_FAILED and (await reading(hub)) == found
            mark, provider.down_after = len(provider.sent), None
            await read_again(client, await client.get(shown))
            await hub.settle(retries=6)
        assert (await reading(hub)) == (list(range(1, 101)), {}) and sorted(provider.since(mark)) == list(unread)


SHAPES = {"one": [50], "two apart": [50, 60], "first two": [1, 2], "middle two": [50, 51], "last two": [99, 100], "first and last": [1, 100]}


@pytest.mark.parametrize("bad", SHAPES.values(), ids=SHAPES)
async def test_the_pages_beside_bad_ones_are_read_once_each_and_the_bad_ones_stay_within_the_bound(tmp_path, monkeypatch, bad):
    provider = Pages(monkeypatch, bad)
    async with lecture_hub(tmp_path, answer=provider) as hub:
        shown = await read(hub, 100)
        good = [page for page in range(1, 101) if page not in bad]
        assert await reading(hub) == (good, dict.fromkeys(bad, answers.TRIES_RAN_OUT))
        assert len(provider.failed) <= MOST_FAILED and collections.Counter(page for page in provider.sent if page not in bad) == collections.Counter(good)
        async with admin_client(hub) as client:
            mark = len(provider.failed)
            await read_again(client, await client.get(shown))
            await hub.settle(retries=6)
        assert len(provider.failed) - mark <= MOST_FAILED and set(provider.since(100 - len(bad) + mark)) == set(bad)


@pytest.mark.parametrize("bad, count", [(range(1, 10), 12), (range(2, 12), 14), (range(1, 21), 21), (range(2, 16), 17)])
async def test_a_page_behind_many_bad_ones_is_read_after_enough_askings(tmp_path, monkeypatch, bad, count):
    """More bad pages side by side than one job's tries get past: each asking goes on after the ones that failed."""
    provider = Pages(monkeypatch, bad)
    good = [page for page in range(1, count + 1) if page not in bad]
    async with lecture_hub(tmp_path, answer=provider) as hub:
        shown = await read(hub, count)
        async with admin_client(hub) as client:
            for _ in range(len(bad)):
                found = await reading(hub)
                if found is not None and found[0] == good:
                    break
                mark = len(provider.failed)
                if found is None:
                    assert (await client.post(f"/jobs/{latest(await hub.jobs(OCR)).id}/retry", headers=ORIGIN)).status_code == 303
                else:
                    await read_again(client, await client.get(shown))
                await hub.settle(retries=6)
                assert len(provider.failed) - mark <= MOST_FAILED
        assert found[0] == good and collections.Counter(page for page in provider.sent if page in good) == collections.Counter(good)


async def test_an_asking_sends_the_pages_never_sent_before_the_ones_that_failed(tmp_path, monkeypatch):
    provider = Pages(monkeypatch, refused=[2], down_after=3)
    async with lecture_hub(tmp_path, answer=provider) as hub:
        shown = await read(hub, 12)
        _, unread = await reading(hub)
        failed = [page for page, why in unread.items() if why == answers.TRIES_RAN_OUT]
        never = [page for page, why in unread.items() if why == answers.NOT_SENT]
        async with admin_client(hub) as client:
            page = await client.get(shown)
            mark, provider.down_after, provider.refused = len(provider.sent), None, set()
            await read_again(client, page)
            await hub.settle()
    assert unread[2] is Cut.REFUSED and never and failed
    assert provider.since(mark) == [*never, 2, *failed]
    assert "not sent" in page.text


async def test_the_last_try_goes_past_two_bad_pages_with_an_answer_between_them(tmp_path, monkeypatch):
    provider = Pages(monkeypatch, down_after=2)
    async with lecture_hub(tmp_path, answer=provider) as hub:
        await hub.document(await hub.session(), pdf_bytes([IMAGE] * 9))
        await hub.settle(retries=3)
        provider.down_after, provider.bad = None, {7, 9}
        await hub.settle(retries=2)
        [job], found = await hub.jobs(OCR), await reading(hub)
    assert job.attempts == jobs.MAX_ATTEMPTS and provider.failed == [3, 4, 5, 6, 7, 9]
    assert found == ([1, 2, 3, 4, 5, 6, 8], {7: answers.TRIES_RAN_OUT, 9: answers.TRIES_RAN_OUT})
