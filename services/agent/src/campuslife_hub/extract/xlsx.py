"""The xlsx extractor (#6 decision 5): a workbook's sheets, row by row, through ooxml with the standard library only.

Sheets come in the workbook's order, hidden ones too; a chart sheet, a dialog sheet or a macro sheet has no rows to
read and adds an objects_skipped warning. A sheet is streamed, each of its rows a block (sheet.Rows) whose text holds
the cached values (<v>): a shared string, an inline string, TRUE or FALSE, an error as written, a number as stored.
A number in a date or time format becomes ISO 8601 (YYYY-MM-DD, THH:MM:SS, both), counted from 1900 or, when the
workbook says so, 1904; no other display format is reproduced. A cell's formula goes in its row's payload as the
workbook stores it. A shared formula is stored once, at its master cell: each dependent cell gets it moved by the
offset between the two (shifted) when it can be, and none otherwise, since an empty formula would fail the whole body
(the PR1 review); an array formula stays at the first cell of its range, where it is stored. The shared strings are
read up to max_text_chars characters; a cell naming one past them leaves its value out, partial with limit_reached.
A cell without a value is an empty cell whatever its type says.
"""

from __future__ import annotations

import re
from collections.abc import Mapping
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta
from pathlib import Path

from .document import LIMIT_REACHED, OBJECTS_SKIPPED, Outline
from .extracted import Extracted
from .ooxml import OoxmlLimits, Package, integer, open_package
from .protocol import Refused, Status
from .safe_xml import End, Start, Text
from .sheet import Cell, Rows, column_letters, column_number, in_grid, sheet_name

VERSION = "1"
LIMITS = OoxmlLimits()
"""The default bounds and OoxmlLimits', kept as they are. Measured (local, Linux, CPython 3.12, 2026-11-30, the real child on synthetic inputs, 5 runs each: median, range in brackets, peak RSS): 200,000 rows of 10 numbers stopped at
max_blocks in 1.30 s [1.29-1.31], 155 MiB; 110,000 shared strings of about 8 million characters and 20,000 rows
in 0.69 s [0.68-0.70], 83 MiB; 1,048,576 rows of empty cells, 54 MiB of XML and no block, in 8.28 s [8.19-8.34],
135 MiB. Streaming a part runs at about 6 to 7 MiB of XML a second here, so one member at zip_max_member_bytes takes some
40 s, inside timeout_s; a package whose parts together take longer ends at the timeout, unsafe_input. Real files: #60."""
MAIN_TYPES = (
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.template.main+xml",
    "application/vnd.ms-excel.sheet.macroEnabled.main+xml",
    "application/vnd.ms-excel.template.macroEnabled.main+xml",
)
CELL_REF = re.compile(r"([A-Z]{1,3})([1-9][0-9]{0,8})")
ROW_NUMBER = re.compile(r"[1-9][0-9]{0,8}")
TRUE_VALUES = ("1", "true")

DATE, TIME, DATETIME = "date", "time", "datetime"
BUILTIN_FORMATS = {
    **dict.fromkeys((14, 15, 16, 17, 27, 28, 29, 30, 31, 34, 35, 36, 50, 51, 52, 53, 54, 57, 58), DATE),
    22: DATETIME,
    **dict.fromkeys((18, 19, 20, 21, 32, 33, 45, 46, 47, 55, 56), TIME),
}
"""The built-in number formats a workbook need not write out that show a date or a time: 14 to 22 and 45 to 47 in
every locale, 27 to 36 and 50 to 58 in the East Asian ones (32, 33, 55 and 56 the times there)."""
FORMAT_NOISE = re.compile(r'"[^"]*"|\\.|_.|\*.|\[(?![hms]+\])[^\]]*\]')
"""What a format code shows as it is or uses for colour, locale and padding, not as a date or time part."""
LAST_SERIAL = 2958465
"""9999-12-31."""
EPOCH_1900 = date(1899, 12, 30)
EPOCH_1900_BEFORE_MARCH = date(1899, 12, 31)
"""Serials below 60 count from here: Excel counts a 29 February 1900 that never was (serial 60)."""
EPOCH_1904 = date(1904, 1, 1)
SECONDS_A_DAY = 86400

