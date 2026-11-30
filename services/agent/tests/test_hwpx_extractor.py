"""The hwpx extractor (#7 decision 1): sections in spine order, headings by outline level alone, paragraphs, tables,
footnotes and equations, each block citing its doc_path."""

from dataclasses import replace

import malicious_files
import pytest
from extracted_bodies import stored
from hwp_files import (
    BODY,
    captioned_picture,
    captioned_table,
    cell,
    content_part,
    deflate_bomb,
    doctype_bomb,
    empty_rows,
    encrypted,
    equation,
    footnote,
    header_part,
    heading,
    hidden_comment,
    hwpx,
    ole,
    page_header,
    paragraph,
    picture,
    run,
    section,
    sub_list,
    table,
    table_paragraph,
    text,
    text_box,
)

from campuslife_hub.extract import flow
from campuslife_hub.extract import hwpx as reader
from campuslife_hub.extract.document import LIMIT_REACHED, OBJECTS_SKIPPED
from campuslife_hub.extract.protocol import Refused, Status

LIMITS = reader.LIMITS


def extracted(path, limits=LIMITS):
    return reader.extract(path, {}, limits)


def places(result):
    return [(block["block_type"], block.get("text"), block["refs"][0]["heading_path"], block["refs"][0]["block_index"]) for block in result.blocks]


def test_outline_levels_make_headings_and_the_doc_path_of_the_paragraphs_under_them(tmp_path):
    body = section(
        paragraph("실습 안내문"),
        heading(1, "1. 개요"),
        paragraph("이번 실습은 정렬입니다."),
        heading(2, "1.1 준비물"),
        paragraph("노트북"),
        paragraph("   "),
        heading(1, "2. 제출"),
        paragraph("금요일까지"),
    )

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert places(result) == [
        ("paragraph", "실습 안내문", [], 0),
        ("heading", "1. 개요", [], 1),
        ("paragraph", "이번 실습은 정렬입니다.", ["1. 개요"], 0),
        ("heading", "1.1 준비물", ["1. 개요"], 1),
        ("paragraph", "노트북", ["1. 개요", "1.1 준비물"], 0),
        ("heading", "2. 제출", [], 2),
        ("paragraph", "금요일까지", ["2. 제출"], 0),
    ]
    assert [block["payload"] for block in result.blocks if block["block_type"] == "heading"] == [{"level": 1}, {"level": 2}, {"level": 1}]
    assert (result.warnings, result.partial) == ([], False)
    stored(result)


def test_a_heading_level_is_the_outline_level_counted_from_one_however_deep(tmp_path):
    body = section(heading(1, "가"), heading(3, "다"), heading(7, "사"), heading(10, "차"), paragraph("본문"))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert [(block["block_type"], block.get("payload")) for block in result.blocks] == [
        ("heading", {"level": 1}), ("heading", {"level": 3}), ("heading", {"level": 7}), ("heading", {"level": 10}), ("paragraph", None),
    ]
    assert result.blocks[-1]["refs"][0]["heading_path"] == ["가", "다", "사", "차"]
    stored(result)


def test_only_an_outline_shape_makes_a_heading_not_numbering_size_or_a_number_in_the_text(tmp_path):
    header = header_part({0: ("NONE", 0), 1: ("NUMBER", 0), 2: ("BULLET", 0), 3: ("OUTLINE", 0), 4: ("OUTLINE", "x")})
    body = section(
        paragraph("1. 번호 같은 본문"), paragraph("번호 문단", shape=1), paragraph("글머리 문단", shape=2),
        paragraph("개요", shape=3), paragraph("수준이 숫자가 아님", shape=4), paragraph("모르는 모양", shape=99),
    )

    result = extracted(hwpx(tmp_path / "a.hwpx", [body], header=header))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [
        ("paragraph", "1. 번호 같은 본문"), ("paragraph", "번호 문단"), ("paragraph", "글머리 문단"),
        ("heading", "개요"), ("paragraph", "수준이 숫자가 아님"), ("paragraph", "모르는 모양"),
    ]


