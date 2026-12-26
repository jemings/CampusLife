"""When the Hub suggests carrying handwriting to a new edition (#17 decision 17, HARNESS "제안을 내는 때"), and when it takes that
back. Synthetic PDFs and strokes only."""

import asyncio
import io
import json
import random
from contextlib import asynccontextmanager
from dataclasses import replace
from datetime import timedelta
from itertools import permutations

import pytest
from blob_files import lose_file
from campuslife_contracts import current_artifact, validate
from extract_harness import hub_with
from handwriting_bench import Bench, add_device, adopt, new_id, resolve
from lecture_harness import admin_client, lecture_hub
from pdf_files import Page, pdf_bytes
from test_admin import submitted
from test_carry_ink import APPLIED, LOST, accepting, copy_of
from test_carry_ink_admin import words
from test_host import serving, until
from test_layer_purge import purged
from test_policy import effective
from test_renditions import converter
from test_reprocess import reprocess
from test_review_admin import MUTATION_ID
from test_revisions import EARLY, LATE, V1, V2, revision_suggestions

from campuslife_hub import backup, jobs, page_matches, purge, renditions, store
from campuslife_hub.core import open_core
from campuslife_hub.extract import extractors, page_sizes
from campuslife_hub.extract.framework import Files
from campuslife_hub.jobs import JobState, OutcomeCode
from campuslife_hub.pipelines import build_registry
from campuslife_hub.store import Entity, EntityRef

SHEET = (595.28, 841.89)
"""A page: its MediaBox's width and height, or a MediaBox of four, then optionally its CropBox and its /Rotate."""


def boxed(page):
    media, crop, turn = (*page, None, 0)[:3] if isinstance(page[0], tuple) else (page, None, 0)
    media = media if len(media) == 4 else (0, 0, *media)
    return f"/MediaBox[{' '.join(map(str, media))}]" + (f"/CropBox[{' '.join(map(str, crop))}]" if crop else "") + f"/Rotate {turn}"


def papers(*pages, mark="1"):
    """A PDF of empty pages; mark makes another file of the same pages."""
    kids = " ".join(f"{number} 0 R" for number in range(3, 3 + len(pages)))
    objects = ["<</Type/Catalog/Pages 2 0 R>>", f"<</Type/Pages/Kids[{kids}]/Count {len(pages)}>>",
               *(f"<</Type/Page/Parent 2 0 R{boxed(page)}/Resources<<>>>>" for page in pages)]
    out, offsets = io.BytesIO(), []
    out.write(f"%PDF-1.7\n%{mark}\n".encode())
    for number, body in enumerate(objects, 1):
        offsets.append(out.tell())
        out.write(f"{number} 0 obj\n{body}\nendobj\n".encode())
    at = out.tell()
    out.write(f"xref\n0 {len(objects) + 1}\n0000000000 65535 f \n".encode() + b"".join(b"%010d 00000 n \n" % each for each in offsets))
    out.write(f"trailer\n<</Size {len(objects) + 1}/Root 1 0 R>>\nstartxref\n{at}\n%%EOF\n".encode())
    return out.getvalue()


def slides(*pages, mark="1"):
    """A file the fake converter renders to that PDF."""
    return papers(*pages, mark=mark).hex().encode()


FAILED = "looking for handwriting to carry failed"


@pytest.fixture(autouse=True)
def no_failure_is_swallowed(request, caplog):
    """plan logs what goes wrong in it and goes on."""
    yield
    if request.node.name != test_a_failure_to_plan_undoes_no_mutation_and_no_purge.__name__:
        assert FAILED not in [record.getMessage() for record in caplog.get_records("call")]


