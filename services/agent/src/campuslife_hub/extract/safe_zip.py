"""The one way into a ZIP container (S8): OOXML, HWPX and ZIP files are opened here and nowhere else.

Opening checks every member the central directory lists before anything is read: its path stays inside the
archive, it is no link, it is not encrypted, and its declared size and compression ratio keep within the limits
table, as do the member count and their total size. Opened for its names only (identify), the total is not checked
and a member's size and ratio wait until it is read. Reading a member is zipfile's: it stops at the size the member
declares, so a header that lies about it cannot make a reader inflate more, and bytes that then fail the member's CRC
end the job as corrupt; read with a limit, it stops there too, and a member read short of its end has no CRC
checked. Whatever zipfile raises on bytes it cannot read, opening the archive or a member, is corrupt (UNREADABLE),
but a host's failure (an OSError) is raised for the runner to try the job again; a member of another method than
stored or deflated is corrupt without being inflated (INFLATED). zipfile cuts a member name at its first NUL, so a
NUL never reaches the path check. An archive inside an archive opens one level deeper, up to zip_max_depth, from a
temporary file in the work directory rather than from memory. Only this module imports zipfile
(tests/test_extract_boundary.py).

A member's name is decoded here and nowhere else (#13 decision 6). zipfile reads a name with the UTF-8 flag as UTF-8,
one with a valid Info-ZIP Unicode Path field (0x7075) by that field, and any other as CP437, which neither the UTF-8
that macOS and some Info-ZIP builds write without the flag nor the CP949 a Korean Windows archiver writes is. Such a
name's bytes are decoded again, strictly, as UTF-8, then CP949, and are left as CP437 when neither decodes.
Member.display is that name with every backslash a slash, whatever the platform, in NFC, and with each character a
line of text cannot show replaced by U+FFFD (DISPLAY_REPLACED): the path an archive_member Locator names (D33). A
member shown by no name, or by another member's, is refused, so a Locator never points at none or at two.
"""

from __future__ import annotations

import errno
import io
import re
import stat
import struct
import tempfile
import unicodedata
import zipfile
import zlib
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import BinaryIO

from .limits import Limits
from .protocol import Refused, Status

ENCRYPTED_FLAG = 0x1
UTF8_FLAG = 0x800
UNICODE_PATH = 0x7075
DISPLAY_REPLACED = re.compile(
    "[\x00-\x1f\x7f-\x9f\N{LINE SEPARATOR}-\N{RIGHT-TO-LEFT OVERRIDE}\N{LEFT-TO-RIGHT ISOLATE}-\N{POP DIRECTIONAL ISOLATE}]"
)
"""Control characters, line and paragraph separators and bidirectional format characters: what the contract's one_line
text (device/pair_request.json) leaves out, so a member is one line of an archive_listing and cannot reorder it."""
REPLACEMENT = "\N{REPLACEMENT CHARACTER}"
INFLATED = frozenset({zipfile.ZIP_STORED, zipfile.ZIP_DEFLATED})
"""The methods a member is read with. zipfile inflates bzip2 in one call with no bound on its output, past
zip_max_ratio, and the lecture files an archive holds are stored or deflated."""
SPILL_CHUNK = 1 << 20
UNREADABLE = (zipfile.BadZipFile, EOFError, ValueError, RuntimeError, zlib.error)
"""What zipfile raises for bytes it cannot read: a CRC, a stream that does not inflate (zlib.error), a version or flag
it does not know (NotImplementedError, a RuntimeError), or a read past the end (EOFError). An OSError is the host's
(no permission, no descriptor, a disk read error), which says nothing of the bytes and is raised for the runner to
try the job again (D26), but for EINVAL: a member offset that lands before the file's start (_bad_offset)."""


@dataclass(frozen=True)
class Member:
    name: str
    """The name zipfile reads, by which the member is read."""
    size: int
    display: str


def _has_unicode_path(info: zipfile.ZipInfo, raw: bytes) -> bool:
    """Whether zipfile took the name from a Unicode Path field, as ZipInfo._decodeExtra does: version 1, the CRC of
    the header's name bytes, and a name."""
    extra = info.extra
    while len(extra) >= 4:
        kind, size = struct.unpack("<HH", extra[:4])
        data = extra[4:4 + size]
        if kind == UNICODE_PATH and len(data) > 5 and struct.unpack("<BL", data[:5]) == (1, zlib.crc32(raw)):
            return True
        extra = extra[4 + size:]
    return False


def _decoded(info: zipfile.ZipInfo) -> str:
    if info.flag_bits & UTF8_FLAG:
        return info.filename
    raw = info.orig_filename.encode("cp437")
    if _has_unicode_path(info, raw):
        return info.filename
    for encoding in ("utf-8", "cp949"):
        try:
            return raw.partition(b"\0")[0].decode(encoding)
        except UnicodeDecodeError:
            pass
    return info.filename


def _display(info: zipfile.ZipInfo) -> str:
    name = unicodedata.normalize("NFC", _decoded(info).replace("\\", "/"))
    return DISPLAY_REPLACED.sub(REPLACEMENT, name)


def _unsafe(reason: str) -> Refused:
    return Refused(Status.UNSAFE_INPUT, reason)


