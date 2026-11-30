"""Synthetic HWPX and HWP 5 documents, written when a test runs (S16, #7 decision 7): nothing binary is committed.

An HWPX file is a ZIP holding a mimetype member, META-INF/container.xml and manifest.xml, Contents/content.hpf (the
package: a manifest of parts and the spine, their reading order), Contents/header.xml (the paragraph shapes, among
them each outline level) and one Contents/sectionN.xml per section, laid out as Hangul writes them. The functions below
write the markup of a section's pieces; hwpx() writes the package around the sections a test gives.

An HWP 5 file is a compound file (cfb_writer, small streams in its mini stream as Hangul writes them) holding FileHeader (signature, version, property bits), DocInfo (among
its records the paragraph shapes, by their order) and BodyText/SectionN, each a sequence of records: a 32-bit header
of tag, level and size, then the payload. A record's children follow it one level deeper; a list's paragraphs (a
cell's, a note's, a text box's) follow its list header at the list header's own level. Streams are raw deflate when
FileHeader says so. The h_ functions below build a section's records as trees of Record; hwp() writes the file.
"""

from __future__ import annotations

import struct
import zipfile
import zlib
from dataclasses import dataclass
from pathlib import Path

import cfb_writer
from xml.sax.saxutils import escape, quoteattr

HANCOM = "http://www.hancom.co.kr/hwpml/2011/"
NS = {
    "hp": f"{HANCOM}paragraph", "hs": f"{HANCOM}section", "hh": f"{HANCOM}head", "hc": f"{HANCOM}core",
    "opf": "http://www.idpf.org/2007/opf/", "ocf": "urn:oasis:names:tc:opendocument:xmlns:container",
    "odf": "urn:oasis:names:tc:opendocument:xmlns:manifest:1.0",
}
DECLARATIONS = " ".join(f'xmlns:{prefix}="{uri}"' for prefix, uri in NS.items())
MIMETYPE = b"application/hwp+zip"
XML = '<?xml version="1.0" encoding="UTF-8" standalone="yes" ?>'

BODY = 0
"""The paragraph shape of body text: no outline level."""
OUTLINE_SHAPES = {1: 0, 2: 1, 3: 2, 7: 6, 10: 9}
"""Paragraph shape id: its hh:heading level, which Hangul counts from 0 for the outermost "개요 1"."""
NUMBERED = 20
"""A paragraph shape numbered as a list (hh:heading type NUMBER): no heading."""


def text(value: str) -> str:
    return f"<hp:t>{escape(value)}</hp:t>"


def run(*inner: str) -> str:
    return f'<hp:run charPrIDRef="0">{"".join(inner)}</hp:run>'


def paragraph(*inner: str, shape: int = BODY) -> str:
    """A paragraph of runs; a str in inner that is no markup is its text."""
    pieces = [piece if piece.startswith("<") else run(text(piece)) for piece in inner]
    return f'<hp:p id="0" paraPrIDRef="{shape}" styleIDRef="0" pageBreak="0" columnBreak="0" merged="0">{"".join(pieces)}</hp:p>'


def heading(level: int, value: str) -> str:
    return paragraph(value, shape=next(shape for shape, outline in OUTLINE_SHAPES.items() if outline == level - 1))


def sub_list(*paragraphs: str) -> str:
    return f'<hp:subList id="" textDirection="HORIZONTAL" lineWrap="BREAK" vertAlign="TOP">{"".join(paragraphs)}</hp:subList>'


def cell(*paragraphs: str, col: int, row: int, col_span: int = 1, row_span: int = 1) -> str:
    """A cell, written as Hangul writes it: its paragraphs, then its address and span."""
    return (
        f'<hp:tc name="" header="0" hasMargin="0" protect="0" editable="0" dirty="0" borderFillIDRef="1">{sub_list(*paragraphs)}'
        f'<hp:cellAddr colAddr="{col}" rowAddr="{row}"/><hp:cellSpan colSpan="{col_span}" rowSpan="{row_span}"/>'
        f'<hp:cellSz width="1000" height="1000"/><hp:cellMargin left="0" right="0" top="0" bottom="0"/></hp:tc>'
    )


