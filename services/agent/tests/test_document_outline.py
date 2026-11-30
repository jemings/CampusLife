"""document.Outline, the place and limit rules every document extractor shares (#6, the extractor issues' common decision)."""

from campuslife_hub.extract.document import Outline
from campuslife_hub.extract.limits import Limits


def places(outline):
    return [
        (block["block_type"], block.get("text"), block["refs"][0].get("heading_path"), block["refs"][0].get("block_index"))
        for block in outline.result.blocks
    ]


def test_a_heading_closes_the_headings_of_its_level_and_deeper():
    outline = Outline(Limits())
    outline.heading(1, "1장")
    outline.heading(2, "1.1")
    outline.block("paragraph", "가")
    outline.heading(2, "1.2")
    outline.block("paragraph", "나")
    outline.heading(1, "2장")
    outline.block("table", "다\t라")

    assert places(outline) == [
        ("heading", "1장", [], 0),
        ("heading", "1.1", ["1장"], 0),
        ("paragraph", "가", ["1장", "1.1"], 0),
        ("heading", "1.2", ["1장"], 1),
        ("paragraph", "나", ["1장", "1.2"], 0),
        ("heading", "2장", [], 1),
        ("table", "다\t라", ["2장"], 0),
    ]
    assert [block.get("payload") for block in outline.result.blocks if block["block_type"] == "heading"] == [
        {"level": 1}, {"level": 2}, {"level": 2}, {"level": 1}
    ]


def test_a_block_with_its_own_ref_is_not_counted_under_the_headings():
    outline = Outline(Limits())
    outline.block("page", None, ref={"kind": "pdf_page", "page": 1})
    outline.block("paragraph", "첫 문단")
    outline.block("notes", "노트", ref={"kind": "slide", "slide": 2})
    outline.block("paragraph", "둘째 문단")

    assert [block["refs"] for block in outline.result.blocks] == [
        [{"kind": "pdf_page", "page": 1}],
        [{"kind": "doc_path", "heading_path": [], "block_index": 0}],
        [{"kind": "slide", "slide": 2}],
        [{"kind": "doc_path", "heading_path": [], "block_index": 1}],
    ]
    assert "text" not in outline.result.blocks[0]
    assert not outline.result.partial and outline.result.warnings == []


def test_a_long_block_is_cut_into_pieces_each_with_the_payload():
    outline = Outline(Limits(max_block_text_chars=3))
    outline.block("table_row", "가나다라마", payload={"formulas": {"B1": "A1"}}, ref={"kind": "document"})

    assert [(block["text"], block["payload"]) for block in outline.result.blocks] == [
        ("가나다", {"formulas": {"B1": "A1"}}), ("라마", {"formulas": {"B1": "A1"}})
    ]


def test_reading_stops_at_max_blocks_and_adds_nothing_after():
    outline = Outline(Limits(max_blocks=2))

    assert [outline.block("paragraph", "가"), outline.block("paragraph", "나"), outline.block("paragraph", "다"), outline.heading(1, "라")] == [
        True, True, False, False
    ]
    assert [block["text"] for block in outline.result.blocks] == ["가", "나"]
    assert outline.result.partial and outline.result.warnings == ["limit_reached"]


def test_reading_stops_inside_a_block_at_max_text_chars():
    outline = Outline(Limits(max_text_chars=4))

    assert outline.block("paragraph", "가나") and not outline.block("paragraph", "다라마")
    assert not outline.block("page", None, ref={"kind": "pdf_page", "page": 1})
    assert [block["text"] for block in outline.result.blocks] == ["가나", "다라"]
    assert outline.result.partial and outline.result.warnings == ["limit_reached"]


def test_a_block_that_spends_the_last_characters_is_whole_and_the_next_adds_nothing():
    outline = Outline(Limits(max_text_chars=4))

    assert outline.block("paragraph", "가나다라")
    assert not outline.block("paragraph", "마")
    assert [block["text"] for block in outline.result.blocks] == ["가나다라"]
    assert outline.result.partial and outline.result.warnings == ["limit_reached"]


def test_a_heading_cut_at_the_limit_opens_no_section():
    outline = Outline(Limits(max_text_chars=3))

    assert not outline.heading(1, "제목입니다")
    assert outline.result.blocks == [
        {"block_type": "heading", "text": "제목입", "refs": [{"kind": "doc_path", "heading_path": [], "block_index": 0}], "payload": {"level": 1}}
    ]


def test_an_empty_heading_is_left_out_and_closes_nothing():
    outline = Outline(Limits())
    outline.heading(1, "장")
    outline.heading(2, "절")

    assert outline.heading(1, " \t ")
    outline.block("paragraph", "본문")

    assert [(block["block_type"], block["refs"][0]["heading_path"]) for block in outline.result.blocks] == [
        ("heading", []), ("heading", ["장"]), ("paragraph", ["장", "절"]),
    ]


def test_a_heading_longer_than_a_block_is_cut_and_names_its_section_as_cut():
    outline = Outline(Limits(max_block_text_chars=3))

    assert outline.heading(1, "제목입니다")
    outline.block("paragraph", "본문")

    assert [(block["text"], block["refs"][0]["heading_path"]) for block in outline.result.blocks] == [("제목입", []), ("본문", ["제목입"])]
    assert not outline.result.partial


def test_a_table_is_its_rows_by_line_feeds_and_cells_by_tabs_with_breaks_inside_a_cell_as_spaces():
    outline = Outline(Limits())

    outline.table([["주차", "주제"], ["1", "트리\t구조\r\n와 그래프"], ["", "끝"]])

    assert places(outline) == [("table", "주차\t주제\n1\t트리 구조 와 그래프\n\t끝", [], 0)]
    assert "payload" not in outline.result.blocks[0]


def test_a_long_table_is_split_between_rows():
    outline = Outline(Limits(max_block_text_chars=7))

    outline.table([["가", "나"], ["다", "라"], ["마", "바"], ["사아자차카타파하"]])

    assert [block["text"] for block in outline.result.blocks] == ["가\t나\n다\t라", "마\t바", "사아자차카타파", "하"]
    assert [block["refs"][0]["block_index"] for block in outline.result.blocks] == [0, 1, 2, 3]


def test_a_table_of_empty_cells_alone_adds_no_block():
    outline = Outline(Limits())

    assert outline.table([["", " "], []])
    assert outline.result.blocks == []


def test_a_table_and_a_heading_may_cite_their_own_place():
    outline = Outline(Limits())
    slide = {"kind": "slide", "slide": 3}

    outline.heading(1, "3강", ref=slide)
    outline.table([["a"]], ref=slide)
    outline.block("paragraph", "doc")

    assert [block["refs"] for block in outline.result.blocks] == [[slide], [slide], [{"kind": "doc_path", "heading_path": ["3강"], "block_index": 0}]]


def test_a_payload_may_go_with_the_first_piece_alone():
    outline = Outline(Limits(max_block_text_chars=3))

    outline.block("table_row", "가나다라", payload={"formulas": {"B1": "A1"}}, ref={"kind": "document"}, payload_on_first_piece=True)

    assert [block.get("payload") for block in outline.result.blocks] == [{"formulas": {"B1": "A1"}}, None]


def test_whole_says_whether_a_text_would_go_in_uncut():
    outline = Outline(Limits(max_block_text_chars=4, max_text_chars=6))

    assert outline.whole("가나다라") and not outline.whole("가나다라마")
    outline.block("paragraph", "가나다")
    assert outline.whole("가나다") and not outline.whole("가나다라")
