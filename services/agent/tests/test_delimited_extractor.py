"""The delimited extractor (#6 decision 6): CSV and TSV rows as table_row and table_header blocks citing sheet_range."""

import codecs
import csv

import pytest
from extracted_bodies import rows, stored

from campuslife_hub.extract import delimited
from campuslife_hub.extract.limits import Limits

CSV = {"fallback_delimiter": ","}
TSV = {"fallback_delimiter": "\t"}


def extracted(tmp_path, data, params=CSV, limits=Limits()):
    path = tmp_path / "input"
    path.write_bytes(data)
    return delimited.extract(path, params, limits)


def at(a1):
    return {"kind": "sheet_range", "a1": a1}


def test_each_row_is_a_block_citing_its_range_and_a_heading_row_is_a_table_header(tmp_path):
    result = extracted(tmp_path, "이름,점수,비고\n김,90,\n이,85,재시험\n".encode())

    assert rows(result) == [
        ("table_header", "이름\t점수\t비고", at("A1:C1")),
        ("table_row", "김\t90", at("A2:B2")),
        ("table_row", "이\t85\t재시험", at("A3:C3")),
    ]
    assert (result.warnings, result.partial) == ([], False)
    assert all("payload" not in block for block in result.blocks)
    assert stored(result, params=CSV)["blocks"][0]["refs"][0]["kind"] == "sheet_range"


def test_the_range_runs_from_the_first_field_with_a_value_to_the_last_and_empty_fields_keep_their_place(tmp_path):
    result = extracted(tmp_path, b"a,b\n,,x,,y,,\n\n,,,\nonly\n")

    assert rows(result)[1:] == [("table_row", "x\t\ty", at("C2:E2")), ("table_row", "only", at("A5"))]
    stored(result)


def test_a_tab_or_line_break_inside_a_field_is_written_as_a_space(tmp_path):
    result = extracted(tmp_path, b'h1,h2\n"two\nlines","tab\there"\n')

    assert rows(result)[1] == ("table_row", "two lines\ttab here", at("A2:B2"))


def test_a_cp949_file_is_read_as_cp949(tmp_path):
    result = extracted(tmp_path, "과목,학점\n자료구조,3\n".encode("cp949"))

    assert [text for _, text, _ in rows(result)] == ["과목\t학점", "자료구조\t3"]
    assert result.warnings == []


def test_a_utf16_tsv_with_its_bom_is_read(tmp_path):
    data = codecs.BOM_UTF16_LE + "주차\t주제\n1\t트리\n".encode("utf-16-le")

    result = extracted(tmp_path, data, TSV)

    assert [text for _, text, _ in rows(result)] == ["주차\t주제", "1\t트리"]


def test_bytes_no_encoding_reads_are_replaced_with_a_warning(tmp_path):
    result = extracted(tmp_path, b"a,b\n\xff\xfe\xfa,1\n")

    assert result.warnings == ["replaced_characters"]
    assert rows(result)[1][1] == "���\t1"


@pytest.mark.parametrize(
    ("data", "params", "fields"),
    [
        (b"a;b;c\n1;2;3\n4;5;6\n", CSV, ["1", "2", "3"]),
        (b"a|b\n1|2\n3|4\n", CSV, ["1", "2"]),
        (b"a\tb\n1\t2\n3\t4\n", CSV, ["1", "2"]),
        (b"a,b\n1,2\n3,4\n", TSV, ["1", "2"]),
    ],
)
def test_the_delimiter_is_sniffed_among_comma_semicolon_tab_and_bar(tmp_path, data, params, fields):
    result = extracted(tmp_path, data, params)

    assert rows(result)[1][1].split("\t") == fields


@pytest.mark.parametrize(
    ("data", "params", "expected"),
    [
        (b"one column\nsecond row\nthird row\n", CSV, ["one column", "second row", "third row"]),
        ("자료구조 강의는 매주 화요일에 합니다\n과제는 금요일까지 냅니다\n".encode(), CSV, ["자료구조 강의는 매주 화요일에 합니다", "과제는 금요일까지 냅니다"]),
        (b"a\tb\nc,d,e\n", TSV, ["a\tb", "c,d,e"]),
        (b"a\tb\nc,d,e\n", CSV, ["a b", "c\td\te"]),
    ],
)
def test_without_a_delimiter_to_sniff_the_fallback_of_its_format_holds_and_a_blank_is_never_one(tmp_path, data, params, expected):
    result = extracted(tmp_path, data, params)

    assert [text for _, text, _ in rows(result)] == expected


def test_a_field_longer_than_the_csv_modules_default_limit_is_read(tmp_path):
    long = "가" * (csv.field_size_limit() + 10)
    before = csv.field_size_limit()

    result = extracted(tmp_path, f"head\n{long}\n".encode())

    assert rows(result)[1] == ("table_row", long, at("A2"))
    assert csv.field_size_limit() == before


def test_a_field_longer_than_a_block_may_hold_stops_reading_partial(tmp_path):
    limits = Limits(max_block_text_chars=10)

    result = extracted(tmp_path, b"a,b\n1,2\n" + b"x" * 11 + b",3\n4,5\n", limits=limits)

    assert [text for _, text, _ in rows(result)] == ["a\tb", "1\t2"]
    assert (result.warnings, result.partial) == (["limit_reached"], True)
    stored(result, limits=limits)


def test_a_file_longer_than_the_text_limit_is_read_that_far_partial(tmp_path):
    limits = Limits(max_text_chars=8)

    result = extracted(tmp_path, b"a,b\n" + b"1,2\n" * 50, limits=limits)

    assert result.partial and result.warnings == ["limit_reached"]
    assert sum(len(text) for _, text, _ in rows(result)) <= 8


