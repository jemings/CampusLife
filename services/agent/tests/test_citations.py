"""Citation aliases (#8 decision 6, D13): a prompt names each block it holds by a short alias, and the Hub maps what
the model cites back to those blocks' Locators, refusing anything the prompt did not hold."""

import pytest

from campuslife_hub import citations
from campuslife_hub.citations import CitationRefused

PDF = "a" * 64
PAGE_1 = {"v": 1, "kind": "pdf_page", "blob": PDF, "page": 1}
PAGE_2 = {"v": 1, "kind": "pdf_page", "blob": PDF, "page": 2}
SPOKEN = {"v": 1, "kind": "media_time", "blob": "b" * 64, "start_ms": 0, "end_ms": 30_000}
EXTRACTION = "0f8fad5b-d9cb-469f-a165-70867728950e"
TRANSCRIPT = "6ba7b811-9dad-41d1-80b4-00c04fd430c8"
BLOCK = "c" * 64
"""The same block id in two Artifacts: ids are unique within one body only."""


def held():
    return citations.allowed([
        (EXTRACTION, {"id": BLOCK, "block_type": "page", "text": "1쪽", "refs": [PAGE_1]}),
        (EXTRACTION, {"id": "d" * 64, "block_type": "page", "text": "2쪽", "refs": [PAGE_2]}),
        (TRANSCRIPT, {"id": BLOCK, "block_type": "paragraph", "text": "말", "refs": [SPOKEN]}),
    ])


def test_each_block_a_prompt_holds_gets_a_short_alias_in_prompt_order():
    allowed = held()

    assert [allowed.mark(EXTRACTION, BLOCK), allowed.mark(EXTRACTION, "d" * 64), allowed.mark(TRANSCRIPT, BLOCK)] == ["[B:1]", "[B:2]", "[B:3]"]


def test_a_block_put_in_twice_keeps_its_first_alias():
    block = {"id": BLOCK, "block_type": "page", "text": "1쪽", "refs": [PAGE_1]}
    allowed = citations.allowed([(EXTRACTION, block), (EXTRACTION, block), (TRANSCRIPT, {**block, "refs": [SPOKEN]})])

    assert [allowed.mark(EXTRACTION, BLOCK), allowed.mark(TRANSCRIPT, BLOCK)] == ["[B:1]", "[B:2]"]


def test_the_cited_aliases_map_to_the_locators_of_their_blocks_each_once_in_order():
    assert citations.resolve(["B:3", "B:1", "B:3"], held()) == [SPOKEN, PAGE_1]


def test_marks_in_text_are_read_in_order_and_a_misshapen_one_is_read_as_it_is():
    """What looks like a mark is read whole, so resolve() refuses a misshapen one rather than leave it in the text."""
    assert citations.marks("판서[B:2]와 설명[B:3][B:2]. [b:1] [B:01] B:1 [B: 4, B:5]") == ["B:2", "B:3", "B:2", "B:01", "B: 4, B:5"]


@pytest.mark.parametrize("text", ["see [B:0]", "see [B:01]", "see [B:1234567]", "see [B:2, B:3]", "see [B: 1]", "see [ B:1]"])
def test_a_mark_shaped_citation_the_prompt_did_not_hold_is_refused(text):
    """Decision 6: the prompt names each block [B:n], one alias a mark; a mark of any other shape, a list among them,
    is refused as one the prompt did not hold."""
    with pytest.raises(CitationRefused):
        citations.resolve(citations.marks(f"[B:1] {text}"), held())


@pytest.mark.parametrize("cited", ["B:4", "B:0", "B:01", "b:1", BLOCK, "[B:1]", "", "B:1 "])
def test_an_alias_the_prompt_did_not_hold_is_refused(cited):
    with pytest.raises(CitationRefused):
        citations.resolve(["B:1", cited], held())


def test_nothing_cited_is_no_locator():
    assert citations.resolve([], held()) == []


def test_a_cited_block_without_evidence_gives_no_locator():
    allowed = citations.allowed([(EXTRACTION, {"id": BLOCK, "block_type": "heading", "text": "제목", "refs": []})])

    assert citations.resolve(["B:1"], allowed) == []


def test_the_locators_given_back_are_copies():
    allowed = held()

    citations.resolve(["B:1"], allowed)[0]["page"] = 99

    assert citations.resolve(["B:1"], allowed) == [PAGE_1]
