"""The docx extractor (#6): headings by outline level, paragraphs and tables, each block citing its doc_path."""

from dataclasses import replace

import pytest
from extracted_bodies import stored
from office_files import DOCM_MAIN, HEADING_STYLES, corrupt_member, docx, macro_members, paragraph

import malicious_files
from campuslife_hub.extract import docx as reader
from campuslife_hub.extract.document import LIMIT_REACHED, OBJECTS_SKIPPED
from campuslife_hub.extract.protocol import Refused, Status

LIMITS = reader.LIMITS


def extracted(path, limits=LIMITS):
    return reader.extract(path, {}, limits)


def places(result):
    return [(block["block_type"], block.get("text"), block["refs"][0]["heading_path"], block["refs"][0]["block_index"]) for block in result.blocks]


def texts(result):
    return [block.get("text") for block in result.blocks]


LECTURE = (
    paragraph("강의 안내")
    + paragraph("1장 트리", "Heading1")
    + paragraph("트리는 계층 구조입니다.")
    + paragraph("1.1 이진 트리", "Heading2")
    + paragraph("자식이 둘 이하입니다.")
    + paragraph("   ")
    + paragraph("2장 그래프", "Heading1")
    + paragraph("정점과 간선")
)


def test_headings_by_their_styles_outline_level_make_the_doc_path_of_the_blocks_under_them(tmp_path):
    result = extracted(docx(tmp_path / "a.docx", LECTURE))

    assert places(result) == [
        ("paragraph", "강의 안내", [], 0),
        ("heading", "1장 트리", [], 1),
        ("paragraph", "트리는 계층 구조입니다.", ["1장 트리"], 0),
        ("heading", "1.1 이진 트리", ["1장 트리"], 1),
        ("paragraph", "자식이 둘 이하입니다.", ["1장 트리", "1.1 이진 트리"], 0),
        ("heading", "2장 그래프", [], 2),
        ("paragraph", "정점과 간선", ["2장 그래프"], 0),
    ]
    assert [block.get("payload") for block in result.blocks if block["block_type"] == "heading"] == [{"level": 1}, {"level": 2}, {"level": 1}]
    assert (result.warnings, result.partial) == ([], False)
    stored(result)


def test_a_strict_document_reads_as_a_transitional_one(tmp_path):
    (tmp_path / "s").mkdir()

    assert extracted(docx(tmp_path / "s" / "a.docx", LECTURE, strict=True)).blocks == extracted(docx(tmp_path / "a.docx", LECTURE)).blocks


def test_a_heading_level_comes_from_a_direct_outline_level_a_built_in_heading_name_or_the_style_it_is_based_on(tmp_path):
    styles = HEADING_STYLES + (
        '<w:style w:type="paragraph" w:styleId="제목3"><w:name w:val="Heading 3"/></w:style>'
        '<w:style w:type="paragraph" w:styleId="Mine"><w:name w:val="My heading"/><w:basedOn w:val="Heading2"/></w:style>'
        '<w:style w:type="paragraph" w:styleId="Loop1"><w:name w:val="a"/><w:basedOn w:val="Loop2"/></w:style>'
        '<w:style w:type="paragraph" w:styleId="Loop2"><w:name w:val="b"/><w:basedOn w:val="Loop1"/></w:style>'
        '<w:style w:type="paragraph" w:styleId="Body"><w:name w:val="Body"/><w:basedOn w:val="Heading1"/><w:pPr><w:outlineLvl w:val="9"/></w:pPr></w:style>'
    )
    body = (
        paragraph("이름으로", "제목3") + paragraph("물려받아", "Mine") + paragraph("고리", "Loop1") + paragraph("본문 수준", "Body")
        + '<w:p><w:pPr><w:outlineLvl w:val="0"/></w:pPr><w:r><w:t>직접</w:t></w:r></w:p>'
        + paragraph("모르는 스타일", "Nowhere")
    )

    result = extracted(docx(tmp_path / "a.docx", body, styles=styles))

    assert [(block["block_type"], block.get("payload")) for block in result.blocks] == [
        ("heading", {"level": 3}), ("heading", {"level": 2}), ("paragraph", None), ("paragraph", None), ("heading", {"level": 1}), ("paragraph", None),
    ]


