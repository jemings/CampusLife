"""identify (S9): the media type family a Blob's bytes show, read in the child.

Magic bytes at the start first, then a PDF header anywhere in the first 1024 bytes, as PDF readers take it, when the
bytes are no text: a note or code that mentions %PDF- is text. So is, accepted for that, a PDF after other bytes
whose sample all decodes: one all ASCII, or a small one whose only other bytes are the binary comment line, which
CP949 decodes. A PDF header right after a text BOM is a PDF when the rest is no text in the BOM's encoding. A ZIP is
opened through safe_zip for its member names to tell OOXML and HWPX from a plain archive, so an archive whose names
are dangerous ends identify with unsafe_input, while one too large to read is left to its extractor. An OLE compound
file is opened through cfb for the entries of its root storage (CFB_ROOTS), so a word in a stream's bytes says
nothing, compared whatever their case as the compound file format compares names; a damaged one ends identify with
corrupt. An ISO base media file (ftyp, QuickTime's included) is application/mp4 whatever its brand, and its name
narrows it (formats.ISO_MEDIA): an .m4a may carry the brand isom or mp42 rather than M4A (how often, in lecture
recordings, #60 checks on real files). ADTS, raw AAC, has twelve sync bits and layer 00, which no MPEG audio frame has,
and is audio/aac, with or without its CRC. Known limits: an .aac file with an ID3 tag before its first frame is
audio/mpeg, its name a mismatch (the media extractor still reads its frames as ADTS); an ISO file declared audio/aac, as an .m4a may be, is a mismatch by its declared type. Bytes with no signature are text when a sample of
them decodes, and application/octet-stream otherwise. UTF-16 is known only by its BOM: without one it is not guessed and reads as
application/octet-stream. The version goes into the identify pipeline: a change to what this reports is a new
version (2: the root entries of a compound file, and the PDF header within 1024 bytes). Comparing those entries whatever
their case (#7) is no new version: it changes only a file whose root entries are written in other than their usual
case, which Hangul and Office do not write, and a new version would keep catch-up from planning a newly added reader
for the files the old one identified (D26), every HWP among them. #6 PR2 kept the version for a change to what
identify reports that likewise only a hand-made file shows. Version 3 (#13): an ISO base media file is
application/mp4 and ADTS audio/aac, which change what identify reports for every MP4, M4A, MOV and AAC file, and a ZIP
whose member names coincide once shown (safe_zip) ends identify with unsafe_input. A file identified under 2 keeps
its old family until the user reprocesses it (D26 decision 5). #13 PR4 kept version 3 for two changes only damaged or
hand-made archives show: a ZIP whose mimetype member cannot be read is application/zip rather than corrupt, and one
that needs a ZIP version zipfile lacks is corrupt rather than a crash; nor has version 3 been released, so no Blob was
identified under it.
"""

from __future__ import annotations

import codecs
from pathlib import Path

from . import formats
from .cfb import open_cfb
from .limits import Limits
from .protocol import Refused, Status
from .safe_zip import SafeZip, open_zip

VERSION = "3"

HEAD_BYTES = 4096
TEXT_SAMPLE_BYTES = 64 * 1024
PDF_HEADER = b"%PDF-"
PDF_HEADER_WITHIN = 1024
MIMETYPE_MAX_BYTES = 256
"""An HWPX mimetype member says application/hwp+zip; a larger one is not read."""
BOM_ENCODINGS = ((codecs.BOM_UTF8, "utf-8"), (codecs.BOM_UTF16_LE, "utf-16-le"), (codecs.BOM_UTF16_BE, "utf-16-be"))
BOMS = tuple(bom for bom, _ in BOM_ENCODINGS)
"""A text BOM comes before every signature: FF FE would otherwise read as an MPEG audio frame."""
CFB_MAGIC = b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1"
ENCRYPTED_ROOTS = frozenset({"EncryptedPackage", "\x06DataSpaces"})
"""An encrypted OOXML file ([MS-OFFCRYPTO]) is a compound file around the encrypted package. Checked before CFB_ROOTS:
an encrypted package says what the rest of the file is not readable."""
CFB_ROOTS = (
    ("WordDocument", "application/msword"),
    ("Workbook", "application/vnd.ms-excel"),
    ("Book", "application/vnd.ms-excel"),
    ("PowerPoint Document", "application/vnd.ms-powerpoint"),
    ("FileHeader", "application/x-hwp"),
)
"""The root entry each format's compound file has, in the order they are looked for; a file with none is a plain
compound file (formats.CFB)."""
HEIF_BRANDS = frozenset({b"heic", b"heix", b"heim", b"heis", b"hevc", b"hevx", b"mif1", b"msf1"})
OOXML_PARTS = (("word/document.xml", formats.DOCX), ("ppt/presentation.xml", formats.PPTX), ("xl/workbook.xml", formats.XLSX))


