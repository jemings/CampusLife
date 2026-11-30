"""An OOXML package (#6 decision 2): the parts of a .docx, .pptx or .xlsx, read with the standard library only and
shared by every reader of one (and #7's HWPX, which is not OOXML, reuses none of it but the gates under it).

The archive is opened through safe_zip and every part is parsed through safe_xml, so what either refuses ends the
job as they say. The content types say what a part is, the relationships where the next part is: a relationship
whose target mode is External names a resource outside the package, which is never read or fetched (decision 8),
and a macro project is a part no reader asks for. Names come out with a fixed prefix per namespace (NAMESPACES), so a
Strict document and a Transitional one read alike. Of an mc:AlternateContent only its first branch is read, its first
mc:Choice or else its mc:Fallback. That is not what markup compatibility asks of a reader that understands none of
the extensions a Choice requires, which would take the Fallback: the Choice is read because Office writes the content
there (a text box's text, an equation) and makes the Fallback a copy of it as a picture or VML, so the Choice keeps
text the Fallback has lost, and reading one branch never reads the same text twice. A part is either streamed as events, as a document or a sheet of any size must be, or, when small
enough (OoxmlLimits.max_tree_part_bytes), read whole as a tree of Nodes.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from io import BytesIO
from pathlib import Path

from . import safe_xml
from .limits import MiB, Limits
from .protocol import Refused, Status
from .safe_xml import End, Event, Start, Text
from .safe_zip import SafeZip, open_zip

_TRANSITIONAL = "http://schemas.openxmlformats.org/"
_STRICT = "http://purl.oclc.org/ooxml/"
NAMESPACES = {
    **{f"{_TRANSITIONAL}wordprocessingml/2006/main": "w", f"{_STRICT}wordprocessingml/main": "w"},
    **{f"{_TRANSITIONAL}spreadsheetml/2006/main": "s", f"{_STRICT}spreadsheetml/main": "s"},
    **{f"{_TRANSITIONAL}presentationml/2006/main": "p", f"{_STRICT}presentationml/main": "p"},
    **{f"{_TRANSITIONAL}drawingml/2006/main": "a", f"{_STRICT}drawingml/main": "a"},
    **{f"{_TRANSITIONAL}drawingml/2006/picture": "pic", f"{_STRICT}drawingml/picture": "pic"},
    **{f"{_TRANSITIONAL}drawingml/2006/chart": "c", f"{_STRICT}drawingml/chart": "c"},
    **{f"{_TRANSITIONAL}drawingml/2006/diagram": "dgm", f"{_STRICT}drawingml/diagram": "dgm"},
    **{f"{_TRANSITIONAL}officeDocument/2006/relationships": "r", f"{_STRICT}officeDocument/relationships": "r"},
    f"{_TRANSITIONAL}package/2006/relationships": "rel",
    f"{_TRANSITIONAL}package/2006/content-types": "ct",
    f"{_TRANSITIONAL}markup-compatibility/2006": "mc",
    **{f"{_TRANSITIONAL}officeDocument/2006/math": "m", f"{_STRICT}officeDocument/math": "m"},
    "http://schemas.microsoft.com/office/drawing/2010/main": "a14",
    "urn:schemas-microsoft-com:vml": "v",
    "urn:schemas-microsoft-com:office:office": "o",
}
"""The namespaces the readers name, each by one prefix for its Transitional and its Strict uri."""
CONTENT_TYPES = "[Content_Types].xml"
PACKAGE_RELATIONSHIPS = "_rels/.rels"
EXTERNAL = "External"
INTEGER = re.compile(r"[0-9]{1,18}")
"""ASCII digits: str.isdigit also takes digits int() refuses, such as a superscript two."""


def integer(value: str | None) -> int | None:
    """An attribute's value as a number, None when it is not one written in ASCII digits."""
    return int(value) if value is not None and INTEGER.fullmatch(value) else None


