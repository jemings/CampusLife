"""The rows of a sheet or of a delimited file (#6 decisions 5, 6 and 9): how a row becomes a table_row or
table_header block, shared by every extractor that reads a grid.

A row's block cites one sheet_range from its first cell with a value, or a formula, to its last; its text is the
cells of that range joined by a tab, an empty cell an empty field (document.cell_text). The range is in A1 notation
inside the grid, columns A to XFD and rows 1 to 1048576. A row the extractor cannot place there, past the grid, at a
position it could not read, or in a sheet whose name the contract would refuse, cites document instead and does not
stop the reading (decision 9: a ref the contract refuses fails the whole body). So does a row whose text is cut,
into pieces longer than a block holds or short at max_text_chars: a piece's fields no longer start at the range's
first column (the orchestrator's decision on the PR3 review). The formulas of a row's cells go in the payload of a
table_row, keyed by cell, which names its own place; a cut row has them on its first piece alone. The first row heads the columns, a table_header without a payload, when all
its values are text and the row after it holds a number, a date or a truth value (decision 5, a guess).
"""

from __future__ import annotations

import re
import unicodedata
from collections.abc import Mapping
from dataclasses import dataclass

from .document import Outline, cell_text

MAX_ROW = 1048576
MAX_COLUMN = 16384
"""Column XFD."""
SHEET_NAME_MAX = 31
SHEET_NAME_FORBIDDEN = re.compile(r"[\\/?*\[\]:\x00-\x1f\x7f-\x9f]")


@dataclass(frozen=True)
class Cell:
    text: str
    typed: bool = False
    """A number, a date or a truth value, not text."""
    formula: str | None = None
    """The formula as the workbook stores it, without =."""


def column_letters(column: int) -> str:
    """The letters of a column, from 1 for A."""
    letters = ""
    while column:
        column, digit = divmod(column - 1, 26)
        letters = chr(ord("A") + digit) + letters
    return letters


def column_number(letters: str) -> int:
    number = 0
    for letter in letters:
        number = number * 26 + ord(letter) - ord("A") + 1
    return number


def in_grid(column: int, row: int) -> bool:
    return 1 <= column <= MAX_COLUMN and 1 <= row <= MAX_ROW


def a1(column: int, row: int) -> str:
    return f"{column_letters(column)}{row}"


def sheet_name(name: str) -> str | None:
    """The name as the Hub stores it (NFC) when the contract's sheet_range takes it, None otherwise."""
    name = unicodedata.normalize("NFC", name)
    if not 1 <= len(name) <= SHEET_NAME_MAX or SHEET_NAME_FORBIDDEN.search(name) or name[0] == "'" or name[-1] == "'":
        return None
    return name


class Rows:
    """The rows of one sheet, in order, written into outline. sheet is the sheet's name as sheet_name returned it, or
    None for a delimited file; a sheet whose name the contract refuses passes placed=False, and every row of it
    cites document."""

    def __init__(self, outline: Outline, sheet: str | None, *, placed: bool = True):
        self._outline = outline
        self._sheet = sheet
        self._placed = placed
        self._first: tuple[int, Mapping[int, Cell], bool] | None = None
        self._rows = 0

    def row(self, number: int, cells: Mapping[int, Cell], *, placed: bool = True) -> bool:
        """Row number (from 1) and its cells by column (from 1); placed=False when its position could not be read.
        A row without a value or a formula adds nothing. False once reading stopped."""
        if not any(cell.text or cell.formula for cell in cells.values()):
            return True
        self._rows += 1
        if self._rows == 1:
            self._first = (number, cells, placed)
            return True
        if self._rows == 2:
            first_number, first_cells, first_placed = self._first
            self._first = None
            header = _all_text(first_cells) and any(cell.typed for cell in cells.values())
            if not self._write(first_number, first_cells, first_placed, header=header):
                return False
        return self._write(number, cells, placed, header=False)

    def end(self) -> bool:
        """The sheet ended: a row still held for the header guess is written. False once reading stopped."""
        if self._first is None:
            return True
        number, cells, placed = self._first
        self._first = None
        return self._write(number, cells, placed, header=False)

    def _write(self, number: int, cells: Mapping[int, Cell], placed: bool, *, header: bool) -> bool:
        columns = sorted(column for column, cell in cells.items() if cell.text or cell.formula)
        first, last = columns[0], columns[-1]
        text = "\t".join(cell_text(cells[column].text) if column in cells else "" for column in range(first, last + 1))
        if self._placed and placed and in_grid(first, number) and in_grid(last, number) and self._outline.whole(text):
            span = a1(first, number) if first == last else f"{a1(first, number)}:{a1(last, number)}"
            ref: dict = {"kind": "sheet_range", "a1": span}
            if self._sheet is not None:
                ref["sheet"] = self._sheet
        else:
            ref = {"kind": "document"}
        if header:
            return self._outline.block("table_header", text, ref=ref)
        formulas = {
            a1(column, number): cells[column].formula for column in columns
            if cells[column].formula and in_grid(column, number)
        } if placed else {}
        return self._outline.block("table_row", text, payload={"formulas": formulas} if formulas else None, ref=ref, payload_on_first_piece=True)


def _all_text(cells: Mapping[int, Cell]) -> bool:
    return all(not cell.typed and not cell.formula for cell in cells.values() if cell.text or cell.formula)
