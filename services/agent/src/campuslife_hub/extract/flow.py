"""The body of a Hangul document as it is read (#7): what HWPX and HWP 5 share once their markup or records are told
apart, so the two readers place and cut blocks alike.

A reader opens and closes what its input nests, innermost last: paragraphs, and what a paragraph anchors. A body
paragraph (one no table, note or box holds) is a heading when its paragraph shape has an outline level and only then
(D13), else a paragraph block. Its footnotes and endnotes (a footnote block each, their paragraphs joined by a line
feed), its equations (an equation block of the Hancom equation script), its tables and its boxes (text boxes and
captions: a paragraph block per paragraph) come right after it, in the order they start (document.Outline makes their
doc_path and cuts them); a note or an equation inside a table comes after that table. Inside a table cell, a note or a
box, a paragraph adds its text to that cell, note or box, and a table or box there is flattened into it. A table's
cells are placed by their address in their row, so a merged cell is written at its top-left cell and the cells it
covers, which neither format writes, are empty.
"""

from __future__ import annotations

from collections.abc import Hashable, Mapping
from dataclasses import dataclass, field

from .document import Outline, cell_text

MAX_COLUMNS = 256
"""The most columns a table's rows are written with: a cell addressed or spanning past it adds none. A bound on what
a forged address makes every row hold, not Hangul's own limit."""
UNCHANGED = object()
"""A cell's column address() leaves as it is."""


@dataclass
class _Text:
    """Text as it comes, kept up to max_chars and a piece past it: reading stops at max_text_chars anyway."""

    max_chars: int
    pieces: list[str] = field(default_factory=list)
    length: int = 0

    def add(self, text: str) -> None:
        if self.length <= self.max_chars:
            self.pieces.append(text)
            self.length += len(text)

    @property
    def text(self) -> str:
        return "".join(self.pieces)


@dataclass
class _Paragraph(_Text):
    shape: Hashable = None
    after: list[_Table | _Box | _Note | _Equation] = field(default_factory=list)
    """What comes right after it: for a body paragraph its tables, boxes, notes and equations; for one inside a cell,
    note or box its tables and boxes, flattened into that."""


@dataclass
class _Equation(_Text):
    pass


@dataclass
class _Holder:
    """A cell, a note or a box: the texts of its paragraphs."""

    pieces: list[str] = field(default_factory=list)


@dataclass
class _Cell(_Holder):
    column: int | None = None
    span: int = 1


@dataclass
class _Note(_Holder):
    pass


@dataclass
class _Box(_Holder):
    pass


@dataclass
class _Table:
    """A table as its rows end. Each row is kept as its line, its cells' texts joined by a tab as far as its own cells
    reach, so a row without cells costs nothing however wide the table; once the lines kept pass max_chars, no more
    are kept, as reading cuts the table's text before them."""

    max_chars: int
    lines: list[str] = field(default_factory=list)
    reaches: list[int] = field(default_factory=list)
    """How many columns each kept line's cells reach."""
    length: int = 0
    """Of the lines kept and a line feed after each."""
    width: int = 0
    row: dict[int, str] = field(default_factory=dict)
    """The open row's cell texts by column."""
    reach: int = 0
    open_row: bool = False

    def next_row(self) -> None:
        self.end_row()
        self.open_row = True

    def place(self, cell: _Cell) -> None:
        """Places cell in the open row at its address, or after the cell before it when that is further right; past
        MAX_COLUMNS it adds nothing."""
        self.open_row = True
        column = max(max(self.row) + 1 if self.row else 0, cell.column or 0)
        if column < MAX_COLUMNS:
            self.row[column] = cell_text("\n".join(cell.pieces))
            self.reach = max(self.reach, min(column + cell.span, MAX_COLUMNS))

    def end_row(self) -> None:
        if self.open_row and self.length <= self.max_chars:
            line = "\t".join(self.row.get(column, "") for column in range(self.reach))
            self.lines.append(line)
            self.reaches.append(self.reach)
            self.length += len(line) + 1
            self.width = max(self.width, self.reach)
        self.row, self.reach, self.open_row = {}, 0, False

    def grid(self) -> list[list[str]]:
        """The rows kept, each as wide as the table, up to the first whose text takes the table's past max_chars."""
        rows: list[list[str]] = []
        length = -1
        for line, reach in zip(self.lines, self.reaches, strict=True):
            cells = (line.split("\t") if reach else []) + [""] * (self.width - reach)
            rows.append(cells)
            length += 1 + sum(map(len, cells)) + max(len(cells) - 1, 0)
            if length > self.max_chars:
                break
        return rows

    def flattened(self) -> str:
        return " ".join(text for line in self.lines for text in line.split("\t") if text)


