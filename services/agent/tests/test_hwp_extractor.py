"""The hwp extractor (#7 decision 2): an HWP 5 compound file read through the cfb gate, FileHeader's bits first, then
the BodyText sections' records into the same blocks as HWPX, each citing its doc_path."""

import struct
from dataclasses import replace

import pytest
from extracted_bodies import stored
from hwp_files import (
    CERTIFICATE_DRM,
    CERTIFICATE_ENCRYPTION,
    CHART_DATA,
    COMPRESSED,
    CTRL_HEADER,
    DISTRIBUTION,
    DOCUMENT_PROPERTIES,
    DRM,
    EQEDIT,
    FWSPACE,
    HYPHEN,
    LIST_HEADER,
    NBSPACE,
    NUMBER,
    OUTLINE,
    PARA_HEADER,
    PARA_SHAPE,
    PARA_TEXT,
    PASSWORD,
    VIDEO_DATA,
    Record,
    ctrl,
    deflated,
    docinfo,
    document_properties,
    extended,
    file_header,
    h_cell,
    h_equation,
    h_footnote,
    h_heading,
    h_hidden_comment,
    h_ole,
    h_page_header,
    h_paragraph,
    h_picture,
    h_section,
    h_table,
    h_text_box,
    hwp,
    para_text,
    record_header,
    records,
    units,
)

from campuslife_hub.extract import flow
from campuslife_hub.extract import hwp as reader
from campuslife_hub.extract.document import LIMIT_REACHED, OBJECTS_SKIPPED, REPLACED_CHARACTERS
from campuslife_hub.extract.protocol import Refused, Status

LIMITS = reader.LIMITS
DOCUMENT = h_section(h_paragraph("본문"))


def extracted(path, limits=LIMITS):
    return reader.extract(path, {}, limits)


def places(result):
    return [(block["block_type"], block.get("text"), block["refs"][0]["heading_path"], block["refs"][0]["block_index"]) for block in result.blocks]


def texts(result):
    return [(block["block_type"], block.get("text")) for block in result.blocks]


def refusal(path, match, limits=LIMITS):
    with pytest.raises(Refused, match=match) as refused:
        extracted(path, limits)
    return refused.value.status


def test_outline_levels_make_headings_and_the_doc_path_of_the_paragraphs_under_them(tmp_path):
    body = h_section(
        h_paragraph("실습 안내문"),
        h_heading(1, "1. 개요"),
        h_paragraph("이번 실습은 정렬입니다."),
        h_heading(2, "1.1 준비물"),
        h_paragraph("노트북"),
        h_paragraph("   "),
        h_heading(1, "2. 제출"),
        h_paragraph("금요일까지"),
    )

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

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


def test_a_heading_level_is_the_outline_level_counted_from_one(tmp_path):
    shapes = {0: (0, 0), 1: (OUTLINE, 7), 2: (OUTLINE, 6)}
    body = h_section(h_paragraph("가장 깊은", shape=1), h_paragraph("일곱째", shape=2))

    result = extracted(hwp(tmp_path / "a.hwp", [body], shapes=shapes))

    assert [block["payload"] for block in result.blocks] == [{"level": 8}, {"level": 7}]


def test_only_an_outline_shape_makes_a_heading_not_numbering_or_a_number_in_the_text(tmp_path):
    shapes = {0: (0, 0), 1: (OUTLINE, 0), 5: (NUMBER, 0), 6: (3, 0)}
    body = h_section(h_paragraph("1. 숫자로 시작", shape=0), h_paragraph("번호 문단", shape=5), h_paragraph("글머리표", shape=6), h_paragraph("개요", shape=1))

    result = extracted(hwp(tmp_path / "a.hwp", [body], shapes=shapes))

    assert texts(result) == [("paragraph", "1. 숫자로 시작"), ("paragraph", "번호 문단"), ("paragraph", "글머리표"), ("heading", "개요")]