def table(rows) -> str:
    """rows: each a list of (text, col, row) or (text, col, row, col_span, row_span), or a cell's markup as it is."""
    def one(each) -> str:
        if isinstance(each, str):
            return each
        value, col, row, *span = each
        return cell(paragraph(value), col=col, row=row, col_span=span[0] if span else 1, row_span=span[1] if span else 1)

    body = "".join(f"<hp:tr>{''.join(one(each) for each in row)}</hp:tr>" for row in rows)
    return f'<hp:tbl id="1" rowCnt="{len(rows)}" colCnt="0" cellSpacing="0" borderFillIDRef="1"><hp:sz width="1" height="1"/>{body}</hp:tbl>'


def table_paragraph(rows) -> str:
    """A table as Hangul anchors one: in a run of a paragraph of its own."""
    return paragraph(run(table(rows)))


def footnote(*paragraphs: str, kind: str = "footNote") -> str:
    """A footnote (kind endNote: an endnote) control; a str that is no markup is a paragraph of that text."""
    body = [each if each.startswith("<") else paragraph(run('<hp:ctrl><hp:autoNum num="1" numType="FOOTNOTE"/></hp:ctrl>', text(each))) for each in paragraphs]
    return run(f'<hp:ctrl><hp:{kind} number="1" suffixChar="41" instId="1">{sub_list(*body)}</hp:{kind}></hp:ctrl>')


def equation(script: str) -> str:
    return run(
        '<hp:equation id="2" version="Equation Version 60" baseLine="85" textColor="#000000" baseUnit="1000" lineMode="CHAR" font="HancomEQN">'
        f'<hp:sz width="1" height="1"/><hp:shapeComment>수식입니다.</hp:shapeComment><hp:script>{escape(script)}</hp:script></hp:equation>'
    )


def text_box(*paragraphs: str) -> str:
    return run(f'<hp:rect id="3"><hp:shapeComment>사각형입니다.</hp:shapeComment><hp:drawText lastWidth="1" name="" editable="0">{_paragraphs(paragraphs)}</hp:drawText></hp:rect>')


def picture() -> str:
    return run('<hp:pic id="4"><hp:shapeComment>그림입니다.</hp:shapeComment><hc:img binaryItemIDRef="image1" bright="0" contrast="0" effect="REAL_PIC" alpha="0"/></hp:pic>')


def ole() -> str:
    return run('<hp:ole id="5" binaryItemIDRef="ole1"/>')


def _paragraphs(paragraphs) -> str:
    return sub_list(*(each if each.startswith("<") else paragraph(each) for each in paragraphs))


def page_header(*paragraphs: str, kind: str = "header") -> str:
    """A header (kind footer: a footer) control, which Hangul writes in the first paragraph of a section; a str that is
    no markup is a paragraph of that text."""
    return run(f'<hp:ctrl><hp:{kind} id="6" applyPageType="BOTH">{_paragraphs(paragraphs)}</hp:{kind}></hp:ctrl>')


def hidden_comment(*paragraphs: str) -> str:
    return run(f"<hp:ctrl><hp:hiddenComment>{_paragraphs(paragraphs)}</hp:hiddenComment></hp:ctrl>")


def section(*paragraphs: str) -> str:
    return f"{XML}<hs:sec {DECLARATIONS}>{''.join(paragraphs)}</hs:sec>"