class Shelf:
    """A Hub, its runner, and a tablet that writes on what was imported."""

    def __init__(self, core, tmp_path, pad, *converters):
        self.core, self.pad, self.bench = core, pad, Bench(core.db, core.blobs)
        self.hub = hub_with(core.db, core.blobs, core.hub_device, tmp_path, *converters, base=())

    async def import_(self, data, name="week3.pdf"):
        """The Blob of a new file, which its jobs have read."""
        await self.hub.capture((name, data))
        await self.hub.settle()
        return await self.bench.put(data)

    async def editions(self, *marks, pages=(SHEET, SHEET)):
        return [await self.import_(papers(*pages, mark=mark)) for mark in marks]

    async def send(self, *batch):
        return await self.bench.send(self.core.hub_device, *batch)

    async def relate(self, newer, older):
        ends = {"from": f"blob:{newer}", "type": "supersedes", "to": f"blob:{older}"}
        identifier = "|".join(ends.values())
        assert await self.send({"mutation_id": new_id(), "op": "create", "entity": "relation", "id": identifier, "data": ends}) == [APPLIED]

    async def part(self, newer, older):
        identifier = f"blob:{newer}|supersedes|blob:{older}"
        assert await self.send({"mutation_id": new_id(), "op": "delete", "entity": "relation", "id": identifier}) == [APPLIED]

    async def write(self, pdf, *ink, layer=None, base=None, page=1):
        layer = layer or new_id()
        assert await self.bench.write(self.pad, layer, pdf, *ink, base=base, page=page) == APPLIED
        return layer

    async def suggestions(self, *states):
        rows = [json.loads(data) for (data,) in await self.core.db.read(lambda snap: snap.execute("SELECT data FROM suggestions ORDER BY rowid").fetchall())]
        return [row for row in rows if row["action"] == "carry_ink" and (not states or row["state"] in states)]

    async def open(self):
        """The (from, to) of the open ones once every job ran."""
        await self.hub.settle()
        return [(row["proposed"]["from"], row["proposed"]["to"]) for row in await self.suggestions("open")]

    async def only(self):
        await self.hub.settle()
        [found] = await self.suggestions("open")
        return found

    async def accept(self):
        return (await self.send(accepting(await self.only())))[0]

    async def dismiss(self):
        return (await self.send({"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": (await self.only())["id"]}))[0]

    async def compared(self):
        return await self.hub.jobs(page_matches.COMPARE_PAGES)

    async def matches(self):
        return await self.hub.artifacts(page_matches.PAGE_MATCH)


@asynccontextmanager
async def shelf(tmp_path, *converters):
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        yield Shelf(core, tmp_path, await add_device(core.db), *converters)


@asynccontextmanager
async def two(tmp_path, first=(SHEET, SHEET), second=(SHEET, SHEET), *, ink=True):
    """Two editions, the second superseding the first, which has ink on its second page."""
    async with shelf(tmp_path) as one:
        old, new = await one.import_(papers(*first)), await one.import_(papers(*second, mark="2"))
        if ink:
            await one.write(old, 1, page=2)
        await one.relate(new, old)
        yield one, old, new


# When


async def test_ink_on_the_older_of_two_editions_with_the_same_pages_is_suggested_with_what_says_so(tmp_path):
    async with two(tmp_path) as (one, old, new):
        found = await one.only()
        [match] = await one.matches()

        assert (found["proposed"], found["source_artifact_id"]) == ({"from": old, "to": new}, match["id"])
        assert found["evidence"] == [{"v": 1, "kind": "document", "blob": pdf} for pdf in (old, new)]
        assert (match["subject_ref"], match["input_hashes"], match["pipeline_version"]) == (f"blob:{new}", [new, old], page_matches.PIPELINE.version)
        assert "provider" not in match and "model" not in match
        body, _ = await one.hub.body(match)
        assert validate("artifact/body", body) == []
        assert [(block["block_type"], block["payload"], block["refs"]) for block in body["blocks"]] == [("page_match", {"pages": 2}, found["evidence"])]
        assert "2 pages" in body["blocks"][0]["text"] and "not compared" in body["blocks"][0]["text"]


TURNED = ((841.89, 595.28), None, 90)
CROPPED = ((-10, -20, 700, 900), (20, 30, 615.28, 871.89))
PAST_ITS_MEDIA = ((0, 0, *SHEET), (-50, -50, 900, 900))


@pytest.mark.parametrize("shown_alike", [SHEET, TURNED, CROPPED, PAST_ITS_MEDIA, (595.2756, 841.8898)], ids=str)
async def test_a_size_is_that_a_page_is_shown_at(tmp_path, shown_alike):
    async with two(tmp_path, (SHEET, SHEET), (SHEET, shown_alike)) as (one, old, new):
        assert await one.open() == [(old, new)]


OTHER = {
    "one page more": (SHEET, SHEET, SHEET), "one page fewer": (SHEET,),
    "a page without ink that is wider": ((600, 841.89), SHEET), "the last page lower": (SHEET, (595.28, 841.8)),
    "a page turned": (SHEET, (SHEET, None, 90)), "a page cropped": (SHEET, (SHEET, (0, 0, 500, 800))),
}


@pytest.mark.parametrize("pages", OTHER.values(), ids=OTHER)
async def test_pages_that_differ_anywhere_are_not_suggested_and_are_compared_once(tmp_path, pages):
    async with two(tmp_path, (SHEET, SHEET), pages) as (one, old, new):
        assert await one.open() == []
        assert await one.matches() == []
        [job] = await one.compared()
        assert job.state is JobState.SUCCEEDED
        await one.write(old, 5)
        assert await one.open() == [] and len(await one.compared()) == 1


