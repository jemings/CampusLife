"""The hwpx extractor (#7 decision 1): a Hangul word-processing document (HWPX, KS X 6101), read with the standard
library only.

The file is opened through safe_zip and every part parsed through safe_xml, so what either refuses ends the job as
they say: a document type declaration in any part is unsafe_input before anything in it is expanded. A manifest
(META-INF/manifest.xml) that says a part is encrypted ends it as password_required; nothing else is read in its
place. The package part (Contents/content.hpf) lists the parts and, in its spine, their reading order: the parts the
spine names are read in that order, each once, the head part (hh:head), which Hangul lists first, for the paragraph
shapes of the sections after it, and each section part (hs:sec) for its body; a part of another root is passed over.
A package without a spine, a spine naming an item the package does not list or a part it does not hold, or one naming
no section is corrupt, as is a part two members name in different case. Once reading stops at a limit, no later part
is opened.

A paragraph is a heading when its paragraph shape has an outline level (hh:heading of type OUTLINE, level 0 the
outermost) and only then: no font size, numbering or "1." is taken for one (D13), so a document without outline
shapes has no headings. A paragraph's text is the hp:t of its runs, a tab or line break where they hold one. Its
footnotes and endnotes (one footnote block each, their paragraphs joined by a line feed), its equations (an equation
block of the Hancom equation script), its tables, its text boxes and the captions of its tables and pictures (a
paragraph block per paragraph) come right after it, in the order they start in it (document.Outline makes their
doc_path and cuts them); a footnote or an equation inside one of its tables comes after that table. Inside a table
cell, a footnote or a text box, a paragraph adds its text to that cell, note or box; a table or text box or caption
there is flattened into it. A table's cells are placed by their address, so a merged cell is written at its top-left
cell and the cells it covers, which HWPX does not write, are empty. Headers, footers, hidden comments and field
instructions are left out; automatic numbers are not written. Pictures, OLE objects, charts and videos are left out
with objects_skipped."""

from __future__ import annotations

import re
from collections.abc import Iterator, Mapping
from dataclasses import dataclass, field
from io import BytesIO
from pathlib import Path

from . import safe_xml
from .document import OBJECTS_SKIPPED, Outline, cell_text
from .extracted import Extracted
from .limits import Limits
from .protocol import Refused, Status
from .safe_xml import End, Event, Start
from .safe_zip import SafeZip, open_zip

VERSION = "1"
LIMITS = Limits()
"""The default bounds, kept as they are: a part is read whole from the archive and parsed as a stream, so the zip bounds
bind each part's size and ratio. Measured (local, Linux, CPython 3.12, 2026-11-30, the real child on synthetic inputs,
5 runs each: median, range in brackets, peak RSS): 300,000 paragraphs (48.8 MiB of section XML) stopped at max_blocks
in 0.27 s [0.26-0.29], 118 MiB; 100,000 paragraphs each with a footnote and an equation stopped at max_blocks in
0.40 s [0.40-0.40], 178 MiB; one paragraph of 2 million runs (111.5 MiB) stopped at max_text_chars in 8.45 s
[8.36-8.51], 262 MiB; one table of 170,000 rows, 251 MiB of XML just under zip_max_member_bytes, in 11.41 s
[11.37-11.49], 525 MiB; one row reaching the last of MAX_COLUMNS over a million empty rows (2.5 MiB packed, 19 MiB of
XML) stopped at max_text_chars in 2.71 s [2.68-2.78], 136 MiB, where writing every row out to the table's width had
passed mem_bytes (1 GiB) before _Table kept rows as lines. So these inputs keep inside mem_bytes and timeout_s, the
largest at half of mem_bytes; that bounds the shapes measured, not every section the member bound lets through.
Sections that together take longer end at the timeout, unsafe_input. Synthetic markup repeated without variation
deflates past zip_max_ratio (2 million like runs: some 300 times) and is unsafe_input. Real files' sizes and ratios:
#60."""
PACKAGE = "Contents/content.hpf"
MANIFEST = "META-INF/manifest.xml"
HEAD = "hh:head"
SECTION = "hs:sec"
HANCOM = re.compile(r"http://www\.hancom\.co\.kr/hwpml/[0-9]{4}/([a-z-]+)")
"""Hangul's namespaces, by year: a later year's elements read as the same names."""
HANCOM_PREFIXES = {"paragraph": "hp", "section": "hs", "head": "hh", "core": "hc"}
NAMESPACES = {
    "http://www.idpf.org/2007/opf/": "opf",
    "http://www.idpf.org/2007/opf": "opf",
    "urn:oasis:names:tc:opendocument:xmlns:manifest:1.0": "odf",
}
NUMBER = re.compile(r"[0-9]{1,9}")
"""A number written in ASCII digits: str.isdigit also takes digits int() refuses."""
MAX_COLUMNS = 256
"""The most columns a table's rows are written with: a cell addressed or spanning past it adds none. A bound on what
a forged address makes every row hold, not Hangul's own limit."""
RUN_CHARACTERS = {"hp:tab": "\t", "hp:lineBreak": "\n", "hp:fwSpace": " ", "hp:nbSpace": " ", "hp:hyphen": "-"}
"""What an element in a run's text writes; text elsewhere in a paragraph (a drawing's alternative text, the blanks of
indented markup) is not its text."""
LEFT_OUT = frozenset({"hp:header", "hp:footer", "hp:hiddenComment", "hp:fieldBegin"})
"""Not the body, with all they hold: page headers and footers, hidden comments, a field's instructions."""
OBJECTS = frozenset({"hp:pic", "hp:ole", "hp:chart", "hp:video"})
"""Left out with objects_skipped."""
NOTES = frozenset({"hp:footNote", "hp:endNote"})
BOXES = frozenset({"hp:drawText", "hp:caption"})
"""A text box's text and a table's or a picture's caption: paragraph blocks after what anchors them."""