def test_a_shape_docinfo_does_not_hold_and_a_paragraph_header_too_short_for_one_make_no_heading(tmp_path):
    short = Record(PARA_HEADER, struct.pack("<II", 1, 0), (Record(PARA_TEXT, para_text("짧은 머리")),))
    body = h_section(h_paragraph("모르는 모양", shape=300), short)

    result = extracted(hwp(tmp_path / "a.hwp", [body], shapes={1: (OUTLINE, 0)}))

    assert texts(result) == [("paragraph", "모르는 모양"), ("paragraph", "짧은 머리")]


def test_the_sections_docinfo_declares_are_read_in_order_and_no_other(tmp_path):
    sections = {f"Section{number}": deflated(h_section(h_paragraph(f"구역 {number}"))) for number in (2, 0, 1, 7)}
    sections["Section00"] = deflated(h_section(h_paragraph("앞에 0이 붙은 이름")))
    sections["Section1x"] = deflated(h_section(h_paragraph("이름이 다른 스트림")))

    result = extracted(hwp(tmp_path / "a.hwp", [], count=3, streams={"BodyText": sections, "PrvText": "미리 보기".encode("utf-16-le")}))

    assert [block["text"] for block in result.blocks] == ["구역 0", "구역 1", "구역 2"]


def test_a_section_docinfo_declares_and_the_file_lacks_is_corrupt(tmp_path):
    path = hwp(tmp_path / "a.hwp", [DOCUMENT, DOCUMENT], count=3)

    assert refusal(path, "no BodyText/Section2") is Status.CORRUPT


def test_a_paragraph_keeps_its_tabs_line_breaks_and_spaces_and_writes_no_automatic_number(tmp_path):
    value = (
        para_text("가\t나\n다") + HYPHEN + NBSPACE + FWSPACE + extended(18, "atno") + para_text("라")
        + extended(3, "%clk") + para_text("필드 글") + units(4) + bytes(12) + units(4) + units(13)
    )
    body = h_section(Record(PARA_HEADER, struct.pack("<IIH", 0, 0, 0) + bytes(14), (Record(PARA_TEXT, value),)))

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

    assert texts(result) == [("paragraph", "가\t나\n다-  라필드 글")]


def test_a_table_is_a_table_block_after_its_paragraph_its_merged_cells_written_at_their_top_left(tmp_path):
    rows = [["주차", "과제"], ["1", "정렬"], [h_cell("2주차 합침", col=0, row=2, col_span=2)]]
    body = h_section(h_heading(1, "과제"), h_paragraph("다음 표를 보세요.", h_table(rows)), h_paragraph("표 뒤"))

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

    assert places(result) == [
        ("heading", "과제", [], 0),
        ("paragraph", "다음 표를 보세요.", ["과제"], 0),
        ("table", "주차\t과제\n1\t정렬\n2주차 합침\t", ["과제"], 1),
        ("paragraph", "표 뒤", ["과제"], 2),
    ]
    stored(result)


def test_a_cells_paragraphs_join_and_a_table_inside_a_cell_is_flattened_into_it(tmp_path):
    inner = h_table([["안", "쪽"]])
    rows = [[h_cell(h_paragraph("첫 줄"), h_paragraph("둘째 줄", inner), col=0, row=0), "옆"]]

    result = extracted(hwp(tmp_path / "a.hwp", [h_section(h_paragraph("", h_table(rows)))]))

    assert texts(result) == [("table", "첫 줄 둘째 줄 안 쪽\t옆")]


def test_rows_follow_the_cells_row_address_and_a_cell_past_the_column_bound_adds_no_column(tmp_path):
    last = flow.MAX_COLUMNS - 1
    rows = [[h_cell("가", col=0, row=0), h_cell("넘침", col=300, row=0), h_cell("나", col=1, row=0)], [h_cell("다", col=0, row=1), h_cell("라", col=1, row=1)]]
    wide = [[h_cell("끝", col=last, row=0, col_span=5)], [h_cell("처음", col=0, row=1)]]

    result = extracted(hwp(tmp_path / "a.hwp", [h_section(h_paragraph("", h_table(rows)), h_paragraph("", h_table(wide)))]))

    assert texts(result)[0] == ("table", "가\t나\n다\t라")
    assert texts(result)[1] == ("table", "\t" * last + "끝\n처음" + "\t" * last)


