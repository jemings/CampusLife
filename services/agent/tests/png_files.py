"""Synthetic PNG files for the tests (#8 PR6c decision 7): a small picture drawn by the Hub's own encoder, and chunks
put around it as cameras, editors and phones write them. Every value is made up, the place in the text chunks too."""

from __future__ import annotations

import struct
import zlib

from campuslife_hub.extract.png import SIGNATURE, grayscale

PLACE = b"GPSLatitude 37.0000N GPSLongitude 127.0000E"


def chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


def chunks(png: bytes) -> list[tuple[bytes, bytes]]:
    """The (type, data) of each chunk of png, in order."""
    found, at = [], len(SIGNATURE)
    while at < len(png):
        (length,) = struct.unpack(">I", png[at:at + 4])
        found.append((png[at + 4:at + 8], png[at + 8:at + 8 + length]))
        at += 12 + length
    return found


def built(*parts: tuple[bytes, bytes]) -> bytes:
    return SIGNATURE + b"".join(chunk(kind, data) for kind, data in parts)


def picture(width: int = 4, height: int = 3) -> bytes:
    """A gray picture of width by height, the Hub's encoder's own: IHDR, IDAT, IEND."""
    return grayscale(width, height, bytes(range(width * height)), stride=width)


def with_metadata(png: bytes | None = None) -> bytes:
    """png with what a phone or an editor adds: text naming a place, a time, EXIF, a physical size and an
    animation control; and a palette's transparency kept where a decoder needs it."""
    parts = chunks(png or picture())
    ihdr, rest = parts[0], parts[1:]
    return built(
        ihdr,
        (b"tEXt", b"Comment\x00" + PLACE),
        (b"zTXt", b"Location\x00\x00" + zlib.compress(PLACE)),
        (b"iTXt", b"XML:com.adobe.xmp\x00\x00\x00\x00\x00" + PLACE),
        (b"eXIf", b"MM\x00\x2a\x00\x00\x00\x08" + PLACE),
        (b"tIME", bytes([0x07, 0xEA, 3, 2, 0, 32, 0])),
        (b"pHYs", struct.pack(">IIB", 2835, 2835, 1)),
        *rest,
    )


def paletted() -> bytes:
    """A 2 by 1 picture of a two-colour palette whose first colour is see-through (PLTE and tRNS)."""
    ihdr = struct.pack(">IIBBBBB", 2, 1, 8, 3, 0, 0, 0)
    pixels = zlib.compress(b"\x00\x00\x01")
    return built((b"IHDR", ihdr), (b"PLTE", b"\x00\x00\x00\xff\xff\xff"), (b"tRNS", b"\x00"), (b"tEXt", b"Author\x00" + PLACE),
                 (b"IDAT", pixels), (b"IEND", b""))
