"""Synthetic .docx, .xlsx and .pptx packages, written when a test runs (S16): nothing binary is committed.

Each function writes one package at path from the XML a test gives and returns the path. strict=True writes the
Strict namespaces and relationship types instead of the Transitional ones. members adds (name, bytes) parts as they
are, such as a macro project; a test that must show a part is never read stores it with corrupt_member.
"""

from __future__ import annotations

import zipfile
from pathlib import Path
from xml.sax.saxutils import escape, quoteattr

TRANSITIONAL = "http://schemas.openxmlformats.org/"
STRICT = "http://purl.oclc.org/ooxml/"
RELS = "http://schemas.openxmlformats.org/package/2006/relationships"
TYPES = "http://schemas.openxmlformats.org/package/2006/content-types"
MC = "http://schemas.openxmlformats.org/markup-compatibility/2006"
WPS = "http://schemas.microsoft.com/office/word/2010/wordprocessingShape"
VBA = "http://schemas.microsoft.com/office/2006/relationships/vbaProject"
MACRO_SOURCE = b'Attribute VB_Name = "Module1"\r\nSub AutoOpen()\r\nEnd Sub\r\n' * 4

DOCX_MAIN = "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"
DOCM_MAIN = "application/vnd.ms-word.document.macroEnabled.main+xml"
XLSX_MAIN = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"
PPTX_MAIN = "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"


def ns(strict: bool) -> dict[str, str]:
    base = STRICT if strict else TRANSITIONAL
    path = (lambda transitional, strict_path: f"{base}{strict_path if strict else transitional}")
    return {
        "w": path("wordprocessingml/2006/main", "wordprocessingml/main"),
        "s": path("spreadsheetml/2006/main", "spreadsheetml/main"),
        "p": path("presentationml/2006/main", "presentationml/main"),
        "a": path("drawingml/2006/main", "drawingml/main"),
        "pic": path("drawingml/2006/picture", "drawingml/picture"),
        "c": path("drawingml/2006/chart", "drawingml/chart"),
        "r": path("officeDocument/2006/relationships", "officeDocument/relationships"),
        "wp": path("drawingml/2006/wordprocessingDrawing", "drawingml/wordprocessingDrawing"),
        "mc": MC,
        "m": path("officeDocument/2006/math", "officeDocument/math"),
        "a14": "http://schemas.microsoft.com/office/drawing/2010/main",
        "wps": WPS,
        "v": "urn:schemas-microsoft-com:vml",
    }


def declarations(strict: bool, *prefixes: str) -> str:
    names = ns(strict)
    return " ".join(f'xmlns:{prefix}="{names[prefix]}"' for prefix in prefixes)


def relationship_type(kind: str, strict: bool) -> str:
    if kind == "vbaProject":
        return VBA
    return f"{STRICT}officeDocument/relationships/{kind}" if strict else f"{TRANSITIONAL}officeDocument/2006/relationships/{kind}"


def relationships(entries, strict: bool) -> bytes:
    """entries: (id, kind, target) or (id, kind, target, "External")."""
    lines = []
    for rid, kind, target, *mode in entries:
        external = f' TargetMode="{mode[0]}"' if mode else ""
        lines.append(f'<Relationship Id="{rid}" Type="{relationship_type(kind, strict)}" Target={quoteattr(target)}{external}/>')
    return f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="{RELS}">{"".join(lines)}</Relationships>'.encode()


def content_types(overrides: dict[str, str]) -> bytes:
    lines = "".join(f'<Override PartName="/{part}" ContentType="{kind}"/>' for part, kind in overrides.items())
    return (
        f'<?xml version="1.0" encoding="UTF-8"?><Types xmlns="{TYPES}"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>'
        f'<Default Extension="xml" ContentType="application/xml"/>{lines}</Types>'
    ).encode()


def write(path: Path, parts: dict[str, bytes | str], members=()) -> Path:
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        for name, data in parts.items():
            archive.writestr(name, data.encode() if isinstance(data, str) else data)
        for name, data in members:
            archive.writestr(zipfile.ZipInfo(name), data, compress_type=zipfile.ZIP_STORED)
    return path


def corrupt_member(path: Path, data: bytes) -> Path:
    """Change one byte of a stored member holding data, so reading it fails its CRC."""
    whole = path.read_bytes()
    assert whole.count(data) == 1
    flipped = bytes([data[0] ^ 0x01]) + data[1:]
    path.write_bytes(whole.replace(data, flipped))
    return path