@dataclass(frozen=True)
class OoxmlLimits(Limits):
    max_tree_part_bytes: int = 16 * MiB
    """The largest part read whole as a tree (relationships, content types, styles, a workbook, a slide); a larger
    one is unsafe_input. A document body, a sheet and the shared strings are streamed and bound by the zip limits.
    Measured (local, Linux, CPython 3.12, 2026-11-30, the real pptx child on synthetic inputs): a 15.8 MiB slide part
    of numbered text runs took 3.98 s [3.89-4.01] and 360 MiB (5 runs); one of the densest runs that still pass
    zip_max_ratio, 381 MiB and 4.3 s (1 run). So a tree part at this bound keeps well inside mem_bytes."""


@dataclass(frozen=True)
class Relationship:
    id: str
    type: str
    """The last segment of the relationship type uri, the same in Strict and Transitional: officeDocument, styles,
    worksheet, slide, notesSlide, vbaProject..."""
    target: str | None
    """The part it names, as the archive names it; None for an External target or one outside the package."""


@dataclass
class Node:
    """An element of a part read as a tree, its name and attributes' names prefixed as NAMESPACES says."""

    name: str
    attributes: dict[str, str] = field(default_factory=dict)
    children: list[Node] = field(default_factory=list)
    text: str = ""
    """Its own text, without its children's."""

    def get(self, attribute: str, default: str | None = None) -> str | None:
        return self.attributes.get(attribute, default)

    def find(self, name: str) -> Node | None:
        return next((child for child in self.children if child.name == name), None)

    def findall(self, name: str) -> list[Node]:
        return [child for child in self.children if child.name == name]

    def iter(self, name: str) -> Iterator[Node]:
        """Itself and its descendants named name, in document order."""
        stack = [self]
        while stack:
            node = stack.pop()
            if node.name == name:
                yield node
            stack.extend(reversed(node.children))


def qualified(name: str) -> str:
    """expat's "<uri> <local>" as "<prefix>:<local>" for a namespace NAMESPACES knows; a name without one as it is."""
    uri, separator, local = name.rpartition(safe_xml.NAMESPACE_SEPARATOR)
    if not separator:
        return name
    prefix = NAMESPACES.get(uri)
    return f"{prefix}:{local}" if prefix else name


def _named(events: Iterable[Event]) -> Iterator[Event]:
    names: dict[str, str] = {}
    """A part names few elements and attributes many times over."""

    def name(raw: str) -> str:
        found = names.get(raw)
        if found is None:
            found = names[raw] = qualified(raw)
        return found

    for event in events:
        if isinstance(event, Start):
            yield Start(name(event.name), {name(key): value for key, value in event.attributes.items()})
        elif isinstance(event, End):
            yield End(name(event.name))
        else:
            yield event


def _first_branch(events: Iterable[Event]) -> Iterator[Event]:
    """The events with each mc:AlternateContent replaced by the content of its first branch."""
    taken: list[bool] = []
    skipping = 0
    for event in events:
        if skipping:
            skipping += 1 if isinstance(event, Start) else -1 if isinstance(event, End) else 0
            continue
        name = event.name if isinstance(event, (Start, End)) else None
        if name == "mc:AlternateContent":
            if isinstance(event, Start):
                taken.append(False)
            else:
                taken.pop()
            continue
        if name in ("mc:Choice", "mc:Fallback") and taken:
            if isinstance(event, Start):
                if taken[-1]:
                    skipping = 1
                taken[-1] = True
            continue
        yield event


def _resolved(source: str, target: str) -> str | None:
    """The part a relationship of source names by target; None when it climbs out of the package."""
    target = target.partition("#")[0]
    parts = [] if target.startswith("/") else source.split("/")[:-1]
    for segment in target.split("/"):
        if segment in ("", "."):
            continue
        if segment == "..":
            if not parts:
                return None
            parts.pop()
        else:
            parts.append(segment)
    return "/".join(parts) or None


