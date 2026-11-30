"""Synthetic PDFs, written when a test runs (S16): nothing binary is committed.

pdf() writes one file of pages. A page's text is drawn in a font the file holds, whose glyphs are squares and whose
ToUnicode CMap maps each code to its character, so Korean text extracts the same on every machine: a font the file
names without embedding it would be stood in for by whatever the machine has, and PDFium drops a lone character whose
stand-in glyph is missing. font=TYPE3 (the default) draws one-byte codes with a Type3 font; font=TYPE0 draws two-byte
codes with a Type0 font (Identity-H) over a CIDFontType2 whose TrueType program is written here, as Korean lecture
PDFs carry their fonts. An image page draws a small grey image and no text. encrypt= protects the file with the standard security handler, RC4 with a 128-bit key (revision 3): an empty
user password opens it in every viewer, as decision 4 says, and a real one asks for the password. page_tree_bomb()
writes a page tree whose nodes name the same child again and again, a page count far past any bound in a few hundred
bytes.
"""

from __future__ import annotations

import hashlib
import struct
import zlib
from dataclasses import dataclass
from pathlib import Path

PADDING = bytes.fromhex("28bf4e5e4e758a4164004e56fffa01082e2e00b6d0683e802f0ca9fe6453697a")
"""The password padding of the standard security handler (ISO 32000-1, 7.6.3.3)."""
FILE_ID = bytes(range(16))
ALL_PERMISSIONS = -4
TYPE3 = "type3"
TYPE0 = "type0"
CODE_BYTES = {TYPE3: 1, TYPE0: 2}
NO_COPY_NO_PRINT = -3904


@dataclass(frozen=True)
class Page:
    text: str | None = None
    """Lines joined by a line feed, each drawn below the one before; None draws no text object."""
    image: bool = False
    font_size: int = 12
    in_form: bool = False
    """The text is drawn inside a form XObject the page draws."""
    repeat: int = 1
    """The page's operators drawn this many times over, in a Flate-compressed content stream when more than once: a
    few hundred KiB that PDFium parses into as many text objects, a memory bomb."""


IMAGE = Page(image=True)
BLANK = Page()
EMPTY_TEXT = Page(text="빈", font_size=0)
"""A text object at font size 0: a text layer in which PDFium counts no character."""


@dataclass(frozen=True)
class Encryption:
    user_password: str = ""
    owner_password: str = "owner"
    permissions: int = ALL_PERMISSIONS


def _rc4(key: bytes, data: bytes) -> bytes:
    state = list(range(256))
    j = 0
    for i in range(256):
        j = (j + state[i] + key[i % len(key)]) % 256
        state[i], state[j] = state[j], state[i]
    out = bytearray()
    i = j = 0
    for byte in data:
        i = (i + 1) % 256
        j = (j + state[i]) % 256
        state[i], state[j] = state[j], state[i]
        out.append(byte ^ state[(state[i] + state[j]) % 256])
    return bytes(out)


def _padded(password: str) -> bytes:
    return (password.encode("latin-1") + PADDING)[:32]


def _rounds(key: bytes, data: bytes) -> bytes:
    """RC4 with key, then 19 more times with each byte of key XORed with the round number (revision 3)."""
    for round_number in range(20):
        data = _rc4(bytes(byte ^ round_number for byte in key), data)
    return data


def _standard_security(encryption: Encryption) -> tuple[bytes, bytes, bytes]:
    """The O and U entries and the file key (ISO 32000-1, algorithms 2, 3 and 5, revision 3, 16-byte key)."""
    owner_key = hashlib.md5(_padded(encryption.owner_password or encryption.user_password)).digest()
    for _ in range(50):
        owner_key = hashlib.md5(owner_key).digest()
    owner = _rounds(owner_key, _padded(encryption.user_password))
    key = hashlib.md5(_padded(encryption.user_password) + owner + encryption.permissions.to_bytes(4, "little", signed=True) + FILE_ID).digest()
    for _ in range(50):
        key = hashlib.md5(key).digest()
    user = _rounds(key, hashlib.md5(PADDING + FILE_ID).digest()) + bytes(16)
    return owner, user, key


def _object_key(key: bytes, number: int) -> bytes:
    return hashlib.md5(key + number.to_bytes(3, "little") + bytes(2)).digest()[:16]


def _codes(pages: list[Page], code_bytes: int) -> dict[str, int]:
    """A code of code_bytes bytes for each character the pages draw, from 1."""
    characters = sorted({char for page in pages if page.text for char in page.text if char != "\n"})
    if len(characters) >= 256 ** code_bytes:
        raise ValueError(f"codes of {code_bytes} bytes draw fewer than {256 ** code_bytes} characters, not {len(characters)}")
    return {char: code for code, char in enumerate(characters, 1)}


def _hex(code: int, code_bytes: int) -> str:
    return f"{code:0{2 * code_bytes}X}"


def _utf16_hex(char: str) -> str:
    return char.encode("utf-16-be").hex().upper()