def test_rows_past_the_grid_cite_the_document_and_reading_goes_on(tmp_path):
    """1048576 rows and column XFD bound sheet_range (decision 9): a row past them cites document, not a guess."""
    past_rows = b"h1,h2\n" + b"\n" * (1048576 - 1) + b"far,down\n"
    result = extracted(tmp_path, past_rows + b"," * 16384 + b"right\n" + b"," * 16383 + b"xfd\n")

    assert rows(result) == [
        ("table_row", "h1\th2", at("A1:B1")),
        ("table_row", "far\tdown", {"kind": "document"}),
        ("table_row", "right", {"kind": "document"}),
        ("table_row", "xfd", {"kind": "document"}),
    ]
    stored(result)


def test_a_row_inside_the_grid_ends_at_column_xfd(tmp_path):
    result = extracted(tmp_path, b"h\n" + b"," * 16383 + b"last\n" + b"first" + b"," * 16384 + b"over\n")

    assert rows(result)[1:] == [("table_row", "last", at("XFD2")), ("table_row", "first" + "\t" * 16384 + "over", {"kind": "document"})]
    stored(result)


@pytest.mark.parametrize(
    ("data", "header"),
    [
        (b"name,score\nkim,90\n", True),
        (b"name,email\nkim,k@example.invalid\nlee,l@example.invalid\n", False),
        (b"1,2\n3,4\n", False),
        (b"name,score\n", False),
        (b"name,\nkim,90\n", True),
    ],
)
def test_the_first_row_heads_the_columns_when_it_is_all_text_over_a_row_with_a_number(tmp_path, data, header):
    result = extracted(tmp_path, data)

    assert result.blocks[0]["block_type"] == ("table_header" if header else "table_row")


def test_an_empty_file_has_no_blocks(tmp_path):
    result = extracted(tmp_path, b"")

    assert (result.blocks, result.warnings, result.partial) == ([], [], False)


def test_the_sniffer_is_given_no_more_than_the_sample_bound_so_quotes_that_never_close_cost_little(tmp_path, monkeypatch):
    samples = []
    sniff = delimited._delimiter

    def recording(sample, fallback):
        samples.append(len(sample))
        return sniff(sample, fallback)

    monkeypatch.setattr(delimited, "_delimiter", recording)

    result = extracted(tmp_path, b',"' * (1 << 20))

    assert samples and max(samples) <= delimited.SNIFF_SAMPLE_CHARS
    assert result.blocks


def test_a_file_cut_at_the_byte_budget_is_partial_even_when_its_text_fits(tmp_path):
    """Four-byte characters: the byte budget (max_text_chars times 4) cuts the file before its characters reach the limit."""
    face = chr(0x1F600)

    result = extracted(tmp_path, (face + "\n").encode() * 200, limits=Limits(max_text_chars=100))

    assert 0 < sum(len(text) for _, text, _ in rows(result)) < 100
    assert result.partial and result.warnings == ["limit_reached"]


@pytest.mark.parametrize("end", ["\n", "\r"])
def test_a_file_cut_mid_line_at_the_byte_budget_keeps_its_whole_lines_and_its_last_record_cites_the_document(tmp_path, end):
    """Nine bytes a line, so the byte budget (400 bytes) falls inside the 45th line, after one of its characters."""
    face = chr(0x1F600)

    result = extracted(tmp_path, (face * 2 + end).encode() * 100, limits=Limits(max_text_chars=100))

    assert [text for _, text, _ in rows(result)] == [face * 2] * 44
    assert [ref for _, _, ref in rows(result)] == [at(f"A{number}") for number in range(1, 44)] + [{"kind": "document"}]
    assert result.partial and result.warnings == ["limit_reached"]


@pytest.mark.parametrize("end", ["\n", "\r"])
def test_a_quoted_field_cut_at_the_byte_budget_does_not_cite_a_range(tmp_path, end):
    """The cut falls inside a quoted field, after a line end in it: the unfinished field is the last record's, whose
    range is unknown (the orchestrator's decision on the PR3 re-review); its text is kept."""
    data = f'a,b,c\n1,"xx{end}'.encode() + b"y" * 200 + b'",3\n'

    result = extracted(tmp_path, data, limits=Limits(max_text_chars=20))

    assert rows(result) == [("table_header", "a\tb\tc", at("A1:C1")), ("table_row", "1\txx ", {"kind": "document"})]
    assert result.partial


def test_a_file_of_carriage_returns_alone_cut_at_the_byte_budget_keeps_its_whole_lines(tmp_path):
    result = extracted(tmp_path, b"a,b\r" + b"1,2\r" * 20, limits=Limits(max_text_chars=8))

    assert [text for _, text, _ in rows(result)][:1] == ["a\tb"]
    assert result.partial


def test_a_row_longer_than_a_block_cites_the_document_from_every_piece(tmp_path):
    """The orchestrator's decision on the PR3 review: a row cut into pieces, or cut short, has no sure range."""
    limits = Limits(max_block_text_chars=6)

    result = extracted(tmp_path, b"h1,h2\nabcd,efgh\nx,y\n", limits=limits)

    assert rows(result) == [
        ("table_row", "h1\th2", at("A1:B1")),
        ("table_row", "abcd\te", {"kind": "document"}),
        ("table_row", "fgh", {"kind": "document"}),
        ("table_row", "x\ty", at("A3:B3")),
    ]
    stored(result, limits=limits)


def test_a_row_cut_short_at_the_text_limit_cites_the_document(tmp_path):
    limits = Limits(max_text_chars=8)

    result = extracted(tmp_path, b"ab,cd\nefgh,ijkl\n", limits=limits)

    assert rows(result) == [("table_row", "ab\tcd", at("A1:B1")), ("table_row", "efg", {"kind": "document"})]
    assert result.partial