async def test_what_was_suggested_by_an_earlier_way_to_compare_goes_once_this_one_finds_that_the_pages_differ(tmp_path, monkeypatch):
    async with two(tmp_path, (SHEET, SHEET), (SHEET, (SHEET, None, 90)), ink=False) as (one, old, new):
        now = page_matches.PIPELINE
        monkeypatch.setattr(page_matches, "PIPELINE", jobs.Pipeline("compare.pages-0"))
        content = await one.bench.put(b"an earlier build's page match")

        def earlier(tx):
            job = jobs.enqueue(tx, page_matches._spec(page_matches.Carry(old, new)), page_matches.PIPELINE)
            jobs.cancel(tx, job.id)
            tx.execute("UPDATE processing_jobs SET state = 'succeeded' WHERE id = ?", (job.id,))
            return page_matches.artifacts.record(tx, job, page_matches.PAGE_MATCH, content)

        await one.core.db.write(earlier)
        await one.write(old, 1)
        assert len(await one.suggestions("open")) == 1
        monkeypatch.setattr(page_matches, "PIPELINE", now)
        assert await one.open() == [(old, new)]
        assert await page_matches.plan(one.core.db) == 1
        assert len(await one.suggestions("open")) == 1, "it stays until the two were compared anew"
        assert await one.open() == []


@pytest.mark.parametrize("missing", ["no ink", "erased ink", "ink on the new edition alone", "no supersedes", "another relation"])
async def test_nothing_is_suggested_without_ink_on_the_old_edition_or_without_the_relation(tmp_path, missing):
    async with shelf(tmp_path) as one:
        old, new = await one.editions("1", "2")
        if missing in ("no supersedes", "another relation"):
            await one.write(old, 1)
        if missing == "erased ink":
            await one.write(old, base=(1,), layer=await one.write(old, 1))
        if missing == "ink on the new edition alone":
            await one.write(new, 1)
        if missing == "another relation":
            ends = {"from": f"blob:{new}", "type": "rendition_of", "to": f"blob:{old}"}
            await one.send({"mutation_id": new_id(), "op": "create", "entity": "relation", "id": "|".join(ends.values()), "data": ends})
        elif missing != "no supersedes":
            await one.relate(new, old)
        assert await one.open() == [] and await one.compared() == []


async def test_a_pdf_that_cannot_be_read_fails_its_job_and_nothing_is_suggested(tmp_path):
    async with shelf(tmp_path) as one:
        old, new = await one.import_(papers(SHEET)), await one.import_(b"%PDF-1.7 no page tree")
        await one.write(old, 1)
        await one.relate(new, old)
        assert await one.open() == []
        [job] = await one.compared()
        assert (job.state, job.outcome_code) == (JobState.FAILED, OutcomeCode.CORRUPT)


async def test_a_missing_file_of_either_is_looked_for_again_and_nothing_is_said_of_the_pages(tmp_path):
    async with shelf(tmp_path) as one:
        old, new = await one.editions("1", "2")
        await one.write(old, 1)
        lose_file(one.core.blobs, old)
        await one.relate(new, old)
        assert await one.open() == []
        [job] = await one.compared()
        assert job.state is JobState.RETRY_WAIT and f"the file of Blob {old} is missing" in job.error, "and no child was run"


# In any order


@pytest.mark.parametrize("order", list(permutations(["old", "new", "ink", "relation"])), ids=" ".join)
async def test_the_files_the_ink_and_the_relation_give_one_suggestion_in_whatever_order_they_come(tmp_path, order):
    """Ink and a relation name a Blob that may come without its Capture, as after a restore."""
    async with shelf(tmp_path) as one:
        data = {"old": papers(SHEET, SHEET), "new": papers(SHEET, SHEET, mark="2")}
        old, new = [await one.bench.put(data[each]) for each in ("old", "new")]
        for step in order:
            if step == "ink":
                await one.write(old, 1)
            elif step == "relation":
                await one.relate(new, old)
            else:
                await one.import_(data[step])
        assert await one.open() == [(old, new)]
        assert len(await one.suggestions()) == len(await one.compared()) == 1


async def test_a_change_of_the_relation_moves_the_suggestion_and_its_end_takes_it_back(tmp_path):
    async with two(tmp_path) as (one, old, new):
        await one.write(new, 8)
        assert await one.open() == [(old, new)]
        await one.part(new, old)
        assert await one.open() == []
        assert [row["state"] for row in await one.suggestions()] == ["superseded"]
        await one.relate(old, new)
        assert await one.open() == [(new, old)], "the same two PDFs the other way round are another job"
        await one.part(old, new)
        await one.relate(new, old)
        assert await one.open() == [(old, new)]
        assert len(await one.compared()) == 2


async def test_erased_ink_takes_it_back_and_new_ink_suggests_it_again_from_the_same_comparison(tmp_path):
    async with two(tmp_path, ink=False) as (one, old, new):
        layer = await one.write(old, 1)
        assert await one.open() == [(old, new)]
        await one.write(old, layer=layer, base=(1,))
        assert await one.open() == []
        await one.write(old, 2, layer=layer, base=())
        assert await one.open() == [(old, new)]
        assert len(await one.compared()) == len(await one.matches()) == 1