FORMULA_TOKEN = re.compile(
    r"""(?P<string>"(?:[^"]|"")*")
    |(?P<sheet>'(?:[^']|'')*'!)
    |(?P<error>\#[A-Z0-9_/]+[!?]?)
    |(?P<cell>(?P<column_fixed>\$?)(?P<letters>[A-Z]{1,3})(?P<row_fixed>\$?)(?P<digits>[0-9]{1,7}))(?![A-Za-z0-9_.(!])
    |(?P<name>[A-Za-z_\\][A-Za-z0-9_.]*)
    |(?P<number>[0-9]+(?:\.[0-9]*)?(?:[eE][+-]?[0-9]+)?|\.[0-9]+(?:[eE][+-]?[0-9]+)?)
    |(?P<other>.)""",
    re.VERBOSE | re.DOTALL,
)
FORMULA_CONSTANTS = frozenset({"TRUE", "FALSE"})


def extract(path: Path, params: Mapping[str, object], limits: OoxmlLimits) -> Extracted:
    with open_package(path, limits) as package:
        workbook_part = package.main_part(MAIN_TYPES)
        workbook = package.tree(workbook_part)
        properties = workbook.find("s:workbookPr")
        book = _Book(
            strings=_SharedStrings.read(package, workbook_part, limits.max_text_chars),
            formats=_formats(package, workbook_part),
            epoch_1904=properties is not None and (properties.get("date1904") or "").lower() in TRUE_VALUES,
        )
        relationships = {each.id: each for each in package.relationships(workbook_part)}
        outline = Outline(limits)
        sheets = workbook.find("s:sheets")
        for entry in sheets.findall("s:sheet") if sheets is not None else ():
            relationship = relationships.get(entry.get("r:id", ""))
            if relationship is None or relationship.target is None:
                raise Refused(Status.CORRUPT, f"sheet {entry.get('name')!r} names no part of the package")
            if relationship.type != "worksheet":
                outline.result.warn(OBJECTS_SKIPPED)
                continue
            name = sheet_name(entry.get("name", ""))
            if not _read_sheet(package, relationship.target, Rows(outline, name, placed=name is not None), book, outline.result):
                break
        return outline.result


class _SharedStrings:
    def __init__(self, strings: list[str], whole: bool):
        self.strings = strings
        self.whole = whole
        """Every string of the part was read, none left out at the text limit."""

    @staticmethod
    def read(package: Package, workbook: str, max_chars: int) -> _SharedStrings:
        parts = package.related(workbook, "sharedStrings")
        if not parts:
            return _SharedStrings([], True)
        strings: list[str] = []
        left = max_chars
        pieces: list[str] = []
        phonetic = 0
        current: list[str] = []
        for event in package.events(parts[0]):
            if isinstance(event, Start):
                current.append(event.name)
                phonetic += event.name == "s:rPh"
                if event.name == "s:si":
                    pieces = []
            elif isinstance(event, End):
                current.pop()
                phonetic -= event.name == "s:rPh"
                if event.name == "s:si":
                    text = "".join(pieces)
                    if len(text) > left:
                        return _SharedStrings(strings, False)
                    left -= len(text)
                    strings.append(text)
            elif current and current[-1] == "s:t" and not phonetic:
                pieces.append(event.data)
        return _SharedStrings(strings, True)


def _format_kind(code: str) -> str | None:
    """DATE, TIME, DATETIME or None for a format code, by its first section."""
    shown = FORMAT_NOISE.sub("", code.split(";")[0]).lower()
    has_date = "y" in shown or "d" in shown
    has_time = "h" in shown or "s" in shown or "am/pm" in shown
    if "m" in shown and not has_time:
        has_date = True
    if has_date and has_time:
        return DATETIME
    return DATE if has_date else TIME if has_time else None


def _formats(package: Package, workbook: str) -> list[str | None]:
    """The date kind of each cell style (cellXfs), by its index."""
    parts = package.related(workbook, "styles")
    if not parts:
        return []
    styles = package.tree(parts[0])
    codes: dict[int, str | None] = dict(BUILTIN_FORMATS)
    custom = styles.find("s:numFmts")
    for each in custom.findall("s:numFmt") if custom is not None else ():
        if (number := integer(each.get("numFmtId"))) is not None:
            codes[number] = _format_kind(each.get("formatCode", ""))
    xfs = styles.find("s:cellXfs")
    return [codes.get(integer(xf.get("numFmtId")) or 0) for xf in (xfs.findall("s:xf") if xfs is not None else ())]