def _qualified(name: str) -> str:
    uri, separator, local = name.rpartition(safe_xml.NAMESPACE_SEPARATOR)
    if not separator:
        return name
    hancom = HANCOM.fullmatch(uri)
    prefix = HANCOM_PREFIXES.get(hancom[1]) if hancom else NAMESPACES.get(uri)
    return f"{prefix}:{local}" if prefix else name


def _named(events: Iterator[Event]) -> Iterator[Event]:
    names: dict[str, str] = {}

    def name(raw: str) -> str:
        found = names.get(raw)
        if found is None:
            found = names[raw] = _qualified(raw)
        return found

    for event in events:
        if isinstance(event, Start):
            yield Start(name(event.name), {name(key): value for key, value in event.attributes.items()})
        elif isinstance(event, End):
            yield End(name(event.name))
        else:
            yield event


class _Package:
    """The members by name, whatever its case; two members whose names differ in case alone are no one part, so
    reading either is corrupt rather than reading one that may not be the one another reader (a rendition) takes."""

    def __init__(self, archive: SafeZip):
        self._archive = archive
        self._names: dict[str, list[str]] = {}
        for member in archive.members:
            self._names.setdefault(member.name.casefold(), []).append(member.name)

    def has(self, part: str) -> bool:
        return part.casefold() in self._names

    def events(self, part: str) -> Iterator[Event]:
        names = self._names.get(part.casefold())
        if names is None:
            raise Refused(Status.CORRUPT, f"the package has no part {part!r}")
        if len(names) > 1:
            raise Refused(Status.CORRUPT, f"the package holds part {part!r} more than once, in other case")
        return _named(safe_xml.events(BytesIO(self._archive.read(names[0]))))


def _refuse_encrypted(package: _Package) -> None:
    if not package.has(MANIFEST):
        return
    for event in package.events(MANIFEST):
        if isinstance(event, Start) and event.name == "odf:encryption-data":
            raise Refused(Status.PASSWORD_REQUIRED, "the manifest says the document is encrypted")


def _spine(package: _Package) -> list[str]:
    """The parts the spine names, in its order, each once."""
    items: dict[str, str] = {}
    order: list[str] | None = None
    for event in package.events(PACKAGE):
        if not isinstance(event, Start):
            continue
        if event.name == "opf:item":
            items.setdefault(event.attributes.get("id", ""), event.attributes.get("href", ""))
        elif event.name == "opf:spine":
            order = [] if order is None else order
        elif event.name == "opf:itemref" and order is not None:
            order.append(event.attributes.get("idref", ""))
    if order is None:
        raise Refused(Status.CORRUPT, "the package has no spine")
    parts = []
    for item in dict.fromkeys(order):
        href = items.get(item)
        if href is None:
            raise Refused(Status.CORRUPT, f"the spine names {item!r}, which the package does not list")
        parts.append(_part(package, href))
    return parts


def _part(package: _Package, href: str) -> str:
    """The member an href names: Hangul writes hrefs from the package's root, the OPF rule reads them from the
    package part's folder."""
    beside = f"{PACKAGE.rpartition('/')[0]}/{href}"
    for name in (href, beside):
        if package.has(name):
            return name
    raise Refused(Status.CORRUPT, f"the spine names {href!r}, which the package does not hold")


def _outline_levels(events: Iterator[Event]) -> dict[str, int]:
    """The heading level, from 1, of each paragraph shape that has an outline level, by its id."""
    levels: dict[str, int] = {}
    shape: str | None = None
    for event in events:
        if isinstance(event, Start):
            if event.name == "hh:paraPr":
                shape = event.attributes.get("id")
            elif event.name == "hh:heading" and shape is not None and event.attributes.get("type") == "OUTLINE":
                level = _number(event.attributes.get("level"))
                if level is not None:
                    levels[shape] = level + 1
        elif isinstance(event, End) and event.name == "hh:paraPr":
            shape = None
    return levels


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
    shape: str | None = None
    after: list[_Table | _Box | _Note | _Equation] = field(default_factory=list)
    """What comes right after it: for a body paragraph its tables, text boxes, notes and equations; for one inside a
    cell, note or box its tables and text boxes, flattened into that."""