def test_a_document_without_outline_shapes_has_no_heading_path(tmp_path):
    body = section(paragraph("공지"), paragraph("내일 휴강입니다."))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body], header=header_part({0: ("NONE", 0)})))

    assert places(result) == [("paragraph", "공지", [], 0), ("paragraph", "내일 휴강입니다.", [], 1)]


def test_sections_are_read_in_the_order_of_the_spine_not_of_the_manifest_or_the_names(tmp_path):
    first, second = section(heading(1, "1부"), paragraph("가")), section(paragraph("나"))

    result = extracted(hwpx(tmp_path / "a.hwpx", [second, first], spine=["header", "section1", "section0"]))

    assert places(result) == [("heading", "1부", [], 0), ("paragraph", "가", ["1부"], 0), ("paragraph", "나", ["1부"], 1)]


def test_a_part_the_spine_does_not_name_is_not_read(tmp_path):
    result = extracted(hwpx(tmp_path / "a.hwpx", [section(paragraph("읽음")), section(paragraph("안 읽음"))], spine=["header", "section0"]))

    assert [block["text"] for block in result.blocks] == ["읽음"]


def test_a_paragraph_keeps_its_tabs_and_line_breaks_and_joins_its_runs(tmp_path):
    body = section(paragraph(run(text("이름")), run('<hp:t>:<hp:tab width="4000" leader="0" type="1"/>김<hp:lineBreak/>학번</hp:t>')))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert [block["text"] for block in result.blocks] == ["이름:\t김\n학번"]


def test_a_table_is_a_table_block_after_its_paragraph_its_merged_cells_written_at_their_top_left(tmp_path):
    rows = [
        [("주차", 0, 0), ("과제", 1, 0), ("비고", 2, 0)],
        [("1", 0, 1), ("정렬\t구현", 1, 1, 2, 1)],
        [("2", 0, 2, 1, 2), ("탐색", 1, 2), ("", 2, 2)],
        [("트리", 1, 3)],
    ]
    body = section(heading(1, "일정"), paragraph(text("아래 표를 보세요."), run(table(rows))), paragraph("끝"))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert places(result) == [
        ("heading", "일정", [], 0),
        ("paragraph", "아래 표를 보세요.", ["일정"], 0),
        ("table", "주차\t과제\t비고\n1\t정렬 구현\t\n2\t탐색\t\n\t트리\t", ["일정"], 1),
        ("paragraph", "끝", ["일정"], 2),
    ]
    stored(result)


def test_a_cells_paragraphs_join_and_a_table_inside_a_cell_is_flattened_into_it(tmp_path):
    inner = table([[("안", 0, 0), ("쪽", 1, 0)]])
    rows = [[cell(paragraph("첫 줄"), paragraph("둘째 줄"), paragraph(run(inner)), col=0, row=0), ("옆", 1, 0)]]

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph(rows))]))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [("table", "첫 줄 둘째 줄 안 쪽\t옆")]


def test_a_cell_addressed_past_the_column_bound_is_left_out_and_a_span_ends_there(tmp_path):
    last = flow.MAX_COLUMNS - 1
    rows = [[("가", 0, 0), ("끝", last, 0, 10, 1), ("넘침", last + 1, 0)], [("나", 0, 1)]]

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph(rows))]))

    first, second = result.blocks[0]["text"].split("\n")
    assert first.split("\t") == ["가", *[""] * (last - 1), "끝"]
    assert second.split("\t") == ["나", *[""] * last]


def test_cells_without_an_address_follow_one_another_and_one_addressed_behind_another_goes_after_it(tmp_path):
    unaddressed = '<hp:tc>' + sub_list(paragraph("{}")) + '</hp:tc>'
    rows = [[unaddressed.format("가"), unaddressed.format("나")], [("다", 1, 1), ("라", 0, 1)]]

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph(rows))]))

    assert result.blocks[0]["text"] == "가\t나\t\n\t다\t라"