def test_runs_join_with_tabs_and_breaks_and_deleted_or_moved_away_text_and_field_codes_are_left_out(tmp_path):
    body = (
        '<w:p><w:r><w:t>가</w:t><w:tab/><w:t>나</w:t><w:br/><w:t>다</w:t></w:r>'
        '<w:hyperlink r:id="rIdLink"><w:r><w:t>링크</w:t></w:r></w:hyperlink>'
        '<w:del><w:r><w:delText>지운 글</w:delText></w:r></w:del><w:ins><w:r><w:t>넣은 글</w:t></w:r></w:ins>'
        '<w:moveFrom><w:r><w:t>옮기기 전</w:t></w:r></w:moveFrom>'
        '<w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText>PAGE</w:instrText></w:r><w:r><w:t>3</w:t></w:r>'
        '<w:pPr><w:tabs><w:tab w:val="left" w:pos="100"/></w:tabs></w:pPr></w:p>'
    )

    result = extracted(docx(tmp_path / "a.docx", body, document_relationships=[("rIdLink", "hyperlink", "https://example.invalid/", "External")]))

    assert texts(result) == ["가\t나\n다링크넣은 글3"]


def test_a_table_is_one_block_of_rows_and_cells_with_a_merged_cell_written_once(tmp_path):
    cell = lambda text, properties="": f"<w:tc><w:tcPr>{properties}</w:tcPr>{text}</w:tc>"
    nested = f"<w:tbl>{'<w:tr>' + cell(paragraph('안1')) + cell(paragraph('안2')) + '</w:tr>'}</w:tbl>"
    table = (
        "<w:tbl><w:tblPr/>"
        f"<w:tr>{cell(paragraph('주차', 'Heading1'))}{cell(paragraph('주제'))}{cell(paragraph('비고'))}</w:tr>"
        f"<w:tr>{cell(paragraph('1') + paragraph('둘째 줄'), '<w:vMerge w:val=\"restart\"/>')}{cell(paragraph('합친 칸'), '<w:gridSpan w:val=\"2\"/>')}</w:tr>"
        f"<w:tr>{cell(paragraph('가려진'), '<w:vMerge/>')}{cell(nested)}{cell('<w:p><w:r><w:t>탭</w:t><w:tab/><w:t>칸</w:t></w:r></w:p>')}</w:tr>"
        "</w:tbl>"
    )

    result = extracted(docx(tmp_path / "a.docx", paragraph("표 앞") + table + paragraph("표 뒤")))

    assert places(result) == [
        ("paragraph", "표 앞", [], 0),
        ("table", "주차\t주제\t비고\n1 둘째 줄\t합친 칸\t\n\t안1 안2\t탭 칸", [], 1),
        ("paragraph", "표 뒤", [], 2),
    ]
    assert "payload" not in result.blocks[1]
    stored(result)


def test_content_controls_are_read_through(tmp_path):
    body = f"<w:sdt><w:sdtPr/><w:sdtContent>{paragraph('제출 일정', 'Heading1')}{paragraph('금요일')}</w:sdtContent></w:sdt>"

    assert places(extracted(docx(tmp_path / "a.docx", body))) == [("heading", "제출 일정", [], 0), ("paragraph", "금요일", ["제출 일정"], 0)]


TEXT_BOX = (
    '<w:p><w:r><w:t>앵커 문단</w:t></w:r><w:r><mc:AlternateContent>'
    '<mc:Choice Requires="wps"><w:drawing><wp:anchor><a:graphic><a:graphicData><wps:wsp><wps:txbx><w:txbxContent>'
    '<w:p><w:r><w:t>글상자 안</w:t></w:r></w:p></w:txbxContent></wps:txbx></wps:wsp></a:graphicData></a:graphic></wp:anchor></w:drawing></mc:Choice>'
    '<mc:Fallback><w:pict><v:shape><v:textbox><w:txbxContent><w:p><w:r><w:t>글상자 안</w:t></w:r></w:p></w:txbxContent></v:textbox></v:shape></w:pict></mc:Fallback>'
    '</mc:AlternateContent></w:r></w:p>'
)


def test_a_text_box_is_read_once_from_the_first_branch_after_the_paragraph_it_is_anchored_in(tmp_path):
    result = extracted(docx(tmp_path / "a.docx", TEXT_BOX + paragraph("다음")))

    assert places(result) == [("paragraph", "앵커 문단", [], 0), ("paragraph", "글상자 안", [], 1), ("paragraph", "다음", [], 2)]
    assert result.warnings == []


@pytest.mark.parametrize(
    "drawing",
    [
        '<w:drawing><wp:inline><a:graphic><a:graphicData><pic:pic><pic:blipFill><a:blip r:embed="rIdImage"/></pic:blipFill></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing>',
        '<w:object><v:shape><v:imagedata r:id="rIdImage"/></v:shape></w:object>',
        '<w:drawing><wp:inline><a:graphic><a:graphicData><c:chart r:id="rIdChart"/></a:graphicData></a:graphic></wp:inline></w:drawing>',
    ],
)
def test_an_image_chart_or_embedded_object_is_left_out_with_a_warning(tmp_path, drawing):
    result = extracted(docx(tmp_path / "a.docx", f"<w:p><w:r><w:t>그림 1</w:t></w:r><w:r>{drawing}</w:r></w:p>"))

    assert texts(result) == ["그림 1"]
    assert result.warnings == [OBJECTS_SKIPPED]
    stored(result)