def header_part(shapes: dict[int, tuple[str, int]] | None = None) -> str:
    """The head part: paragraph shape id to (hh:heading type, level); by default body text, OUTLINE_SHAPES and NUMBERED."""
    if shapes is None:
        shapes = {BODY: ("NONE", 0), **{shape: ("OUTLINE", level) for shape, level in OUTLINE_SHAPES.items()}, NUMBERED: ("NUMBER", 0)}
    paragraph_shapes = "".join(
        f'<hh:paraPr id="{shape}" tabPrIDRef="0" condense="0"><hh:align horizontal="JUSTIFY" vertical="BASELINE"/>'
        f'<hh:heading type="{kind}" idRef="0" level="{level}"/></hh:paraPr>'
        for shape, (kind, level) in shapes.items()
    )
    return (
        f'{XML}<hh:head {DECLARATIONS} version="1.4" secCnt="1"><hh:beginNum page="1" footnote="1" endnote="1"/>'
        f'<hh:refList><hh:paraProperties itemCnt="{len(shapes)}">{paragraph_shapes}</hh:paraProperties>'
        '<hh:styles itemCnt="1"><hh:style id="0" type="PARA" name="바탕글" engName="Normal" paraPrIDRef="0" charPrIDRef="0"/></hh:styles>'
        "</hh:refList></hh:head>"
    )


def content_part(items: list[tuple[str, str]], spine: list[str] | None) -> str:
    """items: (id, href) of the manifest; spine: the ids it lists in reading order, no spine element when None."""
    listed = "".join(f'<opf:item id={quoteattr(item)} href={quoteattr(href)} media-type="application/xml"/>' for item, href in items)
    references = "".join(f'<opf:itemref idref={quoteattr(item)} linear="yes"/>' for item in spine or ())
    spine_element = "" if spine is None else f"<opf:spine>{references}</opf:spine>"
    return (
        f'{XML}<opf:package {DECLARATIONS} version="" unique-identifier="" id="">'
        f'<opf:metadata><opf:title>강의 자료</opf:title><opf:language>ko</opf:language></opf:metadata>'
        f"<opf:manifest>{listed}</opf:manifest>{spine_element}</opf:package>"
    )


def container_part() -> str:
    return (
        f'{XML}<ocf:container {DECLARATIONS}><ocf:rootfiles>'
        '<ocf:rootfile full-path="Contents/content.hpf" media-type="application/hwpml-package+xml"/></ocf:rootfiles></ocf:container>'
    )


def manifest_part(encrypted: tuple[str, ...] = ()) -> str:
    """META-INF/manifest.xml; encrypted names the parts it says are encrypted (odf:encryption-data)."""
    entries = "".join(
        f'<odf:file-entry odf:full-path={quoteattr(name)} odf:media-type="application/xml" odf:size="64">'
        '<odf:encryption-data odf:checksum-type="SHA1" odf:checksum="AAAA"><odf:algorithm odf:algorithm-name="AES" odf:initialisation-vector="AAAA"/>'
        '<odf:key-derivation odf:key-derivation-name="PBKDF2" odf:iteration-count="1024" odf:salt="AAAA"/></odf:encryption-data></odf:file-entry>'
        for name in encrypted
    )
    return f"{XML}<odf:manifest {DECLARATIONS}>{entries}</odf:manifest>"