type _Open = _Paragraph | _Table | _Cell | _Note | _Box | _Equation


def _flattened(item: _Table | _Box) -> str:
    return item.flattened() if isinstance(item, _Table) else "\n".join(item.pieces)


class Flow:
    """What is open, innermost last, and the blocks of each body paragraph once it closes. Each open method opens one
    thing, which a later close closes; one that returns a bool opens only when it returns True."""

    def __init__(self, outline: Outline, levels: Mapping[Hashable, int], max_chars: int):
        """levels: the heading level, from 1, of each paragraph shape that has an outline level."""
        self._outline = outline
        self._levels = levels
        self._max_chars = max_chars
        self._open: list[_Open] = []
        self.reading = True

    def _innermost(self, kind: type) -> object | None:
        return self._open[-1] if self._open and isinstance(self._open[-1], kind) else None

    def _nearest_paragraph(self) -> _Paragraph | None:
        return next((each for each in reversed(self._open) if isinstance(each, _Paragraph)), None)

    def _body_paragraph(self) -> _Paragraph | None:
        return self._open[0] if self._open and isinstance(self._open[0], _Paragraph) else None

    def _opened(self, item: _Open, anchor: _Paragraph | None = None) -> None:
        if anchor is not None:
            anchor.after.append(item)
        self._open.append(item)

    def paragraph(self, shape: Hashable) -> None:
        self._opened(_Paragraph(self._max_chars, shape=shape))

    def table(self) -> None:
        self._opened(_Table(self._max_chars), self._nearest_paragraph())

    def box(self) -> None:
        """A text box or a caption."""
        self._opened(_Box(), self._nearest_paragraph())

    def note(self) -> None:
        self._opened(_Note(), self._body_paragraph())

    def equation(self) -> None:
        self._opened(_Equation(self._max_chars), self._body_paragraph())

    def in_table(self) -> bool:
        return self._innermost(_Table) is not None

    def row(self) -> None:
        """Ends the innermost table's open row and opens the next."""
        if table := self._innermost(_Table):
            table.next_row()

    def cell(self) -> bool:
        """Opens a cell of the innermost table; False, opening nothing, when the innermost is no table."""
        if not self.in_table():
            return False
        self._opened(_Cell())
        return True

    def address(self, *, column: int | None | object = UNCHANGED, span: int | None = None) -> None:
        """Sets the innermost cell's column (None: none, placed after the cell before it) or column span."""
        if cell := self._innermost(_Cell):
            if column is not UNCHANGED:
                cell.column = column
            if span is not None:
                cell.span = max(1, min(span, MAX_COLUMNS))

    def text(self, data: str) -> None:
        """Text of the innermost paragraph."""
        if paragraph := self._innermost(_Paragraph):
            paragraph.add(data)

    def script(self, data: str) -> None:
        """Text of the innermost equation's script."""
        if equation := self._innermost(_Equation):
            equation.add(data)

    def close(self) -> None:
        closed = self._open.pop()
        if isinstance(closed, _Paragraph):
            self._paragraph_ends(closed)
        elif isinstance(closed, _Cell) and (table := self._innermost(_Table)):
            table.place(closed)
        elif isinstance(closed, _Table):
            closed.end_row()

    def _paragraph_ends(self, paragraph: _Paragraph) -> None:
        if self._open:
            if isinstance(holder := self._open[-1], _Holder):
                texts = [paragraph.text, *(_flattened(item) for item in paragraph.after if isinstance(item, (_Table, _Box)))]
                holder.pieces.extend(text for text in texts if text.strip())
            return
        level = self._levels.get(paragraph.shape)
        if level is not None:
            self.reading = self._outline.heading(level, paragraph.text)
        elif paragraph.text.strip():
            self.reading = self._outline.block("paragraph", paragraph.text)
        for item in paragraph.after:
            if not self.reading:
                return
            self.reading = self._after(item)

    def _after(self, item: _Table | _Box | _Note | _Equation) -> bool:
        if isinstance(item, _Table):
            return self._outline.table(item.grid())
        if isinstance(item, _Box):
            return all(self._outline.block("paragraph", text) for text in item.pieces)
        text = "\n".join(item.pieces) if isinstance(item, _Note) else item.text
        return self._outline.block("footnote" if isinstance(item, _Note) else "equation", text) if text.strip() else True
