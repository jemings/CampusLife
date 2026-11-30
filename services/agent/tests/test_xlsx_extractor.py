"""The xlsx extractor (#6 decision 5 and the PR1 review's rules): a sheet's rows as table_row and table_header blocks
citing sheet_range, cached values as text, formulas in the payload."""

import unicodedata
import zipfile
from dataclasses import replace

import pytest
from extracted_bodies import rows, stored
from office_files import cell, corrupt_member, macro_members, row, worksheet, xlsx

import malicious_files
from campuslife_hub.extract import xlsx as reader
from campuslife_hub.extract.document import LIMIT_REACHED
from campuslife_hub.extract.protocol import Refused, Status

LIMITS = reader.LIMITS


def extracted(path, limits=LIMITS):
    return reader.extract(path, {}, limits)


def at(sheet, a1):
    return {"kind": "sheet_range", "sheet": sheet, "a1": a1}


def checked(result):
    """Every block passes the contract and every sheet_range names its sheet (the PR1 review)."""
    body = stored(result)
    assert all("sheet" in ref for block in body["blocks"] for ref in block["refs"] if ref["kind"] == "sheet_range")
    return body


def grades(tmp_path, **options):
    sheet = worksheet(
        row(1, cell("A1", "0", kind="s"), cell("B1", "1", kind="s"), cell("C1", "2", kind="s"))
        + row(2, cell("A2", "3", kind="s"), cell("B2", "90"), cell("C2", "180", formula="B2*2"))
        + row(3, cell("A3", "4", kind="s"), cell("B3", "85.5"), cell("C3", "171", formula="B3*2"))
    )
    return xlsx(tmp_path / "grades.xlsx", [("성적표", sheet)], strings=["이름", "점수", "두 배", "김", "이"], **options)


def test_each_row_is_a_block_of_cached_values_citing_its_sheet_range_with_its_formulas_in_the_payload(tmp_path):
    result = extracted(grades(tmp_path))

    assert rows(result) == [
        ("table_header", "이름\t점수\t두 배", at("성적표", "A1:C1")),
        ("table_row", "김\t90\t180", at("성적표", "A2:C2")),
        ("table_row", "이\t85.5\t171", at("성적표", "A3:C3")),
    ]
    assert [block.get("payload") for block in result.blocks] == [None, {"formulas": {"C2": "B2*2"}}, {"formulas": {"C3": "B3*2"}}]
    assert (result.warnings, result.partial) == ([], False)
    checked(result)


def test_a_strict_workbook_reads_as_a_transitional_one(tmp_path):
    transitional = extracted(grades(tmp_path))
    (tmp_path / "strict").mkdir()

    strict = extracted(grades(tmp_path / "strict", strict=True))

    assert strict.blocks == transitional.blocks


def test_sheets_come_in_workbook_order_and_a_chart_sheet_is_skipped_with_a_warning(tmp_path):
    first = worksheet(row(1, cell("A1", "1")))
    second = worksheet(row(2, cell("B2", "2")))
    path = xlsx(tmp_path / "book.xlsx", [("둘째", second), ("Sheet 1", first)], chart_sheets=["차트"])

    result = extracted(path)

    assert [ref for _, _, ref in rows(result)] == [at("둘째", "B2"), at("Sheet 1", "A1")]
    assert result.warnings == ["objects_skipped"]
    checked(result)


def test_the_range_runs_from_the_first_cell_with_a_value_or_a_formula_to_the_last_and_empty_cells_keep_their_place(tmp_path):
    sheet = worksheet(
        row(4, cell("B4", "x", kind="inlineStr"), cell("C4"), cell("E4", "y", kind="inlineStr"))
        + row(5, cell("C5", "", formula="A1"), cell("D5", "line\nbreak\there", kind="inlineStr"))
        + row(6, cell("A6"), cell("B6", ""))
    )

    result = extracted(xlsx(tmp_path / "a.xlsx", [("S", sheet)]))

    assert rows(result) == [("table_row", "x\t\t\ty", at("S", "B4:E4")), ("table_row", "\tline break here", at("S", "C5:D5"))]
    assert result.blocks[1]["payload"] == {"formulas": {"C5": "A1"}}
    checked(result)