def macro_members(main_folder: str) -> tuple[tuple[str, bytes], ...]:
    return ((f"{main_folder}/vbaProject.bin", MACRO_SOURCE),)


# --- word processing


def paragraph(text: str, style: str | None = None) -> str:
    properties = f'<w:pPr><w:pStyle w:val="{style}"/></w:pPr>' if style else ""
    return f'<w:p>{properties}<w:r><w:t xml:space="preserve">{escape(text)}</w:t></w:r></w:p>'


HEADING_STYLES = "".join(
    f'<w:style w:type="paragraph" w:styleId="Heading{level}"><w:name w:val="heading {level}"/><w:basedOn w:val="Normal"/>'
    f'<w:pPr><w:outlineLvl w:val="{level - 1}"/></w:pPr></w:style>'
    for level in (1, 2, 3)
)


def styles_part(strict: bool, styles: str = HEADING_STYLES) -> str:
    return f'<?xml version="1.0" encoding="UTF-8"?><w:styles {declarations(strict, "w")}><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>{styles}</w:styles>'


def docx(path: Path, body: str, *, styles: str | None = HEADING_STYLES, strict: bool = False, members=(), document_relationships=(), main_type: str = DOCX_MAIN, raw_document: bytes | None = None, raw_parts=None) -> Path:
    document = raw_document or (
        f'<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document {declarations(strict, "w", "r", "mc", "wp", "a", "pic", "wps", "v", "c", "m")}>'
        f'<w:body>{body}<w:sectPr/></w:body></w:document>'
    ).encode()
    document_rels = list(document_relationships)
    overrides = {"word/document.xml": main_type}
    parts: dict[str, bytes | str] = {}
    if styles is not None:
        document_rels.append(("rIdStyles", "styles", "styles.xml"))
        parts["word/styles.xml"] = styles_part(strict, styles)
        overrides["word/styles.xml"] = "application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"
    if members:
        document_rels.append(("rIdVba", "vbaProject", "vbaProject.bin"))
    return write(path, {
        "[Content_Types].xml": content_types(overrides),
        "_rels/.rels": relationships([("rId1", "officeDocument", "word/document.xml")], strict),
        "word/document.xml": document,
        "word/_rels/document.xml.rels": relationships(document_rels, strict),
        **parts,
        **(raw_parts or {}),
    }, members)


# --- spreadsheets


def cell(ref: str, value: str | None = None, *, kind: str | None = None, style: int | None = None, formula: str | None = None, formula_attributes: str = "") -> str:
    attributes = f' r="{ref}"' if ref else ""
    attributes += f' t="{kind}"' if kind else ""
    attributes += f' s="{style}"' if style is not None else ""
    inner = ""
    if formula is not None or formula_attributes:
        inner += f"<f{formula_attributes}>{escape(formula or '')}</f>" if formula else f"<f{formula_attributes}/>"
    if kind == "inlineStr":
        inner += f"<is><t>{escape(value or '')}</t></is>"
    elif value is not None:
        inner += f"<v>{escape(value)}</v>"
    return f"<c{attributes}>{inner}</c>"


def row(number: int | None, *cells: str) -> str:
    attribute = f' r="{number}"' if number is not None else ""
    return f"<row{attribute}>{''.join(cells)}</row>"


def worksheet(rows: str, strict: bool = False, after: str = "") -> str:
    return f'<?xml version="1.0" encoding="UTF-8"?><worksheet xmlns="{ns(strict)["s"]}" {declarations(strict, "r", "mc")}><sheetData>{rows}</sheetData>{after}</worksheet>'


def shared_strings(strings, strict: bool = False) -> str:
    items = "".join(each if each.startswith("<si>") else f"<si><t xml:space=\"preserve\">{escape(each)}</t></si>" for each in strings)
    return f'<?xml version="1.0" encoding="UTF-8"?><sst xmlns="{ns(strict)["s"]}" count="{len(strings)}">{items}</sst>'


DATE_STYLES = (
    '<numFmts count="2"><numFmt numFmtId="164" formatCode="yyyy\\-mm\\-dd\\ hh:mm"/><numFmt numFmtId="165" formatCode="&quot;day&quot;\\ 0.00"/></numFmts>'
    '<cellXfs count="6"><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="164"/><xf numFmtId="20"/><xf numFmtId="165"/><xf numFmtId="10"/></cellXfs>'
)
"""Style 1: a built-in date; 2: a custom date and time; 3: a built-in time; 4: a custom number with a quoted d; 5: a percent."""


def styles_sheet(strict: bool = False, inner: str = DATE_STYLES) -> str:
    return f'<?xml version="1.0" encoding="UTF-8"?><styleSheet xmlns="{ns(strict)["s"]}">{inner}</styleSheet>'


