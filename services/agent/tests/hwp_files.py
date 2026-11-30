"""Synthetic HWPX documents, written when a test runs (S16, #7 decision 7): nothing binary is committed.

An HWPX file is a ZIP holding a mimetype member, META-INF/container.xml and manifest.xml, Contents/content.hpf (the
package: a manifest of parts and the spine, their reading order), Contents/header.xml (the paragraph shapes, among
them each outline level) and one Contents/sectionN.xml per section, laid out as Hangul writes them. The functions below
write the markup of a section's pieces; hwpx() writes the package around the sections a test gives.
"""

from __future__ import annotations

import zipfile
from pathlib import Path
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