@dataclass
class _Equation(_Text):
    pass


@dataclass
class _Holder:
    """A cell, a note or a text box: the texts of its paragraphs."""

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


def _number(value: str | None) -> int | None:
    return int(value) if value is not None and NUMBER.fullmatch(value) else None


class _Body:
    """The open paragraphs and what they hold as a section's events come, innermost last."""

    def __init__(self, outline: Outline, levels: Mapping[str, int], max_chars: int):
        self._outline = outline
        self._levels = levels
        self._max_chars = max_chars
        self._open: list[_Open] = []
        self.reading = True

    def _innermost(self, kind: type) -> object | None:
        return self._open[-1] if self._open and isinstance(self._open[-1], kind) else None

    def _nearest_paragraph(self) -> _Paragraph | None:
        return next((each for each in reversed(self._open) if isinstance(each, _Paragraph)), None)

    def _opened(self, item: _Open, anchor: _Paragraph | None = None) -> bool:
        if anchor is not None:
            anchor.after.append(item)
        self._open.append(item)
        return True

    def start(self, name: str, attributes: Mapping[str, str], parent: str | None) -> bool:
        """Whether name opened something, which its end closes."""
        body = self._open[0] if self._open and isinstance(self._open[0], _Paragraph) else None
        paragraph = self._innermost(_Paragraph)
        if name == "hp:p":
            return self._opened(_Paragraph(self._max_chars, shape=attributes.get("paraPrIDRef")))
        if name == "hp:tbl":
            return self._opened(_Table(self._max_chars), self._nearest_paragraph())
        if name in BOXES:
            return self._opened(_Box(), self._nearest_paragraph())
        if name in NOTES:
            return self._opened(_Note(), body)
        if name == "hp:equation":
            return self._opened(_Equation(self._max_chars), body)
        if name == "hp:tr" and (table := self._innermost(_Table)):
            table.next_row()
        elif name == "hp:tc" and self._innermost(_Table):
            return self._opened(_Cell())
        elif name == "hp:cellAddr" and parent == "hp:tc" and (cell := self._innermost(_Cell)):
            cell.column = _number(attributes.get("colAddr"))
        elif name == "hp:cellSpan" and parent == "hp:tc" and (cell := self._innermost(_Cell)):
            cell.span = max(1, min(_number(attributes.get("colSpan")) or 1, MAX_COLUMNS))
        elif name in RUN_CHARACTERS and paragraph:
            paragraph.add(RUN_CHARACTERS[name])
        return False

    def text(self, data: str, element: str) -> None:
        if element == "hp:t" and (paragraph := self._innermost(_Paragraph)):
            paragraph.add(data)
        elif element == "hp:script" and (equation := self._innermost(_Equation)):
            equation.add(data)

    def close(self) -> None:
        """Closes what the start of the element now ending opened."""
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
        level = self._levels.get(paragraph.shape or "")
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


def _flattened(item: _Table | _Box) -> str:
    return item.flattened() if isinstance(item, _Table) else "\n".join(item.pieces)


def _section(events: Iterator[Event], outline: Outline, levels: Mapping[str, int], max_chars: int) -> bool:
    """Reads the events of a section after its root element's start; False once reading stopped."""
    body = _Body(outline, levels, max_chars)
    current: list[tuple[str, bool]] = [(SECTION, False)]
    """Each open element's name and whether its start opened something in body."""
    left_out = 0
    for event in events:
        if isinstance(event, Start):
            opened = False
            if left_out or event.name in LEFT_OUT:
                left_out += 1
            elif event.name in OBJECTS:
                outline.result.warn(OBJECTS_SKIPPED)
            else:
                opened = body.start(event.name, event.attributes, current[-1][0])
            current.append((event.name, opened))
        elif isinstance(event, End):
            _, opened = current.pop()
            if left_out:
                left_out -= 1
            elif opened:
                body.close()
        elif not left_out:
            body.text(event.data, current[-1][0])
        if not body.reading:
            return False
    return True


def _root(events: Iterator[Event]) -> str | None:
    return next((event.name for event in events if isinstance(event, Start)), None)


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    with open_zip(path, limits) as archive:
        package = _Package(archive)
        _refuse_encrypted(package)
        if not package.has(PACKAGE):
            raise Refused(Status.CORRUPT, f"the package has no {PACKAGE}")
        outline = Outline(limits)
        levels: dict[str, int] = {}
        sections = 0
        for part in _spine(package):
            events = package.events(part)
            root = _root(events)
            if root == HEAD:
                levels = _outline_levels(events)
            elif root == SECTION:
                sections += 1
                if not _section(events, outline, levels, limits.max_text_chars):
                    break
        if not sections:
            raise Refused(Status.CORRUPT, "the spine names no section")
        return outline.result