async def test_ink_counts_as_it_is_drawn(tmp_path):
    """An adopted layer is drawn no more and its copy is; one of two that conflict is enough."""
    async with two(tmp_path, ink=False) as (one, old, new):
        layer, copy, beside = await one.write(old, 1), new_id(), new_id()
        await one.send(adopt(layer, copy))
        assert await one.open() == [(old, new)]
        other = await add_device(one.core.db)
        await one.bench.write(other, copy, old, 5, mutation_id=beside)
        await one.bench.write(one.core.hub_device, copy, old, base=(1,))
        assert await one.open() == [(old, new)]
        rows = await one.bench.layers()
        await one.send(resolve(rows[beside], rows[copy], "original"))
        assert await one.open() == []


async def test_ink_that_loses_to_an_erasing_save_is_still_drawn_and_counts(tmp_path):
    """The Hub keeps it as a layer beside the one that was erased."""
    async with two(tmp_path, ink=False) as (one, old, new):
        layer = await one.write(old, 1)
        await one.write(old, layer=layer, base=(1,))
        assert await one.open() == []
        assert await one.bench.write(await add_device(one.core.db), layer, old, 1, 5, base=(1,)) == APPLIED
        assert await one.open() == [(old, new)]


async def test_what_was_applied_counts_beside_what_was_refused_in_its_batch(tmp_path):
    async with shelf(tmp_path) as one:
        old, new = await one.editions("1", "2")
        await one.write(old, 1)
        ends = {"from": f"blob:{new}", "type": "supersedes", "to": f"blob:{old}"}
        relation = {"mutation_id": new_id(), "op": "create", "entity": "relation", "id": "|".join(ends.values()), "data": ends}
        nothing = {"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": new_id()}
        assert [answer["result"] for answer in await one.send(relation, nothing)] == ["applied", "rejected"]
        assert await one.open() == [(old, new)]


async def test_planners_at_once_leave_one_suggestion_and_one_job(tmp_path):
    async with two(tmp_path) as (one, old, new):
        assert await asyncio.gather(*(page_matches.plan(one.core.db) for _ in range(5))) == [0] * 5
        assert len(await one.compared()) == 1
        assert await one.open() == [(old, new)]
        await asyncio.gather(*(one.core.db.write(page_matches.converge) for _ in range(5)))
        assert len(await one.suggestions()) == 1


async def test_a_failure_to_plan_undoes_no_mutation_and_no_purge(tmp_path, monkeypatch, caplog):
    async with two(tmp_path) as (one, old, new):
        def broken(runner):
            raise RuntimeError("synthetic")

        monkeypatch.setattr(page_matches, "_due", broken)
        await one.write(old, 5)
        await purged(one.bench, new)
        assert FAILED in caplog.text


# Decided


@pytest.mark.parametrize("decision", ["accept", "dismiss"])
async def test_what_the_user_decided_is_not_suggested_again(tmp_path, decision):
    async with two(tmp_path) as (one, old, new):
        assert await getattr(one, decision)() == APPLIED
        await one.write(old, 5)
        await one.part(new, old)
        await one.relate(new, old)
        await one.part(new, old)
        await one.hub.settle()
        assert [row["state"] for row in await one.suggestions()] == [{"accept": "accepted", "dismiss": "dismissed"}[decision]]
        assert not await one.core.db.read(page_matches._due), "nothing is left to do at each Mutation"
        await one.relate(new, old)
        assert not await one.core.db.read(page_matches._due)


async def test_a_suggestion_taken_back_cannot_be_accepted(tmp_path):
    async with two(tmp_path) as (one, old, new):
        suggestion = await one.only()
        await one.part(new, old)
        assert await one.send(accepting(suggestion)) == [LOST]
        assert len(await one.bench.layers()) == 1


# More than two editions


async def test_each_edition_is_suggested_from_the_one_right_before_it_alone(tmp_path):
    """The comparison of revisions relates each two of three editions."""
    async with shelf(tmp_path) as one:
        first, second, third = await one.editions("1", "2", "3")
        layer = await one.write(first, 1)
        for newer, older in ((third, first), (second, first), (third, second)):
            await one.relate(newer, older)
        assert await one.open() == [(first, second)]
        assert await one.accept() == APPLIED
        assert await one.open() == [(second, third)]
        assert await one.accept() == APPLIED
        assert await one.open() == []
        drawn = {each: row["ink"] for each, row in (await one.bench.layers()).items() if row["target_blob_sha256"] == third}
        assert drawn == {copy_of(copy_of(layer, second), third): {1}}