def hwpx(
    path: Path, sections, *, header: str | None = None, spine: list[str] | None | bool = True, encrypted: tuple[str, ...] = (),
    parts: dict[str, bytes | str] | None = None, compression: int = zipfile.ZIP_DEFLATED,
) -> Path:
    """An HWPX file of sections (each a section's markup, or the sectionN.xml's bytes as they are), listed in the
    manifest in their order. spine: True lists the head and every section in order, a list names the ids in that
    order (head and section0, section1...), None writes no spine. parts adds or replaces members as they are."""
    names = [(f"section{index}", f"Contents/section{index}.xml") for index in range(len(sections))]
    items = [("header", "Contents/header.xml"), *names]
    members: dict[str, bytes | str] = {
        "mimetype": MIMETYPE,
        "version.xml": f'{XML}<hv:HCFVersion xmlns:hv="http://www.hancom.co.kr/hwpml/2011/version" tagetApplication="WORDPROCESSOR" major="5" minor="1" micro="0" buildNumber="1"/>',
        "META-INF/container.xml": container_part(),
        "META-INF/manifest.xml": manifest_part(encrypted),
        "Contents/content.hpf": content_part(items, [item for item, _ in items] if spine is True else spine),
        "Contents/header.xml": header_part() if header is None else header,
        **{name: body for (_, name), body in zip(names, sections, strict=True)},
        **(parts or {}),
    }
    with zipfile.ZipFile(path, "w") as archive:
        for name, data in members.items():
            archive.writestr(zipfile.ZipInfo(name) if name == "mimetype" else name, data.encode() if isinstance(data, str) else data, zipfile.ZIP_STORED if name == "mimetype" else compression)
    return path


def doctype_bomb(depth: int = 10) -> str:
    """Billion laughs: each entity ten of the one before it."""
    entities = '<!ENTITY lol0 "lol">' + "".join(f'<!ENTITY lol{n} "{f"&lol{n - 1};" * 10}">' for n in range(1, depth))
    return f'{XML}<!DOCTYPE hs:sec [{entities}]><hs:sec {DECLARATIONS}><hp:p paraPrIDRef="0"><hp:run><hp:t>&lol{depth - 1};</hp:t></hp:run></hp:p></hs:sec>'


def deflate_bomb(path: Path, size: int = 8 << 20) -> Path:
    """A section of blanks that deflates past zip_max_ratio; the extractor never inflates it."""
    blanks = section(paragraph("앞")).replace("</hs:sec>", " " * size + "</hs:sec>")
    return hwpx(path, [blanks])


ENCRYPTED_BYTES = bytes(range(256)) * 4
"""What an encrypted part holds here: no XML."""


def encrypted(path: Path, *, package: bool = False) -> Path:
    """What Hangul writes for a document saved with a password: the manifest says the parts are encrypted, and they
    are no XML; package=True encrypts the package part (content.hpf) too, so a reader that looks for the spine before
    the manifest fails otherwise."""
    parts = ("Contents/section0.xml", "Contents/header.xml", *(("Contents/content.hpf",) if package else ()))
    return hwpx(
        path, [ENCRYPTED_BYTES], encrypted=parts, header=ENCRYPTED_BYTES,
        parts={"Contents/content.hpf": ENCRYPTED_BYTES} if package else None,
    )


def empty_rows(path: Path, rows: int = 1_000_000) -> Path:
    """A table whose first row has one cell at the last column and whose other rows are empty: some 2.6 MiB packed, it
    would be 256 columns by a million rows written out."""
    last = ('<hp:tc>' + sub_list(paragraph("끝")) + '<hp:cellAddr colAddr="255" rowAddr="0"/><hp:cellSpan colSpan="1" rowSpan="1"/></hp:tc>')
    empty = "".join(f'<hp:tr id="{number}"/>' for number in range(rows))
    return hwpx(path, [section(paragraph(run(table([[last]]).replace("</hp:tbl>", f"{empty}</hp:tbl>"))))])


def caption(*paragraphs: str) -> str:
    """The caption of a table or a picture, which Hangul writes inside it."""
    return f'<hp:caption side="BOTTOM" fullSz="0" width="1000" gap="850" lastWidth="1000">{_paragraphs(paragraphs)}</hp:caption>'


def captioned_table(rows, *paragraphs: str) -> str:
    return table(rows).replace('<hp:sz width="1" height="1"/>', f'<hp:sz width="1" height="1"/>{caption(*paragraphs)}', 1)


def captioned_picture(*paragraphs: str) -> str:
    return picture().replace("</hp:pic>", f"{caption(*paragraphs)}</hp:pic>")


# HWP 5