def test_footnotes_and_equations_follow_their_paragraph_in_the_order_they_start(tmp_path):
    body = h_section(
        h_heading(1, "통계"),
        h_paragraph(
            "평균과 분산",
            h_footnote(h_paragraph("표본 평균입니다."), h_paragraph("둘째 문단")),
            h_equation("bar{x} = {1} over {n} sum x_i"),
            h_footnote(h_paragraph("미주입니다."), kind="en  "),
        ),
        h_paragraph("다음 문단"),
    )

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

    assert places(result) == [
        ("heading", "통계", [], 0),
        ("paragraph", "평균과 분산", ["통계"], 0),
        ("footnote", "표본 평균입니다.\n둘째 문단", ["통계"], 1),
        ("equation", "bar{x} = {1} over {n} sum x_i", ["통계"], 2),
        ("footnote", "미주입니다.", ["통계"], 3),
        ("paragraph", "다음 문단", ["통계"], 4),
    ]
    stored(result)


def test_a_footnote_or_equation_inside_a_table_comes_after_the_table(tmp_path):
    rows = [[h_cell(h_paragraph("칸", h_footnote(h_paragraph("칸의 각주")), h_equation("y = x")), col=0, row=0)]]

    result = extracted(hwp(tmp_path / "a.hwp", [h_section(h_paragraph("앞", h_table(rows)))]))

    assert texts(result) == [("paragraph", "앞"), ("table", "칸"), ("footnote", "칸의 각주"), ("equation", "y = x")]


def test_an_empty_footnote_or_equation_adds_no_block_and_an_equation_without_its_script_none(tmp_path):
    bare = Record(CTRL_HEADER, b"deqe" + bytes(40), (Record(EQEDIT, b"\0\0"),))

    result = extracted(hwp(tmp_path / "a.hwp", [h_section(h_paragraph("본문", h_footnote(h_paragraph(" ")), h_equation(""), bare))]))

    assert texts(result) == [("paragraph", "본문")]


def test_a_text_box_is_read_after_its_paragraph_and_into_a_cell_it_sits_in(tmp_path):
    rows = [[h_cell(h_paragraph("칸", h_text_box(h_paragraph("칸 글상자"))), col=0, row=0)]]
    body = h_section(h_paragraph("본문", h_text_box(h_paragraph("글상자 첫 줄"), h_paragraph("둘째 줄"))), h_paragraph("", h_table(rows)))

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

    assert texts(result) == [("paragraph", "본문"), ("paragraph", "글상자 첫 줄"), ("paragraph", "둘째 줄"), ("table", "칸 칸 글상자")]


def test_headers_footers_hidden_comments_and_other_controls_are_left_out_with_all_they_hold(tmp_path):
    field = Record(CTRL_HEADER, b"klc%" + bytes(40), (Record(LIST_HEADER, bytes(8)), h_paragraph("필드 안 문단")))
    body = h_section(
        h_paragraph(
            "본문",
            h_page_header(h_paragraph("머리말", h_equation("x"), h_picture())),
            h_page_header(h_paragraph("꼬리말"), kind="foot"),
            h_hidden_comment(h_paragraph("숨은 설명")),
            field,
            h_footnote(h_paragraph("그 뒤의 각주")),
        ),
        h_paragraph("다음"),
    )

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

    assert texts(result) == [("paragraph", "본문"), ("footnote", "그 뒤의 각주"), ("paragraph", "다음")]
    assert result.warnings == []


def test_the_captions_of_a_table_and_a_picture_are_paragraphs_after_them(tmp_path):
    rows = [["주차", "과제"], ["1", "정렬"]]
    inner = [[h_cell(h_paragraph("칸", h_picture(caption=(h_paragraph("칸 그림"),))), col=0, row=0)]]
    body = h_section(
        h_heading(1, "과제"),
        h_paragraph("", h_table(rows, caption=(h_paragraph("표 1. 주차별 과제"),))),
        h_paragraph("아래 그림 참고", h_picture(caption=(h_paragraph("그림 1. 정렬 과정"),))),
        h_paragraph("", h_table(inner)),
    )

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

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