async def test_one_suggested_before_the_edition_between_came_is_taken_back(tmp_path):
    async with shelf(tmp_path) as one:
        first, second, third = await one.editions("1", "2", "3")
        await one.write(first, 1)
        await one.relate(third, first)
        assert await one.open() == [(first, third)]
        await one.relate(second, first)
        assert sorted(await one.open()) == sorted([(first, second), (first, third)])
        await one.relate(third, second)
        assert await one.open() == [(first, second)]


async def test_two_editions_that_each_follow_the_first_are_both_suggested(tmp_path):
    async with shelf(tmp_path) as one:
        first, second, third = await one.editions("1", "2", "3")
        await one.write(first, 1)
        await one.relate(second, first)
        await one.relate(third, first)
        assert sorted(await one.open()) == sorted([(first, second), (first, third)])


async def test_editions_that_each_come_before_the_other_are_not_suggested(tmp_path):
    async with shelf(tmp_path) as one:
        first, second, third = await one.editions("1", "2", "3")
        for each in (first, second, third):
            await one.write(each, 1)
        for newer, older in ((second, first), (third, second), (first, third)):
            await one.relate(newer, older)
        assert await one.open() == []
        await one.part(first, third)
        assert sorted(await one.open()) == sorted([(first, second), (second, third)])


async def test_ink_that_was_carried_does_not_go_back_when_the_relation_is_turned_round(tmp_path):
    async with two(tmp_path) as (one, old, new):
        assert await one.accept() == APPLIED
        await one.part(new, old)
        await one.relate(old, new)
        assert await one.open() == []


async def test_ink_carried_through_an_edition_is_not_suggested_past_it_when_their_relation_ends(tmp_path):
    async with shelf(tmp_path) as one:
        first, second, third = await one.editions("1", "2", "3")
        await one.write(first, 1)
        for newer, older in ((second, first), (third, second), (third, first)):
            await one.relate(newer, older)
        assert await one.accept() == APPLIED
        await one.part(second, first)
        assert await one.open() == [(second, third)]


# Documents that open a rendition


def office(mark="1"):
    return converter("pdf_in_hex", accepts={"text/plain": {"mark": mark}})


@asynccontextmanager
async def decks(tmp_path, *converters):
    """Two decks, the second superseding the first, and the PDF each opens."""
    async with shelf(tmp_path, *converters or (office(),)) as one:
        old, new = await one.import_(slides(SHEET), "week3.txt"), await one.import_(slides(SHEET, mark="2"), "week3 (1).txt")
        await one.relate(new, old)
        made = {row["subject_ref"].removeprefix("blob:"): row["content_blob"] for row in await one.hub.artifacts("rendition")}
        yield one, made.get(old), made.get(new)


async def rendered_again(one, tmp_path, mark):
    """The Hub with a converter that writes other bytes, once it converted everything again."""
    again = Shelf(one.core, tmp_path, one.pad, office(mark))
    await reprocess(again.hub)
    await again.hub.settle()
    return again


async def test_two_decks_are_suggested_by_the_pdfs_made_of_them(tmp_path):
    async with decks(tmp_path) as (one, old, new):
        await one.write(old, 1)
        assert await one.open() == [(old, new)]
        assert await one.accept() == APPLIED
        assert {row["target_blob_sha256"] for row in (await one.bench.layers()).values()} == {old, new}


async def test_a_deck_and_its_own_rendition_put_in_as_a_file_open_one_pdf_and_nothing_is_suggested(tmp_path):
    async with decks(tmp_path) as (one, old, new):
        exported = await one.import_(one.core.blobs.path_of(old).read_bytes(), "week3.pdf")
        assert exported == old
        await one.write(old, 1)
        await one.dismiss()
        await one.relate(await self_of(one, old), exported)
        assert await one.open() == [] and len(await one.compared()) == 1


@pytest.mark.parametrize("deck", ["older", "newer"])
async def test_a_carry_between_a_deck_and_a_pdf_ties_the_two_documents(tmp_path, deck):
    """carried_ink names the PDFs alone; the third edition follows the documents."""
    async with shelf(tmp_path, office()) as one:
        async def edition(mark, is_deck):
            if not is_deck:
                return (await one.import_(papers(SHEET, mark=mark)),) * 2
            document = await one.import_(slides(SHEET, mark=mark), f"week3 ({mark}).txt")
            [made] = await one.hub.artifacts("rendition")
            return document, made["content_blob"]

        first, second, third = await edition("1", deck == "older"), await edition("2", deck == "newer"), await edition("3", False)
        await one.write(first[1], 1)
        for newer, older in ((second, first), (third, second), (third, first)):
            await one.relate(newer[0], older[0])
        assert await one.accept() == APPLIED
        await one.part(second[0], first[0])
        assert await one.open() == [(second[1], third[1])]


