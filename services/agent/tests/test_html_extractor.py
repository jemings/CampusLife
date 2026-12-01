"""The html extractor (#63 decision 15): a page's text in reading order, its h1-h6 the doc_path of the blocks under
them, from synthetic pages the tests write."""

import io
import zipfile

import pytest
from extract_harness import hub_with, valid_body
from test_capture_commit import blob_store, device

from campuslife_hub.extract import html
from campuslife_hub.extract.limits import DEFAULT_LIMITS, Limits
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


@pytest.mark.parametrize(
    ("page", "text"),
    [
        ("<p>a <b>bold</b> <i> x </i> b</p>", "a bold x b"),
        ('<p>see <img alt="d"> here</p>', "see here"),
        ("<p>one\r\ntwo\r\n\r\n three</p>", "one two three"),
    ],
)
def test_blanks_between_inline_elements_fold_into_one_space(tmp_path, page, text):
    assert [block["text"] for block in extracted(tmp_path, page.encode()).blocks] == [text]


def test_a_table_row_is_a_paragraph_of_its_cells_joined_by_a_tab(tmp_path):
    page = "<table><tr><th>요일</th><th>시간</th></tr><tr><td> 월 </td><td>09:00</td></tr></table>"

    result = extracted(tmp_path, page.encode())

    assert [block["text"] for block in result.blocks] == ["요일\t시간", "월\t09:00"]


def text_of(result):
    return [block["text"] for block in result.blocks]


def test_a_cp949_page_without_a_charset_reads_as_cp949(tmp_path):
    result = extracted(tmp_path, "<p>수강 신청 안내</p>".encode("cp949"))

    assert (text_of(result), result.warnings) == (["수강 신청 안내"], [])


def test_a_cp949_page_whose_meta_says_so_reads_as_cp949(tmp_path):
    page = '<html><head><meta charset="euc-kr"></head><body><p>수강 신청 안내</p></body></html>'.encode("cp949")

    assert text_of(extracted(tmp_path, page)) == ["수강 신청 안내"]


@pytest.mark.parametrize(
    "meta",
    ['<meta charset="euc-kr">', '<!-- <meta http-equiv="Content-Type" content="text/html; charset=euc-kr"> -->'],
)
def test_a_utf_8_page_reads_as_utf_8_whatever_its_meta_says(tmp_path, meta):
    """A meta left from a site's EUC-KR days, live or commented out, must not turn its UTF-8 into CP949 mojibake:
    마감 강의 is valid CP949 too."""
    result = extracted(tmp_path, f"<html><head>{meta}</head><body><p>마감 강의</p></body></html>".encode())

    assert (text_of(result), result.warnings) == (["마감 강의"], [])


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


def test_every_heading_level_from_h1_to_h6_is_a_heading(tmp_path):
    page = "".join(f"<h{level}>{level}</h{level}>" for level in range(1, 7)) + "<p>under</p>"

    result = extracted(tmp_path, page.encode())

    assert [block.get("payload") for block in result.blocks] == [{"level": level} for level in range(1, 7)] + [None]
    assert result.blocks[-1]["refs"][0]["heading_path"] == ["1", "2", "3", "4", "5", "6"]


def test_text_after_the_last_tag_is_kept_though_it_ends_with_what_could_start_a_character_reference(tmp_path):
    """html.parser holds back a trailing & until close()."""
    assert text_of(extracted(tmp_path, b"<p>a</p>R&D")) == ["a", "R&D"]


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


def test_a_page_of_exactly_the_bytes_the_text_bound_takes_is_read_whole(tmp_path):
    page = b"<p>0123456789</p>" + b" " * 23

    result = extracted(tmp_path, page, Limits(max_text_chars=10))

    assert len(page) == 40
    assert (text_of(result), result.warnings, result.partial) == (["0123456789"], [], False)


def test_html_runs_under_the_default_limits():
    """The bounds and their measurements in html.LIMITS' docstring are those of the default table."""
    assert html.LIMITS == DEFAULT_LIMITS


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


OVERLONG = [("&#" + "1" * 5000 + ";", "decimal"), ("&#x" + "F" * 5000 + ";", "hex"), ("&#" + "1" * 5000, "decimal without a semicolon")]