@pytest.mark.parametrize(
    "item",
    [h_picture(), h_ole(), Record(CTRL_HEADER, b" osg" + bytes(40), (Record(CHART_DATA, bytes(4)),)), Record(CTRL_HEADER, b" osg" + bytes(40), (Record(VIDEO_DATA, bytes(4)),))],
    ids=["picture", "ole", "chart", "video"],
)
def test_pictures_ole_objects_charts_and_videos_are_left_out_with_objects_skipped(tmp_path, item):
    result = extracted(hwp(tmp_path / "a.hwp", [h_section(h_paragraph("그림 앞", item), h_paragraph("그림 뒤"))]))

    assert texts(result) == [("paragraph", "그림 앞"), ("paragraph", "그림 뒤")]
    assert result.warnings == [OBJECTS_SKIPPED]


def test_an_uncompressed_document_reads_as_a_compressed_one(tmp_path):
    body = h_section(h_heading(1, "제목"), h_paragraph("본문", h_footnote(h_paragraph("각주"))))

    compressed = extracted(hwp(tmp_path / "a.hwp", [body]))
    plain = extracted(hwp(tmp_path / "b.hwp", [body], bits=0))

    assert compressed.blocks == plain.blocks
    assert texts(plain) == [("heading", "제목"), ("paragraph", "본문"), ("footnote", "각주")]


def test_records_a_compressed_document_holds_unpacked_are_corrupt(tmp_path):
    path = hwp(tmp_path / "a.hwp", [], streams={"BodyText": {"Section0": DOCUMENT}})

    assert refusal(path, "does not inflate") is Status.CORRUPT


def test_an_unpaired_surrogate_reads_as_a_replacement_character_with_a_warning(tmp_path):
    broken = "가".encode("utf-16-le") + units(0xD800) + "나".encode("utf-16-le")
    body = h_section(h_paragraph(broken), h_paragraph("", h_equation(units(0xDC00) + b"x\0")))

    result = extracted(hwp(tmp_path / "a.hwp", [body]))

    assert texts(result) == [("paragraph", "가�나"), ("equation", "�x")]
    assert result.warnings == [REPLACED_CHARACTERS]


def test_text_past_a_surrogate_pair_keeps_it(tmp_path):
    result = extracted(hwp(tmp_path / "a.hwp", [h_section(h_paragraph("𝑥 = 1"))]))

    assert (texts(result), result.warnings) == ([("paragraph", "𝑥 = 1")], [])


@pytest.mark.parametrize(
    ("bits", "status", "reason"),
    [
        (COMPRESSED | PASSWORD, Status.PASSWORD_REQUIRED, "password"),
        (COMPRESSED | DISTRIBUTION, Status.PASSWORD_REQUIRED, "distribution"),
        (COMPRESSED | DRM, Status.UNSUPPORTED, "DRM"),
        (COMPRESSED | CERTIFICATE_DRM, Status.UNSUPPORTED, "certificate DRM"),
        (COMPRESSED | CERTIFICATE_ENCRYPTION, Status.UNSUPPORTED, "certificate"),
        (COMPRESSED | PASSWORD | DRM, Status.UNSUPPORTED, "DRM"),
    ],
    ids=["password", "distribution", "drm", "certificate_drm", "certificate_encryption", "drm_over_password"],
)
def test_fileheaders_protection_bits_end_the_job_before_any_section_is_read(tmp_path, bits, status, reason):
    path = hwp(tmp_path / "a.hwp", [], bits=bits, streams={"BodyText": {"Section0": b"no records here"}, "ViewText": {"Section0": bytes(64)}})

    assert refusal(path, reason) is status


def test_a_distribution_document_is_not_read_from_its_preview_text(tmp_path):
    path = hwp(tmp_path / "a.hwp", [], bits=COMPRESSED | DISTRIBUTION, streams={"BodyText": {}, "PrvText": "미리 보기".encode("utf-16-le")})

    assert refusal(path, "distribution") is Status.PASSWORD_REQUIRED