def test_a_merged_range_is_written_once_at_its_top_left_cell(tmp_path):
    merges = '<mergeCells count="2"><mergeCell ref="A1:C1"/><mergeCell ref="B2:C3"/></mergeCells>'
    sheet = worksheet(
        row(1, cell("A1", "제목", kind="inlineStr"), cell("B1"), cell("C1"))
        + row(2, cell("A2", "1"), cell("B2", "합친 칸", kind="inlineStr"), cell("C2"), cell("D2", "4"))
        + row(3, cell("A3", "2"), cell("B3"), cell("C3"), cell("D3", "5")),
        after=merges,
    )

    result = extracted(xlsx(tmp_path / "m.xlsx", [("S", sheet)]))

    assert [(text, ref["a1"]) for _, text, ref in rows(result)] == [("제목", "A1"), ("1\t합친 칸\t\t4", "A2:D2"), ("2\t\t\t5", "A3:D3")]


def test_cell_types_read_as_their_cached_values(tmp_path):
    sheet = worksheet(row(
        1,
        cell("A1", "1", kind="b"), cell("B1", "0", kind="b"), cell("C1", "#DIV/0!", kind="e", formula="1/0"),
        cell("D1", "합계", kind="str", formula='"합"&"계"'), cell("E1", "인라인", kind="inlineStr"), cell("F1", "2023-03-15T00:00:00", kind="d"),
        cell("G1", "1.5E-3"),
    ))

    result = extracted(xlsx(tmp_path / "t.xlsx", [("S", sheet)]))

    assert rows(result)[0][1].split("\t") == ["TRUE", "FALSE", "#DIV/0!", "합계", "인라인", "2023-03-15T00:00:00", "1.5E-3"]
    assert result.blocks[0]["payload"] == {"formulas": {"C1": "1/0", "D1": '"합"&"계"'}}


@pytest.mark.parametrize(
    ("value", "style", "text"),
    [
        ("45000", 1, "2023-03-15"),
        ("45000.5", 2, "2023-03-15T12:00:00"),
        ("0.75", 3, "18:00:00"),
        ("1.75", 3, "1.75"),
        ("45000", 4, "45000"),
        ("0.25", 5, "0.25"),
        ("45000", 0, "45000"),
        ("59", 1, "1900-02-28"),
        ("61", 1, "1900-03-01"),
        ("60", 1, "60"),
        ("-1", 1, "-1"),
        ("not a number", 1, "not a number"),
        ("45000", 99, "45000"),
    ],
)
def test_a_date_format_turns_a_serial_into_iso_and_no_display_format_is_reproduced(tmp_path, value, style, text):
    sheet = worksheet(row(1, cell("A1", value, style=style)))

    result = extracted(xlsx(tmp_path / "d.xlsx", [("S", sheet)]))

    assert rows(result)[0][1] == text


def test_a_1904_workbook_counts_its_serials_from_1904(tmp_path):
    sheet = worksheet(row(1, cell("A1", "45000", style=1), cell("B1", "0", style=1)))

    result = extracted(xlsx(tmp_path / "d.xlsx", [("S", sheet)], date1904=True))

    assert rows(result)[0][1] == "2027-03-16\t1904-01-01"


def test_a_shared_formula_is_moved_to_each_dependent_cell_or_left_out_where_it_cannot_be(tmp_path):
    """The PR1 review: a dependent's <f t="shared"/> is empty, and an empty formula would fail the whole body."""
    sheet = worksheet(
        row(2, cell("C2", "3", formula="A2+$B$1*SUM(A2:B2)", formula_attributes=' t="shared" ref="C2:C4" si="0"'),
            cell("D2", "1", formula='Rate*A2&"A2"', formula_attributes=' t="shared" ref="D2:D3" si="1"'))
        + row(3, cell("C3", "5", formula_attributes=' t="shared" si="0"'), cell("D3", "2", formula_attributes=' t="shared" si="1"'),
              cell("E3", "9", formula_attributes=' t="shared" si="7"'))
        + row(4, cell("C4", "7", formula_attributes=' t="shared" si="0"'))
        + row(5, cell("C5", "8", formula_attributes=' t="shared" si="0"'))
    )

    result = extracted(xlsx(tmp_path / "f.xlsx", [("S", sheet)]))

    assert [block.get("payload") for block in result.blocks] == [
        {"formulas": {"C2": "A2+$B$1*SUM(A2:B2)", "D2": 'Rate*A2&"A2"'}},
        {"formulas": {"C3": "A3+$B$1*SUM(A3:B3)"}},
        {"formulas": {"C4": "A4+$B$1*SUM(A4:B4)"}},
        None,
    ]
    checked(result)


