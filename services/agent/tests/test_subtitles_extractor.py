"""The subtitles extractor (#13): SRT, WebVTT and SAMI cues, each a cue block citing its time in the file (media_time
by blob, D33)."""

import codecs
import time

import pytest

from campuslife_hub.extract import subtitles
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.lines import lines

SRT = {"format": "srt"}
VTT = {"format": "vtt"}
SAMI = {"format": "sami"}

LECTURE_SRT = """1
00:00:01,000 --> 00:00:04,500
오늘은 <i>정렬</i>을 배웁니다.

2
00:00:05,000 --> 01:02:03,004
버블 정렬부터
보겠습니다 &amp; 끝.
"""

LECTURE_VTT = """WEBVTT - 1주차

NOTE 이 큐는 시험용입니다

STYLE
::cue { color: yellow }

intro
00:01.000 --> 00:04.500 align:start position:10%
<v 교수>오늘은 정렬을 배웁니다.

01:00:05.000 --> 01:00:06.000
<c.loud>버블</c> 정렬
"""

LECTURE_SAMI = """<SAMI>
<HEAD><STYLE><!-- .KRCC { Name: 한국어; lang: ko-KR; } --></STYLE></HEAD>
<BODY>
<SYNC Start=1000><P Class=KRCC>오늘은 정렬을<br>배웁니다.
<SYNC Start="4500"><P Class=KRCC>&nbsp;
<sync start=5000><p class=KRCC><font color="yellow">버블</font> 정렬
<SYNC Start=6000><P Class=KRCC>끝
</BODY>
</SAMI>
"""


def extracted(tmp_path, data, params, limits=subtitles.LIMITS):
    path = tmp_path / "input"
    path.write_bytes(data if isinstance(data, bytes) else data.encode())
    return subtitles.extract(path, params, limits)


def cues(result):
    assert all(block["block_type"] == "cue" and block["refs"][0]["kind"] == "media_time" for block in result.blocks)
    return [(block["text"], block["refs"][0]["start_ms"], block["refs"][0]["end_ms"]) for block in result.blocks]


def test_srt_cues_read_with_their_times_tags_and_entities_removed(tmp_path):
    result = extracted(tmp_path, LECTURE_SRT, SRT)

    assert cues(result) == [("오늘은 정렬을 배웁니다.", 1000, 4500), ("버블 정렬부터\n보겠습니다 & 끝.", 5000, 3_723_004)]
    assert (result.warnings, result.partial) == ([], False)


def test_webvtt_cues_read_past_the_header_notes_styles_and_settings(tmp_path):
    result = extracted(tmp_path, codecs.BOM_UTF8 + LECTURE_VTT.encode(), VTT)

    assert cues(result) == [("오늘은 정렬을 배웁니다.", 1000, 4500), ("버블 정렬", 3_605_000, 3_606_000)]
    assert result.warnings == []


def test_a_sami_cue_lasts_until_the_next_sync_and_a_blank_one_shows_nothing(tmp_path):
    result = extracted(tmp_path, LECTURE_SAMI, SAMI)

    assert cues(result) == [("오늘은 정렬을\n배웁니다.", 1000, 4500), ("버블 정렬", 5000, 6000), ("끝", 6000, 6000)]
    assert result.warnings == []


@pytest.mark.parametrize(("data", "params"), [(LECTURE_SRT, SRT), (LECTURE_SAMI, SAMI)], ids=["srt", "sami"])
def test_cp949_subtitles_decode(tmp_path, data, params):
    assert cues(extracted(tmp_path, data.encode("cp949"), params)) == cues(extracted(tmp_path, data, params))