async def test_a_rendition_that_comes_late_suggests_it_as_it_comes(tmp_path):
    """Nothing but the end of its job tells of it."""
    async with shelf(tmp_path) as one:
        old = await one.import_(papers(SHEET))
        await one.write(old, 1)
        deck = await one.import_(slides(SHEET, mark="2"), "week3 (1).txt")
        await one.relate(deck, old)
        assert await one.open() == []
        one = await rendered_again(one, tmp_path, "1")
        [rendition] = await one.hub.artifacts("rendition")
        assert await one.open() == [(old, rendition["content_blob"])]


async def test_a_new_rendition_of_the_new_edition_takes_the_place_of_the_one_suggested(tmp_path):
    async with decks(tmp_path) as (one, old, new):
        await one.write(old, 1)
        before = await one.only()
        again = await rendered_again(one, tmp_path, "2")
        [latest] = {row["content_blob"] for row in await one.hub.artifacts("rendition") if row["subject_ref"] == f"blob:{await self_of(one, new)}"} - {new}
        assert await again.open() == [(old, latest)]
        assert (await one.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.SUGGESTION, before["id"]))))["state"] == "superseded"


async def self_of(one, pdf):
    """The document a rendition is of."""
    [row] = [row for row in await one.hub.artifacts("rendition") if row["content_blob"] == pdf]
    return row["subject_ref"].removeprefix("blob:")


async def test_a_rendition_written_on_stays_the_one_suggested_after_another_came(tmp_path):
    """Ink holds both the old edition's PDF and, once there, the new one's."""
    async with decks(tmp_path) as (one, old, new):
        await one.write(old, 1)
        await one.write(new, 8)
        assert await one.open() == [(old, new)]
        again = await rendered_again(one, tmp_path, "2")
        assert len(await again.hub.artifacts("rendition")) == 4
        assert await again.open() == [(old, new)]


async def test_a_rendition_tied_to_its_document_again_after_a_restore_is_suggested(tmp_path):
    """The app brings back the PDF and its ink; that the PDF renders the deck is read off the PDF (decision 14)."""
    for name in ("before", "after"):
        (tmp_path / name).mkdir()
    async with decks(tmp_path / "after", office("after")) as (one, _, new), shelf(tmp_path / "before", office("before")) as gone:
        await gone.core.db.write(lambda tx: tx.execute("UPDATE hub_state SET hub_id = ?", (one.core.identity.hub_id,)))
        await gone.import_(slides(SHEET), "week3.txt")
        [rendition] = await gone.hub.artifacts("rendition")
        old = await one.bench.put(gone.core.blobs.path_of(rendition["content_blob"]).read_bytes())
        await one.write(old, 1)
        assert await one.open() == []
        assert await renditions.plan_rejoins(one.core.db, one.core.blobs) == 1
        assert await one.open() == [(old, new)]


async def test_a_pdf_too_large_for_the_child_is_not_read_whichever_of_the_two_it_is(tmp_path, monkeypatch):
    async with shelf(tmp_path) as one:
        old, new = await one.import_(papers(*[SHEET] * 30)), await one.import_(papers(SHEET))
        monkeypatch.setattr(page_sizes, "LIMITS", replace(page_sizes.LIMITS, input_max_bytes=len(papers(SHEET)) + 1))
        await one.write(old, 1)
        await one.relate(new, old)
        assert await one.open() == []
        assert [job.outcome_code for job in await one.compared()] == [OutcomeCode.UNSAFE_INPUT]


# Purge and restore


@pytest.mark.parametrize("which", ["old", "new"])
@pytest.mark.parametrize("when", ["open", "accepted"])
async def test_a_purge_of_either_edition_ends_it_and_the_file_put_in_again_starts_it_anew(tmp_path, which, when):
    async with two(tmp_path) as (one, old, new):
        await one.only()
        if when == "accepted":
            assert await one.accept() == APPLIED
        gone = {"old": old, "new": new}[which]
        await purged(one.bench, gone)
        assert await one.open() == [] and await one.suggestions() == [] and await one.matches() == []
        await one.import_(one.bench.stored[gone])
        await one.write(old, 7, page=2)
        assert await one.open() == []
        await one.relate(new, old)
        assert await one.open() == [(old, new)]


async def test_a_purge_of_the_edition_between_lets_the_one_before_it_be_suggested_at_once(tmp_path):
    async with shelf(tmp_path) as one:
        first, second, third = await one.editions("1", "2", "3")
        await one.write(first, 1)
        for newer, older in ((second, first), (third, second), (third, first)):
            await one.relate(newer, older)
        assert await one.open() == [(first, second)]
        await purge.purge_blob(one.core.db, one.core.blobs, second, hooks=purge.PurgeHooks())
        assert await one.open() == [(first, third)]


