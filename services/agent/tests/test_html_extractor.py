"""The html extractor (#63 decision 15): a page's text in reading order, its h1-h6 the doc_path of the blocks under
them, from synthetic pages the tests write."""

import codecs

import pytest
from extract_harness import hub_with, valid_body
from test_capture_commit import blob_store, device

from campuslife_hub.extract import html
from campuslife_hub.extract.limits import Limits
from campuslife_hub.jobs import JobState

__all__ = ["blob_store", "device"]

NOTICE = """<!DOCTYPE html>
<html><head><title>학사 공지</title></head>
<body>
<h1>장학금 안내</h1>
<p>신청은   이번 주
금요일까지입니다.</p>
<h2>제출 서류</h2>
<ul><li>신청서</li><li>성적 증명서</li></ul>
<h2>문의</h2>
<p>학생처</p>
<h1>행사</h1>
<p>축제는 다음 달입니다.</p>
</body></html>
"""


def extracted(tmp_path, data, limits=Limits()):
    path = tmp_path / "input"
    path.write_bytes(data)
    return html.extract(path, {}, limits)


def places(result):
    return [(block["block_type"], block["text"], block["refs"][0]["heading_path"], block["refs"][0]["block_index"]) for block in result.blocks]


def test_headings_make_the_doc_path_of_the_blocks_under_them(tmp_path):
    result = extracted(tmp_path, NOTICE.encode())

    assert places(result) == [
        ("paragraph", "학사 공지", [], 0),
        ("heading", "장학금 안내", [], 1),
        ("paragraph", "신청은 이번 주 금요일까지입니다.", ["장학금 안내"], 0),
        ("heading", "제출 서류", ["장학금 안내"], 1),
        ("paragraph", "신청서", ["장학금 안내", "제출 서류"], 0),
        ("paragraph", "성적 증명서", ["장학금 안내", "제출 서류"], 1),
        ("heading", "문의", ["장학금 안내"], 2),
        ("paragraph", "학생처", ["장학금 안내", "문의"], 0),
        ("heading", "행사", [], 2),
        ("paragraph", "축제는 다음 달입니다.", ["행사"], 0),
    ]
    assert [block["payload"] for block in result.blocks if block["block_type"] == "heading"] == [{"level": 1}, {"level": 2}, {"level": 2}, {"level": 1}]
    assert all(block["refs"][0]["kind"] == "doc_path" for block in result.blocks)
    assert (result.warnings, result.partial) == ([], False)


def test_script_and_style_are_left_out_and_inline_markup_stays_in_its_paragraph(tmp_path):
    page = (
        "<head><style>p { color: red }</style><script>var note = '<p>숨김</p>';</script></head>"
        "<body><p>마감은 <b>금요일</b><script>track()</script>입니다 &amp; 연장 &#xC5C6;음</p>"
        "<p>주소<br>본관 1층<br/>  학생처</p><!-- 주석 --></body>"
    )

    result = extracted(tmp_path, page.encode())

    assert [block["text"] for block in result.blocks] == ["마감은 금요일입니다 & 연장 없음", "주소\n본관 1층\n학생처"]


def test_a_table_row_is_a_paragraph_of_its_cells_joined_by_a_tab(tmp_path):
    page = "<table><tr><th>요일</th><th>시간</th></tr><tr><td> 월 </td><td>09:00</td></tr></table>"

    result = extracted(tmp_path, page.encode())

    assert [block["text"] for block in result.blocks] == ["요일\t시간", "월\t09:00"]


AMBIGUOUS = "책 창 청"
"""Its CP949 bytes are valid UTF-8 too (å â û): only a page's charset tells the two apart."""


def text_of(result):
    return [block["text"] for block in result.blocks]


def test_a_cp949_page_without_a_charset_reads_as_cp949(tmp_path):
    result = extracted(tmp_path, "<p>수강 신청 안내</p>".encode("cp949"))

    assert (text_of(result), result.warnings) == (["수강 신청 안내"], [])


@pytest.mark.parametrize(
    "meta",
    [
        '<meta charset="euc-kr">',
        "<META CHARSET=EUC-KR>",
        '<meta http-equiv="Content-Type" content="text/html; charset=ks_c_5601-1987">',
        "<meta http-equiv=content-type content='text/html; charset = korean'>",
    ],
)
def test_the_charset_a_meta_names_is_tried_before_utf_8(tmp_path, meta):
    page = f"<html><head>{meta}</head><body><p>{AMBIGUOUS}</p></body></html>".encode("cp949")

    assert text_of(extracted(tmp_path, page)) == [AMBIGUOUS]


def test_without_a_meta_the_same_bytes_read_as_utf_8(tmp_path):
    assert text_of(extracted(tmp_path, f"<p>{AMBIGUOUS}</p>".encode("cp949"))) == ["\u00e5 \u00e2 \u00fb"]


def test_a_meta_past_the_first_1024_bytes_is_not_read(tmp_path):
    """The HTML standard's prescan reads 1,024 bytes."""
    padding = "<!--" + " " * 1024 + "-->"
    page = f'{padding}<meta charset="euc-kr"><p>{AMBIGUOUS}</p>'.encode("cp949")

    assert text_of(extracted(tmp_path, page)) == ["\u00e5 \u00e2 \u00fb"]


def test_a_bom_outranks_the_meta(tmp_path):
    page = codecs.BOM_UTF8 + f'<meta charset="euc-kr"><p>{AMBIGUOUS}</p>'.encode()

    assert text_of(extracted(tmp_path, page)) == [AMBIGUOUS]