def test_an_array_formula_is_kept_at_the_first_cell_of_its_range_alone(tmp_path):
    sheet = worksheet(
        row(2, cell("D2", "3", formula="A2:A3*B2:B3", formula_attributes=' t="array" ref="D2:D3"'))
        + row(3, cell("D3", "8", formula="A2:A3*B2:B3", formula_attributes=' t="array" ref="D2:D3"'))
        + row(4, cell("D4", "9", formula="A4", formula_attributes=' t="array"'))
    )

    result = extracted(xlsx(tmp_path / "f.xlsx", [("S", sheet)]))

    assert [block.get("payload") for block in result.blocks] == [{"formulas": {"D2": "A2:A3*B2:B3"}}, None, {"formulas": {"D4": "A4"}}]


def test_formula_keys_are_cells_of_the_blocks_own_row(tmp_path):
    sheet = worksheet("".join(row(n, cell(f"A{n}", str(n)), cell(f"B{n}", str(n), formula=f"A{n}")) for n in range(1, 30)))

    result = extracted(xlsx(tmp_path / "f.xlsx", [("S", sheet)]))

    for block in result.blocks:
        number = block["refs"][0]["a1"].split(":")[0][1:]
        assert all(key[1:] == number for key in block.get("payload", {}).get("formulas", {}))


@pytest.mark.parametrize("name", ["이름이 아주 긴 시트입니다 서른한 글자를 넘어갑니다 정말로", "'quoted'", "bad[1]"])
def test_a_sheet_name_the_contract_refuses_makes_its_rows_cite_the_document(tmp_path, name):
    sheet = worksheet(row(1, cell("A1", "1"), cell("B1", "2", formula="A1")))
    path = xlsx(tmp_path / "n.xlsx", [(name, sheet), ("ok", sheet)])

    result = extracted(path)

    assert [ref for _, _, ref in rows(result)] == [{"kind": "document"}, at("ok", "A1:B1")]
    assert result.blocks[0]["payload"] == {"formulas": {"B1": "A1"}}
    stored(result)


def test_a_cell_or_a_row_past_the_grid_or_unreadable_makes_its_row_cite_the_document(tmp_path):
    sheet = worksheet(
        row(1, cell("A1", "in"), cell("XFE1", "past"))
        + row(1048577, cell("A1048577", "below"))
        + row(5, cell("b5", "lower"))
        + row(6, cell("A6", "fine"))
    )

    result = extracted(xlsx(tmp_path / "g.xlsx", [("S", sheet)]))

    assert [ref for _, _, ref in rows(result)] == [{"kind": "document"}, {"kind": "document"}, {"kind": "document"}, at("S", "A6")]
    stored(result)


def test_rows_and_cells_without_a_position_follow_the_one_before(tmp_path):
    sheet = worksheet(row(3, cell("B3", "a")) + row(None, cell("", "b"), cell("", "c")) + row(None, cell("D5", "d"), cell("", "e")))

    result = extracted(xlsx(tmp_path / "p.xlsx", [("S", sheet)]))

    assert [(text, ref["a1"]) for _, text, ref in rows(result)] == [("a", "B3"), ("b\tc", "A4:B4"), ("d\te", "D5:E5")]


def test_rich_text_runs_join_and_phonetic_runs_are_left_out(tmp_path):
    rich = '<si><r><t>자료</t></r><r><t xml:space="preserve"> 구조</t></r><rPh sb="0" eb="1"><t>じりょう</t></rPh></si>'
    sheet = worksheet(row(1, cell("A1", "0", kind="s")))

    result = extracted(xlsx(tmp_path / "r.xlsx", [("S", sheet)], strings=[rich]))

    assert rows(result)[0][1] == "자료 구조"


def test_reading_stops_at_max_blocks_partial(tmp_path):
    sheet = worksheet("".join(row(n, cell(f"A{n}", str(n))) for n in range(1, 11)))
    limits = replace(LIMITS, max_blocks=3)

    result = extracted(xlsx(tmp_path / "big.xlsx", [("S", sheet)]), limits)

    assert len(result.blocks) == 3 and result.partial and result.warnings == [LIMIT_REACHED]