def xlsx(path: Path, sheets, *, strings=None, styles: str | None = DATE_STYLES, date1904: bool = False, strict: bool = False, members=(), chart_sheets=(), main_type: str = XLSX_MAIN, raw_parts=None, workbook_relationships=()) -> Path:
    """sheets: (name, worksheet XML) in workbook order; chart_sheets: names of chart sheets listed after them."""
    names = ns(strict)
    entries, workbook_rels, parts = [], list(workbook_relationships), {}
    overrides = {"xl/workbook.xml": main_type}
    for index, (name, xml) in enumerate(sheets, 1):
        entries.append(f'<sheet name={quoteattr(name)} sheetId="{index}" r:id="rIdSheet{index}"/>')
        workbook_rels.append((f"rIdSheet{index}", "worksheet", f"worksheets/sheet{index}.xml"))
        parts[f"xl/worksheets/sheet{index}.xml"] = xml
        overrides[f"xl/worksheets/sheet{index}.xml"] = "application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"
    for index, name in enumerate(chart_sheets, len(sheets) + 1):
        entries.append(f'<sheet name={quoteattr(name)} sheetId="{index}" r:id="rIdChart{index}"/>')
        workbook_rels.append((f"rIdChart{index}", "chartsheet", f"chartsheets/sheet{index}.xml"))
        parts[f"xl/chartsheets/sheet{index}.xml"] = f'<chartsheet xmlns="{names["s"]}"/>'
    if strings is not None:
        workbook_rels.append(("rIdStrings", "sharedStrings", "sharedStrings.xml"))
        parts["xl/sharedStrings.xml"] = shared_strings(strings, strict)
    if styles is not None:
        workbook_rels.append(("rIdStyles", "styles", "styles.xml"))
        parts["xl/styles.xml"] = styles_sheet(strict, styles)
    if members:
        workbook_rels.append(("rIdVba", "vbaProject", "vbaProject.bin"))
    properties = '<workbookPr date1904="1"/>' if date1904 else "<workbookPr/>"
    workbook = f'<?xml version="1.0" encoding="UTF-8"?><workbook xmlns="{names["s"]}" {declarations(strict, "r")}>{properties}<sheets>{"".join(entries)}</sheets></workbook>'
    return write(path, {
        "[Content_Types].xml": content_types(overrides),
        "_rels/.rels": relationships([("rId1", "officeDocument", "xl/workbook.xml")], strict),
        "xl/workbook.xml": workbook,
        "xl/_rels/workbook.xml.rels": relationships(workbook_rels, strict),
        **parts,
        **(raw_parts or {}),
    }, members)


# --- presentations


def shape(text_paragraphs, *, placeholder: str | None = None) -> str:
    ph = f'<p:nvPr><p:ph type="{placeholder}"/></p:nvPr>' if placeholder else "<p:nvPr/>"
    body = "".join(f"<a:p><a:r><a:t>{escape(text)}</a:t></a:r></a:p>" for text in text_paragraphs)
    return f'<p:sp><p:nvSpPr><p:cNvPr id="2" name="s"/><p:cNvSpPr/>{ph}</p:nvSpPr><p:spPr/><p:txBody><a:bodyPr/>{body}</p:txBody></p:sp>'


def picture() -> str:
    return '<p:pic><p:nvPicPr><p:cNvPr id="9" name="pic"/><p:cNvPicPr/><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdImage"/></p:blipFill><p:spPr/></p:pic>'


def table_frame(rows) -> str:
    """rows: lists of cells, each a text or (text, attributes)."""
    cells = lambda row: "".join(
        f"<a:tc{each[1] if isinstance(each, tuple) else ''}><a:txBody><a:bodyPr/><a:p><a:r><a:t>{escape(each[0] if isinstance(each, tuple) else each)}</a:t></a:r></a:p></a:txBody></a:tc>"
        for each in row
    )
    body = "".join(f'<a:tr h="1">{cells(row)}</a:tr>' for row in rows)
    return (
        '<p:graphicFrame><p:nvGraphicFramePr><p:cNvPr id="4" name="t"/><p:cNvGraphicFramePr/><p:nvPr/></p:nvGraphicFramePr><p:xfrm/>'
        f'<a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/table"><a:tbl><a:tblGrid/>{body}</a:tbl></a:graphicData></a:graphic></p:graphicFrame>'
    )