def _serial_date(days: int, epoch_1904: bool) -> date | None:
    if epoch_1904:
        return EPOCH_1904 + timedelta(days) if 0 <= days <= LAST_SERIAL - 1462 else None
    if 1 <= days < 60:
        return EPOCH_1900_BEFORE_MARCH + timedelta(days)
    if 61 <= days <= LAST_SERIAL:
        return EPOCH_1900 + timedelta(days)
    return None


def _iso(value: str, kind: str, epoch_1904: bool) -> str:
    """The serial value in kind as ISO 8601; value as it is when it is no serial of that kind."""
    try:
        serial = float(value)
    except ValueError:
        return value
    if serial != serial or serial < 0 or serial > LAST_SERIAL + 1:
        return value
    days = int(serial)
    seconds = round((serial - days) * SECONDS_A_DAY)
    if seconds == SECONDS_A_DAY:
        days, seconds = days + 1, 0
    clock = time(seconds // 3600, seconds // 60 % 60, seconds % 60)
    if kind == TIME:
        return clock.isoformat() if days == 0 else value
    day = _serial_date(days, epoch_1904)
    if day is None:
        return value
    if kind == DATE and seconds == 0:
        return day.isoformat()
    return datetime.combine(day, clock).isoformat()


def shifted(formula: str, rows: int, columns: int) -> str | None:
    """formula moved by rows and columns, as a shared formula is to a dependent cell: each relative reference moves,
    an absolute one ($) stays. None when it holds what cannot be moved for sure: a defined name, a whole row or
    column, an external or structured reference ([), or a reference the move takes off the grid."""
    out: list[str] = []
    tokens = list(FORMULA_TOKEN.finditer(formula))
    for index, token in enumerate(tokens):
        kind = token.lastgroup
        following = formula[token.end():token.end() + 1]
        before = tokens[index - 1].group() if index else ""
        if kind == "cell":
            column, row = column_number(token["letters"]), int(token["digits"])
            column += 0 if token["column_fixed"] else columns
            row += 0 if token["row_fixed"] else rows
            if not in_grid(column, row):
                return None
            out.append(f"{token['column_fixed']}{column_letters(column)}{token['row_fixed']}{row}")
        elif kind == "name":
            if following not in ("(", "!") and token.group() not in FORMULA_CONSTANTS:
                return None
            out.append(token.group())
        elif kind == "number" and ":" in (following, before):
            return None
        elif kind == "other" and token.group() == "[":
            return None
        else:
            out.append(token.group())
    return "".join(out)


@dataclass(frozen=True)
class _Book:
    strings: _SharedStrings
    formats: list[str | None]
    epoch_1904: bool


@dataclass(frozen=True)
class _Master:
    row: int
    column: int
    formula: str
    last_row: int
    last_column: int


@dataclass
class _CellReading:
    """What one <c> holds as its events come."""

    column: int
    row: int
    placed: bool
    kind: str
    style: int
    value: str = ""
    inline: str = ""
    formula: str = ""
    formula_kind: str = ""
    formula_range: str = ""
    shared_index: str = ""


def _corner(reference: str) -> tuple[int, int] | None:
    found = CELL_REF.fullmatch(reference)
    return (column_number(found[1]), int(found[2])) if found else None


def _range_start(span: str) -> tuple[int, int] | None:
    return _corner(span.partition(":")[0])


def _range_end(span: str) -> tuple[int, int] | None:
    return _corner(span.rpartition(":")[2])


class _Sheet:
    def __init__(self, book: _Book, result: Extracted):
        self._book = book
        self._result = result
        self._masters: dict[str, _Master] = {}

    def cell(self, reading: _CellReading) -> Cell:
        return Cell(*self._value(reading), formula=self._formula(reading))

    def _value(self, reading: _CellReading) -> tuple[str, bool]:
        value, kind = reading.value, reading.kind
        if not value and kind != "inlineStr":
            return "", False
        if kind == "s":
            strings = self._book.strings
            index = integer(value.strip())
            index = -1 if index is None else index
            if 0 <= index < len(strings.strings):
                return strings.strings[index], False
            if strings.whole or index < 0:
                raise Refused(Status.CORRUPT, f"a cell names shared string {value!r}, which the workbook does not have")
            self._result.partial = True
            self._result.warn(LIMIT_REACHED)
            return "", False
        if kind == "inlineStr":
            return reading.inline, False
        if kind == "b":
            return ("TRUE" if value.strip().lower() in TRUE_VALUES else "FALSE"), True
        if kind in ("str", "e"):
            return value, False
        if kind == "d":
            return value, bool(value)
        formats = self._book.formats
        date_kind = formats[reading.style] if 0 <= reading.style < len(formats) else None
        try:
            float(value)
        except ValueError:
            return value, False
        return (_iso(value, date_kind, self._book.epoch_1904) if date_kind else value), True

    def _formula(self, reading: _CellReading) -> str | None:
        text = reading.formula
        if reading.formula_kind == "dataTable" or text.startswith("="):
            return None
        if reading.formula_kind == "shared":
            if text:
                end = _range_end(reading.formula_range) or (reading.column, reading.row)
                self._masters[reading.shared_index] = _Master(reading.row, reading.column, text, end[1], end[0])
                return text
            master = self._masters.get(reading.shared_index)
            if master is None or not (master.row <= reading.row <= master.last_row and master.column <= reading.column <= master.last_column):
                return None
            return shifted(master.formula, reading.row - master.row, reading.column - master.column)
        if reading.formula_kind == "array" and reading.formula_range and _range_start(reading.formula_range) != (reading.column, reading.row):
            return None
        return text or None


def _cell_position(attributes: Mapping[str, str], row: int, previous_column: int) -> tuple[int, int, bool]:
    """(column, row, placed) of a <c>: its r, or the column after the previous one in its row when it has none."""
    reference = attributes.get("r")
    if reference is None:
        return previous_column + 1, row, True
    found = CELL_REF.fullmatch(reference)
    if found is None:
        return previous_column + 1, row, False
    return column_number(found[1]), int(found[2]), int(found[2]) == row


def _read_sheet(package: Package, part: str, rows: Rows, book: _Book, result: Extracted) -> bool:
    """The rows of one worksheet into rows; False once reading stopped."""
    sheet = _Sheet(book, result)
    current: list[str] = []
    number, placed, column = 0, True, 0
    cells: dict[int, Cell] = {}
    reading: _CellReading | None = None
    phonetic = 0
    for event in package.events(part):
        if isinstance(event, Start):
            current.append(event.name)
            attributes = event.attributes
            if event.name == "s:row":
                given = attributes.get("r")
                number = int(given) if given is not None and ROW_NUMBER.fullmatch(given) else number + 1
                placed = given is None or ROW_NUMBER.fullmatch(given) is not None
                cells, column = {}, 0
            elif event.name == "s:c":
                column, cell_row, cell_placed = _cell_position(attributes, number, column)
                reading = _CellReading(column, cell_row, cell_placed, attributes.get("t", "n"), integer(attributes.get("s")) or 0)
            elif event.name == "s:f" and reading is not None:
                reading.formula_kind = attributes.get("t", "")
                reading.formula_range = attributes.get("ref", "")
                reading.shared_index = attributes.get("si", "")
            elif event.name == "s:rPh":
                phonetic += 1
        elif isinstance(event, End):
            current.pop()
            if event.name == "s:c" and reading is not None:
                cells[reading.column] = sheet.cell(reading)
                placed = placed and reading.placed
                reading = None
            elif event.name == "s:row":
                if not rows.row(number, cells, placed=placed):
                    return False
            elif event.name == "s:rPh":
                phonetic -= 1
        elif reading is not None and current:
            _text(reading, current[-1], event, phonetic)
    return rows.end()


def _text(reading: _CellReading, element: str, event: Text, phonetic: int) -> None:
    if element == "s:v":
        reading.value += event.data
    elif element == "s:f":
        reading.formula += event.data
    elif element == "s:t" and not phonetic:
        reading.inline += event.data