@pytest.mark.parametrize(
    ("data", "params"),
    [
        ("1\n00:00:01,000 -> 00:00:02,000\n틀림\n\n2\n00:00:03,000 --> 00:00:04,000\n맞음\n", SRT),
        ("1\n00:00:01,000 --> 00:00:61,000\n틀림\n\n2\n00:00:03,000 --> 00:00:04,000\n맞음\n", SRT),
        ("1\n00:00:05,000 --> 00:00:01,000\n틀림\n\n2\n00:00:03,000 --> 00:00:04,000\n맞음\n", SRT),
        (f"1\n{'9' * 30}:00:00,000 --> {'9' * 30}:00:01,000\n틀림\n\n2\n00:00:03,000 --> 00:00:04,000\n맞음\n", SRT),
        ("WEBVTT\n\n00:01.000 --> 00:0x.000\n틀림\n\n00:03.000 --> 00:04.000\n맞음\n", VTT),
        ("<SYNC Start=abc><P>틀림\n<SYNC Start=3000><P>맞음\n<SYNC Start=4000><P>&nbsp;\n", SAMI),
        (f"<SYNC Start={'9' * 5000}><P>틀림\n<SYNC Start=3000><P>맞음\n<SYNC Start=4000><P>&nbsp;\n", SAMI),
        (f"1\n{'9' * 5000}:00:00,000 --> 00:00:01,000\n틀림\n\n2\n00:00:03,000 --> 00:00:04,000\n맞음\n", SRT),
        (f"1\n{'9' * 17}:00:00,000 --> {'9' * 17}:00:01,000\n틀림\n\n2\n00:00:03,000 --> 00:00:04,000\n맞음\n", SRT),
        (f"<SYNC Start=3000><P>맞음\n<SYNC Start=4000><P>&nbsp;\n<SYNC Start={'9' * 20}><P>틀림\n", SAMI),
    ],
    ids=["arrow", "seconds", "backwards", "past int64", "vtt digits", "sami start", "sami start of 5,000 digits", "5,000 digits", "17 digits of hours", "sami start of 20 digits"],
)
def test_a_cue_whose_time_does_not_read_is_left_out_with_a_warning(tmp_path, data, params):
    result = extracted(tmp_path, data, params)

    assert cues(result) == [("맞음", 3000, 4000)]
    assert (result.warnings, result.partial) == (["malformed_cues"], False)


def test_cue_text_keeps_its_own_line_breaks_only(tmp_path):
    data = "1\r\n00:00:01,000 --> 00:00:02,000\r\n가\N{LINE SEPARATOR}나\x85다\r\n라\r\n"

    assert cues(extracted(tmp_path, data, SRT)) == [("가\N{LINE SEPARATOR}나\x85다\n라", 1000, 2000)]


def test_subtitles_past_the_bounds_stop_partial(tmp_path):
    data = "".join(f"{n}\n00:00:0{n},000 --> 00:00:0{n},500\n큐 {n}\n\n" for n in range(1, 4))

    result = extracted(tmp_path, data, SRT, limits=Limits(max_blocks=2))

    assert [text for text, _, _ in cues(result)] == ["큐 1", "큐 2"]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


@pytest.mark.parametrize(
    ("data", "params"),
    [
        ("1\n00:00:01,000 --> 00:00:02,000\n" + "<" * 1_000_000 + "\n", SRT),
        ("<SYNC Start=1000><P>" + "<sync" * 200_000 + "<br" * 200_000 + "<" * 200_000, SAMI),
        ("1\n" + "1" * 1_000_000 + ":00:00,000 --> 00:00:01,000\n큐\n", SRT),
    ],
    ids=["srt angle brackets", "sami unclosed tags", "srt digits"],
)
def test_a_cue_built_to_make_a_pattern_backtrack_reads_in_linear_time(tmp_path, data, params):
    started = time.perf_counter()

    extracted(tmp_path, data, params)

    assert time.perf_counter() - started < 2


def test_a_sami_cue_breaks_its_lines_at_br_alone_as_html_shows_it(tmp_path):
    data = "<SYNC Start=1000><P>오늘은\n  정렬을<BR/>배웁니다\r\n<SYNC Start=2000><P>&nbsp;"

    assert cues(extracted(tmp_path, data, SAMI)) == [("오늘은 정렬을\n배웁니다", 1000, 2000)]


def test_a_sami_cue_ends_at_the_next_sync_whose_start_reads(tmp_path):
    data = "<SYNC Start=1000><P>하나\n<SYNC Start=abc><P>깨짐\n<SYNC Start=3000><P>셋\n"

    result = extracted(tmp_path, data, SAMI)

    assert cues(result) == [("하나", 1000, 3000), ("셋", 3000, 3000)]
    assert result.warnings == ["malformed_cues"]


@pytest.mark.parametrize(("fraction", "ms"), [("5", 500), ("50", 500), ("05", 50), ("500", 500)])
def test_a_fraction_of_fewer_than_three_digits_is_tenths_or_hundredths(tmp_path, fraction, ms):
    data = f"1\n00:00:01,{fraction} --> 00:00:02,{fraction}\n큐\n"

    assert cues(extracted(tmp_path, data, SRT)) == [("큐", 1000 + ms, 2000 + ms)]


def test_subtitles_past_their_byte_budget_are_read_that_far_and_partial(tmp_path):
    data = "1\n00:00:01,000 --> 00:00:02,000\n큐\n" + "\n" * 200

    result = extracted(tmp_path, data, SRT, limits=Limits(max_text_chars=40))

    assert cues(result) == [("큐", 1000, 2000)]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