@pytest.mark.parametrize(
    ("make", "status", "reason"),
    [
        (lambda path: hwp(path, [DOCUMENT], version=(3, 0, 0, 0)), Status.UNSUPPORTED, "HWP 3"),
        (lambda path: hwp(path, [DOCUMENT], version=(6, 0, 0, 0)), Status.UNSUPPORTED, "HWP 6"),
        (lambda path: hwp(path, [DOCUMENT], streams={"FileHeader": file_header(signature=b"HWP Document Fil_")}), Status.CORRUPT, "signature"),
        (lambda path: hwp(path, [DOCUMENT], streams={"FileHeader": b"HWP Document File"}), Status.CORRUPT, "too few"),
        (lambda path: hwp(path, [DOCUMENT], names={"FileHeader": "Header"}), Status.CORRUPT, "no FileHeader"),
        (lambda path: hwp(path, [DOCUMENT], names={"DocInfo": "Info"}), Status.CORRUPT, "no DocInfo"),
        (lambda path: hwp(path, [], count=1, streams={"BodyText": {"Other": b"x"}}), Status.CORRUPT, "no BodyText/Section0"),
        (lambda path: hwp(path, [], count=1, names={"BodyText": "ViewText"}), Status.CORRUPT, "no BodyText/Section0"),
        (lambda path: hwp(path, [DOCUMENT], count=0), Status.CORRUPT, "declares no section"),
        (lambda path: hwp(path, [DOCUMENT], streams={"DocInfo": deflated(docinfo()[30:])}), Status.CORRUPT, "declares no section"),
        (lambda path: hwp(path, [DOCUMENT], streams={"DocInfo": deflated(records([Record(DOCUMENT_PROPERTIES, b"\x01")]))}), Status.CORRUPT, "declares no section"),
    ],
    ids=[
        "a_cfb_declaring_version_3", "a_cfb_declaring_version_6", "signature", "short_header", "no_fileheader", "no_docinfo",
        "no_section", "only_viewtext", "no_section_declared", "no_document_properties", "document_properties_too_short",
    ],
)
def test_a_fileheader_or_stream_layout_that_is_no_hwp_5_ends_the_job(tmp_path, make, status, reason):
    assert refusal(make(tmp_path / "a.hwp"), reason) is status


@pytest.mark.parametrize(
    "section",
    [
        record_header(PARA_HEADER, 0, 40) + bytes(10),
        record_header(PARA_HEADER, 0, 0xFFF) + struct.pack("<I", 1 << 30) + bytes(16),
        h_section(h_paragraph("본문")) + b"\x42\x00",
        h_section(h_paragraph("", ctrl("eqed", Record(EQEDIT, struct.pack("<IH", 0, 500) + b"x\0")))),
    ],
    ids=["past_the_stream", "extended_size_past_the_stream", "half_a_header", "equation_script_past_its_record"],
)
def test_a_record_whose_length_runs_past_what_holds_it_is_corrupt(tmp_path, section):
    assert refusal(hwp(tmp_path / "a.hwp", [section]), "past") is Status.CORRUPT


def test_docinfo_records_are_held_to_the_stream_too(tmp_path):
    path = hwp(tmp_path / "a.hwp", [DOCUMENT], streams={"DocInfo": deflated(docinfo() + record_header(PARA_SHAPE, 0, 900))})

    assert refusal(path, "past") is Status.CORRUPT


def test_a_section_that_inflates_past_the_ratio_or_the_stream_bound_is_unsafe_input(tmp_path):
    bomb = h_section(*(h_paragraph("가" * 2000) for _ in range(400)))
    path = hwp(tmp_path / "a.hwp", [bomb])

    assert refusal(path, "inflates") is Status.UNSAFE_INPUT
    assert refusal(hwp(tmp_path / "b.hwp", [DOCUMENT]), "inflates past 300", replace(LIMITS, zip_max_member_bytes=300)) is Status.UNSAFE_INPUT