def _path_escapes(name: str) -> bool:
    parts = name.replace("\\", "/").split("/")
    return (
        name.startswith(("/", "\\"))
        or (len(name) > 1 and name[1] == ":")
        or ".." in parts
    )


def _is_link(info: zipfile.ZipInfo) -> bool:
    return stat.S_ISLNK(info.external_attr >> 16)


def _check_bytes(info: zipfile.ZipInfo, limits: Limits) -> None:
    name = info.filename
    if info.file_size > limits.zip_max_member_bytes:
        raise _unsafe(f"member {name!r} declares {info.file_size} bytes, more than {limits.zip_max_member_bytes}")
    if info.file_size > max(info.compress_size, 1) * limits.zip_max_ratio:
        raise _unsafe(f"member {name!r} inflates more than {limits.zip_max_ratio} times")


def _check(infos: list[zipfile.ZipInfo], limits: Limits, *, names_only: bool) -> None:
    if len(infos) > limits.zip_max_members:
        raise _unsafe(f"{len(infos)} members, more than {limits.zip_max_members}")
    shown: set[str] = set()
    total = 0
    for info in infos:
        name = info.filename
        if _path_escapes(name):
            raise _unsafe(f"member {name!r} reaches outside the archive")
        display = _display(info)
        if not display:
            raise _unsafe("a member has no name")
        if display in shown:
            raise _unsafe(f"member {display!r} is listed twice")
        shown.add(display)
        if _is_link(info):
            raise _unsafe(f"member {name!r} is a link")
        if info.flag_bits & ENCRYPTED_FLAG:
            raise Refused(Status.PASSWORD_REQUIRED, f"member {name!r} is encrypted")
        if not names_only:
            _check_bytes(info, limits)
        total += info.file_size
    if not names_only and total > limits.zip_max_total_bytes:
        raise _unsafe(f"the members declare {total} bytes together, more than {limits.zip_max_total_bytes}")


class SafeZip:
    """An archive whose members all passed the checks; read them by name."""

    def __init__(self, archive: zipfile.ZipFile, limits: Limits, depth: int):
        self._archive = archive
        self._limits = limits
        self.depth = depth
        self.members = tuple(Member(info.filename, info.file_size, _display(info)) for info in archive.infolist())

    def read(self, name: str, limit: int | None = None) -> bytes:
        """The member's bytes, at most limit of them when one is given; its size and ratio are checked either way."""
        if limit is not None and limit < 0:
            raise ValueError(f"a member is read up to a limit of no fewer than 0 bytes, not {limit}")
        with self._member(name) as member:
            return self._chunk(name, member, -1 if limit is None else limit)

    @contextmanager
    def open_nested(self, name: str) -> Iterator[SafeZip]:
        """The archive held in member name, one level deeper. It is written to a temporary file, in the child's work
        directory (TMPDIR), and read from there, so an inner archive takes none of the child's memory."""
        with tempfile.TemporaryFile() as spill:
            with self._member(name) as member:
                while chunk := self._chunk(name, member, SPILL_CHUNK):
                    spill.write(chunk)
            spill.seek(0)
            with open_zip(spill, self._limits, depth=self.depth + 1) as nested:
                yield nested

    def _member(self, name: str) -> BinaryIO:
        info = self._archive.getinfo(name)
        _check_bytes(info, self._limits)
        if info.compress_type not in INFLATED:
            raise Refused(Status.CORRUPT, f"member {name!r} is compressed with method {info.compress_type}, which the Hub does not inflate")
        try:
            return self._archive.open(info)
        except (*UNREADABLE, OSError) as error:
            if isinstance(error, OSError) and not _bad_offset(error):
                raise
            raise _unreadable(name, error) from None

    @staticmethod
    def _chunk(name: str, member: BinaryIO, size: int) -> bytes:
        try:
            return member.read(size)
        except UNREADABLE as error:
            raise _unreadable(name, error) from None


def _bad_offset(error: OSError) -> bool:
    return error.errno == errno.EINVAL


def _unreadable(name: str, error: Exception) -> Refused:
    return Refused(Status.CORRUPT, f"member {name!r} cannot be read: {type(error).__name__}: {error}")


@contextmanager
def open_zip(source: Path | BinaryIO, limits: Limits, *, depth: int = 1, names_only: bool = False) -> Iterator[SafeZip]:
    """The archive at source, checked; Refused when it is not a ZIP (corrupt), holds an encrypted member
    (password_required) or breaks a check (unsafe_input).

    names_only is for identify, which tells a format by its member names: the names and the member count are
    checked, the members' sizes, ratios and total are not, and a member's own size and ratio are checked only when it
    is read. A large archive is then left to the extractor that reads its members."""
    if depth > limits.zip_max_depth:
        raise _unsafe(f"an archive nested {depth} deep, more than {limits.zip_max_depth}")
    if isinstance(source, Path):
        with open(source, "rb") as handle, open_zip(handle, limits, depth=depth, names_only=names_only) as archive:
            yield archive
        return
    try:
        archive = zipfile.ZipFile(source)
    except UNREADABLE as error:
        raise Refused(Status.CORRUPT, f"not a readable ZIP archive: {error}") from None
    with archive:
        _check(archive.infolist(), limits, names_only=names_only)
        yield SafeZip(archive, limits, depth)
