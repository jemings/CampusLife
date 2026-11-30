"""The hwp extractor (#7 decision 2): a Hangul word-processing document in the HWP 5 binary format, read with the
standard library and the cfb gate.

The file is a compound file opened through cfb, so what olefile cannot parse is corrupt and running out of memory
goes on to the child's EXIT_MEMORY. A file of more entries than cfb_max_entries is unsafe_input, and one holding two
entries whose paths differ in case alone is corrupt (the compound file format takes them for one name, so which a
rendition reads is not known). FileHeader comes first: its signature, version 5 (another version is unsupported:
HWP 3 is no compound file, and a later one is not known), then its property bits. DRM, certificate DRM and
certificate encryption are unsupported, as no password opens them; a password and a distribution document (배포용,
its body encrypted for viewing only) need a password, each named in the reason. Nothing is read in their place: not
PrvText, the preview text. Then DocInfo for the paragraph shapes and BodyText/SectionN by N.

DocInfo and each section are raw deflate when FileHeader's compressed bit says so, inflated under the zip bounds of
this reader's table: zip_max_member_bytes and zip_max_ratio a stream, zip_max_total_bytes the streams together,
unsafe_input past them; one that does not inflate or ends before its deflate stream does is corrupt. A stream
is a run of records, each a 32-bit header (tag, level, size, the size in the next 32 bits when it is 0xFFF) and its
payload; one that runs past its stream is corrupt. A record's children follow it one level deeper, and a list's
paragraphs (a cell's, a note's, a text box's, a caption's) follow its list header at that header's own level.

A paragraph is a heading when its paragraph shape (the DocInfo PARA_SHAPE of its index) has an outline head and only
then (D13): its level is the shape's level counted from 1. A paragraph's text is its PARA_TEXT, UTF-16 with a
replacement character and replaced_characters for a lone surrogate; a tab, a line break, a hyphen and the two fixed
spaces are written, the other control characters (an automatic number, a field's start and end, a control's anchor)
are not. Paragraphs, tables, footnotes and endnotes, equations (the EQEDIT script), text boxes and captions are placed
as flow.py places them, as for HWPX. A table's cells are the list headers after its TABLE record, each placed in the
column its address names, a new row where the row address changes; list headers before that record are its caption.
A control other than a table, a drawing (gso: a text box, a picture...), an equation and a note is left out with all
it holds: headers, footers, hidden comments, fields. Pictures, OLE objects, charts and videos are left out with
objects_skipped.
"""

from __future__ import annotations

import re
import struct
import zlib
from collections.abc import Iterator, Mapping, Sequence
from dataclasses import dataclass
from pathlib import Path

from .cfb import Compound, open_cfb
from .document import OBJECTS_SKIPPED, REPLACED_CHARACTERS, Outline
from .extracted import Extracted
from .flow import Flow
from .limits import Limits
from .protocol import Refused, Status

VERSION = "1"


@dataclass(frozen=True)
class HwpLimits(Limits):
    cfb_max_entries: int = 10_000
    """Streams and storages of one file; more is unsafe_input before any is read. olefile finds a stream by walking
    its storage's entries in turn, so reading every section of a file costs about the square of their number.
    Measured (local, Linux, CPython 3.12, 2026-12-01, the real child on synthetic inputs of tests/hwp_files.py, 5
    runs each: median, range in brackets, peak RSS): 9,997 one-paragraph sections, 10,000 entries, read in 4.10 s
    [4.06-4.11], 43 MiB; 25,000 entries with the bound lifted stopped at max_blocks, 20,000 sections in, after
    20.03 s [19.63-20.41], 68 MiB. The bound is checked once olefile has read the directory: that file under the
    default was unsafe_input in 1.45 s [1.42-1.45], 50 MiB. Real files' counts: #60."""


LIMITS = HwpLimits()
"""The zip bounds kept as they are for DocInfo and the sections. Measured as cfb_max_entries: 300,000 paragraphs
stopped at max_blocks in 0.16 s [0.15-0.16], 59 MiB; one paragraph of 12 million characters at max_text_chars in
0.27 s [0.26-0.28], 111 MiB; a table of 60,000 rows of three cells (row addresses are 16-bit) in 1.16 s
[1.13-1.16], 71 MiB; 100,000 paragraphs each with a footnote and an equation at max_blocks in 0.21 s [0.20-0.22],
83 MiB; a section inflating to 248 MiB, just under zip_max_member_bytes at some 150 times its size, at
max_text_chars in 0.37 s [0.36-0.40], 518 MiB, the most: a section is inflated whole before its records are read,
so that bound and mem_bytes go together. Syllables that vary deflate some 1.7 times, a 3,000-syllable run repeated
some 150; one repeated without variation passes zip_max_ratio and is unsafe_input. Real files' ratios: #60."""

