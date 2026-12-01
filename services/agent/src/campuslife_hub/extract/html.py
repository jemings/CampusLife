"""The html extractor (#63 decision 15): a web page's text, HTML or XHTML, with the standard library's html.parser.

The bytes decode as text.decode does: a BOM's UTF-8 or UTF-16, then UTF-8, then CP949, else UTF-8 with U+FFFD and
a replaced_characters warning. A <meta> charset is not read: Korean bytes valid as UTF-8 are nearly always UTF-8, a
site's old EUC-KR meta left on its UTF-8 pages included, while CP949 bytes fail UTF-8 and reach CP949 anyway. Nor is
a Content-Type's charset, which an extractor never sees (it reads the Blob's bytes alone, D2), or an XML encoding
declaration; a page in another legacy charset reads with U+FFFD.

The text of script and style is left out; nothing else is: no sanitising, since the text is all that is kept and
the page itself is only ever sent as an attachment (E18), and no boilerplate removal, so a menu's words are read too.
An h1 to h6 is a heading of its level, and the headings above a block make its doc_path. Each element of BREAKS ends
a paragraph and a br breaks a line within one. A table row is a paragraph of its cells joined by a tab, not a table
block as docx and pptx make: school sites lay pages out with nested tables, which as table blocks would be tables of
nothing. Runs of blanks within a line or a cell are one space, inline elements between them or not, as a browser
shows them. Markup that does not close is read as html.parser leaves it. A page longer than max_text_chars
characters can take is read only that far, partial, with a limit_reached warning, as is one whose text stops at
document.Outline's bounds.
"""

from __future__ import annotations

import re
from collections.abc import Mapping
from html.parser import HTMLParser
from pathlib import Path
from types import MappingProxyType

from .document import LIMIT_REACHED, REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .limits import Limits
from .text import MAX_BYTES_PER_CHAR, decode, head

VERSION = "1"
LIMITS = Limits()
"""The default bounds, kept as they are. A page is read as far as max_text_chars times MAX_BYTES_PER_CHAR bytes,
markup included, 32,000,000 bytes, a little short of a web snapshot's 32 MiB (webfetch FETCH_LIMITS). Measured
(local, Linux, CPython 3.12, 2026-11-30, the real child on synthetic 32 MiB pages, 5 runs each: median, range in
brackets, peak RSS): short paragraphs stopped at max_blocks in 0.21 s [0.20-0.22], 109 MiB; long Korean paragraphs
stopped at max_text_chars in 0.17 s [0.17-0.20], 119 MiB; markup alone, read to the byte bound, took 2.97 s
[2.93-3.08] and 111 MiB for short tags with attributes, 7.39 s [7.30-7.45] and 326 MiB for a tag around every
character, and 5.26 s [5.24-5.30] and 468 MiB, the most memory found, for text of nothing but words and < signs.
Not measured on real pages."""

DROPPED = frozenset({"script", "style"})
HEADINGS: Mapping[str, int] = MappingProxyType({f"h{level}": level for level in range(1, 7)})
BREAKS = frozenset({
    "address", "article", "aside", "blockquote", "body", "caption", "dd", "details", "dialog", "div", "dl", "dt",
    "fieldset", "figcaption", "figure", "footer", "form", "head", "header", "hgroup", "hr", "html", "legend", "li",
    "main", "nav", "ol", "p", "pre", "section", "summary", "table", "tbody", "tfoot", "thead", "title", "tr", "ul",
})
"""The elements whose start or end ends a paragraph or a heading: HTML's block-level ones, a table's rows and parts."""
CELLS = frozenset({"td", "th"})
BLANKS = re.compile(r"[ \t\n\r\f]+")
"""HTML's white space. A text node's becomes spaces as it is read, so that a line feed or tab in it is not taken for
the br or the cell that _Page writes as one; a cell's runs of spaces, the ones between inline elements among them,
fold into one when its paragraph ends."""
DECIMAL_REFERENCE = re.compile(r"&#0*([0-9]+)(;?)")
"""A decimal character reference, its leading zeros apart. html.unescape's int() refuses more than 4,300 digits,
zeros included, so a reference is bounded before it is handed on, as the subtitles extractor bounds one: see
bounded. A hexadecimal one has no such limit and is left alone."""
MAX_DIGITS = 20
"""The digits of a decimal reference, leading zeros aside, that are read; more are past any code point."""


def bounded(found: re.Match) -> str:
    """The reference with its leading zeros dropped, or U+FFFD, as html.unescape reads a reference out of range, when
    its digits past those zeros are more than MAX_DIGITS. The text of xmp and plaintext, which html.parser
    gives as it is, is bounded too: a reference there past the limit is U+FFFD, not itself."""
    digits, semicolon = found.groups()
    if len(digits) > MAX_DIGITS:
        return "\N{REPLACEMENT CHARACTER}"
    return f"&#{digits}{semicolon}"


class _Stopped(Exception):
    """Outline took no more."""


class _Page(HTMLParser):
    def __init__(self, outline: Outline):
        super().__init__(convert_charrefs=True)
        self._outline = outline
        self._level: int | None = None
        """The level of the heading being read; None in a paragraph."""
        self._pieces: list[str] = []
        self._dropping: str | None = None

    def handle_starttag(self, tag: str, attrs: list) -> None:
        if tag in DROPPED:
            self._dropping = tag
        elif tag in HEADINGS:
            self.end_unit()
            self._level = HEADINGS[tag]
        elif tag in BREAKS:
            self.end_unit()
        elif tag == "br":
            self._pieces.append("\n")
        elif tag in CELLS:
            self._pieces.append("\t")

    def handle_endtag(self, tag: str) -> None:
        if tag == self._dropping:
            self._dropping = None
        elif tag in HEADINGS or tag in BREAKS:
            self.end_unit()

    def handle_data(self, data: str) -> None:
        if self._dropping is None:
            self._pieces.append(BLANKS.sub(" ", data))

    def end_unit(self) -> None:
        """Hand Outline the heading or paragraph read since the last one ended."""
        lines = (
            "\t".join(BLANKS.sub(" ", cell).strip() for cell in line.split("\t")).strip() for line in "".join(self._pieces).split("\n")
        )
        text = [line for line in lines if line]
        level, self._level, self._pieces = self._level, None, []
        if level is not None:
            taken = self._outline.heading(level, " ".join(text))
        else:
            taken = not text or self._outline.block("paragraph", "\n".join(text))
        if not taken:
            raise _Stopped


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    return extract_bytes(head(path, limits), params, limits)


def extract_bytes(data: bytes, params: Mapping[str, object], limits: Limits) -> Extracted:
    """What extract reads from data, the file's first bytes: those past the budget, if any, say only that it goes on
    (text.head)."""
    budget = limits.max_text_chars * MAX_BYTES_PER_CHAR
    cut = len(data) > budget
    text, replaced = decode(data[:budget], final=not cut)
    outline = Outline(limits)
    result = outline.result
    if replaced:
        result.warn(REPLACED_CHARACTERS)
    if cut:
        result.warn(LIMIT_REACHED)
        result.partial = True
    page = _Page(outline)
    try:
        page.feed(DECIMAL_REFERENCE.sub(bounded, text))
        page.close()
        page.end_unit()
    except _Stopped:
        pass
    return result