def slide_part(shapes: str, strict: bool, hidden: bool = False) -> str:
    show = ' show="0"' if hidden else ""
    return f'<?xml version="1.0" encoding="UTF-8"?><p:sld {declarations(strict, "p", "a", "r", "mc", "m", "a14")}{show}><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>{shapes}</p:spTree></p:cSld></p:sld>'


def notes_part(text_paragraphs, strict: bool) -> str:
    return (
        f'<?xml version="1.0" encoding="UTF-8"?><p:notes {declarations(strict, "p", "a", "r")}><p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>'
        f'{shape(["1"], placeholder="sldImg")}{shape(text_paragraphs, placeholder="body")}{shape(["7"], placeholder="sldNum")}</p:spTree></p:cSld></p:notes>'
    )


def pptx(path: Path, slides, *, order=None, strict: bool = False, members=(), main_type: str = PPTX_MAIN, presentation_relationships=(), slide_relationships=None) -> Path:
    """slides: dicts of shapes (XML), and optionally notes (paragraph texts) and hidden, written as slide1.xml...;
    order: the slide part numbers in the order sldIdLst lists them, every slide in its own order by default."""
    order = order or list(range(1, len(slides) + 1))
    parts, presentation_rels = {}, list(presentation_relationships)
    overrides = {"ppt/presentation.xml": main_type}
    for number, slide in enumerate(slides, 1):
        parts[f"ppt/slides/slide{number}.xml"] = slide_part(slide["shapes"], strict, slide.get("hidden", False))
        overrides[f"ppt/slides/slide{number}.xml"] = "application/vnd.openxmlformats-officedocument.presentationml.slide+xml"
        presentation_rels.append((f"rIdSlide{number}", "slide", f"slides/slide{number}.xml"))
        rels = list((slide_relationships or {}).get(number, ()))
        if "notes" in slide:
            parts[f"ppt/notesSlides/notesSlide{number}.xml"] = notes_part(slide["notes"], strict)
            rels.append(("rIdNotes", "notesSlide", f"../notesSlides/notesSlide{number}.xml"))
        if rels:
            parts[f"ppt/slides/_rels/slide{number}.xml.rels"] = relationships(rels, strict)
    if members:
        presentation_rels.append(("rIdVba", "vbaProject", "vbaProject.bin"))
    ids = "".join(f'<p:sldId id="{255 + position}" r:id="rIdSlide{number}"/>' for position, number in enumerate(order, 1))
    presentation = f'<?xml version="1.0" encoding="UTF-8"?><p:presentation {declarations(strict, "p", "r")}><p:sldIdLst>{ids}</p:sldIdLst></p:presentation>'
    return write(path, {
        "[Content_Types].xml": content_types(overrides),
        "_rels/.rels": relationships([("rId1", "officeDocument", "ppt/presentation.xml")], strict),
        "ppt/presentation.xml": presentation,
        "ppt/_rels/presentation.xml.rels": relationships(presentation_rels, strict),
        **parts,
    }, members)


PRESENTATION_PART = "application/vnd.openxmlformats-officedocument.presentationml.{}+xml"
THEME_PART = "application/vnd.openxmlformats-officedocument.theme+xml"
EMPTY_TREE = '<p:spTree><p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/></p:spTree>'
COLOURS = (
    ("dk1", "000000"), ("lt1", "FFFFFF"), ("dk2", "1F497D"), ("lt2", "EEECE1"), ("accent1", "4F81BD"), ("accent2", "C0504D"),
    ("accent3", "9BBB59"), ("accent4", "8064A2"), ("accent5", "4BACC6"), ("accent6", "F79646"), ("hlink", "0000FF"), ("folHlink", "800080"),
)


def theme_part() -> str:
    colours = "".join(f'<a:{name}><a:srgbClr val="{value}"/></a:{name}>' for name, value in COLOURS)
    font = '<a:latin typeface="Arial"/><a:ea typeface=""/><a:cs typeface=""/>'
    fill = '<a:solidFill><a:schemeClr val="phClr"/></a:solidFill>'
    return (
        f'<?xml version="1.0" encoding="UTF-8"?><a:theme {declarations(False, "a")} name="Synthetic"><a:themeElements>'
        f'<a:clrScheme name="Synthetic">{colours}</a:clrScheme>'
        f'<a:fontScheme name="Synthetic"><a:majorFont>{font}</a:majorFont><a:minorFont>{font}</a:minorFont></a:fontScheme>'
        f'<a:fmtScheme name="Synthetic"><a:fillStyleLst>{fill * 3}</a:fillStyleLst>'
        f'<a:lnStyleLst>{f"<a:ln w=\"9525\">{fill}</a:ln>" * 3}</a:lnStyleLst>'
        f'<a:effectStyleLst>{"<a:effectStyle><a:effectLst/></a:effectStyle>" * 3}</a:effectStyleLst>'
        f'<a:bgFillStyleLst>{fill * 3}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>'
    )