def test_footnotes_and_equations_follow_their_paragraph_in_the_order_they_start(tmp_path):
    body = section(
        heading(1, "실습"),
        paragraph(text("평균을 구합니다"), footnote("표본 평균입니다.", "둘째 문단"), equation("bar x = {1} over {n} sum x_i"), text(".")),
        paragraph("다음"),
        paragraph(text("부록"), footnote("미주입니다.", kind="endNote")),
    )

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert places(result) == [
        ("heading", "실습", [], 0),
        ("paragraph", "평균을 구합니다.", ["실습"], 0),
        ("footnote", "표본 평균입니다.\n둘째 문단", ["실습"], 1),
        ("equation", "bar x = {1} over {n} sum x_i", ["실습"], 2),
        ("paragraph", "다음", ["실습"], 3),
        ("paragraph", "부록", ["실습"], 4),
        ("footnote", "미주입니다.", ["실습"], 5),
    ]
    stored(result)


def test_a_footnote_or_equation_inside_a_table_comes_after_the_table(tmp_path):
    rows = [[cell(paragraph(text("값"), footnote("단위는 초")), col=0, row=0), cell(paragraph(equation("x^2")), col=1, row=0)]]

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph(rows))]))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [("table", "값\t"), ("footnote", "단위는 초"), ("equation", "x^2")]


def test_an_empty_footnote_or_equation_adds_no_block(tmp_path):
    result = extracted(hwpx(tmp_path / "a.hwpx", [section(paragraph(text("본문"), footnote(" "), equation("")))]))

    assert [block["block_type"] for block in result.blocks] == ["paragraph"]


def test_a_text_box_is_read_after_its_paragraph_and_into_a_cell_it_sits_in(tmp_path):
    rows = [[cell(paragraph(text("칸"), text_box("상자 안")), col=0, row=0)]]
    body = section(paragraph(text("본문"), text_box("글상자 첫째", "글상자 둘째")), table_paragraph(rows))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [
        ("paragraph", "본문"), ("paragraph", "글상자 첫째"), ("paragraph", "글상자 둘째"), ("table", "칸 상자 안"),
    ]


def test_headers_footers_hidden_comments_and_field_instructions_are_left_out_with_all_they_hold(tmp_path):
    def holding(value):
        return paragraph(text(value), equation("y"), picture())

    field = run(
        '<hp:ctrl><hp:fieldBegin type="HYPERLINK" name=""><hp:parameters><hp:stringParam name="Path">https://campuslife.invalid/</hp:stringParam>'
        f'</hp:parameters>{sub_list(holding("필드 안"))}</hp:fieldBegin></hp:ctrl>'
    )
    body = section(
        paragraph(page_header(holding("머리말")), page_header(holding("꼬리말"), kind="footer"), text("본문")),
        paragraph(text("링크"), field, text(" 끝")),
        paragraph(hidden_comment(holding("숨은 설명")), text("둘째")),
        paragraph(run('<hp:ctrl><hp:autoNum num="3" numType="PAGE"/></hp:ctrl>'), text("쪽")),
    )

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [("paragraph", "본문"), ("paragraph", "링크 끝"), ("paragraph", "둘째"), ("paragraph", "쪽")]
    assert result.warnings == []


def test_text_outside_a_runs_text_is_not_the_paragraphs(tmp_path):
    indented = '<hp:p paraPrIDRef="0">\n  <hp:run charPrIDRef="0">\n    <hp:t>본문</hp:t>\n  </hp:run>\n</hp:p>'

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(indented, paragraph(text("그림"), picture(), equation("x+1")))]))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [("paragraph", "본문"), ("paragraph", "그림"), ("equation", "x+1")]


def test_a_cell_spanning_columns_no_other_cell_starts_in_keeps_their_places(tmp_path):
    rows = [[("제목", 0, 0, 2, 1)], [("본문", 0, 1, 2, 1)]]

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph(rows))]))

    assert result.blocks[0]["text"] == "제목\t\n본문\t"