def _zip_family(path: Path, limits: Limits) -> str:
    with open_zip(path, limits, names_only=True) as archive:
        sizes = {member.name: member.size for member in archive.members}
        if sizes.get("mimetype", MIMETYPE_MAX_BYTES + 1) <= MIMETYPE_MAX_BYTES and _mimetype(archive) == formats.HWPX.encode():
            return formats.HWPX
        names = set(sizes)
        if "[Content_Types].xml" in names:
            for part, media_type in OOXML_PARTS:
                if part in names:
                    return media_type
        return formats.ZIP


def _mimetype(archive: SafeZip) -> bytes | None:
    """The mimetype member's bytes, or None when it cannot be read: the archive is then a ZIP, whose extractor lists
    that member as unreadable."""
    try:
        return archive.read("mimetype").strip()
    except Refused as refused:
        if refused.status is not Status.CORRUPT:
            raise
        return None


def _cfb_family(path: Path) -> str:
    with open_cfb(path) as compound:
        roots = {name.casefold() for name in compound.root_entries()}
    if any(name.casefold() in roots for name in ENCRYPTED_ROOTS):
        raise Refused(Status.PASSWORD_REQUIRED, "an encrypted Office document (a compound file around an EncryptedPackage)")
    return next((media_type for entry, media_type in CFB_ROOTS if entry.casefold() in roots), formats.CFB)


def _is_text(sample: bytes, whole: bool) -> bool:
    """Bytes without a BOM that decode as UTF-8 or CP949 and hold no NUL."""
    if b"\x00" in sample:
        return False
    return any(_decodes(sample, encoding, whole) for encoding in ("utf-8", "cp949"))


def _decodes(sample: bytes, encoding: str, whole: bool) -> bool:
    try:
        codecs.getincrementaldecoder(encoding)().decode(sample, final=whole)
    except UnicodeDecodeError:
        return False
    return True


def _pdf_after_bom(sample: bytes, whole: bool) -> bool:
    bom, encoding = next((bom, encoding) for bom, encoding in BOM_ENCODINGS if sample.startswith(bom))
    rest = sample[len(bom):]
    return rest.startswith(PDF_HEADER) and not _decodes(rest, encoding, whole)


def signature(head: bytes) -> str | None:
    """The family the first HEAD_BYTES of a Blob say by their signature alone; None without one."""
    if head.startswith(PDF_HEADER):
        return formats.PDF
    if head.startswith((b"PK\x03\x04", b"PK\x05\x06")):
        return formats.ZIP
    if head.startswith(CFB_MAGIC):
        return formats.CFB
    if head.startswith(b"\x89PNG\r\n\x1a\n"):
        return formats.PNG
    if head.startswith(b"\xff\xd8\xff"):
        return formats.JPEG
    if head[:4] == b"RIFF" and head[8:12] == b"WEBP":
        return formats.WEBP
    if head[:4] == b"RIFF" and head[8:12] == b"WAVE":
        return formats.WAV
    if head[4:8] == b"ftyp":
        return formats.HEIC if head[8:12] in HEIF_BRANDS else formats.ISO_MEDIA
    if len(head) > 1 and head[0] == 0xFF and head[1] & 0xF6 == 0xF0:
        return formats.AAC
    if head.startswith(b"ID3") or (len(head) > 1 and head[0] == 0xFF and head[1] & 0xE0 == 0xE0):
        return formats.MP3
    return None


def identify(path: Path, limits: Limits) -> str:
    with open(path, "rb") as source:
        sample = source.read(TEXT_SAMPLE_BYTES)
        whole = not source.read(1)
    if sample.startswith(BOMS):
        return formats.PDF if _pdf_after_bom(sample, whole) else formats.TEXT
    family = signature(sample[:HEAD_BYTES])
    if family == formats.ZIP:
        return _zip_family(path, limits)
    if family == formats.CFB:
        return _cfb_family(path)
    if family is not None:
        return family
    if _is_text(sample, whole):
        return formats.TEXT
    return formats.PDF if PDF_HEADER in sample[:PDF_HEADER_WITHIN] else formats.UNKNOWN