def test_sections_that_inflate_past_the_total_together_are_unsafe_input(tmp_path):
    path = hwp(tmp_path / "a.hwp", [DOCUMENT] * 3)
    total = len(docinfo()) + 2 * len(DOCUMENT)

    assert len(extracted(path, replace(LIMITS, zip_max_total_bytes=total + len(DOCUMENT))).blocks) == 3
    assert refusal(path, "together", replace(LIMITS, zip_max_total_bytes=total + len(DOCUMENT) - 1)) is Status.UNSAFE_INPUT


def test_a_compressed_stream_that_ends_before_its_deflate_end_is_corrupt(tmp_path):
    cut = deflated(DOCUMENT)[:-3]

    assert refusal(hwp(tmp_path / "a.hwp", [], streams={"BodyText": {"Section0": cut + bytes(4096)}}), None) is Status.CORRUPT
    assert refusal(hwp(tmp_path / "b.hwp", [], streams={"BodyText": {"Section0": cut}}), "ends before") is Status.CORRUPT


def test_more_entries_than_the_bound_are_unsafe_input_and_as_many_read(tmp_path):
    path = hwp(tmp_path / "a.hwp", [DOCUMENT, DOCUMENT])
    entries = 5
    """FileHeader, DocInfo, BodyText and its two sections."""

    assert len(extracted(path, replace(LIMITS, cfb_max_entries=entries)).blocks) == 2
    assert refusal(path, "entries", replace(LIMITS, cfb_max_entries=entries - 1)) is Status.UNSAFE_INPUT


def test_streams_whose_names_differ_in_case_alone_are_corrupt(tmp_path):
    path = hwp(tmp_path / "a.hwp", [DOCUMENT], streams={"BodyText": {"Section0": deflated(DOCUMENT), "SECTION0": deflated(h_section(h_paragraph("가린 본문")))}})

    assert refusal(path, "in other case") is Status.CORRUPT


def test_streams_named_in_other_case_are_read(tmp_path):
    path = hwp(tmp_path / "a.hwp", [], count=1, names={"FileHeader": "FILEHEADER", "DocInfo": "docinfo", "BodyText": "bodytext"}, streams={"bodytext": {"SECTION0": deflated(DOCUMENT)}})

    assert texts(extracted(path)) == [("paragraph", "본문")]


def varied(count: int) -> bytes:
    """A section of count paragraphs of syllables that vary, so it deflates to many sectors as well."""
    return h_section(*(h_paragraph("".join(chr(0xAC00 + (number * 131 + index * 37) % 11172) for index in range(120))) for number in range(count)))


def test_a_fat_chain_that_loops_under_a_large_declared_size_is_corrupt(tmp_path):
    path = hwp(tmp_path / "a.hwp", [varied(100)], links={"BodyText/Section0": {3: 0}}, sizes={"BodyText/Section0": 64 << 20})

    assert refusal(path, "more than the file") is Status.CORRUPT


@pytest.mark.parametrize("bits", [COMPRESSED, 0], ids=["compressed", "plain"])
def test_a_fat_chain_that_loops_within_the_declared_size_is_judged_by_what_it_repeats(tmp_path, bits):
    """cfb reads the looped sectors again up to the declared size; the records or the deflate stream they make are
    damaged."""
    path = hwp(tmp_path / "a.hwp", [varied(100)], bits=bits, links={"BodyText/Section0": {2: 0}})

    assert refusal(path, None) is Status.CORRUPT


def test_a_sector_out_of_range_is_corrupt(tmp_path):
    assert refusal(hwp(tmp_path / "a.hwp", [varied(100)], links={"BodyText/Section0": {2: 100_000}}), "fewer bytes") is Status.CORRUPT


@pytest.mark.parametrize("keep", [0.95, 0.5, 0.1])
def test_a_truncated_file_is_corrupt(tmp_path, keep):
    path = hwp(tmp_path / "a.hwp", [varied(100)])
    path.write_bytes(path.read_bytes()[: int(path.stat().st_size * keep)])

    assert refusal(path, None) is Status.CORRUPT


def test_reading_stops_at_max_blocks_partial_and_reads_no_later_section(tmp_path):
    body = h_section(*(h_paragraph(f"문단 {number}") for number in range(10)))
    broken = record_header(PARA_HEADER, 0, 4000)

    result = extracted(hwp(tmp_path / "a.hwp", [body, broken]), replace(LIMITS, max_blocks=4))

    assert [block["text"] for block in result.blocks] == ["문단 0", "문단 1", "문단 2", "문단 3"]
    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)