def test_shared_strings_past_the_text_limit_are_not_read_and_a_cell_naming_one_is_partial(tmp_path):
    sheet = worksheet(row(1, cell("A1", "0", kind="s"), cell("B1", "1", kind="s")))

    result = extracted(xlsx(tmp_path / "s.xlsx", [("S", sheet)], strings=["하나", "둘" * 10]), replace(LIMITS, max_text_chars=5))

    assert rows(result)[0][1] == "하나"
    assert result.partial and result.warnings == [LIMIT_REACHED]


def test_a_shared_string_index_the_workbook_does_not_have_is_corrupt(tmp_path):
    sheet = worksheet(row(1, cell("A1", "5", kind="s")))

    with pytest.raises(Refused) as refused:
        extracted(xlsx(tmp_path / "s.xlsx", [("S", sheet)], strings=["하나"]))

    assert refused.value.status is Status.CORRUPT


def test_a_macro_project_and_an_external_link_are_never_read(tmp_path):
    """Decision 8: the macro member fails its CRC if anything reads it."""
    sheet = worksheet(row(1, cell("A1", "1")))
    external = [("rIdBook", "externalLink", "https://example.invalid/other.xlsx", "External"), ("rIdOutside", "sharedStrings", "file:///C:/strings.xml", "External")]
    path = xlsx(
        tmp_path / "m.xlsm", [("S", sheet)], members=macro_members("xl"), main_type="application/vnd.ms-excel.sheet.macroEnabled.main+xml",
        workbook_relationships=external,
    )
    corrupt_member(path, macro_members("xl")[0][1])

    result = extracted(path)

    assert rows(result) == [("table_row", "1", at("S", "A1"))]


LAUGHS = '<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol"><!ENTITY lol2 "&lol;&lol;&lol;&lol;&lol;&lol;&lol;&lol;">]><sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><si><t>&lol2;</t></si></sst>'


@pytest.mark.parametrize(
    ("make", "status"),
    [
        (lambda path: xlsx(path, [("S", worksheet(row(1, cell("A1", "0", kind="s"))))], raw_parts={"xl/sharedStrings.xml": LAUGHS}, strings=[]), Status.UNSAFE_INPUT),
        (lambda path: xlsx(path, [("S", LAUGHS.replace("sst", "worksheet"))]), Status.UNSAFE_INPUT),
        (lambda path: xlsx(path, [("S", "<worksheet><sheetData><row>")]), Status.CORRUPT),
        (lambda path: xlsx(path, [("S", worksheet(""))], raw_parts={"xl/_rels/workbook.xml.rels": b"<Relationships"}), Status.CORRUPT),
        (lambda path: xlsx(path, [("S", worksheet(""))], main_type="application/vnd.ms-excel.addin.macroEnabled.main+xml"), Status.UNSUPPORTED),
        (lambda path: malicious_files.xlsx(path), Status.CORRUPT),
        (lambda path: malicious_files.traversal(path), Status.UNSAFE_INPUT),
        (lambda path: malicious_files.bomb(path), Status.UNSAFE_INPUT),
        (lambda path: malicious_files.encrypted_member(path), Status.PASSWORD_REQUIRED),
    ],
)
def test_a_dangerous_or_broken_workbook_ends_with_its_outcome(tmp_path, make, status):
    path = make(tmp_path / "bad.xlsx")

    with pytest.raises(Refused) as refused:
        extracted(path)

    assert refused.value.status is status


def test_a_worksheet_listed_but_missing_is_corrupt(tmp_path):
    path = xlsx(tmp_path / "x.xlsx", [("S", worksheet(""))])
    with zipfile.ZipFile(path) as source, zipfile.ZipFile(tmp_path / "y.xlsx", "w") as target:
        for info in source.infolist():
            if info.filename != "xl/worksheets/sheet1.xml":
                target.writestr(info, source.read(info))

    with pytest.raises(Refused) as refused:
        extracted(tmp_path / "y.xlsx")

    assert refused.value.status is Status.CORRUPT