SIGNATURE = b"HWP Document File"
HEADER_BYTES = 40
"""FileHeader's signature (32 bytes), version and property bits."""
COMPRESSED, PASSWORD, DISTRIBUTION, DRM, CERTIFICATE_ENCRYPTION, CERTIFICATE_DRM = 1, 2, 4, 16, 256, 1024
UNSUPPORTED = (
    (DRM, "the document is DRM-protected"),
    (CERTIFICATE_DRM, "the document is protected by certificate DRM"),
    (CERTIFICATE_ENCRYPTION, "the document is encrypted to a certificate"),
)
"""Checked before the password bits: no password opens these."""
NEEDS_PASSWORD = (
    (PASSWORD, "the document is protected by a password"),
    (DISTRIBUTION, "the document is a distribution document (배포용), its body encrypted"),
)

TAG = 0x010
PARA_SHAPE = TAG + 9
PARA_HEADER, PARA_TEXT = TAG + 50, TAG + 51
CTRL_HEADER, LIST_HEADER = TAG + 55, TAG + 56
SHAPE_COMPONENT, TABLE = TAG + 60, TAG + 61
SHAPE_COMPONENT_OLE, SHAPE_COMPONENT_PICTURE, EQEDIT = TAG + 68, TAG + 69, TAG + 72
CHART_DATA, VIDEO_DATA = TAG + 79, TAG + 82
OBJECTS = frozenset({SHAPE_COMPONENT_OLE, SHAPE_COMPONENT_PICTURE, CHART_DATA, VIDEO_DATA})
"""Left out with objects_skipped."""
TABLE_CONTROL, DRAWING, EQUATION = "tbl ", "gso ", "eqed"
NOTES = frozenset({"fn  ", "en  "})
READ_CONTROLS = frozenset({TABLE_CONTROL, DRAWING, EQUATION, *NOTES})
OUTLINE_HEAD = 1
"""A paragraph shape's head kind (bits 23-24 of its first property word): 1 is an outline, 2 a number, 3 a bullet."""

RECORD = struct.Struct("<I")
EXTENDED_SIZE = 0xFFF
CHARACTERS = {9: "\t", 10: "\n", 24: "-", 30: " ", 31: " "}
"""What a control character in a paragraph's text writes: a tab, a line break, a hyphen, a non-breaking and a
fixed-width space."""
ONE_UNIT = frozenset({0, 10, 13, *range(24, 32)})
"""Control characters of one code unit; the others below 32 take eight, the rest of them the control's data."""
CONTROL = re.compile(rb"(?=[\x00-\x1f]\x00)")
"""Where a control character may start; one at an odd offset is no code unit."""
SECTION = re.compile(r"section([0-9]{1,9})")


def _records(data: bytes, stream: str) -> Iterator[tuple[int, int, bytes]]:
    """The tag, level and payload of each record of a stream."""
    offset, end = 0, len(data)
    while offset < end:
        if offset + RECORD.size > end:
            raise Refused(Status.CORRUPT, f"a record header at {offset} of {stream} runs past its {end} bytes")
        (header,) = RECORD.unpack_from(data, offset)
        offset += RECORD.size
        tag, level, size = header & 0x3FF, header >> 10 & 0x3FF, header >> 20
        if size == EXTENDED_SIZE:
            if offset + RECORD.size > end:
                raise Refused(Status.CORRUPT, f"a record size at {offset} of {stream} runs past its {end} bytes")
            (size,) = RECORD.unpack_from(data, offset)
            offset += RECORD.size
        if offset + size > end:
            raise Refused(Status.CORRUPT, f"a record of {size} bytes at {offset} of {stream} runs past its {end} bytes")
        yield tag, level, data[offset:offset + size]
        offset += size


def _inflated(raw: bytes, stream: str, limits: Limits) -> bytes:
    by_ratio = max(len(raw), 1) * limits.zip_max_ratio
    bound = min(limits.zip_max_member_bytes, by_ratio)
    inflater = zlib.decompressobj(-zlib.MAX_WBITS)
    try:
        data = inflater.decompress(raw, bound + 1)
    except zlib.error as error:
        raise Refused(Status.CORRUPT, f"{stream} does not inflate: {error}") from None
    if len(data) > bound:
        past = f"more than {limits.zip_max_ratio} times its {len(raw)} bytes" if bound == by_ratio else f"past {bound} bytes"
        raise Refused(Status.UNSAFE_INPUT, f"{stream} inflates {past}")
    if not inflater.eof:
        raise Refused(Status.CORRUPT, f"{stream} ends before its deflate stream does")
    return data