def test_a_page_its_meta_mislabels_reads_as_what_its_bytes_decode_as(tmp_path):
    result = extracted(tmp_path, '<meta charset="euc-kr"><p>공지 안내</p>'.encode())

    assert (text_of(result), result.warnings) == (["공지 안내"], [])


@pytest.mark.parametrize("label", ["base64", "zlib", "rot13", "utf-16", "shift_jis", "x-unknown"])
def test_a_meta_naming_no_charset_this_extractor_knows_is_ignored(tmp_path, label):
    """A Python codec name that is no charset (base64, zlib) must never reach the decoder."""
    page = f'<meta charset="{label}"><p>수강 신청</p>'.encode()

    assert text_of(extracted(tmp_path, page)) == ["수강 신청"]


def test_bytes_no_charset_decodes_are_replaced_with_a_warning(tmp_path):
    result = extracted(tmp_path, b"<p>ok \xff\xfe\xfd end</p>")

    assert text_of(result) == ["ok \ufffd\ufffd\ufffd end"]
    assert (result.warnings, result.partial) == (["replaced_characters"], False)


def test_malformed_markup_is_read_as_far_as_it_makes_sense(tmp_path):
    page = (
        "<h2>모집 <i>요강</h3>"
        "<p>첫 문단<p>둘째 문단 a < b"
        "<div>닫히지 않은 div"
        "</span></div></div><li>항목<li>다음 항목"
        "<h1>제목<p>제목 뒤 본문"
        "<td>표 밖 셀</td><a href=x>링크</a><p class=unquoted>끝"
    )

    result = extracted(tmp_path, page.encode())

    assert places(result) == [
        ("heading", "모집 요강", [], 0),
        ("paragraph", "첫 문단", ["모집 요강"], 0),
        ("paragraph", "둘째 문단 a < b", ["모집 요강"], 1),
        ("paragraph", "닫히지 않은 div", ["모집 요강"], 2),
        ("paragraph", "항목", ["모집 요강"], 3),
        ("paragraph", "다음 항목", ["모집 요강"], 4),
        ("heading", "제목", [], 1),
        ("paragraph", "제목 뒤 본문\t표 밖 셀링크", ["제목"], 0),
        ("paragraph", "끝", ["제목"], 1),
    ]
    assert (result.warnings, result.partial) == ([], False)


def test_a_line_break_in_a_heading_is_a_space_in_its_doc_path(tmp_path):
    assert places(extracted(tmp_path, "<h1>2학기<br>수강 신청</h1><p>안내</p>".encode())) == [
        ("heading", "2학기 수강 신청", [], 0), ("paragraph", "안내", ["2학기 수강 신청"], 0),
    ]


def test_text_right_after_a_heading_ends_is_a_paragraph_under_it(tmp_path):
    assert places(extracted(tmp_path, "<h2>일정</h2>다음 주 월요일".encode())) == [("heading", "일정", [], 0), ("paragraph", "다음 주 월요일", ["일정"], 0)]


def test_a_script_that_never_closes_takes_the_rest_of_the_page(tmp_path):
    assert text_of(extracted(tmp_path, b"<p>before</p><script>var x = '<p>never shown</p>';")) == ["before"]


def test_a_page_with_only_markup_has_no_blocks(tmp_path):
    result = extracted(tmp_path, b"<html><head><script>x()</script></head><body><div> </div><br></body></html>")

    assert (result.blocks, result.warnings, result.partial) == ([], [], False)


def test_a_page_longer_than_the_text_bound_takes_is_read_that_far_partial(tmp_path):
    """max_text_chars 10 reads 40 bytes of the page, markup included."""
    page = b"<p>0123456789</p><p>abcdefghij</p><p>later</p>"

    result = extracted(tmp_path, page, Limits(max_text_chars=10))

    assert text_of(result) == ["0123456789"]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_a_page_past_max_blocks_stops_there_partial(tmp_path):
    page = "".join(f"<p>문단 {number}</p>" for number in range(10)).encode()

    result = extracted(tmp_path, page, Limits(max_blocks=3))

    assert text_of(result) == ["문단 0", "문단 1", "문단 2"]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_a_paragraph_longer_than_a_block_is_cut_into_blocks_and_a_heading_is_cut(tmp_path):
    result = extracted(tmp_path, "<h3>아주 긴 제목입니다</h3><p>가나다라마바사</p>".encode(), Limits(max_block_text_chars=3))

    assert places(result) == [
        ("heading", "아주 ", [], 0),
        ("paragraph", "가나다", ["아주 "], 0),
        ("paragraph", "라마바", ["아주 "], 1),
        ("paragraph", "사", ["아주 "], 2),
    ]


def test_a_character_cut_where_the_reading_stops_is_left_out_not_replaced(tmp_path):
    """max_text_chars 3 reads 12 bytes, which end two bytes into 다."""
    page = "<p>a가나다</p>".encode()

    result = extracted(tmp_path, page, Limits(max_text_chars=3))

    assert text_of(result) == ["a가나"]
    assert result.warnings == ["limit_reached"]


async def test_an_html_file_a_client_sends_is_read_by_the_same_extractor(db, device, blob_store, tmp_path):
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("saved.htm", "<h1>강의 계획</h1><p>1주차 소개</p>".encode("cp949")))

    await hub.settle()

    assert [(job.job_type, job.state) for job in await hub.jobs() if job.job_type.startswith("extract.")] == [("extract.html", JobState.SUCCEEDED)]
    [extraction] = await hub.artifacts("extraction")
    body, _ = await hub.body(extraction)
    assert valid_body("artifact/extraction", body)
    assert [block["text"] for block in body["blocks"]] == ["강의 계획", "1주차 소개"]
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == "text/html"
