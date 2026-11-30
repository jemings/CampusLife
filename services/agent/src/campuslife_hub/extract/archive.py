"""The archive extractor (#13 decision 5): a ZIP's members listed, and those of the text family read by their own
formats' readers, never run.

The listing comes first: archive_listing blocks citing the archive (document), each member's path (safe_zip's
display) a line in the archive's order, a directory and anything under __MACOSX/ left out. A member of an archive
inside it is written as the member array from the outermost, joined by " › ", right after the inner archive's own
line. A listing past max_block_text_chars is cut between its lines into several blocks, as a table is. A member
whose bytes start as a program's do (MZ, ELF, #!) is named in its block's payload executables when the block's text
holds its line whole (a line longer than a block, or past max_text_chars, is cut); it is shown, and neither read
further nor run.

Then each member whose name's extension the format table puts in the text family is read, in the listing's order,
by the reader its media type has as an Attachment (READERS): the same function on the member's bytes, under that
reader's limits table with max_blocks and max_text_chars lowered to what this archive has left, so the archive's
bounds hold for all of it together. A member's bytes are read as far as its reader would read a file
(text.head), a notebook's whole when it is no larger than the notebook reader's input_max_bytes; a larger one is
not read, partial with limit_reached. Each block keeps its type, text and payload and cites the member
(archive_member), since a Locator does not yet say where inside a member a block rests (D33); the member's warnings
are the archive's, and a member read in part makes the archive partial. Any other member (a PDF, an Office file, an
image) is listed and not read: the extraction of an archive is one Artifact (D33), so it holds no member's own.

A member that does not inflate, fails its CRC, is compressed with another method than stored or deflated, or that
its reader finds corrupt is listed and adds a member_unreadable warning, partial; so is an inner archive zipfile
cannot open. An archive inside one (a member named .zip) opens one level deeper; one at
zip_max_depth is listed and not opened, partial with limit_reached. What safe_zip refuses of the archive itself, a
nested one's included (a link, a path out of it, an encrypted member, a bomb), ends the job as it says.

VERSION holds this reader's own version, each member reader's after its initial (code, delimited, html, notebook,
subtitles, text) and the hash of their limits tables, so a change to any of them reads archives again.
"""

from __future__ import annotations

import hashlib
from collections.abc import Callable, Iterator, Mapping
from dataclasses import dataclass, replace
from pathlib import Path
from types import MappingProxyType

from . import code, delimited, formats, html, notebook, subtitles, text
from .document import LIMIT_REACHED, Outline
from .extracted import Extracted
from .limits import DEFAULT_LIMITS, Limits, MiB
from .protocol import Refused, Status
from .safe_zip import Member, SafeZip, open_zip
from .text import MAX_BYTES_PER_CHAR

OWN_VERSION = "1"
MEMBER_UNREADABLE = "member_unreadable"
SEPARATOR = " \N{SINGLE RIGHT-POINTING ANGLE QUOTATION MARK} "
SKIPPED = "__MACOSX/"
"""What macOS's archiver adds beside each file: resource forks, not the user's files."""
EXECUTABLE_MAGIC = (b"MZ", b"\x7fELF", b"#!")
MAGIC_BYTES = 4


@dataclass(frozen=True)
class _Reader:
    module: str
    parse: Callable[[bytes, Mapping[str, object], Limits], Extracted]
    version: str
    limits: Limits
    whole: bool = False
    """It reads a file whole (the notebook reader); the others read text.head of it."""


def _readers() -> Mapping[str, tuple[_Reader, Mapping[str, object]]]:
    text_reader = _Reader("text", text.extract_bytes, text.VERSION, DEFAULT_LIMITS)
    delimited_reader = _Reader("delimited", delimited.extract_bytes, delimited.VERSION, delimited.LIMITS)
    html_reader = _Reader("html", html.extract_bytes, html.VERSION, html.LIMITS)
    code_reader = _Reader("code", code.extract_bytes, code.VERSION, code.LIMITS)
    notebook_reader = _Reader("notebook", notebook.extract_bytes, notebook.VERSION, notebook.LIMITS, whole=True)
    subtitles_reader = _Reader("subtitles", subtitles.extract_bytes, subtitles.VERSION, subtitles.LIMITS)
    table = {
        formats.TEXT: (text_reader, {"syntax": "plain"}), "text/markdown": (text_reader, {"syntax": "markdown"}),
        "text/csv": (delimited_reader, {"fallback_delimiter": ","}), "text/tab-separated-values": (delimited_reader, {"fallback_delimiter": "\t"}),
        formats.HTML: (html_reader, {}), formats.XHTML: (html_reader, {}),
        "text/x-python": (code_reader, {"syntax": "python"}),
        **{media_type: (code_reader, {"syntax": "lines"}) for media_type in (
            "text/x-c", "text/x-c++", "text/x-java", "text/javascript", "text/x-typescript", "application/json", "application/xml", "application/yaml",
        )},
        "application/x-ipynb+json": (notebook_reader, {}),
        "application/x-subrip": (subtitles_reader, {"format": "srt"}), "text/vtt": (subtitles_reader, {"format": "vtt"}),
        "application/x-sami": (subtitles_reader, {"format": "sami"}),
    }
    return MappingProxyType({media_type: (reader, MappingProxyType(params)) for media_type, (reader, params) in table.items()})


READERS = _readers()
"""Each text-family media type and its reader with the params it reads it with, as extractors.ALL has them (a test
holds the two the same)."""


def _version() -> str:
    readers = {reader.module: reader for reader, _ in READERS.values()}
    tables = hashlib.sha256("".join(readers[name].limits.hash8() for name in sorted(readers)).encode()).hexdigest()[:8]
    return f"{OWN_VERSION}_{'.'.join(f'{name[0]}{readers[name].version}' for name in sorted(readers))}_{tables}"