class _Streams:
    """The file's entries by path whatever its case, read under the reader's bounds."""

    def __init__(self, compound: Compound, limits: HwpLimits):
        self._compound = compound
        self._limits = limits
        self._total = 0
        entries = compound.entries()
        if len(entries) > limits.cfb_max_entries:
            raise Refused(Status.UNSAFE_INPUT, f"the file holds {len(entries)} entries, more than {limits.cfb_max_entries}")
        self._paths: dict[tuple[str, ...], tuple[str, ...]] = {}
        for path in entries:
            key = tuple(name.casefold() for name in path)
            if key in self._paths:
                raise Refused(Status.CORRUPT, f"the file holds {'/'.join(path)} more than once, in other case")
            self._paths[key] = path

    def read(self, *path: str) -> bytes:
        found = self._paths.get(tuple(name.casefold() for name in path))
        if found is None:
            raise Refused(Status.CORRUPT, f"the file has no {'/'.join(path)}")
        return self._compound.read(found, max_bytes=self._limits.zip_max_member_bytes)

    def unpacked(self, path: Sequence[str], compressed: bool) -> bytes:
        raw = self.read(*path)
        data = _inflated(raw, "/".join(path), self._limits) if compressed else raw
        self._total += len(data)
        if self._total > self._limits.zip_max_total_bytes:
            raise Refused(Status.UNSAFE_INPUT, f"the streams hold more than {self._limits.zip_max_total_bytes} bytes together")
        return data

    def sections(self) -> list[tuple[str, ...]]:
        """BodyText's SectionN streams by N."""
        numbered = [
            (int(found[1]), path) for key, path in self._paths.items()
            if len(key) == 2 and key[0] == "bodytext" and (found := SECTION.fullmatch(key[1]))
        ]
        if not numbered:
            raise Refused(Status.CORRUPT, "the file has no BodyText section")
        return [path for _, path in sorted(numbered)]


def _properties(header: bytes) -> int:
    """FileHeader's property bits, once its signature and version say HWP 5 and no bit says it cannot be read."""
    if len(header) < HEADER_BYTES:
        raise Refused(Status.CORRUPT, f"FileHeader holds {len(header)} bytes, too few")
    if not header.startswith(SIGNATURE):
        raise Refused(Status.CORRUPT, "FileHeader's signature is not an HWP document's")
    revision, build, minor, major, properties = struct.unpack_from("<BBBBI", header, 32)
    if major != 5:
        raise Refused(Status.UNSUPPORTED, f"HWP {major}.{minor} is not read, only HWP 5: save it as HWPX and add it again")
    for status, bits in ((Status.UNSUPPORTED, UNSUPPORTED), (Status.PASSWORD_REQUIRED, NEEDS_PASSWORD)):
        for bit, reason in bits:
            if properties & bit:
                raise Refused(status, f"{reason} (FileHeader)")
    return properties


def _outline_levels(docinfo: bytes) -> dict[int, int]:
    """The heading level, from 1, of each paragraph shape that has an outline head, by its index among the shapes."""
    levels: dict[int, int] = {}
    index = 0
    for tag, _, payload in _records(docinfo, "DocInfo"):
        if tag != PARA_SHAPE:
            continue
        if len(payload) >= RECORD.size:
            (properties,) = RECORD.unpack_from(payload)
            if properties >> 23 & 0b11 == OUTLINE_HEAD:
                levels[index] = (properties >> 25 & 0b111) + 1
        index += 1
    return levels


def _decoded(raw: bytes, outline: Outline) -> str:
    try:
        return raw.decode("utf-16-le")
    except UnicodeDecodeError:
        outline.result.warn(REPLACED_CHARACTERS)
        return raw.decode("utf-16-le", "replace")


def _text(payload: bytes, flow: Flow, outline: Outline, max_chars: int) -> None:
    """Adds a PARA_TEXT's text to the open paragraph, no further than reading could return."""
    position = length = 0
    for match in CONTROL.finditer(payload):
        at = match.start()
        if at % 2 or at < position:
            continue
        if at > position:
            text = _decoded(payload[position:at], outline)
            flow.text(text)
            length += len(text)
        if length > max_chars:
            return
        code = payload[at]
        if code in CHARACTERS:
            flow.text(CHARACTERS[code])
            length += 1
        position = at + (2 if code in ONE_UNIT else 16)
    if position < len(payload) and length <= max_chars:
        flow.text(_decoded(payload[position:], outline))