def test_a_macro_project_and_external_relationships_are_never_read(tmp_path):
    """Decision 8: the macro member fails its CRC if anything reads it, and the external template is never fetched."""
    external = [("rIdLink", "hyperlink", "https://example.invalid/x", "External"), ("rIdTemplate", "attachedTemplate", "file:///C:/evil.dotm", "External")]
    path = docx(tmp_path / "a.docm", paragraph("매크로 문서"), members=macro_members("word"), main_type=DOCM_MAIN, document_relationships=external)
    corrupt_member(path, macro_members("word")[0][1])

    assert texts(extracted(path)) == ["매크로 문서"]


def test_a_part_named_by_an_external_relationship_is_never_read(tmp_path):
    external_styles = [("rIdOutside", "styles", "https://example.invalid/styles.xml", "External")]

    result = extracted(docx(tmp_path / "a.docx", paragraph("제목처럼", "Heading1"), styles=None, document_relationships=external_styles))

    assert places(result) == [("paragraph", "제목처럼", [], 0)]


def test_a_document_without_styles_has_paragraphs_alone(tmp_path):
    result = extracted(docx(tmp_path / "a.docx", paragraph("제목처럼", "Heading1"), styles=None))

    assert places(result) == [("paragraph", "제목처럼", [], 0)]


def test_reading_stops_at_max_blocks_partial(tmp_path):
    result = extracted(docx(tmp_path / "a.docx", "".join(paragraph(str(n)) for n in range(10))), replace(LIMITS, max_blocks=4))

    assert texts(result) == ["0", "1", "2", "3"]
    assert result.partial and result.warnings == [LIMIT_REACHED]


def test_a_paragraph_longer_than_the_text_limit_is_read_that_far(tmp_path):
    result = extracted(docx(tmp_path / "a.docx", paragraph("가" * 50) + paragraph("다음")), replace(LIMITS, max_text_chars=10))

    assert texts(result) == ["가" * 10]
    assert result.partial and result.warnings == [LIMIT_REACHED]


LAUGHS = (
    b'<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">]>'
    b'<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>&lol2;</w:t></w:r></w:p></w:body></w:document>'
)


@pytest.mark.parametrize(
    ("make", "status"),
    [
        (lambda path: docx(path, "", raw_document=LAUGHS), Status.UNSAFE_INPUT),
        (lambda path: docx(path, paragraph("x"), raw_parts={"word/styles.xml": LAUGHS.split(b"]>")[0] + b"]><w:styles/>"}), Status.UNSAFE_INPUT),
        (lambda path: docx(path, "", raw_document=b"<w:document><w:body>"), Status.CORRUPT),
        (lambda path: docx(path, paragraph("x"), main_type="application/vnd.ms-word.vbaData+xml"), Status.UNSUPPORTED),
        (lambda path: malicious_files.docx(path), Status.CORRUPT),
        (lambda path: malicious_files.symlink(path), Status.UNSAFE_INPUT),
        (lambda path: malicious_files.encrypted_member(path), Status.PASSWORD_REQUIRED),
    ],
)
def test_a_dangerous_or_broken_document_ends_with_its_outcome(tmp_path, make, status):
    path = make(tmp_path / "bad.docx")

    with pytest.raises(Refused) as refused:
        extracted(path)

    assert refused.value.status is status


def test_a_tracked_property_change_keeps_the_paragraphs_present_style(tmp_path):
    """The old properties a revision keeps (w:pPrChange and its kin) are not the paragraph's: they never set its level."""
    changed = (
        '<w:p><w:pPr><w:pStyle w:val="Heading2"/><w:pPrChange w:id="1" w:author="a" w:date="2026-01-01T00:00:00Z">'
        '<w:pPr><w:pStyle w:val="Heading1"/><w:outlineLvl w:val="0"/></w:pPr></w:pPrChange></w:pPr>'
        '<w:r><w:rPr><w:rPrChange w:id="2" w:author="a" w:date="2026-01-01T00:00:00Z"><w:rPr/></w:rPrChange></w:rPr><w:t>절</w:t></w:r></w:p>'
    )
    demoted = (
        '<w:p><w:pPr><w:pStyle w:val="Normal"/><w:pPrChange w:id="3" w:author="a" w:date="2026-01-01T00:00:00Z">'
        '<w:pPr><w:pStyle w:val="Heading1"/></w:pPr></w:pPrChange></w:pPr><w:r><w:t>본문이 된 제목</w:t></w:r></w:p>'
    )

    result = extracted(docx(tmp_path / "a.docx", paragraph("장", "Heading1") + changed + paragraph("본문") + demoted))

    assert places(result) == [
        ("heading", "장", [], 0), ("heading", "절", ["장"], 0), ("paragraph", "본문", ["장", "절"], 0), ("paragraph", "본문이 된 제목", ["장", "절"], 1),
    ]
    assert [block.get("payload") for block in result.blocks[:2]] == [{"level": 1}, {"level": 2}]