@pytest.mark.parametrize("params", [SRT, SAMI])
def test_a_cue_past_the_text_bound_is_not_gathered_and_reading_stops_partial(tmp_path, params):
    if params is SRT:
        data = "1\n00:00:00,000 --> 00:00:01,000\n앞\n\n2\n00:00:01,000 --> 00:00:02,000\n" + "ab\n" * 50 + "\n3\n00:00:02,000 --> 00:00:03,000\n뒤\n"
    else:
        data = "<SYNC Start=0><P>앞\n<SYNC Start=1000><P>" + "ab<br>" * 50 + "\n<SYNC Start=2000><P>뒤\n"

    result = extracted(tmp_path, data, params, limits=Limits(max_text_chars=100))

    assert cues(result) == [("앞", 0, 1000)]
    assert (result.warnings, result.partial) == (["limit_reached"], True)


def test_the_cue_bound_is_each_cues_own(tmp_path):
    data = "".join(f"{n}\n00:00:0{n},000 --> 00:00:0{n},500\n큐 {n}\n\n" for n in range(1, 6))

    result = extracted(tmp_path, data, SRT, limits=Limits(max_text_chars=100))

    assert [text for text, _, _ in cues(result)] == ["큐 1", "큐 2", "큐 3", "큐 4", "큐 5"]
    assert (result.warnings, result.partial) == ([], False)


@pytest.mark.parametrize(
    ("line", "shown"),
    [
        ("Q&notes R&paradise &amp 끝", "Q&notes R&paradise &amp 끝"),
        ("&notes; &amp; &lt;b&gt; &nbsp;끝", "&notes; & <b> \N{NO-BREAK SPACE}끝"),
        ("&#44032;&#xAC00;&#XAC00; &#0; &#xD800;", "가가가 \N{REPLACEMENT CHARACTER} \N{REPLACEMENT CHARACTER}"),
        ("&#" + "1" * 5000 + ";", "&#" + "1" * 5000 + ";"),
    ],
    ids=["no semicolon", "named", "numeric", "5,000 digits"],
)
def test_cue_text_reads_only_the_character_references_a_semicolon_ends(tmp_path, line, shown):
    data = f"1\n00:00:01,000 --> 00:00:02,000\n{line}\n"

    assert cues(extracted(tmp_path, data, SRT)) == [(shown, 1000, 2000)]


@pytest.mark.parametrize("text", ["", "a", "a\n", "a\n\n", "\n", "a\r\nb\rc\nd", "\r\n\r", "a\r\rb\x85c\N{LINE SEPARATOR}\r\n"])
def test_lines_read_one_at_a_time_are_the_lines(text):
    assert list(subtitles._each_line(text)) == lines(text)


BOUND = 100


@pytest.mark.parametrize(("past", "found", "partial"), [(0, ["앞", "a" * 67], False), (1, ["앞"], True)], ids=["at the bound", "one past it"])
def test_a_cue_whose_lines_with_their_ends_reach_the_bound_is_gathered_and_one_past_is_not(tmp_path, past, found, partial):
    """The cue's lines with their line ends: 1 + 1 of its number, 29 + 1 of its timing line, 67 + past + 1 of its text."""
    data = "0\n00:00:00,000 --> 00:00:00,500\n앞\n\n1\n00:00:00,000 --> 00:00:01,000\n" + "a" * (67 + past) + "\n"

    result = extracted(tmp_path, data, SRT, limits=Limits(max_text_chars=BOUND))

    assert [text for text, _, _ in cues(result)] == found
    assert result.partial is partial


@pytest.mark.parametrize(("past", "found", "partial"), [(0, ["앞", "a" * 97], False), (1, ["앞"], True)], ids=["at the bound", "one past it"])
def test_a_sami_cue_whose_markup_reaches_the_bound_is_gathered_and_one_past_is_not(tmp_path, past, found, partial):
    data = "<SYNC Start=0><P>앞\n<SYNC Start=1000><P>" + "a" * (97 + past)

    result = extracted(tmp_path, data, SAMI, limits=Limits(max_text_chars=BOUND))

    assert [text for text, _, _ in cues(result)] == found
    assert result.partial is partial


@pytest.mark.parametrize(
    ("line", "shown"),
    [("&#00000000000000000065;", "A"), ("&#x00000000000000000041;", "A"), ("&CounterClockwiseContourIntegral;", "\N{ANTICLOCKWISE CONTOUR INTEGRAL}")],
    ids=["20 decimal digits", "20 hex digits", "the longest name"],
)
def test_the_longest_references_read(tmp_path, line, shown):
    data = f"1\n00:00:01,000 --> 00:00:02,000\n{line}\n"

    assert cues(extracted(tmp_path, data, SRT)) == [(shown, 1000, 2000)]