async def test_ink_carried_through_a_purged_edition_is_not_suggested_where_nothing_supersedes(tmp_path):
    """The purge ties the first edition to the third, for the policy alone."""
    async with shelf(tmp_path) as one:
        first, second, third, other, another = await one.editions("1", "2", "3", "4", "5")
        await one.relate(another, other)
        await one.write(first, 1)
        for newer, older in ((second, first), (third, second)):
            await one.relate(newer, older)
            assert await one.accept() == APPLIED
        await purged(one.bench, second)
        assert (first, third) in await one.core.db.read(lambda snap: snap.execute("SELECT source, target FROM carried_ink").fetchall())
        assert await one.open() == [] and {first, third} not in [set(job.inputs) for job in await one.compared()]


async def test_a_restored_hub_is_led_to_the_same_and_copies_nothing_twice(tmp_path):
    async with two(tmp_path) as (one, old, new):
        suggestion = await one.only()
        assert (await backup.back_up(one.core, tmp_path / "drive")).missing == ()
        assert await one.accept() == APPLIED
        copies = {each for each, row in (await one.bench.layers()).items() if row["target_blob_sha256"] == new}
        stored = one.bench.stored
    await backup.restore(tmp_path / "drive", tmp_path / "restored", sync_roots=[])
    async with open_core(tmp_path / "restored", create=False, sync_roots=[]) as core:
        again = Shelf(core, tmp_path, one.pad)
        again.bench.stored.update(stored)
        await again.hub.runner.catch_up()
        assert await again.open() == [(old, new)] and (await again.only())["id"] == suggestion["id"]
        await again.write(new, 1, 5, layer=next(iter(copies)), page=2)
        assert await again.accept() == APPLIED
        assert {each for each, row in (await again.bench.layers()).items() if row["target_blob_sha256"] == new} == copies


async def test_what_was_missed_is_found_at_the_start(tmp_path, monkeypatch):
    """The Hub died between the last write and the look after it."""
    async with shelf(tmp_path) as one:
        old, new = await one.editions("1", "2")
        await one.write(old, 1)

        async def died(db):
            return 0

        with monkeypatch.context() as patched:
            patched.setattr(page_matches, "plan", died)
            await one.relate(new, old)
        assert await one.compared() == []
        await one.hub.runner.catch_up()
        assert await one.open() == [(old, new)]


# Any order of everything


def expected(relations, inked, carried, known):
    """The rule of HARNESS worked out another way: by every path through the editions."""
    edges = relations | carried

    def paths(at, end, seen):
        if at == end and len(seen) > 1:
            return [seen]
        return [path for older, newer in edges if older == at and (newer not in seen or newer == end) for path in paths(newer, end, [*seen, newer])]

    return {
        (older, newer) for older, newer in relations
        if older in inked and not paths(newer, older, [newer]) and all(len(path) == 2 for path in paths(older, newer, [older]))
    } - known


@pytest.mark.parametrize("seed", range(12))
async def test_whatever_happens_the_open_ones_are_those_the_rule_asks_for(tmp_path, seed):
    dice = random.Random(seed)
    async with shelf(tmp_path) as one:
        pdfs = await one.editions("1", "2", "3", "4", pages=(SHEET,))
        relations, layers, carried, known = set(), {}, set(), set()
        for _ in range(30):
            older, newer = dice.sample(pdfs, 2)
            match dice.randrange(8):
                case 0 | 1 | 2 if (older, newer) not in relations:
                    await one.relate(newer, older)
                    relations.add((older, newer))
                case 3 if relations:
                    older, newer = dice.choice(sorted(relations))
                    await one.part(newer, older)
                    relations.discard((older, newer))
                case 4 | 5 if older not in layers:
                    layers[older] = await one.write(older, 1)
                case 6 if older in layers:
                    await one.write(older, layer=layers.pop(older), base=(1,))
                case 7 if there := await one.open():
                    pair, accepts = there[0], dice.random() < 0.5
                    [suggestion] = [row for row in await one.suggestions("open") if (row["proposed"]["from"], row["proposed"]["to"]) == pair]
                    decision = accepting(suggestion) if accepts else {"mutation_id": new_id(), "op": "suggestion.dismiss", "suggestion_id": suggestion["id"]}
                    assert await one.send(decision) == [APPLIED]
                    known.add(pair)
                    if accepts:
                        carried.add(pair)
            inked = {row["target_blob_sha256"] for row in (await one.bench.layers()).values() if row["has_ink"]}
            there = await one.open()
            assert len(there) == len(set(there)) and set(there) == expected(relations, inked, carried, known)


# With the rest of the Hub


