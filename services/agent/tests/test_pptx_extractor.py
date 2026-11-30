"""The pptx extractor (#6 decision 7): each slide's title, text, tables and notes, every block citing its slide."""

import zipfile
from dataclasses import replace

import pytest
from extracted_bodies import rows, stored
from office_files import corrupt_member, macro_members, picture, pptx, shape, table_frame

import malicious_files
from campuslife_hub.extract import pptx as reader
from campuslife_hub.extract.document import LIMIT_REACHED, OBJECTS_SKIPPED
from campuslife_hub.extract.protocol import Refused, Status

LIMITS = reader.LIMITS


def extracted(path, limits=LIMITS):
    return reader.extract(path, {}, limits)


def slide(number):
    return {"kind": "slide", "slide": number}


DECK = [
    {"shapes": shape(["본문 첫 줄", "본문 둘째 줄"]) + shape(["3강 트리"], placeholder="title"), "notes": ["말할 것", "둘째 메모"]},
    {"shapes": shape(["표지"], placeholder="ctrTitle") + shape(["   "]), "hidden": True},
    {"shapes": shape(["제목 없는 슬라이드"])},
]


def test_slides_count_from_1_in_the_listed_order_hidden_ones_too_with_the_title_a_level_1_heading(tmp_path):
    result = extracted(pptx(tmp_path / "a.pptx", DECK, order=[2, 1, 3]))

    assert rows(result) == [
        ("heading", "표지", slide(1)),
        ("heading", "3강 트리", slide(2)),
        ("paragraph", "본문 첫 줄\n본문 둘째 줄", slide(2)),
        ("notes", "말할 것\n둘째 메모", slide(2)),
        ("paragraph", "제목 없는 슬라이드", slide(3)),
    ]
    assert [block.get("payload") for block in result.blocks if block["block_type"] == "heading"] == [{"level": 1}, {"level": 1}]
    assert (result.warnings, result.partial) == ([], False)
    stored(result)


def test_a_strict_presentation_reads_as_a_transitional_one(tmp_path):
    (tmp_path / "s").mkdir()

    assert extracted(pptx(tmp_path / "s" / "a.pptx", DECK, strict=True)).blocks == extracted(pptx(tmp_path / "a.pptx", DECK)).blocks


def test_a_table_is_a_table_block_with_merged_cells_written_once(tmp_path):
    frame = table_frame([
        ["주차", "주제", "비고"],
        [("1", ' rowSpan="2"'), ("합친 칸", ' gridSpan="2"'), ("가려진", ' hMerge="1"')],
        [("가려진", ' vMerge="1"'), "줄\n바꿈", "끝"],
    ])

    result = extracted(pptx(tmp_path / "a.pptx", [{"shapes": frame}]))

    assert rows(result) == [("table", "주차\t주제\t비고\n1\t합친 칸\t\n\t줄 바꿈\t끝", slide(1))]
    stored(result)


def test_shapes_inside_a_group_are_read_and_pictures_and_charts_are_left_out_with_a_warning(tmp_path):
    chart = '<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="5" name="c"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr><p:xfrm/><a:graphic><a:graphicData uri="chart"/></a:graphic></p:graphicFrame>'
    group = f'<p:grpSp><p:nvGrpSpPr><p:cNvPr id="3" name="g"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>{shape(["묶음 안"])}{picture()}</p:grpSp>'

    result = extracted(pptx(tmp_path / "a.pptx", [{"shapes": group + chart}]))

    assert rows(result) == [("paragraph", "묶음 안", slide(1))]
    assert result.warnings == [OBJECTS_SKIPPED]


def test_a_macro_project_and_an_external_link_are_never_read(tmp_path):
    path = pptx(
        tmp_path / "a.pptm", [{"shapes": shape(["매크로"])}], members=macro_members("ppt"),
        main_type="application/vnd.ms-powerpoint.presentation.macroEnabled.main+xml",
        slide_relationships={1: [("rIdLink", "hyperlink", "https://example.invalid/", "External")]},
    )
    corrupt_member(path, macro_members("ppt")[0][1])

    assert rows(extracted(path)) == [("paragraph", "매크로", slide(1))]


def test_reading_stops_at_max_blocks_partial(tmp_path):
    result = extracted(pptx(tmp_path / "a.pptx", [{"shapes": shape([str(n)])} for n in range(6)]), replace(LIMITS, max_blocks=2))

    assert [text for _, text, _ in rows(result)] == ["0", "1"]
    assert result.partial and result.warnings == [LIMIT_REACHED]