TAG = 0x010
DOCUMENT_PROPERTIES, ID_MAPPINGS = TAG, TAG + 1
PARA_SHAPE = TAG + 9
PARA_HEADER, PARA_TEXT, PARA_CHAR_SHAPE, PARA_LINE_SEG = TAG + 50, TAG + 51, TAG + 52, TAG + 53
CTRL_HEADER, LIST_HEADER = TAG + 55, TAG + 56
SHAPE_COMPONENT, TABLE, RECTANGLE = TAG + 60, TAG + 61, TAG + 63
SHAPE_COMPONENT_OLE, SHAPE_COMPONENT_PICTURE, EQEDIT = TAG + 68, TAG + 69, TAG + 72
CHART_DATA, VIDEO_DATA = TAG + 79, TAG + 82

SIGNATURE = b"HWP Document File"
COMPRESSED, PASSWORD, DISTRIBUTION, DRM, CERTIFICATE_ENCRYPTION, CERTIFICATE_DRM = 1, 2, 4, 16, 256, 1024
"""FileHeader property bits."""
HWP_OUTLINE_SHAPES = {1: 0, 2: 1, 3: 2, 7: 6}
"""Paragraph shape id: its outline level, three bits from 0 for the outermost "개요 1"."""
OUTLINE, NUMBER = 1, 2
"""A paragraph shape's head kind (bits 23-24)."""


@dataclass(frozen=True)
class Record:
    tag: int
    payload: bytes = b""
    children: tuple[Record, ...] = ()
    size: int | None = None
    """The size its header declares in place of its payload's."""


def record_header(tag: int, level: int, size: int) -> bytes:
    if size >= 0xFFF:
        return struct.pack("<II", tag | level << 10 | 0xFFF << 20, size)
    return struct.pack("<I", tag | level << 10 | size << 20)


def records(nodes, level: int = 0) -> bytes:
    out = bytearray()
    for node in nodes:
        out += record_header(node.tag, level, len(node.payload) if node.size is None else node.size) + node.payload
        out += records(node.children, level + 1)
    return bytes(out)


def ctrl_id(name: str) -> bytes:
    """A control's id as HWP stores it: four ASCII characters as a big-endian number, written little-endian."""
    return name.encode("ascii")[::-1]


def units(*values: int) -> bytes:
    return struct.pack(f"<{len(values)}H", *values)


def extended(char: int, name: str) -> bytes:
    """The eight code units an extended control takes in a paragraph's text."""
    return units(char) + ctrl_id(name) + bytes(8) + units(char)


TAB = units(9) + bytes(12) + units(9)
LINE_BREAK, HYPHEN, NBSPACE, FWSPACE, PARAGRAPH_END = units(10), units(24), units(30), units(31), units(13)
CONTROL_CHARS = {"tbl ": 11, "gso ": 11, "eqed": 11, "fn  ": 17, "en  ": 17, "head": 16, "foot": 16, "tcmt": 15}


def para_text(value: str | bytes) -> bytes:
    """A paragraph's text: a tab and a line feed in value as Hangul writes them."""
    if isinstance(value, bytes):
        return value
    pieces = []
    for character in value:
        pieces.append(TAB if character == "\t" else LINE_BREAK if character == "\n" else character.encode("utf-16-le"))
    return b"".join(pieces)