def text_box(number: int, text: str) -> str:
    return (
        f'<p:sp><p:nvSpPr><p:cNvPr id="{number + 1}" name="Text {number}"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>'
        '<p:spPr><a:xfrm><a:off x="914400" y="914400"/><a:ext cx="7315200" cy="1371600"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr>'
        f'<p:txBody><a:bodyPr/><a:lstStyle/><a:p><a:r><a:rPr lang="ko-KR"/><a:t>{escape(text)}</a:t></a:r></a:p></p:txBody></p:sp>'
    )


def presentation(path: Path, titles, hidden=()) -> Path:
    """A whole deck as PowerPoint writes one, with a slide master, a layout, a theme and a slide size, a slide per
    title, those numbered in hidden (from 1) hidden: what an application that renders a deck, LibreOffice, needs."""
    p = declarations(False, "p", "a", "r")
    parts = {
        "ppt/theme/theme1.xml": theme_part(),
        "ppt/slideMasters/slideMaster1.xml": (
            f'<?xml version="1.0" encoding="UTF-8"?><p:sldMaster {p}><p:cSld>{EMPTY_TREE}</p:cSld>'
            '<p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4"'
            ' accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>'
            '<p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rIdLayout"/></p:sldLayoutIdLst></p:sldMaster>'
        ),
        "ppt/slideMasters/_rels/slideMaster1.xml.rels": relationships(
            [("rIdLayout", "slideLayout", "../slideLayouts/slideLayout1.xml"), ("rIdTheme", "theme", "../theme/theme1.xml")], False,
        ),
        "ppt/slideLayouts/slideLayout1.xml": (
            f'<?xml version="1.0" encoding="UTF-8"?><p:sldLayout {p} type="blank"><p:cSld name="Blank">{EMPTY_TREE}</p:cSld>'
            "<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>"
        ),
        "ppt/slideLayouts/_rels/slideLayout1.xml.rels": relationships([("rIdMaster", "slideMaster", "../slideMasters/slideMaster1.xml")], False),
    }
    overrides = {
        "ppt/presentation.xml": PPTX_MAIN, "ppt/theme/theme1.xml": THEME_PART,
        "ppt/slideMasters/slideMaster1.xml": PRESENTATION_PART.format("slideMaster"),
        "ppt/slideLayouts/slideLayout1.xml": PRESENTATION_PART.format("slideLayout"),
    }
    presentation_rels = [("rIdMaster", "slideMaster", "slideMasters/slideMaster1.xml"), ("rIdTheme", "theme", "theme/theme1.xml")]
    ids = []
    for number, title in enumerate(titles, 1):
        show = ' show="0"' if number in hidden else ""
        parts[f"ppt/slides/slide{number}.xml"] = (
            f'<?xml version="1.0" encoding="UTF-8"?><p:sld {p}{show}><p:cSld>'
            f"{EMPTY_TREE.replace('</p:spTree>', text_box(number, title) + '</p:spTree>')}</p:cSld>"
            "<p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>"
        )
        parts[f"ppt/slides/_rels/slide{number}.xml.rels"] = relationships([("rIdLayout", "slideLayout", "../slideLayouts/slideLayout1.xml")], False)
        overrides[f"ppt/slides/slide{number}.xml"] = PRESENTATION_PART.format("slide")
        presentation_rels.append((f"rIdSlide{number}", "slide", f"slides/slide{number}.xml"))
        ids.append(f'<p:sldId id="{255 + number}" r:id="rIdSlide{number}"/>')
    parts["ppt/presentation.xml"] = (
        f'<?xml version="1.0" encoding="UTF-8"?><p:presentation {p}>'
        '<p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rIdMaster"/></p:sldMasterIdLst>'
        f'<p:sldIdLst>{"".join(ids)}</p:sldIdLst><p:sldSz cx="9144000" cy="6858000" type="screen4x3"/><p:notesSz cx="6858000" cy="9144000"/>'
        "</p:presentation>"
    )
    parts["ppt/_rels/presentation.xml.rels"] = relationships(presentation_rels, False)
    return write(path, {
        "[Content_Types].xml": content_types(overrides),
        "_rels/.rels": relationships([("rId1", "officeDocument", "ppt/presentation.xml")], False),
        **parts,
    })