def test_once_reading_stops_the_parts_after_are_not_read(tmp_path):
    result = extracted(hwpx(tmp_path / "a.hwpx", [section(paragraph("가"), paragraph("나")), b"<hs:sec"]), replace(LIMITS, max_blocks=1))

    assert ([block["text"] for block in result.blocks], result.partial) == (["가"], True)


def test_pictures_and_ole_objects_are_left_out_with_objects_skipped(tmp_path):
    body = section(paragraph(text("그림 아래"), picture()), paragraph(ole()))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert [block["text"] for block in result.blocks] == ["그림 아래"]
    assert (result.warnings, result.partial) == ([OBJECTS_SKIPPED], False)
    stored(result)


def test_names_of_a_later_hangul_namespace_read_as_the_same_elements(tmp_path):
    later = section(heading(1, "제목"), paragraph("본문")).replace("hwpml/2011/paragraph", "hwpml/2016/paragraph")

    assert extracted(hwpx(tmp_path / "a.hwpx", [later])).blocks == extracted(hwpx(tmp_path / "b.hwpx", [section(heading(1, "제목"), paragraph("본문"))])).blocks


def refusal(path, reason, limits=LIMITS):
    with pytest.raises(Refused, match=reason) as refused:
        extracted(path, limits)
    return refused.value.status


DOCUMENT = section(paragraph("본문"))


@pytest.mark.parametrize("part", ["Contents/section0.xml", "Contents/header.xml", "Contents/content.hpf", "META-INF/manifest.xml"])
def test_a_document_type_declaration_in_any_part_it_reads_is_unsafe_input_before_any_entity_expands(tmp_path, part):
    assert refusal(hwpx(tmp_path / "a.hwpx", [DOCUMENT], parts={part: doctype_bomb()}), "document type") is Status.UNSAFE_INPUT


def test_a_document_the_manifest_says_is_encrypted_needs_a_password(tmp_path):
    assert refusal(encrypted(tmp_path / "a.hwpx"), "encrypted") is Status.PASSWORD_REQUIRED


def test_a_manifest_without_encryption_reads_the_document(tmp_path):
    assert [block["text"] for block in extracted(hwpx(tmp_path / "a.hwpx", [DOCUMENT])).blocks] == ["본문"]


def test_a_section_that_deflates_past_the_ratio_is_unsafe_input(tmp_path):
    assert refusal(deflate_bomb(tmp_path / "a.hwpx"), "inflates more than") is Status.UNSAFE_INPUT


def test_an_encrypted_zip_member_needs_a_password(tmp_path):
    assert refusal(malicious_files.encrypted_member(tmp_path / "a.hwpx"), "is encrypted") is Status.PASSWORD_REQUIRED


@pytest.mark.parametrize(
    ("make", "reason"),
    [
        (lambda path: hwpx(path, [DOCUMENT], spine=None), "no spine"),
        (lambda path: hwpx(path, [DOCUMENT], spine=["header"]), "no section"),
        (lambda path: hwpx(path, [DOCUMENT], spine=["header", "section0", "section9"]), "does not list"),
        (lambda path: hwpx(path, [DOCUMENT], parts={"Contents/content.hpf": content_part([("section0", "Contents/gone.xml")], ["section0"])}), "does not hold"),
        (lambda path: malicious_files.hwpx(path), "no Contents/content.hpf"),
        (lambda path: hwpx(path, [b"<hs:sec"]), "does not parse"),
        (lambda path: path.write_bytes(b"PK\x03\x04 not a zip") and path, "not a readable ZIP"),
    ],
    ids=["no spine", "a spine without a section", "a spine naming an unlisted item", "an item naming a missing part", "no package part", "a section that is no XML", "no ZIP"],
)
def test_a_package_without_a_readable_spine_and_section_is_corrupt(tmp_path, make, reason):
    with pytest.raises(Refused, match=reason) as refused:
        extracted(make(tmp_path / "a.hwpx"))

    assert refused.value.status is Status.CORRUPT