@pytest.mark.parametrize(
    ("formula", "moved"),
    [
        ("A1+B$1+$C1+$D$1", "A2+B$1+$C2+$D$1"),
        ("Sheet2!A1*'내 시트'!B1", "Sheet2!A2*'내 시트'!B2"),
        ("LOG10(A1)+DATA1!A1", "LOG10(A2)+DATA1!A2"),
        ('IF(A1>0,"A1",#REF!)+TRUE', 'IF(A2>0,"A1",#REF!)+TRUE'),
        ("1.5E+3*A1", "1.5E+3*A2"),
        ("SUM(A:A)", None),
        ("SUM(1:3)", None),
        ("Table1[Col]", None),
        ("[1]Sheet1!A1", None),
        ("Rate*A1", None),
        ("XFD1", None),
    ],
)
def test_a_shared_formula_moves_its_relative_references_or_gives_up(formula, moved):
    assert reader.shifted(formula, 1, 0 if formula != "XFD1" else 1) == moved


def test_a_move_off_the_top_of_the_grid_gives_up():
    assert reader.shifted("A1", -1, 0) is None


def test_a_formula_past_column_xfd_is_not_keyed(tmp_path):
    sheet = worksheet(row(1, cell("A1", "1"), cell("XFE1", "2", formula="A1")))

    result = extracted(xlsx(tmp_path / "g.xlsx", [("S", sheet)]))

    assert result.blocks[0]["refs"][0] == {"kind": "document"}
    assert "payload" not in result.blocks[0]
    stored(result)


def test_a_cell_placed_in_another_row_keys_no_formula(tmp_path):
    result = extracted(xlsx(tmp_path / "g.xlsx", [("S", worksheet(row(5, cell("A7", "1", formula="B1"))))]))

    assert result.blocks[0]["refs"][0] == {"kind": "document"} and "payload" not in result.blocks[0]


def test_a_decomposed_sheet_name_is_measured_as_the_hub_stores_it(tmp_path):
    name = unicodedata.normalize("NFD", "가" * 31)

    result = extracted(xlsx(tmp_path / "n.xlsx", [(name, worksheet(row(1, cell("A1", "1"))))]))

    assert result.blocks[0]["refs"][0] == at("가" * 31, "A1")


def test_a_shared_string_index_in_other_digits_than_ascii_is_corrupt(tmp_path):
    sheet = worksheet(row(1, cell("A1", "x", kind="inlineStr"), cell("B1", "²", kind="s")))

    with pytest.raises(Refused) as refused:
        extracted(xlsx(tmp_path / "d.xlsx", [("S", sheet)], strings=["a"]))

    assert refused.value.status is Status.CORRUPT


def test_a_number_in_other_digits_in_a_style_or_a_row_is_read_as_none(tmp_path):
    styles = '<numFmts count="1"><numFmt numFmtId="²" formatCode="yyyy"/></numFmts><cellXfs count="1"><xf numFmtId="²"/></cellXfs>'
    sheet = worksheet('<row r="²">' + cell("", "45000").replace("<c>", '<c s="²">') + "</row>")

    result = extracted(xlsx(tmp_path / "d.xlsx", [("S", sheet)], styles=styles))

    assert rows(result) == [("table_row", "45000", {"kind": "document"})]


def test_a_cell_without_a_value_is_an_empty_cell_whatever_its_type(tmp_path):
    sheet = worksheet(row(1, cell("A1", "x", kind="inlineStr"), '<c r="B1" t="s"/>', '<c r="C1" t="b"/>', '<c r="D1" t="e"/>', cell("E1", "y", kind="inlineStr")))

    result = extracted(xlsx(tmp_path / "e.xlsx", [("S", sheet)], strings=["a"]))

    assert rows(result) == [("table_row", "x\t\t\t\ty", at("S", "A1:E1"))]


def test_a_row_longer_than_a_block_cites_the_document_and_keeps_its_formulas_once(tmp_path):
    limits = replace(LIMITS, max_block_text_chars=6)
    sheet = worksheet(row(1, cell("A1", "abcd", kind="inlineStr"), cell("B1", "efgh", kind="str", formula='"efgh"')) + row(2, cell("A2", "x", kind="inlineStr")))

    result = extracted(xlsx(tmp_path / "l.xlsx", [("S", sheet)]), limits)

    assert [(text, ref, block.get("payload")) for (_, text, ref), block in zip(rows(result), result.blocks)] == [
        ("abcd\te", {"kind": "document"}, {"formulas": {"B1": '"efgh"'}}),
        ("fgh", {"kind": "document"}, None),
        ("x", at("S", "A2"), None),
    ]
    stored(result, limits=limits)