def relationships_part(source: str | None) -> str:
    if source is None:
        return PACKAGE_RELATIONSHIPS
    folder, _, name = source.rpartition("/")
    return f"{folder}/_rels/{name}.rels" if folder else f"_rels/{name}.rels"


class Package:
    def __init__(self, archive: SafeZip, limits: OoxmlLimits):
        self._archive = archive
        self._limits = limits
        self._names = {member.name.casefold(): member for member in archive.members}
        self._content_types = self._read_content_types()

    def has(self, part: str) -> bool:
        return part.casefold() in self._names

    def _member(self, part: str):
        member = self._names.get(part.casefold())
        if member is None:
            raise Refused(Status.CORRUPT, f"the package has no part {part!r}")
        return member

    def events(self, part: str) -> Iterator[Event]:
        """The part's events, names prefixed and markup compatibility resolved; corrupt when there is no such part."""
        data = self._archive.read(self._member(part).name)
        return _first_branch(_named(safe_xml.events(BytesIO(data))))

    def tree(self, part: str) -> Node:
        """The part read whole; unsafe_input when it is larger than max_tree_part_bytes."""
        member = self._member(part)
        if member.size > self._limits.max_tree_part_bytes:
            raise Refused(Status.UNSAFE_INPUT, f"part {part!r} declares {member.size} bytes, more than {self._limits.max_tree_part_bytes} read whole")
        root = Node("")
        stack = [root]
        for event in self.events(part):
            if isinstance(event, Start):
                node = Node(event.name, event.attributes)
                stack[-1].children.append(node)
                stack.append(node)
            elif isinstance(event, End):
                stack.pop()
            else:
                stack[-1].text += event.data
        if not root.children:
            raise Refused(Status.CORRUPT, f"part {part!r} has no root element")
        return root.children[0]

    def _read_content_types(self) -> dict[str, str]:
        if not self.has(CONTENT_TYPES):
            raise Refused(Status.CORRUPT, "the package has no [Content_Types].xml")
        types = self.tree(CONTENT_TYPES)
        defaults = {f"*.{each.get('Extension', '').casefold()}": each.get("ContentType", "") for each in types.findall("ct:Default")}
        overrides = {each.get("PartName", "").lstrip("/").casefold(): each.get("ContentType", "") for each in types.findall("ct:Override")}
        return {**defaults, **overrides}

    def content_type(self, part: str) -> str | None:
        key = part.casefold()
        return self._content_types.get(key) or self._content_types.get(f"*.{key.rpartition('.')[2]}")

    def relationships(self, source: str | None) -> list[Relationship]:
        """The relationships of part source, of the package when None; none when it has no relationships part."""
        part = relationships_part(source)
        if not self.has(part):
            return []
        found = []
        for each in self.tree(part).findall("rel:Relationship"):
            external = each.get("TargetMode") == EXTERNAL
            target = None if external else _resolved(source or "", each.get("Target", ""))
            found.append(Relationship(each.get("Id", ""), each.get("Type", "").rpartition("/")[2], target))
        return found

    def related(self, source: str | None, kind: str) -> list[str]:
        """The parts source's relationships of type kind name inside the package, in their order."""
        return [each.target for each in self.relationships(source) if each.type == kind and each.target is not None]

    def main_part(self, content_types: Iterable[str]) -> str:
        """The package's officeDocument part: corrupt when there is none, unsupported when its content type is none
        of content_types."""
        found = self.related(None, "officeDocument")
        if not found or not self.has(found[0]):
            raise Refused(Status.CORRUPT, "the package names no main part")
        main = found[0]
        if self.content_type(main) not in set(content_types):
            raise Refused(Status.UNSUPPORTED, f"the main part is {self.content_type(main)!r}")
        return main


@contextmanager
def open_package(path: Path, limits: OoxmlLimits) -> Iterator[Package]:
    with open_zip(path, limits) as archive:
        yield Package(archive, limits)
