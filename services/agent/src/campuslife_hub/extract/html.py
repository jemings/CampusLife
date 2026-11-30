"""The html extractor (#63 decision 15): a web page's text, HTML or XHTML, with the standard library's html.parser.

The bytes decode as text.decode does, with the charset a <meta> in the first PRESCAN_BYTES names tried before
UTF-8 when no BOM says otherwise (BOM, then meta, then UTF-8, then CP949, else UTF-8 with U+FFFD and a
replaced_characters warning); the charset a server sent in its Content-Type is not seen, since an extractor reads
the Blob's bytes alone (D2), and a page sent as EUC-KR without a meta still reads as CP949. The text of script and style is left out; nothing else is: no sanitising, since the
text is all that is kept and the page itself is only ever sent as an attachment (E18), and no boilerplate removal,
so a menu's words are read too. An h1 to h6 is a heading of its level, and the headings above a block make its
doc_path; each element of BREAKS ends a paragraph, a br breaks a line within one, and the cells of a table row are
joined by a tab. Runs of blanks are one space, as a browser shows them. Markup that does not close is read as
html.parser leaves it. A page longer than max_text_chars characters can take is read only that far, partial, with a
limit_reached warning, as is one whose text stops at document.Outline's bounds.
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
from .text import MAX_BYTES_PER_CHAR, decode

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

PRESCAN_BYTES = 1024
"""How far into the page a <meta> charset is looked for: the HTML standard's prescan."""
META_CHARSET = re.compile(rb"<meta[^>]*?charset\s*=\s*[\"']?\s*([a-z0-9_.:-]+)", re.IGNORECASE)
"""<meta charset=...> and <meta http-equiv=Content-Type content="...; charset=...">."""
EUC_KR = frozenset({
    "cseuckr", "csksc56011987", "euc-kr", "iso-ir-149", "korean", "ks_c_5601-1987", "ks_c_5601-1989", "ksc5601", "ksc_5601",
    "windows-949",
})
"""The Encoding standard's labels of EUC-KR, read as CP949, its superset. Only these change the reading: UTF-8 comes
first anyway, and a label of another charset is not read, so no label reaches the codec registry, which also holds
codecs that are no charset (base64, zlib)."""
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
"""HTML's white space."""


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
        lines = ("\t".join(cell.strip() for cell in line.split("\t")).strip() for line in "".join(self._pieces).split("\n"))
        text = [line for line in lines if line]
        level, self._level, self._pieces = self._level, None, []
        if level is not None:
            taken = self._outline.heading(level, " ".join(text))
        else:
            taken = not text or self._outline.block("paragraph", "\n".join(text))
        if not taken:
            raise _Stopped


def declared_charset(head: bytes) -> str | None:
    """cp949 when the first <meta> in head that names a charset names EUC-KR; None otherwise."""
    found = META_CHARSET.search(head)
    return "cp949" if found and found.group(1).decode("ascii").lower() in EUC_KR else None


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    budget = limits.max_text_chars * MAX_BYTES_PER_CHAR
    with open(path, "rb") as source:
        data = source.read(budget + 1)
    cut = len(data) > budget
    text, replaced = decode(data[:budget], final=not cut, declared=declared_charset(data[:PRESCAN_BYTES]))
    outline = Outline(limits)
    result = outline.result
    if replaced:
        result.warn(REPLACED_CHARACTERS)
    if cut:
        result.warn(LIMIT_REACHED)
        result.partial = True
    page = _Page(outline)
    try:
        page.feed(text)
        page.close()
        page.end_unit()
    except _Stopped:
        pass
    return result