def test_reading_stops_inside_a_section_before_the_records_after_the_stop(tmp_path):
    body = h_section(*(h_paragraph(f"문단 {number}") for number in range(10))) + record_header(PARA_HEADER, 0, 4000)

    result = extracted(hwp(tmp_path / "a.hwp", [body]), replace(LIMITS, max_blocks=4))

    assert [block["text"] for block in result.blocks] == ["문단 0", "문단 1", "문단 2", "문단 3"]
    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)


def test_reading_stops_at_max_text_chars_inside_a_footnote_partial(tmp_path):
    body = h_section(h_paragraph("가나다", h_footnote(h_paragraph("라마바사아")), h_equation("x")), h_paragraph("뒤"))

    result = extracted(hwp(tmp_path / "a.hwp", [body]), replace(LIMITS, max_text_chars=5))

    assert texts(result) == [("paragraph", "가나다"), ("footnote", "라마")]
    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)


def test_a_paragraph_longer_than_reading_could_return_stops_at_max_text_chars(tmp_path):
    syllables = "".join(chr(0xAC00 + index * 37 % 11172) for index in range(3000))
    body = h_section(h_paragraph(syllables + "\t" * 3000 + syllables))

    result = extracted(hwp(tmp_path / "a.hwp", [body]), replace(LIMITS, max_text_chars=2000))

    assert texts(result) == [("paragraph", syllables[:2000])]
    assert (result.warnings, result.partial) == ([LIMIT_REACHED], True)


def test_running_out_of_memory_while_inflating_is_not_taken_for_a_damaged_file(tmp_path, monkeypatch):
    path = hwp(tmp_path / "a.hwp", [DOCUMENT])

    class Exhausted:
        def __init__(self, *args):
            pass

        def decompress(self, *args):
            raise MemoryError

    monkeypatch.setattr(reader.zlib, "decompressobj", Exhausted)

    with pytest.raises(MemoryError):
        extracted(path)


def test_a_damaged_deflate_stream_is_corrupt(tmp_path):
    path = hwp(tmp_path / "a.hwp", [], streams={"BodyText": {"Section0": b"\xff" * 64}})

    assert refusal(path, "does not inflate") is Status.CORRUPT


class Recorded:
    def __init__(self):
        self.texts = []

    def text(self, data):
        self.texts.append(data)


def test_a_paragraphs_text_is_decoded_no_further_than_reading_could_return():
    """Memory only: the output is cut at max_text_chars anyway, so this is not seen in a result."""
    flow_ = Recorded()
    payload = para_text("가나다\t라마\t바사\t아자")

    reader._text(payload, flow_, None, max_chars=4)

    assert flow_.texts == ["가나다", "\t", "라"]


class Stub:
    def __init__(self):
        self.result = None


def test_a_long_run_of_text_is_decoded_no_further_than_reading_could_return_nor_inside_a_surrogate_pair():
    """Memory only: a paragraph of 133 million characters and no control character was decoded whole."""
    flow_ = Recorded()
    reader._text(para_text("가나다라마바사아자차"), flow_, Stub(), max_chars=4)
    paired = Recorded()
    reader._text(para_text("가나다라𝑥바사"), paired, Stub(), max_chars=4)

    assert flow_.texts == ["가나다라마"]
    assert paired.texts == ["가나다라𝑥"]


def test_docinfo_keeps_the_outline_levels_of_the_shapes_a_paragraph_can_name_only():
    """A paragraph names its shape in 16 bits; a DocInfo of more shapes kept a level for each (the review's 0.7 MB
    file of 16 million). Memory only, as no paragraph names one past them."""
    shape = record_header(PARA_SHAPE, 1, 4) + struct.pack("<I", OUTLINE << 23)

    sections, levels = reader._docinfo(records([document_properties(4)]) + shape * 0x10002)

    assert sections == 4
    assert (len(levels), max(levels)) == (0x10000, 0xFFFF)