@pytest.mark.parametrize(
    "body",
    [
        '<w:p><w:pPr><w:outlineLvl w:val="¹"/></w:pPr><w:r><w:t>x</w:t></w:r></w:p>',
        f'<w:tbl><w:tr><w:tc><w:tcPr><w:gridSpan w:val="²"/></w:tcPr>{paragraph("x")}</w:tc></w:tr></w:tbl>',
        f'<w:p><w:pPr><w:outlineLvl w:val="{chr(0x660)}"/></w:pPr><w:r><w:t>x</w:t></w:r></w:p>',
        f'<w:tbl><w:tr><w:tc><w:tcPr><w:gridSpan w:val="{chr(0x663)}"/></w:tcPr>{paragraph("x")}</w:tc></w:tr></w:tbl>',
    ],
    ids=["superscript level", "superscript span", "arabic-indic level", "arabic-indic span"],
)
def test_a_number_written_in_other_digits_than_ascii_is_no_number(tmp_path, body):
    result = extracted(docx(tmp_path / "a.docx", body))

    assert texts(result) == ["x"] and result.blocks[0]["block_type"] in ("paragraph", "table")


def test_a_long_chain_of_based_on_styles_is_followed_to_its_end(tmp_path):
    chain = "".join(f'<w:style w:type="paragraph" w:styleId="S{i}"><w:name w:val="s{i}"/><w:basedOn w:val="S{i + 1}"/></w:style>' for i in range(3000))
    styles = HEADING_STYLES + chain + '<w:style w:type="paragraph" w:styleId="S3000"><w:name w:val="s"/><w:basedOn w:val="Heading2"/></w:style>'

    result = extracted(docx(tmp_path / "a.docx", paragraph("깊이", "S0"), styles=styles))

    assert [(block["block_type"], block.get("payload")) for block in result.blocks] == [("heading", {"level": 2})]


def test_an_equation_is_left_out_with_a_warning(tmp_path):
    """No linear form of an OMML equation is defined, so its text would mislead (the orchestrator's decision)."""
    equation = '<m:oMathPara><m:oMath><m:r><m:t>x</m:t></m:r><m:r><m:t>=1</m:t></m:r></m:oMath></m:oMathPara>'
    body = f'<w:p><w:r><w:t>식: </w:t></w:r>{equation}</w:p>'

    result = extracted(docx(tmp_path / "a.docx", body))

    assert texts(result) == ["식: "]
    assert result.warnings == [OBJECTS_SKIPPED]


def test_a_tracked_cell_change_keeps_the_cells_present_merge_and_span(tmp_path):
    """The old w:vMerge and w:gridSpan a w:tcPrChange keeps neither hide the cell's text nor widen it."""
    change = '<w:tcPrChange w:id="1" w:author="a" w:date="2026-01-01T00:00:00Z"><w:tcPr><w:vMerge/><w:gridSpan w:val="3"/></w:tcPr></w:tcPrChange>'
    body = f'<w:tbl><w:tr><w:tc>{paragraph("위")}</w:tc></w:tr><w:tr><w:tc><w:tcPr>{change}</w:tcPr>{paragraph("A")}</w:tc><w:tc>{paragraph("B")}</w:tc></w:tr></w:tbl>'

    assert texts(extracted(docx(tmp_path / "a.docx", body))) == ["위\nA\tB"]


def test_an_inline_equation_is_left_out_with_a_warning(tmp_path):
    body = '<w:p><w:r><w:t>식 </w:t></w:r><m:oMath><m:r><m:t>x=1</m:t></m:r></m:oMath><w:r><w:t>끝</w:t></w:r></w:p>'

    result = extracted(docx(tmp_path / "a.docx", body))

    assert texts(result) == ["식 끝"]
    assert result.warnings == [OBJECTS_SKIPPED]


@pytest.mark.parametrize("equation", ["m:oMath", "m:oMathPara"])
def test_word_text_inside_an_equation_is_left_out_with_it(tmp_path, equation):
    """An equation's run may carry w:t (Word's own run properties around math text); it is the equation's, not the paragraph's."""
    inner = '<m:oMath><m:r><w:rPr/><w:t>leak</w:t></m:r></m:oMath>'
    math = inner if equation == "m:oMath" else f"<m:oMathPara>{inner}</m:oMathPara>"
    body = f'<w:p><w:r><w:t>a</w:t></w:r>{math}</w:p>'

    result = extracted(docx(tmp_path / "a.docx", body))

    assert texts(result) == ["a"]
    assert result.warnings == [OBJECTS_SKIPPED]