async def test_a_serving_hub_finds_what_was_missed_at_its_next_maintenance(tmp_path, monkeypatch):
    async with serving(tmp_path, registry=build_registry(web_snapshots=False), config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
        one = Shelf(core, tmp_path, await add_device(core.db))
        old, new = await one.bench.put(papers(SHEET)), await one.bench.put(papers(SHEET, mark="2"))
        for data in (papers(SHEET), papers(SHEET, mark="2")):
            await one.hub.capture(("week3.pdf", data))

        async def ended():
            return await core.db.read(lambda snap: snap.execute("SELECT count(*) FROM processing_jobs WHERE state IN ('pending', 'running')").fetchone()[0]) == 0

        await until(ended)

        async def died(db):
            return 0

        with monkeypatch.context() as patched:
            patched.setattr(page_matches, "plan", died)
            await one.write(old, 1)
            await one.relate(new, old)
            assert await one.suggestions() == []
        await until(lambda: one.suggestions("open"))
        assert [row["proposed"] for row in await one.suggestions("open")] == [{"from": old, "to": new}]


async def test_from_two_files_of_a_lecture_to_ink_on_the_new_one(tmp_path):
    """The comparison of revisions, the user who takes its word, the suggestion, its card, the accept, the policy and the purge."""
    async with lecture_hub(tmp_path) as hub, admin_client(hub) as client:
        page_matches.register(hub.registry, Files(extractors.ALL))
        session = await hub.session()
        v1, v2 = (pdf_bytes([Page(text=text) for text in (each, "3주차 과제")]) for each in (V1, V2))
        old, new = [
            (await hub.document(session, data, name=name, created_at=at, policy=policy))["attachments"][0]["blob_sha256"]
            for data, name, at, policy in ((v1, "week3-slides.pdf", EARLY, "local_only"), (v2, "week3-slides-v2.pdf", LATE, "cloud_allowed"))
        ]
        await hub.settle()
        bench, pad = Bench(hub.core.db, hub.core.blobs), await add_device(hub.core.db)
        layer = new_id()
        assert await bench.write(pad, layer, old, 1, 2, page=2) == APPLIED
        await hub.settle()
        [revision] = revision_suggestions(await hub.suggestions())
        [comparison] = await hub.artifacts("comparison")
        calls, sends = len(hub.provider.calls), await rows(hub, "SELECT count(*) FROM audit_log WHERE event LIKE 'provider%'")
        policies = await effective(hub.core, [f"blob:{new}"]), await effective(hub.core, [f"blob:{old}"])

        async def accept(suggestion):
            address = f"/suggestions/{suggestion['id']}"
            form = {"mutation_id": MUTATION_ID.search((await client.get(address)).text)[1]}
            answer = (await submitted(client, address, f"{address}/accept", data=form))[1]
            await hub.settle()
            return answer

        await accept(revision)
        [carry] = [row for row in await hub.suggestions() if row["action"] == "carry_ink"]
        assert (carry["state"], carry["proposed"]) == ("open", {"from": old, "to": new})
        card = words(await client.get("/inbox"))
        assert "옛 판의 필기 1쪽" in card and "week3-slides.pdf" in card and "week3-slides-v2.pdf" in card

        answer = await accept(carry)
        assert answer.headers["location"] == f"/handwriting/{new}/pages/2"
        copied = await bench.layers()
        assert {each: (row["target_blob_sha256"], row["page_number"], row["ink"]) for each, row in copied.items()} == {
            layer: (old, 2, {1, 2}), copy_of(layer, new): (new, 2, {1, 2})}
        assert policies == ("cloud_allowed", "local_only")
        assert await effective(hub.core, [f"blob:{copied[copy_of(layer, new)]['strokes_blob']}"]) == "local_only"

        [match] = await hub.artifacts("page_match")
        assert match["subject_ref"] == comparison["subject_ref"] == f"blob:{new}"
        assert current_artifact(await hub.artifacts(), f"blob:{new}", "comparison") == comparison
        assert (len(hub.provider.calls), await rows(hub, "SELECT count(*) FROM audit_log WHERE event LIKE 'provider%'")) == (calls, sends)
        await hub.core.search.catch_up(hub.core.db, hub.core.blobs)
        assert match["id"] not in (await client.get("/search", params={"q": "every page is shown at the same size"})).text

        await purge.purge_blob(hub.core.db, hub.core.blobs, old, hooks=purge.PurgeHooks())
        await hub.settle()
        assert [row["target_blob_sha256"] for row in (await bench.layers()).values()] == [new]
        assert await effective(hub.core, [f"blob:{copied[copy_of(layer, new)]['strokes_blob']}"]) == "local_only"
        assert [row for row in await hub.suggestions() if row["action"] == "carry_ink"] == [] == await hub.artifacts("page_match")


async def rows(hub, sql, *params):
    return await hub.core.db.read(lambda snap: snap.execute(sql, params).fetchall())