def _to_unicode(codes: dict[str, int], code_bytes: int) -> bytes:
    entries = "\n".join(f"<{_hex(code, code_bytes)}> <{_utf16_hex(char)}>" for char, code in codes.items())
    return (
        "/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n"
        "/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n/CMapName /Synthetic-UCS def\n/CMapType 2 def\n"
        f"1 begincodespacerange\n<{_hex(0, code_bytes)}> <{'FF' * code_bytes}>\nendcodespacerange\n"
        f"{len(codes)} beginbfchar\n{entries}\nendbfchar\nendcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n"
    ).encode("ascii")


def _text_operators(page: Page, codes: dict[str, int], code_bytes: int) -> str:
    shown = " ".join(f"<{''.join(_hex(codes[char], code_bytes) for char in line)}> Tj 0 -16 Td" for line in page.text.split("\n"))
    return f"BT /F1 {page.font_size} Tf 72 720 Td {shown} ET"


def _content(page: Page, codes: dict[str, int], code_bytes: int) -> bytes:
    parts = []
    if page.image:
        parts.append("q 200 0 0 200 100 400 cm /Im1 Do Q")
    if page.text is not None:
        parts.append("/Fm1 Do" if page.in_form else _text_operators(page, codes, code_bytes))
    return ("\n".join(parts) + "\n").encode("ascii") * page.repeat