VERSION = _version()
LIMITS = Limits(input_max_bytes=1024 * MiB)
"""The archive is never read whole: a member is inflated when it is read, under zip_max_member_bytes and
zip_max_ratio, and the members together under zip_max_total_bytes, which input_max_bytes matches. An inner archive
is written to a file in the work directory to be opened (safe_zip), so it holds no memory of its size (local, Linux,
CPython 3.12, 2026-12-01, the real child, synthetic, 5 runs): an archive holding a stored 250 MiB inner one, near
zip_max_member_bytes, whose member is 250 MiB of Korean text, read in 0.47 s [0.45-0.51] and 106 MiB (356 MiB while
it was read whole into memory), partial at max_text_chars. 10,000 short text members, zip_max_members, read in 0.39 s
[0.39-0.41] and 44 MiB, partial at max_blocks."""


@dataclass(frozen=True)
class _Entry:
    path: tuple[str, ...]
    """The member's display path, the outermost archive's member first: what its archive_member Locator names."""
    member: Member


def _listed(members: tuple[Member, ...]) -> Iterator[Member]:
    for member in members:
        if not member.display.endswith("/") and not member.display.startswith(SKIPPED):
            yield member


def _media_type(member: Member) -> str | None:
    found = formats.BY_EXTENSION.get(formats.extension(member.display) or "")
    return found.media_type if found is not None else None


def _unreadable(result: Extracted) -> None:
    result.partial = True
    result.warn(MEMBER_UNREADABLE)


def _left_out(result: Extracted) -> None:
    """A limit of this reader's own left a member unread; reading goes on."""
    result.partial = True
    result.warn(LIMIT_REACHED)


def _corrupt_only(refused: Refused, result: Extracted) -> None:
    if refused.status is not Status.CORRUPT:
        raise refused
    _unreadable(result)


Visit = Callable[[SafeZip, _Entry], bool]


def _walk(archive: SafeZip, path: tuple[str, ...], visit: Visit, limits: Limits, result: Extracted) -> bool:
    """visit on every listed member of archive and, right after an inner archive's, on its members; False once visit
    returns False."""
    for member in _listed(archive.members):
        entry = _Entry((*path, member.display), member)
        if not visit(archive, entry):
            return False
        if _media_type(member) != formats.ZIP:
            continue
        if archive.depth >= limits.zip_max_depth:
            _left_out(result)
            continue
        try:
            with archive.open_nested(member.name) as nested:
                if not _walk(nested, entry.path, visit, limits, result):
                    return False
        except Refused as refused:
            _corrupt_only(refused, result)
    return True


class _Listing:
    def __init__(self, outline: Outline, limits: Limits):
        self._outline = outline
        self._size = limits.max_block_text_chars
        self._lines: list[str] = []
        self._executables: dict[str, None] = {}
        """A dict, so a line written twice is named once: a member's own name may hold SEPARATOR."""
        self._chars = -1

    def add(self, archive: SafeZip, entry: _Entry) -> bool:
        line = SEPARATOR.join(entry.path)
        if self._lines and self._chars + 1 + len(line) > self._size and not self.flush():
            return False
        self._lines.append(line)
        self._chars += 1 + len(line)
        try:
            if archive.read(entry.member.name, MAGIC_BYTES).startswith(EXECUTABLE_MAGIC):
                self._executables[line] = None
        except Refused as refused:
            _corrupt_only(refused, self._outline.result)
        return True

    def flush(self) -> bool:
        if not self._lines:
            return True
        text = "\n".join(self._lines)
        whole = set(_whole_lines(text, min(self._size, self._outline.room()[1])))
        executables = [line for line in self._executables if line in whole]
        payload = {"executables": executables} if executables else None
        added = self._outline.block("archive_listing", text, payload=payload, ref={"kind": "document"}, payload_on_first_piece=True)
        self._lines, self._executables, self._chars = [], {}, -1
        return added


def _whole_lines(text: str, size: int) -> list[str]:
    """The lines of text that its first size characters, the block the payload goes on, hold whole."""
    if len(text) <= size:
        return text.split("\n")
    return text[:size + 1].split("\n")[:-1]


def _member_blocks(outline: Outline, archive: SafeZip, entry: _Entry) -> bool:
    found = READERS.get(_media_type(entry.member) or "")
    if found is None:
        return True
    reader, params = found
    blocks, chars = outline.room()
    if not (blocks and chars):
        return outline.stop()
    if reader.whole and entry.member.size > reader.limits.input_max_bytes:
        _left_out(outline.result)
        return True
    limits = replace(reader.limits, max_blocks=min(blocks, reader.limits.max_blocks), max_text_chars=min(chars, reader.limits.max_text_chars))
    try:
        read = reader.parse(archive.read(entry.member.name, None if reader.whole else limits.max_text_chars * MAX_BYTES_PER_CHAR + 1), params, limits)
    except Refused as refused:
        _corrupt_only(refused, outline.result)
        return True
    for warning in read.warnings:
        outline.result.warn(warning)
    outline.result.partial |= read.partial
    ref = {"kind": "archive_member", "member": list(entry.path)}
    return all(outline.block(block["block_type"], block.get("text"), payload=block.get("payload"), ref=ref) for block in read.blocks)


def extract(path: Path, params: Mapping[str, object], limits: Limits) -> Extracted:
    outline = Outline(limits)
    with open_zip(path, limits) as archive:
        listing = _Listing(outline, limits)
        if _walk(archive, (), listing.add, limits, outline.result) and listing.flush():
            _walk(archive, (), lambda inner, entry: _member_blocks(outline, inner, entry), limits, outline.result)
    return outline.result