def h_paragraph(value: str | bytes = "", *controls: Record, shape: int = BODY, end: bool = True) -> Record:
    """A paragraph of value's text and the controls it anchors, their characters written after its text."""
    anchors = b"".join(extended(CONTROL_CHARS.get(control.payload[:4][::-1].decode("ascii"), 11), control.payload[:4][::-1].decode("ascii")) for control in controls)
    text = para_text(value) + anchors + (PARAGRAPH_END if end else b"")
    header = struct.pack("<IIHBB", len(text) // 2, 0, shape, 0, 0) + bytes(12)
    return Record(PARA_HEADER, header, (Record(PARA_TEXT, text), Record(PARA_CHAR_SHAPE, bytes(8)), Record(PARA_LINE_SEG, bytes(36)), *controls))


def h_heading(level: int, value: str) -> Record:
    return h_paragraph(value, shape={level: shape for shape, level in HWP_OUTLINE_SHAPES.items()}[level - 1])


def ctrl(name: str, *children: Record) -> Record:
    return Record(CTRL_HEADER, ctrl_id(name) + bytes(40), children)


def list_header(count: int, extra: bytes = b"") -> Record:
    return Record(LIST_HEADER, struct.pack("<HHI", count, 0, 0) + extra)


def h_list(*paragraphs: Record) -> tuple[Record, ...]:
    return (list_header(len(paragraphs)), *paragraphs)


def h_cell(*paragraphs: Record | str, col: int, row: int, col_span: int = 1, row_span: int = 1) -> tuple[Record, ...]:
    written = [h_paragraph(each) if isinstance(each, str) else each for each in paragraphs]
    address = struct.pack("<HHHH", col, row, col_span, row_span) + bytes(18)
    return (list_header(len(written), address), *written)


def h_table(rows, *, caption: tuple[Record, ...] = ()) -> Record:
    """A table control; rows: lists of cell texts (addressed by their place) or h_cell tuples."""
    cells = []
    for row_number, row in enumerate(rows):
        for column, each in enumerate(row):
            cells.extend(each if isinstance(each, tuple) else h_cell(each, col=column, row=row_number))
    width = max((len(row) for row in rows), default=0)
    table_record = Record(TABLE, struct.pack("<IHH", 0, len(rows), width) + bytes(10))
    return ctrl("tbl ", *(h_list(*caption) if caption else ()), table_record, *cells)


def h_footnote(*paragraphs: Record, kind: str = "fn  ") -> Record:
    return ctrl(kind, *h_list(*paragraphs))


def h_equation(script: str | bytes) -> Record:
    encoded = script if isinstance(script, bytes) else script.encode("utf-16-le")
    payload = struct.pack("<IH", 0, len(encoded) // 2) + encoded + struct.pack("<IIh", 1000, 0, 85) + units(0)
    return ctrl("eqed", Record(EQEDIT, payload))


def shape(component: str, *children: Record) -> Record:
    return Record(SHAPE_COMPONENT, ctrl_id(component) * 2 + bytes(40), children)


def h_text_box(*paragraphs: Record) -> Record:
    return ctrl("gso ", shape("$rec", *h_list(*paragraphs), Record(RECTANGLE, bytes(33))))


def h_picture(*, caption: tuple[Record, ...] = ()) -> Record:
    return ctrl("gso ", *(h_list(*caption) if caption else ()), shape("$pic", Record(SHAPE_COMPONENT_PICTURE, bytes(80))))


def h_ole() -> Record:
    return ctrl("gso ", shape("$ole", Record(SHAPE_COMPONENT_OLE, bytes(24))))


def h_page_header(*paragraphs: Record, kind: str = "head") -> Record:
    return ctrl(kind, *h_list(*paragraphs))


def h_hidden_comment(*paragraphs: Record) -> Record:
    return ctrl("tcmt", *h_list(*paragraphs))


def para_shape(head: int = 0, level: int = 0) -> Record:
    return Record(PARA_SHAPE, struct.pack("<I", head << 23 | level << 25) + bytes(50))


def document_properties(sections: int) -> Record:
    """DOCUMENT_PROPERTIES: the section count (UINT16), then the starting numbers and the caret's place."""
    return Record(DOCUMENT_PROPERTIES, struct.pack("<H", sections) + bytes(24))


def docinfo(shapes: dict[int, tuple[int, int]] | None = None, sections: int = 1) -> bytes:
    """DocInfo's records: DOCUMENT_PROPERTIES declaring sections, then the paragraph shapes among the ID_MAPPINGS
    children as Hangul writes them; shapes: paragraph shape id -> (head kind, level), the outline shapes and NUMBERED
    by default."""
    if shapes is None:
        shapes = {**{shape_id: (OUTLINE, level) for shape_id, level in HWP_OUTLINE_SHAPES.items()}, NUMBERED: (NUMBER, 0)}
    count = max(shapes, default=-1) + 1
    mappings = Record(ID_MAPPINGS, bytes(72), tuple(para_shape(*shapes.get(index, (0, 0))) for index in range(count)))
    return records([document_properties(sections), mappings])


def file_header(bits: int = COMPRESSED, *, version: tuple[int, int, int, int] = (5, 0, 3, 0), signature: bytes = SIGNATURE) -> bytes:
    major, minor, build, revision = version
    return signature.ljust(32, b"\0") + bytes((revision, build, minor, major)) + struct.pack("<III", bits, 0, 0) + bytes(208)


def deflated(data: bytes) -> bytes:
    packer = zlib.compressobj(9, zlib.DEFLATED, -15)
    return packer.compress(data) + packer.flush()


def h_section(*paragraphs: Record) -> bytes:
    return records(paragraphs)


def hwp(
    path: Path, sections, *, bits: int = COMPRESSED, shapes: dict[int, tuple[int, int]] | None = None,
    version: tuple[int, int, int, int] = (5, 0, 3, 0), streams: dict | None = None, names: dict[str, str] | None = None,
    count: int | None = None, **damage,
) -> Path:
    """An HWP 5 file of sections (each the bytes of its records, h_section), packed as bits say. streams adds or
    replaces root entries as they are written; names renames the standard ones; damage goes to cfb_writer.write.
    DocInfo declares count sections, by default as many as the BodyText written holds."""
    pack = deflated if bits & COMPRESSED else bytes
    body = next((value for name, value in (streams or {}).items() if name.casefold() == "bodytext"), None)
    if count is None:
        count = len(body) if isinstance(body, dict) else len(sections)
    standard = {
        "FileHeader": file_header(bits, version=version),
        "DocInfo": pack(docinfo(shapes, count)),
        "BodyText": {f"Section{number}": pack(section) for number, section in enumerate(sections)},
    }
    tree = {(names or {}).get(name, name): value for name, value in standard.items()}
    tree.update(streams or {})
    return cfb_writer.write(path, tree, mini=True, **damage)


def repeating(count: int) -> str:
    """count syllables: a run of 3,000 that vary, repeated with one other syllable between, so a long text deflates
    some 150 times, under zip_max_ratio, to a file the CFB writer holds."""
    base = "".join(chr(0xAC00 + index * 37 % 11172) for index in range(3_000))
    return "".join(base + chr(0xAC00 + run % 11172) for run in range(count // 3_001 + 1))[:count]


def long_paragraph(path: Path, characters: int = 133_000_000) -> Path:
    """One paragraph of characters and no control character: the review's 1.7 MB file of 133 million."""
    text = repeating(characters).encode("utf-16-le") + PARAGRAPH_END
    header = Record(PARA_HEADER, struct.pack("<IIH", len(text) // 2, 0, 0) + bytes(14), (Record(PARA_TEXT, text),))
    return hwp(path, [records([header])])


def many_shapes(path: Path, count: int = 16_000_000) -> Path:
    """DocInfo of count outline paragraph shapes, the review's 0.7 MB file of 16 million: runs of 32 alike, the
    level of each run another, so it deflates under zip_max_ratio."""
    runs = []
    for run in range(-(-count // 32)):
        shape = record_header(PARA_SHAPE, 1, 4) + struct.pack("<I", OUTLINE << 23 | (run % 8) << 25)
        runs.append(shape * min(32, count - run * 32))
    info = records([document_properties(1)]) + b"".join(runs)
    return hwp(path, [h_section(h_paragraph("본문"))], streams={"DocInfo": deflated(info)})