def test_an_href_beside_the_package_part_is_read_too(tmp_path):
    package = content_part([("header", "header.xml"), ("section0", "section0.xml")], ["header", "section0"])

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(heading(1, "제목"), paragraph("본문"))], parts={"Contents/content.hpf": package}))

    assert places(result) == [("heading", "제목", [], 0), ("paragraph", "본문", ["제목"], 0)]


def test_reading_stops_at_max_blocks_partial(tmp_path):
    body = section(*(paragraph(f"문단 {number}") for number in range(10)), footnote("각주"))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body, section(paragraph("다음 구역"))]), replace(LIMITS, max_blocks=4))

    assert [block["text"] for block in result.blocks] == ["문단 0", "문단 1", "문단 2", "문단 3"]
    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)


def test_reading_stops_at_max_text_chars_inside_a_footnote_partial(tmp_path):
    body = section(paragraph(text("가나다"), footnote("라마바사아"), equation("x")), paragraph("뒤"))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]), replace(LIMITS, max_text_chars=5))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [("paragraph", "가나다"), ("footnote", "라마")]
    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)


def test_a_spine_part_that_is_neither_head_nor_section_is_passed_over(tmp_path):
    items = [("header", "Contents/header.xml"), ("settings", "settings.xml"), ("section0", "Contents/section0.xml")]
    settings = '<?xml version="1.0" encoding="UTF-8"?><ha:HWPApplicationSetting xmlns:ha="http://www.hancom.co.kr/hwpml/2011/app"><hp:p xmlns:hp="http://www.hancom.co.kr/hwpml/2011/paragraph"><hp:run><hp:t>설정</hp:t></hp:run></hp:p></ha:HWPApplicationSetting>'
    parts = {"settings.xml": settings, "Contents/content.hpf": content_part(items, ["header", "settings", "section0"])}

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(heading(1, "제목"))], parts=parts))

    assert [block["text"] for block in result.blocks] == ["제목"]


def test_the_manifest_is_read_before_the_package_part_an_encrypted_document_hides(tmp_path):
    assert refusal(encrypted(tmp_path / "a.hwpx", package=True), "manifest says") is Status.PASSWORD_REQUIRED


def test_a_table_of_empty_rows_under_a_wide_one_stops_where_its_text_is_cut(tmp_path):
    result = extracted(empty_rows(tmp_path / "a.hwpx", rows=20_000), replace(LIMITS, max_text_chars=300_000))

    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)
    assert sum(len(block["text"]) for block in result.blocks) == 300_000
    assert {block["block_type"] for block in result.blocks} == {"table"}
    assert result.blocks[0]["text"].startswith("\t" * 255 + "끝\n" + "\t" * 255 + "\n")


def test_a_section_the_spine_names_again_is_read_once(tmp_path):
    result = extracted(hwpx(tmp_path / "a.hwpx", [section(paragraph("한 번"))], spine=["header", "section0", "section0", "section0"]))

    assert [block["text"] for block in result.blocks] == ["한 번"]


def test_a_cell_addressed_past_the_bound_adds_no_column_and_moves_none_after_it(tmp_path):
    rows = [[("가", 0, 0), ("넘침", 300, 0), ("나", 1, 0)], [("다", 0, 1), ("라", 1, 1)]]

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph(rows))]))

    assert result.blocks[0]["text"] == "가\t나\n다\t라"