def _true_type(glyphs: int) -> bytes:
    """A TrueType font program of glyphs glyphs: glyph 0 (.notdef) empty, every other one a square of one contour."""
    square = (
        struct.pack(">hhhhh", 1, 50, 0, 950, 900) + struct.pack(">HH", 3, 0) + bytes([1, 1, 1, 1])
        + struct.pack(">hhhh", 50, 900, 0, -900) + struct.pack(">hhhh", 0, 0, 900, 0)
    )
    offsets = [0] + [len(square) * glyph // 2 for glyph in range(glyphs)]
    tables = {
        b"glyf": square * (glyphs - 1),
        b"head": struct.pack(">IIIIHHqqhhhhHHhhh", 0x10000, 0x10000, 0, 0x5F0F3CF5, 0, 1000, 0, 0, 0, 0, 950, 900, 0, 8, 2, 0, 0),
        b"hhea": struct.pack(">IhhhHhhhhhhhhhhhH", 0x10000, 880, -120, 0, 1000, 0, 0, 950, 1, 0, 0, 0, 0, 0, 0, 0, glyphs),
        b"hmtx": struct.pack(f">{'Hh' * glyphs}", *[value for _ in range(glyphs) for value in (1000, 50)]),
        b"loca": struct.pack(f">{len(offsets)}H", *offsets),
        b"maxp": struct.pack(">IHHHHHHHHHHHHHH", 0x10000, glyphs, 4, 1, 0, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0),
    }
    directory, body = b"", b""
    start = 12 + 16 * len(tables)
    for tag, data in sorted(tables.items()):
        padded = data + bytes(-len(data) % 4)
        checksum = sum(struct.unpack(f">{len(padded) // 4}I", padded)) & 0xFFFFFFFF
        directory += tag + struct.pack(">III", checksum, start + len(body), len(data))
        body += padded
    return struct.pack(">IHHHH", 0x10000, len(tables), 64, 2, len(tables) * 16 - 64) + directory + body


class _Writer:
    def __init__(self) -> None:
        self.objects: list[bytes | None] = []

    def reserve(self) -> int:
        self.objects.append(None)
        return len(self.objects)

    def put(self, body: str | bytes, number: int | None = None) -> int:
        number = number or self.reserve()
        self.objects[number - 1] = body.encode("latin-1") if isinstance(body, str) else body
        return number

    def stream(self, data: bytes, extra: str = "", number: int | None = None) -> int:
        return self.put(f"<< /Length {len(data)} {extra}>>\nstream\n".encode("latin-1") + data + b"\nendstream", number)

    def file(self, root: int, encrypt: int | None = None) -> bytes:
        out = bytearray(b"%PDF-1.7\n%\xe2\xe3\xcf\xd3\n")
        offsets = []
        for number, body in enumerate(self.objects, 1):
            offsets.append(len(out))
            out += f"{number} 0 obj\n".encode() + (body or b"null") + b"\nendobj\n"
        xref = len(out)
        out += f"xref\n0 {len(self.objects) + 1}\n0000000000 65535 f \n".encode()
        out += b"".join(f"{offset:010d} 00000 n \n".encode() for offset in offsets)
        encrypted = f" /Encrypt {encrypt} 0 R" if encrypt else ""
        file_id = FILE_ID.hex()
        out += f"trailer\n<< /Size {len(self.objects) + 1} /Root {root} 0 R{encrypted} /ID [<{file_id}> <{file_id}>] >>\nstartxref\n{xref}\n%%EOF\n".encode()
        return bytes(out)


def pdf_bytes(pages: list[Page | str], *, encrypt: Encryption | None = None, font: str = TYPE3) -> bytes:
    pages = [Page(text=page) if isinstance(page, str) else page for page in pages]
    code_bytes = CODE_BYTES[font]
    codes = _codes(pages, code_bytes)
    owner, user, key = _standard_security(encrypt) if encrypt else (b"", b"", b"")
    writer = _Writer()

    def stream(data: bytes, extra: str = "") -> int:
        number = writer.reserve()
        return writer.stream(_rc4(_object_key(key, number), data) if encrypt else data, extra, number)

    catalog, tree = writer.reserve(), writer.reserve()
    to_unicode = stream(_to_unicode(codes, code_bytes))
    if font == TYPE0:
        program = _true_type(len(codes) + 1)
        program_stream = stream(program, f"/Length1 {len(program)} ")
        descriptor = writer.put(
            "<< /Type /FontDescriptor /FontName /AAAAAA+Squares /Flags 4 /FontBBox [0 0 1000 1000] /ItalicAngle 0 /Ascent 880 "
            f"/Descent -120 /CapHeight 700 /StemV 80 /FontFile2 {program_stream} 0 R >>"
        )
        cid_font = writer.put(
            "<< /Type /Font /Subtype /CIDFontType2 /BaseFont /AAAAAA+Squares /CIDSystemInfo << /Registry (Adobe) /Ordering (Identity) "
            f"/Supplement 0 >> /FontDescriptor {descriptor} 0 R /DW 1000 /CIDToGIDMap /Identity >>"
        )
        font_object = writer.put(
            f"<< /Type /Font /Subtype /Type0 /BaseFont /AAAAAA+Squares /Encoding /Identity-H /DescendantFonts [{cid_font} 0 R] /ToUnicode {to_unicode} 0 R >>"
        )
    else:
        square = stream(b"1000 0 50 0 950 900 d1 50 0 900 900 re f")
        glyphs = " ".join(f"/g{code} {square} 0 R" for code in codes.values())
        font_object = writer.put(
            f"<< /Type /Font /Subtype /Type3 /FontBBox [0 0 1000 1000] /FontMatrix [0.001 0 0 0.001 0 0] /CharProcs << {glyphs} >> "
            f"/Encoding << /Type /Encoding /Differences [1 {' '.join(f'/g{code}' for code in codes.values())}] >> "
            f"/FirstChar 1 /LastChar {max(len(codes), 1)} /Widths [{' '.join(['1000'] * max(len(codes), 1))}] /ToUnicode {to_unicode} 0 R /Resources << >> >>"
        )
    image = stream(bytes([0x80] * 4), "/Type /XObject /Subtype /Image /Width 2 /Height 2 /ColorSpace /DeviceGray /BitsPerComponent 8 ")
    kids = []
    fonts = f"/Font << /F1 {font_object} 0 R >>"
    for page in pages:
        operators = _content(page, codes, code_bytes)
        content = stream(zlib.compress(operators, 9), "/Filter /FlateDecode ") if page.repeat > 1 else stream(operators)
        forms = ""
        if page.in_form and page.text is not None:
            form = stream(_text_operators(page, codes, code_bytes).encode("ascii"), f"/Type /XObject /Subtype /Form /BBox [0 0 612 792] /Resources << {fonts} >> ")
            forms = f" /Fm1 {form} 0 R"
        kids.append(writer.put(
            f"<< /Type /Page /Parent {tree} 0 R /MediaBox [0 0 612 792] /Contents {content} 0 R "
            f"/Resources << {fonts} /XObject << /Im1 {image} 0 R{forms} >> >> >>"
        ))
    writer.put(f"<< /Type /Pages /Kids [{' '.join(f'{kid} 0 R' for kid in kids)}] /Count {len(kids)} >>", tree)
    writer.put(f"<< /Type /Catalog /Pages {tree} 0 R >>", catalog)
    encrypt_dict = None
    if encrypt:
        encrypt_dict = writer.put(
            f"<< /Filter /Standard /V 2 /R 3 /Length 128 /P {encrypt.permissions} /O <{owner.hex()}> /U <{user.hex()}> >>"
        )
    return writer.file(catalog, encrypt_dict)


def pdf(path: Path, pages: list[Page | str], *, encrypt: Encryption | None = None, font: str = TYPE3) -> Path:
    path.write_bytes(pdf_bytes(pages, encrypt=encrypt, font=font))
    return path


def page_tree_bomb(path: Path, *, fanout: int = 10, depth: int = 9) -> Path:
    """A page tree of depth levels of nodes, each naming the node below it fanout times, over one page: fanout**depth
    pages declared and reachable, in one page's bytes."""
    writer = _Writer()
    catalog = writer.reserve()
    nodes = [writer.reserve() for _ in range(depth)]
    content = writer.stream(b"")
    page = writer.put(f"<< /Type /Page /Parent {nodes[-1]} 0 R /MediaBox [0 0 612 792] /Contents {content} 0 R >>")
    for level, node in enumerate(nodes):
        child = nodes[level + 1] if level + 1 < depth else page
        parent = f"/Parent {nodes[level - 1]} 0 R " if level else ""
        writer.put(f"<< /Type /Pages {parent}/Kids [{' '.join([f'{child} 0 R'] * fanout)}] /Count {fanout ** (depth - level)} >>", node)
    writer.put(f"<< /Type /Catalog /Pages {nodes[0]} 0 R >>", catalog)
    path.write_bytes(writer.file(catalog))
    return path