def _script(payload: bytes, outline: Outline) -> str:
    """An EQEDIT record's script: after its property word, a length in code units and those units."""
    if len(payload) < 6:
        return ""
    (count,) = struct.unpack_from("<H", payload, 4)
    if 6 + 2 * count > len(payload):
        raise Refused(Status.CORRUPT, f"an equation's script of {count} characters runs past its {len(payload)}-byte record")
    return _decoded(payload[6:6 + 2 * count], outline)


@dataclass
class _Frame:
    """A record whose children may follow, and what it opened in the flow."""

    level: int
    tag: int
    opened: bool = False
    control: str = ""
    table_read: bool = False
    """For a table control, whether its TABLE record has come: the list headers after it are its cells."""
    row: int | None = None
    cells: int = 0

    def ends_at(self, tag: int, level: int) -> bool:
        """Whether a record of tag at level comes after all this one holds: a list's paragraphs follow it at its
        level."""
        return self.level > level or (self.level == level and not (self.tag == LIST_HEADER and tag == PARA_HEADER))


def _list(flow: Flow, parent: _Frame | None, payload: bytes) -> bool:
    """Opens what a list header heads: nothing for a note's (the note is open), a cell after a table's TABLE record,
    a box (a caption, a text box) otherwise."""
    if parent is not None and parent.control in NOTES:
        return False
    if parent is not None and parent.control == TABLE_CONTROL and parent.table_read:
        column, row, span = struct.unpack_from("<HHH", payload, 8) if len(payload) >= 14 else (None, None, None)
        if not parent.cells or row != parent.row:
            flow.row()
        parent.row = row
        parent.cells += 1
        if not flow.cell():
            return False
        flow.address(column=column, span=span)
        return True
    flow.box()
    return True


def _section(data: bytes, stream: str, flow: Flow, outline: Outline, max_chars: int) -> bool:
    """Reads a section's records; False once reading stopped."""
    frames: list[_Frame] = []
    left_out: int | None = None
    """The level of a control left out: the records deeper than it are what it holds."""
    for tag, level, payload in _records(data, stream):
        if left_out is not None:
            if level > left_out:
                continue
            left_out = None
        while frames and frames[-1].ends_at(tag, level):
            if frames.pop().opened:
                flow.close()
        if not flow.reading:
            return False
        parent = frames[-1] if frames else None
        frame = _Frame(level, tag)
        if tag == PARA_HEADER:
            flow.paragraph(struct.unpack_from("<H", payload, 8)[0] if len(payload) >= 10 else None)
            frame.opened = True
        elif tag == PARA_TEXT:
            _text(payload, flow, outline, max_chars)
        elif tag == CTRL_HEADER:
            frame.control = payload[:4][::-1].decode("latin-1")
            if frame.control not in READ_CONTROLS:
                left_out = level
                continue
            if frame.control == TABLE_CONTROL:
                flow.table()
            elif frame.control == EQUATION:
                flow.equation()
            elif frame.control in NOTES:
                flow.note()
            frame.opened = frame.control != DRAWING
        elif tag == LIST_HEADER:
            frame.opened = _list(flow, parent, payload)
        elif tag == TABLE and parent is not None and parent.control == TABLE_CONTROL:
            parent.table_read = True
        elif tag == EQEDIT:
            flow.script(_script(payload, outline))
        elif tag in OBJECTS:
            outline.result.warn(OBJECTS_SKIPPED)
        frames.append(frame)
    while frames:
        if frames.pop().opened:
            flow.close()
    return flow.reading


def extract(path: Path, params: Mapping[str, object], limits: HwpLimits) -> Extracted:
    with open_cfb(path) as compound:
        streams = _Streams(compound, limits)
        compressed = bool(_properties(streams.read("FileHeader")) & COMPRESSED)
        levels = _outline_levels(streams.unpacked(("DocInfo",), compressed))
        outline = Outline(limits)
        for section in streams.sections():
            stream = "/".join(section)
            flow = Flow(outline, levels, limits.max_text_chars)
            if not _section(streams.unpacked(section, compressed), stream, flow, outline, limits.max_text_chars):
                break
        return outline.result
