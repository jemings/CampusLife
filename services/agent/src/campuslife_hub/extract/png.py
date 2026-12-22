"""A PNG from a bitmap's rows, with the standard library alone (#8 decision 6: no Pillow in the child).

The image is 8-bit grayscale or RGB, not interlaced, each row under filter 0 (none) and the rows deflated into one IDAT
chunk: a page drawn for a model or the local UI, where size matters less than holding no dependency.
"""

from __future__ import annotations

import struct
import zlib

SIGNATURE = b"\x89PNG\r\n\x1a\n"


def _chunk(kind: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))


_GRAY, _RGB = 0, 2
"""PNG's color types."""


def grayscale(width: int, height: int, pixels: bytes, *, stride: int) -> bytes:
    """The PNG of a bitmap of height rows, each width bytes of gray at the start of stride bytes; ValueError for a
    bitmap that does not hold its rows."""
    return _png(width, height, pixels, stride, _GRAY, 1)


def rgb(width: int, height: int, pixels: bytes, *, stride: int) -> bytes:
    """As grayscale, each pixel three bytes: red, green and blue."""
    return _png(width, height, pixels, stride, _RGB, 3)


def _png(width: int, height: int, pixels: bytes, stride: int, color_type: int, pixel_bytes: int) -> bytes:
    row_bytes = width * pixel_bytes
    if width < 1 or height < 1 or stride < row_bytes or len(pixels) < stride * (height - 1) + row_bytes:
        raise ValueError(f"a {width}x{height} bitmap does not fit {len(pixels)} bytes at a stride of {stride}")
    rows = b"".join(b"\x00" + pixels[row * stride:row * stride + row_bytes] for row in range(height))
    header = struct.pack(">IIBBBBB", width, height, 8, color_type, 0, 0, 0)
    return SIGNATURE + _chunk(b"IHDR", header) + _chunk(b"IDAT", zlib.compress(rows)) + _chunk(b"IEND", b"")
