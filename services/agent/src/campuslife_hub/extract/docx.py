"""The docx extractor (#6): a word-processing document's body, streamed through ooxml with the standard library only.

The body comes in reading order: a paragraph is a paragraph block, or a heading block when its outline level says
so, and a table a table block (document.Outline makes their doc_path and cuts them). A paragraph's outline level is
its own w:outlineLvl, else its style's, else that of the built-in heading style it is ("heading 1" to "heading 9"),
else that of the style it is based on; level 9 is body text. Nothing else makes a heading: no font size or numbering
is taken for one (D13). The text of a paragraph is its runs' w:t, a tab or a line break where the run has one; deleted
and moved-away text and field codes are left out. Hyperlinks, content controls and insertions are read through. Of a
tracked formatting change only the properties as they stand are read: the old ones it keeps (w:pPrChange, w:tcPrChange
and their kin) set no style, level, merge or span. A text box is read from the first branch of its markup (ooxml), its
paragraphs after the paragraph it is anchored in. In a table, a cell's paragraphs join by a line feed, so by a space
in the table's text; a merged cell is written at its top-left cell, and a table inside a cell is flattened into the
cell. Images, charts, diagrams, embedded objects and equations (OMML, whatever text they hold) are left out with
objects_skipped. Headers, footers, footnotes and comments are other parts and not read.
"""

from __future__ import annotations

import re
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

from .document import OBJECTS_SKIPPED, Outline
from .extracted import Extracted
from .ooxml import OoxmlLimits, Package, integer, open_package
from .safe_xml import End, Start

VERSION = "1"
LIMITS = OoxmlLimits()
"""The default bounds and OoxmlLimits', kept as they are. Measured (local, Linux, CPython 3.12, 2026-11-30, the real child on synthetic inputs, 5 runs each: median, range in brackets, peak RSS): 300,000 paragraphs (0.8 MiB packed) stopped
at max_blocks in 0.25 s [0.25-0.25], 83 MiB; one paragraph of 2 million runs, 53 MiB of XML and 13 million
characters, stopped at max_text_chars in 8.81 s [8.74-8.90], 170 MiB; one table of 200,000 rows, 44 MiB of XML,
in 6.09 s [6.08-6.24], 143 MiB. Streaming a part runs at about 6 to 7 MiB of XML a second here, so one member at zip_max_member_bytes takes some
40 s, inside timeout_s; a package whose parts together take longer ends at the timeout, unsafe_input. Real files: #60."""
MAIN_TYPES = (
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml",
    "application/vnd.openxmlformats-officedocument.wordprocessingml.template.main+xml",
    "application/vnd.ms-word.document.macroEnabled.main+xml",
    "application/vnd.ms-word.template.macroEnabledTemplate.main+xml",
)
BUILT_IN_HEADING = re.compile(r"heading ([1-9])", re.IGNORECASE)
BODY_TEXT_LEVEL = 9
MAX_COLUMNS = 63
"""The most columns a Word table has; a cell spanning more is taken to span that many."""
RUN_CHARACTERS = {"w:tab": "\t", "w:br": "\n", "w:cr": "\n", "w:noBreakHyphen": "-"}
"""What an element inside a run writes."""
LEFT_OUT = frozenset({
    "w:moveFrom", "w:pPrChange", "w:rPrChange", "w:tcPrChange", "w:trPrChange", "w:tblPrChange", "w:tblPrExChange",
    "w:tblGridChange", "w:sectPrChange", "w:numberingChange",
})
"""Elements that are not the document as it stands: moved-away text, and the old properties a tracked change keeps,
which would otherwise set a paragraph's style or level (deleted text and field codes are no w:t)."""
OBJECTS = frozenset({"pic:pic", "v:imagedata", "c:chart", "dgm:relIds", "o:OLEObject", "w:object"})
"""Left out with objects_skipped."""
EQUATIONS = frozenset({"m:oMath", "m:oMathPara"})
"""Left out with objects_skipped, all they hold, w:t too: OMML has no linear text form, and its runs joined would read
otherwise than it means (the orchestrator's decision on the PR3 review)."""


def _outline_level(value: str | None) -> int | None:
    """A w:outlineLvl value as a heading level from 1; None for body text or a value that is no level."""
    level = integer(value)
    if level is None or level >= BODY_TEXT_LEVEL:
        return None
    return level + 1


def _levels(package: Package, document: str) -> dict[str, int]:
    """The heading level of each paragraph style that has one, by style id."""
    parts = package.related(document, "styles")
    if not parts:
        return {}
    own: dict[str, tuple[str | None, str | None, str | None]] = {}
    for style in package.tree(parts[0]).findall("w:style"):
        if style.get("w:type", "paragraph") != "paragraph":
            continue
        name, based_on = style.find("w:name"), style.find("w:basedOn")
        properties = style.find("w:pPr")
        outline = properties.find("w:outlineLvl") if properties is not None else None
        own[style.get("w:styleId", "")] = (
            outline.get("w:val") if outline is not None else None,
            name.get("w:val") if name is not None else None,
            based_on.get("w:val") if based_on is not None else None,
        )

    def own_level(style_id: str) -> tuple[bool, int | None]:
        """(whether the style says its level itself, that level)."""
        outline, name, _ = own[style_id]
        if outline is not None:
            return True, _outline_level(outline)
        built_in = BUILT_IN_HEADING.fullmatch(name or "")
        return (True, int(built_in[1])) if built_in else (False, None)

    levels: dict[str, int | None] = {}
    for start in own:
        chain: list[str] = []
        style_id: str | None = start
        found = None
        while style_id in own and style_id not in levels and style_id not in chain:
            chain.append(style_id)
            said, found = own_level(style_id)
            if said:
                break
            style_id = own[style_id][2]
        else:
            found = levels.get(style_id) if style_id is not None else None
        levels.update(dict.fromkeys(chain, found))
    return {style_id: level for style_id, level in levels.items() if level is not None}


