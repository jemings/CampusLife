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
from io import BytesIO
from pathlib import Path

from . import safe_xml
from .document import OBJECTS_SKIPPED, Outline
from .extracted import Extracted
from .flow import Flow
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


def _number(value: str | None) -> int | None:
    return int(value) if value is not None and NUMBER.fullmatch(value) else None


def _start(flow: Flow, name: str, attributes: Mapping[str, str], parent: str | None) -> bool:
    """Whether name opened something in flow, which its end closes."""
    if name == "hp:p":
        flow.paragraph(attributes.get("paraPrIDRef") or "")
    elif name == "hp:tbl":
        flow.table()
    elif name in BOXES:
        flow.box()
    elif name in NOTES:
        flow.note()
    elif name == "hp:equation":
        flow.equation()
    elif name == "hp:tc":
        return flow.cell()
    else:
        if name == "hp:tr":
            flow.row()
        elif name == "hp:cellAddr" and parent == "hp:tc":
            flow.address(column=_number(attributes.get("colAddr")))
        elif name == "hp:cellSpan" and parent == "hp:tc":
            flow.address(span=_number(attributes.get("colSpan")) or 1)
        elif name in RUN_CHARACTERS:
            flow.text(RUN_CHARACTERS[name])
        return False
    return True


def _section(events: Iterator[Event], outline: Outline, levels: Mapping[str, int], max_chars: int) -> bool:
    """Reads the events of a section after its root element's start; False once reading stopped."""
    flow = Flow(outline, levels, max_chars)
    current: list[tuple[str, bool]] = [(SECTION, False)]
    """Each open element's name and whether its start opened something in flow."""
    left_out = 0
    for event in events:
        if isinstance(event, Start):
            opened = False
            if left_out or event.name in LEFT_OUT:
                left_out += 1
            elif event.name in OBJECTS:
                outline.result.warn(OBJECTS_SKIPPED)
            else:
                opened = _start(flow, event.name, event.attributes, current[-1][0])
            current.append((event.name, opened))
        elif isinstance(event, End):
            _, opened = current.pop()
            if left_out:
                left_out -= 1
            elif opened:
                flow.close()
        elif not left_out:
            if current[-1][0] == "hp:t":
                flow.text(event.data)
            elif current[-1][0] == "hp:script":
                flow.script(event.data)
        if not flow.reading:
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
