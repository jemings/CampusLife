"""What of a PNG leaves the Hub (#8 PR6c decision 7): only the chunks that draw the picture, IHDR, PLTE, tRNS, IDAT
and IEND, are kept, in their order; text (tEXt, zTXt, iTXt), times (tIME), EXIF (eXIf) and every other ancillary
chunk stay behind, and nothing after IEND is kept, as jpeg.without_metadata does for a JPEG.

The bytes come from outside, so they are read as a whole PNG before anything is sent (boundary): every chunk's
length is within the bytes and its CRC matches; IHDR comes first and once, with a size, depth and colour type PNG
has; a palette comes before the pixels, is whole colours and is there exactly when the colour type needs or allows
one; the IDAT chunks follow one another; IEND ends it empty; an unknown critical chunk, which a decoder could not
pass over, refuses the file. The pixels are inflated without being kept, and must come to exactly the bytes the
picture's rows need, interlaced or not, and to no more than MAX_RAW_BYTES; past MAX_CHUNKS chunks it is not read
on. Pure Python (zlib), no decoder.
"""

from __future__ import annotations

import struct
import zlib

SIGNATURE = b"\x89PNG\r\n\x1a\n"
KEPT = frozenset({b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"})
MAX_RAW_BYTES = 512 << 20
"""Not measured (측정하지 않은 값): the most bytes a PNG's rows may inflate to (a 8000 by 6000 RGBA picture is some 192 MB);
past it the PNG is refused rather than inflated. [사내] #138 measures real images."""
DEPTHS = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
"""The bit depths each colour type allows."""
CHANNELS = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}
ADAM7 = ((0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2))
"""Each Adam7 pass's first column, first row and the steps between them."""
INFLATE_STEP = 1 << 20
MAX_CHUNKS = 1 << 16
"""Not measured (측정하지 않은 값): the most chunks a PNG may have. Encoders write IDAT in 8 to 64 KiB, so a 20 MiB PNG
has some thousands; a million empty chunks would hold the Hub's memory and time for no picture. [사내] #138."""


class NotPng(ValueError):
    """Bytes that are not a whole PNG."""


def is_png(data: bytes) -> bool:
    return data[:len(SIGNATURE)] == SIGNATURE


def _chunks(data: bytes) -> list[tuple[bytes, bytes, bytes]]:
    """Each chunk's (type, data, the chunk's own bytes) up to and with IEND."""
    if not is_png(data):
        raise NotPng("no PNG signature")
    found, at = [], len(SIGNATURE)
    while True:
        if at + 12 > len(data):
            raise NotPng("the file ends before its IEND chunk")
        (length,) = struct.unpack(">I", data[at:at + 4])
        kind = data[at + 4:at + 8]
        end = at + 12 + length
        if length >= 1 << 31 or end > len(data):
            raise NotPng(f"a chunk at byte {at} runs past the file")
        if not kind.isalpha() or not kind.isascii():
            raise NotPng(f"a chunk at byte {at} has no type")
        body = data[at + 8:at + 8 + length]
        if struct.unpack(">I", data[end - 4:end])[0] != zlib.crc32(kind + body):
            raise NotPng(f"the {kind.decode()} chunk at byte {at} does not match its CRC")
        found.append((kind, body, data[at:end]))
        if kind == b"IEND":
            return found
        if len(found) >= MAX_CHUNKS:
            raise NotPng(f"more than {MAX_CHUNKS} chunks")
        at = end


def _row_bytes(width: int, bits: int) -> int:
    return 1 + (width * bits + 7) // 8


def _raw_size(width: int, height: int, bits: int, interlaced: bool) -> int:
    """The bytes the picture's filtered rows hold, each with its filter byte."""
    if not interlaced:
        return height * _row_bytes(width, bits)
    total = 0
    for x0, y0, dx, dy in ADAM7:
        columns, rows = len(range(x0, width, dx)), len(range(y0, height, dy))
        if columns and rows:
            total += rows * _row_bytes(columns, bits)
    return total


def _header(body: bytes) -> tuple[int, int, int, bool]:
    """The colour type, the bits of a pixel, the raw size of the rows and whether IHDR asks for a palette."""
    if len(body) != 13:
        raise NotPng("IHDR is not 13 bytes")
    width, height, depth, colour, compression, filtering, interlace = struct.unpack(">IIBBBBB", body)
    if not (0 < width < 1 << 31 and 0 < height < 1 << 31):
        raise NotPng(f"a picture of {width} by {height} pixels")
    if depth not in DEPTHS.get(colour, ()):
        raise NotPng(f"colour type {colour} at bit depth {depth}")
    if compression or filtering or interlace not in (0, 1):
        raise NotPng("an unknown compression, filter or interlace method")
    return colour, depth * CHANNELS[colour], _raw_size(width, height, depth * CHANNELS[colour], interlace == 1), colour == 3


def _inflated_size(pixels: bytes, most: int) -> int:
    """How many bytes the zlib stream pixels inflates to, more than most when it does; NotPng when it is not one
    whole stream."""
    stream, size, left = zlib.decompressobj(), 0, pixels
    try:
        while left:
            size += len(stream.decompress(left, INFLATE_STEP))
            left = stream.unconsumed_tail
            if size > most:
                return size
        size += len(stream.flush())
    except zlib.error as error:
        raise NotPng(f"the pixels are not a zlib stream: {error}") from error
    if not stream.eof or stream.unused_data:
        raise NotPng("the pixels' zlib stream does not end where the IDAT chunks do")
    return size


def without_metadata(data: bytes) -> bytes:
    """data, a PNG, with only its IHDR, PLTE, tRNS, IDAT and IEND chunks; NotPng when it does not read as a whole PNG."""
    chunks = _chunks(data)
    if chunks[0][0] != b"IHDR":
        raise NotPng("the first chunk is not IHDR")
    colour, _, raw, needs_palette = _header(chunks[0][1])
    if raw > MAX_RAW_BYTES:
        raise NotPng(f"the picture's rows hold {raw} bytes, more than {MAX_RAW_BYTES}")
    kinds = [kind for kind, _, _ in chunks]
    pictured = [index for index, kind in enumerate(kinds) if kind == b"IDAT"]
    if kinds.count(b"IHDR") != 1:
        raise NotPng("more than one IHDR")
    if not pictured or pictured != list(range(pictured[0], pictured[-1] + 1)):
        raise NotPng("no IDAT chunk, or IDAT chunks with others between them")
    if chunks[-1][1]:
        raise NotPng("an IEND chunk that holds data")
    palettes = [index for index, kind in enumerate(kinds) if kind == b"PLTE"]
    if needs_palette and not palettes or colour in (0, 4) and palettes or len(palettes) > 1:
        raise NotPng("a palette where the colour type has none, or none where it needs one")
    if palettes and (palettes[0] > pictured[0] or len(chunks[palettes[0]][1]) % 3 or not 0 < len(chunks[palettes[0]][1]) <= 3 * 256):
        raise NotPng("a palette after the pixels, or not of whole colours")
    for kind, _, _ in chunks:
        if kind not in KEPT and kind[:1].isupper():
            raise NotPng(f"an unknown critical chunk {kind.decode()}")
    inflated = _inflated_size(b"".join(chunks[index][1] for index in pictured), raw)
    if inflated != raw:
        raise NotPng(f"the pixels inflate to {inflated} bytes, not the {raw} the picture's rows hold")
    return SIGNATURE + b"".join(whole for kind, _, whole in chunks if kind in KEPT)