def test_a_slide_part_larger_than_a_tree_may_be_is_unsafe(tmp_path):
    path = pptx(tmp_path / "a.pptx", [{"shapes": shape(["가" * 400])}])

    with pytest.raises(Refused) as refused:
        extracted(path, replace(LIMITS, max_tree_part_bytes=1024))

    assert refused.value.status is Status.UNSAFE_INPUT


LAUGHS = '<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">]><p:sld xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main">&lol2;</p:sld>'


def laughing_slide(path):
    pptx(path, [{"shapes": ""}])
    copy = path.with_suffix(".tmp")
    with zipfile.ZipFile(path) as source, zipfile.ZipFile(copy, "w") as target:
        for info in source.infolist():
            target.writestr(info.filename, LAUGHS if info.filename == "ppt/slides/slide1.xml" else source.read(info))
    copy.replace(path)
    return path


@pytest.mark.parametrize(
    ("make", "status"),
    [
        (laughing_slide, Status.UNSAFE_INPUT),
        (lambda path: pptx(path, [{"shapes": ""}], order=[1, 2]), Status.CORRUPT),
        (lambda path: pptx(path, [{"shapes": ""}], main_type="application/vnd.ms-powerpoint.slideshow.macroEnabled.main+xml-not"), Status.UNSUPPORTED),
        (lambda path: malicious_files.pptx(path), Status.CORRUPT),
        (lambda path: malicious_files.absolute(path), Status.UNSAFE_INPUT),
    ],
)
def test_a_dangerous_or_broken_presentation_ends_with_its_outcome(tmp_path, make, status):
    path = make(tmp_path / "bad.pptx")

    with pytest.raises(Refused) as refused:
        extracted(path)

    assert refused.value.status is status


def test_the_slide_number_footer_date_and_header_placeholders_are_left_out(tmp_path):
    shapes = (
        shape(["7강"], placeholder="title") + shape(["본문"]) + shape(["12"], placeholder="sldNum") + shape(["자료구조"], placeholder="ftr")
        + shape(["2026-03-02"], placeholder="dt") + shape(["머리글"], placeholder="hdr")
    )

    assert rows(extracted(pptx(tmp_path / "a.pptx", [{"shapes": shapes}]))) == [("heading", "7강", slide(1)), ("paragraph", "본문", slide(1))]


def test_shapes_inside_groups_nested_deeper_than_the_interpreters_recursion_are_read(tmp_path):
    """Group names are varied so the part passes zip_max_ratio."""
    depth = 1200
    group = lambda index: f'<p:grpSp><p:nvGrpSpPr><p:cNvPr id="{index}" name="group {index * 7919 % 100003}"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>'
    shapes = "".join(group(index) for index in range(depth)) + shape(["깊은 곳"]) + "</p:grpSp>" * depth

    assert rows(extracted(pptx(tmp_path / "a.pptx", [{"shapes": shapes}]))) == [("paragraph", "깊은 곳", slide(1))]


def test_an_equation_is_left_out_with_a_warning(tmp_path):
    equation = (
        '<p:sp><p:nvSpPr><p:cNvPr id="2" name="s"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:p><a:r><a:t>식 </a:t></a:r>'
        '<mc:AlternateContent><mc:Choice Requires="a14"><a14:m><m:oMathPara><m:oMath><m:r><m:t>x=1</m:t></m:r></m:oMath></m:oMathPara></a14:m></mc:Choice>'
        '<mc:Fallback><a:r><a:t>그림으로 대신</a:t></a:r></mc:Fallback></mc:AlternateContent></a:p></p:txBody></p:sp>'
    )

    result = extracted(pptx(tmp_path / "a.pptx", [{"shapes": equation}]))

    assert rows(result) == [("paragraph", "식 ", slide(1))]
    assert result.warnings == [OBJECTS_SKIPPED]


def test_an_equation_outside_an_alternate_content_is_left_out_with_a_warning(tmp_path):
    equation = (
        '<p:sp><p:nvSpPr><p:cNvPr id="2" name="s"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/><a:p><a:r><a:t>식 </a:t></a:r>'
        '<m:oMath><m:r><m:t>x=1</m:t></m:r></m:oMath></a:p></p:txBody></p:sp>'
    )

    result = extracted(pptx(tmp_path / "a.pptx", [{"shapes": equation}]))

    assert rows(result) == [("paragraph", "식 ", slide(1))]
    assert result.warnings == [OBJECTS_SKIPPED]