@dataclass
class _Paragraph:
    max_chars: int
    style: str | None = None
    own_level: str | None = None
    pieces: list[str] = field(default_factory=list)
    length: int = 0
    after: list[str] = field(default_factory=list)
    """The paragraphs of text boxes anchored in it, read after it."""

    def add(self, text: str) -> None:
        if self.length <= self.max_chars:
            self.pieces.append(text)
            self.length += len(text)

    @property
    def text(self) -> str:
        return "".join(self.pieces)


@dataclass
class _Cell:
    pieces: list[str] = field(default_factory=list)
    span: int = 1
    continued: bool = False
    """A vertically merged cell below the one that holds the text."""


@dataclass
class _Table:
    rows: list[list[str]] = field(default_factory=list)
    row: list[str] | None = None

    def flattened(self) -> str:
        return " ".join(cell for row in self.rows for cell in row if cell)


class _Body:
    """The open paragraphs, tables and cells as the body's events come, innermost last."""

    def __init__(self, outline: Outline, levels: Mapping[str, int], max_chars: int):
        self._outline = outline
        self._levels = levels
        self._max_chars = max_chars
        self._open: list[_Paragraph | _Table | _Cell] = []
        self.reading = True

    def _innermost(self, kind: type) -> object | None:
        return self._open[-1] if self._open and isinstance(self._open[-1], kind) else None

    def start(self, name: str, attributes: Mapping[str, str], parent: str | None) -> None:
        if name == "w:p":
            self._open.append(_Paragraph(self._max_chars))
        elif name == "w:tbl":
            self._open.append(_Table())
        elif name == "w:tr" and (table := self._innermost(_Table)):
            table.row = []
        elif name == "w:tc" and self._innermost(_Table):
            self._open.append(_Cell())
        elif name == "w:pStyle" and parent == "w:pPr" and (paragraph := self._innermost(_Paragraph)):
            paragraph.style = attributes.get("w:val")
        elif name == "w:outlineLvl" and parent == "w:pPr" and (paragraph := self._innermost(_Paragraph)):
            paragraph.own_level = attributes.get("w:val")
        elif name == "w:gridSpan" and parent == "w:tcPr" and (cell := self._innermost(_Cell)):
            cell.span = max(1, min(integer(attributes.get("w:val")) or 1, MAX_COLUMNS))
        elif name == "w:vMerge" and parent == "w:tcPr" and (cell := self._innermost(_Cell)):
            cell.continued = attributes.get("w:val", "continue") == "continue"
        elif name in RUN_CHARACTERS and parent == "w:r" and (paragraph := self._innermost(_Paragraph)):
            paragraph.add(RUN_CHARACTERS[name])

    def text(self, data: str) -> None:
        if paragraph := self._innermost(_Paragraph):
            paragraph.add(data)

    def end(self, name: str) -> None:
        if name == "w:p" and self._innermost(_Paragraph):
            self._paragraph_ends(self._open.pop())
        elif name == "w:tc" and (cell := self._innermost(_Cell)):
            self._open.pop()
            if table := self._innermost(_Table):
                table.row = (table.row or []) + ["" if cell.continued else "\n".join(cell.pieces)] + [""] * (cell.span - 1)
        elif name == "w:tr" and (table := self._innermost(_Table)):
            table.rows.append(table.row or [])
            table.row = None
        elif name == "w:tbl" and self._innermost(_Table):
            self._table_ends(self._open.pop())

    def _paragraph_ends(self, paragraph: _Paragraph) -> None:
        texts = [paragraph.text, *paragraph.after]
        if outer := self._innermost(_Paragraph):
            outer.after.extend(text for text in texts if text.strip())
        elif cell := self._innermost(_Cell):
            cell.pieces.extend(text for text in texts if text.strip())
        else:
            level = _outline_level(paragraph.own_level) if paragraph.own_level is not None else self._levels.get(paragraph.style or "")
            if level is not None:
                self.reading = self._outline.heading(level, paragraph.text)
            elif paragraph.text.strip():
                self.reading = self._outline.block("paragraph", paragraph.text)
            for text in paragraph.after:
                self.reading = self.reading and self._outline.block("paragraph", text)

    def _table_ends(self, table: _Table) -> None:
        if cell := self._innermost(_Cell):
            cell.pieces.append(table.flattened())
        elif paragraph := self._innermost(_Paragraph):
            paragraph.after.append(table.flattened())
        else:
            self.reading = self._outline.table(table.rows)


def extract(path: Path, params: Mapping[str, object], limits: OoxmlLimits) -> Extracted:
    with open_package(path, limits) as package:
        document = package.main_part(MAIN_TYPES)
        outline = Outline(limits)
        body = _Body(outline, _levels(package, document), limits.max_text_chars)
        current: list[str] = []
        left_out = 0
        for event in package.events(document):
            if isinstance(event, Start):
                if left_out or event.name in LEFT_OUT:
                    left_out += 1
                elif event.name in EQUATIONS:
                    outline.result.warn(OBJECTS_SKIPPED)
                    left_out += 1
                elif event.name in OBJECTS:
                    outline.result.warn(OBJECTS_SKIPPED)
                else:
                    body.start(event.name, event.attributes, current[-1] if current else None)
                current.append(event.name)
            elif isinstance(event, End):
                current.pop()
                if left_out:
                    left_out -= 1
                else:
                    body.end(event.name)
            elif not left_out and current and current[-1] == "w:t":
                body.text(event.data)
            if not body.reading:
                break
        return outline.result