def test_the_captions_of_a_table_and_a_picture_are_paragraphs_after_them(tmp_path):
    rows = [[("주차", 0, 0), ("과제", 1, 0)], [("1", 0, 1), ("정렬", 1, 1)]]
    inner = [[cell(paragraph(text("칸"), run(captioned_picture("칸 그림"))), col=0, row=0)]]
    body = section(
        heading(1, "과제"),
        paragraph(run(captioned_table(rows, "표 1. 주차별 과제"))),
        paragraph(text("아래 그림"), run(captioned_picture("그림 1. 정렬 과정")), text(" 참고")),
        table_paragraph(inner),
    )

    result = extracted(hwpx(tmp_path / "a.hwpx", [body]))

    assert places(result) == [
        ("heading", "과제", [], 0),
        ("table", "주차\t과제\n1\t정렬", ["과제"], 0),
        ("paragraph", "표 1. 주차별 과제", ["과제"], 1),
        ("paragraph", "아래 그림 참고", ["과제"], 2),
        ("paragraph", "그림 1. 정렬 과정", ["과제"], 3),
        ("table", "칸 칸 그림", ["과제"], 4),
    ]
    assert result.warnings == [OBJECTS_SKIPPED]
    stored(result)


def test_a_part_whose_name_another_member_repeats_in_other_case_is_corrupt(tmp_path):
    path = hwpx(tmp_path / "a.hwpx", [section(paragraph("본문"))], parts={"contents/SECTION0.xml": section(paragraph("가린 본문"))})

    with pytest.raises(Refused, match="in other case") as refused:
        extracted(path)

    assert refused.value.status is Status.CORRUPT


def test_a_part_named_in_other_case_is_read_when_no_other_member_shares_its_name(tmp_path):
    package = content_part([("header", "contents/HEADER.xml"), ("section0", "CONTENTS/section0.XML")], ["header", "section0"])

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(heading(1, "제목"))], parts={"Contents/content.hpf": package}))

    assert [(block["block_type"], block["text"]) for block in result.blocks] == [("heading", "제목")]


def test_a_package_part_in_the_opf_namespace_without_its_trailing_slash_reads_alike(tmp_path):
    items = [("header", "Contents/header.xml"), ("section0", "Contents/section0.xml")]
    package = content_part(items, ["section0"]).replace("http://www.idpf.org/2007/opf/", "http://www.idpf.org/2007/opf")

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(paragraph("본문"))], parts={"Contents/content.hpf": package}))

    assert [block["text"] for block in result.blocks] == ["본문"]


def test_a_paragraph_keeps_no_more_text_than_reading_could_return():
    """Memory only: the output is cut at max_text_chars whatever a paragraph holds, so this is not seen in a result."""
    paragraph_text = flow._Text(max_chars=5)
    for piece in ["가나다", "라마바", "사아자", "차카타"]:
        paragraph_text.add(piece)

    assert paragraph_text.text == "가나다라마바"


def test_a_table_keeps_no_rows_past_the_text_reading_could_return():
    """Memory only, as for a paragraph: the rows after the cut are never written out."""
    table = flow._Table(max_chars=10)
    for number in range(100):
        table.next_row()
        table.place(flow._Cell(pieces=[f"{number:03}"], column=0))
        table.place(flow._Cell(pieces=["값"], column=1))
    table.end_row()

    assert table.lines == ["000\t값", "001\t값"]


def test_a_paragraph_without_a_shape_reference_takes_the_shape_whose_id_is_empty(tmp_path):
    """As before the flow was shared with HWP: a missing paraPrIDRef looks up the shape of id ""."""
    header = header_part({"": ("OUTLINE", 0), BODY: ("NONE", 0)})
    body = section('<hp:p id="0">' + run(text("모양 없는 제목")) + "</hp:p>", paragraph("본문"))

    result = extracted(hwpx(tmp_path / "a.hwpx", [body], header=header))

    assert places(result) == [("heading", "모양 없는 제목", [], 0), ("paragraph", "본문", ["모양 없는 제목"], 0)]


def test_a_later_cell_address_that_is_no_number_clears_the_one_before(tmp_path):
    """As before the flow was shared with HWP: the last cellAddr of a cell is its address, unreadable or not."""
    cell_markup = cell(paragraph("칸"), col=1, row=0).replace("<hp:cellSpan", '<hp:cellAddr colAddr="x" rowAddr="0"/><hp:cellSpan')

    result = extracted(hwpx(tmp_path / "a.hwpx", [section(table_paragraph([[cell_markup]]))]))

    assert result.blocks[0]["text"] == "칸"
