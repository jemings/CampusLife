"""The pptx extractor (#6 decision 7): a presentation's slides through ooxml, with the standard library only.

Slides are numbered from 1 in the order the presentation lists them (p:sldIdLst), hidden ones too, and every block
cites its slide; shapes within it are not cited (v1). A slide's title placeholder is a heading of level 1 (the PR1
review), first; then, in the order of the shape tree, groups read through, each other shape with text is a paragraph
block of its paragraphs joined by a line feed (the slide number, footer, date and header placeholders apart), and a
table a table block whose merged cells are written once.
Pictures, charts, diagrams, media, ink and equations are left out with objects_skipped. The text of the body placeholders of
the slide's notes page is its notes block. Each slide and notes part is read whole, up to max_tree_part_bytes.
"""

from __future__ import annotations

from collections.abc import Iterator, Mapping
from pathlib import Path

from .document import OBJECTS_SKIPPED, Outline
from .extracted import Extracted
from .ooxml import Node, OoxmlLimits, Package, open_package
from .protocol import Refused, Status

VERSION = "1"
LIMITS = OoxmlLimits()
"""The default bounds and OoxmlLimits', kept as they are. Measured (local, Linux, CPython 3.12, 2026-11-30, the real child on synthetic inputs, 5 runs each: median, range in brackets, peak RSS): 3,000 slides with notes, 9,000 blocks, in
0.85 s [0.84-0.87], 83 MiB; one 15.8 MiB slide part read as a tree in 3.98 s [3.89-4.01], 360 MiB (OoxmlLimits).
Real files: #60."""
MAIN_TYPES = (
    "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml",
    "application/vnd.openxmlformats-officedocument.presentationml.slideshow.main+xml",
    "application/vnd.openxmlformats-officedocument.presentationml.template.main+xml",
    "application/vnd.ms-powerpoint.presentation.macroEnabled.main+xml",
    "application/vnd.ms-powerpoint.slideshow.macroEnabled.main+xml",
    "application/vnd.ms-powerpoint.template.macroEnabled.main+xml",
)
TITLES = frozenset({"title", "ctrTitle"})
FURNITURE = frozenset({"sldNum", "ftr", "dt", "hdr"})
"""Placeholders the master fills on every slide (number, footer, date, header), not the slide's content."""
OBJECTS = frozenset({"p:pic", "p:contentPart"})
"""Shapes that are pictures or ink; a graphic frame that holds no table is left out too."""
EQUATIONS = ("a14:m", "m:oMathPara", "m:oMath")
"""An equation in a text body is left out with objects_skipped: OMML has no linear text form (the orchestrator's
decision on the PR3 review)."""


def _paragraph_text(paragraph: Node) -> str:
    pieces = []
    for child in paragraph.children:
        if child.name in ("a:r", "a:fld"):
            pieces.extend(text.text for text in child.findall("a:t"))
        elif child.name == "a:br":
            pieces.append("\n")
    return "".join(pieces)


def _paragraphs(shape: Node) -> list[str]:
    body = shape.find("p:txBody") if shape.name == "p:sp" else shape.find("a:txBody")
    return [_paragraph_text(paragraph) for paragraph in body.findall("a:p")] if body is not None else []


def _placeholder(shape: Node) -> str | None:
    properties = shape.find("p:nvSpPr")
    common = properties.find("p:nvPr") if properties is not None else None
    placeholder = common.find("p:ph") if common is not None else None
    return placeholder.get("type", "body") if placeholder is not None else None


def _shapes(tree: Node) -> Iterator[Node]:
    """The shapes of a shape tree in document order, those inside groups in their place, however deep."""
    stack = list(reversed(tree.children))
    while stack:
        child = stack.pop()
        if child.name == "p:grpSp":
            stack.extend(reversed(child.children))
        else:
            yield child


def _shape_tree(part: Node) -> Node | None:
    common = part.find("p:cSld")
    return common.find("p:spTree") if common is not None else None


def _table_rows(table: Node) -> list[list[str]]:
    return [
        ["" if cell.get("hMerge") in ("1", "true") or cell.get("vMerge") in ("1", "true") else "\n".join(_paragraphs(cell)) for cell in row.findall("a:tc")]
        for row in table.findall("a:tr")
    ]


def _table(frame: Node) -> Node | None:
    graphic = frame.find("a:graphic")
    data = graphic.find("a:graphicData") if graphic is not None else None
    return data.find("a:tbl") if data is not None else None


def _slide(package: Package, part: str, number: int, outline: Outline) -> bool:
    ref = {"kind": "slide", "slide": number}
    whole = package.tree(part)
    if any(next(whole.iter(name), None) is not None for name in EQUATIONS):
        outline.result.warn(OBJECTS_SKIPPED)
    tree = _shape_tree(whole)
    shapes = list(_shapes(tree)) if tree is not None else []
    for shape in shapes:
        if shape.name == "p:sp" and _placeholder(shape) in TITLES and not outline.heading(1, " ".join(_paragraphs(shape)), ref=ref):
            return False
    for shape in shapes:
        if shape.name == "p:sp" and _placeholder(shape) not in TITLES | FURNITURE:
            text = "\n".join(_paragraphs(shape))
            if text.strip() and not outline.block("paragraph", text, ref=ref):
                return False
        elif shape.name == "p:graphicFrame":
            table = _table(shape)
            if table is None:
                outline.result.warn(OBJECTS_SKIPPED)
            elif not outline.table(_table_rows(table), ref=ref):
                return False
        elif shape.name in OBJECTS:
            outline.result.warn(OBJECTS_SKIPPED)
    for notes_part in package.related(part, "notesSlide")[:1]:
        notes_tree = _shape_tree(package.tree(notes_part))
        texts = ["\n".join(_paragraphs(shape)) for shape in (_shapes(notes_tree) if notes_tree is not None else ()) if shape.name == "p:sp" and _placeholder(shape) == "body"]
        notes = "\n".join(text for text in texts if text.strip())
        if notes and not outline.block("notes", notes, ref=ref):
            return False
    return True


def extract(path: Path, params: Mapping[str, object], limits: OoxmlLimits) -> Extracted:
    with open_package(path, limits) as package:
        presentation = package.main_part(MAIN_TYPES)
        listed = package.tree(presentation).find("p:sldIdLst")
        relationships = {each.id: each for each in package.relationships(presentation)}
        outline = Outline(limits)
        for number, entry in enumerate(listed.findall("p:sldId") if listed is not None else (), 1):
            relationship = relationships.get(entry.get("r:id", ""))
            if relationship is None or relationship.target is None or relationship.type != "slide":
                raise Refused(Status.CORRUPT, f"slide {number} names no slide part of the package")
            if not _slide(package, relationship.target, number, outline):
                break
        return outline.result