@pytest.mark.parametrize(("reference", "kind"), OVERLONG, ids=[kind for _, kind in OVERLONG])
async def test_a_numeric_reference_of_thousands_of_digits_is_read_in_the_real_child_as_a_replacement_character(db, device, blob_store, tmp_path, reference, kind):
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("page.html", f"<p>a{reference}b &#44032;&#xAC00;&amp;</p>".encode()))

    await hub.settle()

    [read] = await hub.jobs("extract.html")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [extraction] = await hub.artifacts("extraction")
    body, _ = await hub.body(extraction)
    assert [block["text"] for block in body["blocks"]] == ["a\N{REPLACEMENT CHARACTER}b \N{HANGUL SYLLABLE GA}\N{HANGUL SYLLABLE GA}&"]


async def test_a_zip_whose_html_member_holds_such_a_reference_is_still_read_in_the_real_child(db, device, blob_store, tmp_path):
    out = io.BytesIO()
    with zipfile.ZipFile(out, "w") as written:
        written.writestr("a.html", "<p>x&#" + "1" * 5000 + ";y</p>")
        written.writestr("b.html", "<p>x&#x" + "F" * 5000 + ";y</p>")
        written.writestr("c.txt", "plain")
    hub = hub_with(db, blob_store, device, tmp_path)
    await hub.capture(("course.zip", out.getvalue()))

    await hub.settle()

    [read] = await hub.jobs("extract.archive")
    assert (read.state, read.outcome_code) == (JobState.SUCCEEDED, None)
    [extraction] = await hub.artifacts("extraction")
    body, _ = await hub.body(extraction)
    assert [block["text"] for block in body["blocks"] if block["block_type"] == "paragraph"] == ["x\N{REPLACEMENT CHARACTER}y", "x\N{REPLACEMENT CHARACTER}y", "plain"]


@pytest.mark.parametrize("quote", ['"', "'", ""], ids=["double", "single", "none"])
def test_an_overlong_reference_in_an_attribute_value_does_not_crash_and_the_text_stays(tmp_path, quote):
    page = f"<a title={quote}&#{'1' * 5000};{quote}>link</a><p>after</p>"

    assert text_of(extracted(tmp_path, page.encode())) == ["link", "after"]


@pytest.mark.parametrize(
    ("page", "shown"),
    [
        ("&#44032;&#xAC00;&#XAC00;&amp;&lt;", "\N{HANGUL SYLLABLE GA}" * 3 + "&<"),
        ("&#0;&#xD800;&#x110000;&#" + "9" * 20 + ";", "\N{REPLACEMENT CHARACTER}" * 4),
        *[(f"&#{'0' * zeros}65{semicolon}", "A") for zeros in (21, 4000, 5000) for semicolon in (";", "")],
        ("&#x" + "0" * 30 + "41;", "A"),
        ("&#" + "0" * 5000 + "0;", "\N{REPLACEMENT CHARACTER}"),
        ("&#" + "0" * 5000 + "1" * 21 + ";", "\N{REPLACEMENT CHARACTER}"),
        ("&#" + "1" * 5000 + ";&#44032;", "\N{REPLACEMENT CHARACTER}\N{HANGUL SYLLABLE GA}"),
    ],
    ids=["ordinary", "out of range", *[f"{zeros} zeros{semicolon}" for zeros in (21, 4000, 5000) for semicolon in (";", " no ;")], "hex padded", "all zeros", "padded overlong", "overlong then ordinary"],
)
def test_character_references_read_as_html_unescape_reads_them_and_an_overlong_numeric_one_as_a_replacement_character(tmp_path, page, shown):
    assert text_of(extracted(tmp_path, f"<p>{page}</p>".encode())) == [shown]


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


async def test_an_xhtml_file_a_client_sends_is_read_by_the_html_extractor(db, device, blob_store, tmp_path):
    """Only its name says XHTML: the format table's .xhtml narrows the text identify finds."""
    hub = hub_with(db, blob_store, device, tmp_path)
    capture = await hub.capture(("page.xhtml", b'<html xmlns="http://www.w3.org/1999/xhtml"><body><h1>T</h1><p>x</p></body></html>'))

    await hub.settle()

    assert [(job.job_type, job.state) for job in await hub.jobs() if job.job_type.startswith("extract.")] == [("extract.html", JobState.SUCCEEDED)]
    assert (await hub.attachment(capture["attachments"][0]["id"]))["detected_mime"] == "application/xhtml+xml"
