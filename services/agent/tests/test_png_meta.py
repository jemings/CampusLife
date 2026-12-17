"""#8 PR6c decision 7: what of a PNG leaves the Hub. Only the chunks that draw the picture (IHDR, PLTE, tRNS, IDAT,
IEND) are kept, so text, times, EXIF and the rest stay behind; and the result is checked to be a whole PNG first.
Synthetic PNGs only."""

import struct
import zlib

import pytest
from png_files import PLACE, built, chunk, chunks, paletted, picture, with_metadata

from campuslife_hub import png_meta
from campuslife_hub.extract.png import SIGNATURE
from campuslife_hub.png_meta import NotPng, without_metadata


def kinds(png: bytes) -> list[bytes]:
    return [kind for kind, _ in chunks(png)]


def test_text_time_and_exif_chunks_are_taken_out_and_the_picture_kept_as_it_is():
    kept = without_metadata(with_metadata())

    assert kept == picture()
    assert PLACE not in kept and b"tIME" not in kept and b"eXIf" not in kept


def test_a_palette_and_its_transparency_are_kept():
    kept = without_metadata(paletted())

    assert kinds(kept) == [b"IHDR", b"PLTE", b"tRNS", b"IDAT", b"IEND"]
    assert PLACE not in kept


def test_a_picture_split_over_idat_chunks_keeps_them_all():
    ihdr, (_, data), iend = chunks(picture())
    split = built(ihdr, (b"IDAT", data[:5]), (b"IDAT", data[5:]), iend)

    assert without_metadata(split) == split


def test_bytes_after_the_end_chunk_are_not_kept():
    assert without_metadata(picture() + b"trailing bytes " + PLACE) == picture()


def adam7(width: int, height: int) -> bytes:
    """The filtered rows of an 8-bit gray picture interlaced by Adam7: each pass's rows, each with its filter byte."""
    passes = [(0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4), (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2)]
    raw = b""
    for x0, y0, dx, dy in passes:
        columns = len(range(x0, width, dx))
        rows = len(range(y0, height, dy))
        if columns and rows:
            raw += (b"\x00" + bytes(columns)) * rows
    return raw


def test_an_interlaced_picture_is_whole_and_kept():
    interlaced = built((b"IHDR", struct.pack(">IIBBBBB", 5, 3, 8, 0, 0, 0, 1)), (b"IDAT", zlib.compress(adam7(5, 3))), (b"IEND", b""))

    assert without_metadata(interlaced) == interlaced


def test_an_unknown_ancillary_chunk_is_left_out_and_an_unknown_critical_one_refused():
    ihdr, idat, iend = chunks(picture())
    assert without_metadata(built(ihdr, (b"zzZz", PLACE), idat, iend)) == picture()
    with pytest.raises(NotPng):
        without_metadata(built(ihdr, (b"ZZZZ", PLACE), idat, iend))


def broken_crc(png: bytes, index: int) -> bytes:
    at = len(SIGNATURE)
    for _ in range(index):
        (length,) = struct.unpack(">I", png[at:at + 4])
        at += 12 + length
    (length,) = struct.unpack(">I", png[at:at + 4])
    end = at + 8 + length
    return png[:end] + bytes([png[end] ^ 1]) + png[end + 1:]


def ihdr(width=4, height=3, depth=8, colour=0, interlace=0, compression=0, filtering=0) -> bytes:
    return struct.pack(">IIBBBBB", width, height, depth, colour, compression, filtering, interlace)


def with_ihdr(data: bytes) -> bytes:
    _, idat, iend = chunks(picture())
    return built((b"IHDR", data), idat, iend)


BROKEN = {
    "not a png": b"\x89PNG\r\n\x1a\x0b" + picture()[8:],
    "only the signature": SIGNATURE,
    "cut in a chunk": picture()[:-6],
    "no end chunk": picture()[:-12],
    "a bad crc on the picture": broken_crc(picture(), 1),
    "a bad crc on a chunk left out": broken_crc(with_metadata(), 1),
    "no IHDR first": built(*chunks(picture())[1:]),
    "an IHDR of the wrong length": with_ihdr(ihdr() + b"\x00"),
    "no width": with_ihdr(ihdr(width=0)),
    "a height past 2^31": with_ihdr(ihdr(height=2**31)),
    "a depth gray does not have": with_ihdr(ihdr(depth=3)),
    "a colour type PNG has not": with_ihdr(ihdr(colour=5)),
    "an unknown compression": with_ihdr(ihdr(compression=1)),
    "an unknown filter method": with_ihdr(ihdr(filtering=1)),
    "an unknown interlace": with_ihdr(ihdr(interlace=2)),
    "a second IHDR": built(*chunks(picture())[:1], *chunks(picture())),
    "no IDAT": built(chunks(picture())[0], chunks(picture())[2]),
    "IDATs apart": built(chunks(picture())[0], (b"IDAT", chunks(picture())[1][1][:5]), (b"tEXt", b"a\x00b"),
                         (b"IDAT", chunks(picture())[1][1][5:]), chunks(picture())[2]),
    "an end chunk with data": built(*chunks(picture())[:2], (b"IEND", b"x")),
    "pixels that are not zlib": built(chunks(picture())[0], (b"IDAT", b"not zlib at all"), chunks(picture())[2]),
    "too few pixels": built(chunks(picture())[0], (b"IDAT", zlib.compress(bytes(14))), chunks(picture())[2]),
    "too many pixels": built(chunks(picture())[0], (b"IDAT", zlib.compress(bytes(16))), chunks(picture())[2]),
    "a palette picture without its palette": built((b"IHDR", ihdr(2, 1, 8, 3)), (b"IDAT", zlib.compress(b"\x00\x00\x01")), (b"IEND", b"")),
    "a palette after the pixels": built((b"IHDR", ihdr(2, 1, 8, 3)), (b"IDAT", zlib.compress(b"\x00\x00\x01")), (b"PLTE", b"\x00\x00\x00"), (b"IEND", b"")),
    "a palette of a gray picture": built(chunks(picture())[0], (b"PLTE", b"\x00\x00\x00"), *chunks(picture())[1:]),
    "a palette not of whole colours": built((b"IHDR", ihdr(2, 1, 8, 3)), (b"PLTE", b"\x00\x00"), (b"IDAT", zlib.compress(b"\x00\x00\x01")), (b"IEND", b"")),
    "a chunk length past 2^31": SIGNATURE + struct.pack(">I", 2**31) + b"IHDR" + bytes(17),
    "bytes after the pixels' zlib stream in the IDAT": built(chunks(picture())[0], (b"IDAT", chunks(picture())[1][1] + b"hidden"), chunks(picture())[2]),
    "a second palette": built((b"IHDR", ihdr(2, 1, 8, 3)), (b"PLTE", b"\x00\x00\x00\xff\xff\xff"), (b"PLTE", b"\x00\x00\x00\xff\xff\xff"),
                              (b"IDAT", zlib.compress(b"\x00\x00\x01")), (b"IEND", b"")),
    "a chunk type that is not letters": built(chunks(picture())[0], (b"t3Xt", b"a\x00b"), *chunks(picture())[1:]),
    "an IHDR after another chunk": built((b"tEXt", ihdr()), *chunks(picture())),
}


@pytest.mark.parametrize("name", list(BROKEN))
def test_a_png_that_is_not_whole_is_refused(name):
    with pytest.raises(NotPng):
        without_metadata(BROKEN[name])


def test_a_picture_past_the_raw_bound_is_refused_before_its_pixels_are_read(monkeypatch):
    monkeypatch.setattr(png_meta, "MAX_RAW_BYTES", 14)
    with pytest.raises(NotPng):
        without_metadata(picture())
    monkeypatch.setattr(png_meta, "MAX_RAW_BYTES", 15)
    assert without_metadata(picture()) == picture()


def test_a_png_of_more_chunks_than_the_bound_is_refused(monkeypatch):
    """Row 3 of the PR6c review: a 20 MiB PNG may hold a million empty chunks; past MAX_CHUNKS it is not read on."""
    png = with_metadata()
    monkeypatch.setattr(png_meta, "MAX_CHUNKS", len(chunks(png)))
    assert without_metadata(png) == picture()
    monkeypatch.setattr(png_meta, "MAX_CHUNKS", len(chunks(png)) - 1)
    with pytest.raises(NotPng):
        without_metadata(png)


def test_pixels_that_inflate_past_the_picture_are_not_inflated_on(monkeypatch):
    """A few KiB of IDAT may inflate to GiBs (a bomb): inflating goes INFLATE_STEP at a time and stops once past what
    the rows hold."""
    produced = []
    real = zlib.decompressobj

    class Counted:
        def __init__(self):
            self.stream = real()

        def decompress(self, data, max_length=0):
            out = self.stream.decompress(data, max_length)
            produced.append(len(out))
            return out

        def __getattr__(self, name):
            return getattr(self.stream, name)

    monkeypatch.setattr(png_meta.zlib, "decompressobj", Counted)
    monkeypatch.setattr(png_meta, "INFLATE_STEP", 1024)
    bomb = built(chunks(picture())[0], (b"IDAT", zlib.compress(bytes(1 << 20), 9)), chunks(picture())[2])

    with pytest.raises(NotPng):
        without_metadata(bomb)
    assert produced and max(produced) <= 1024 and sum(produced) <= 2048


def test_a_png_is_told_by_its_signature():
    assert png_meta.is_png(picture()) and not png_meta.is_png(b"\xff\xd8\xff" + bytes(10)) and not png_meta.is_png(SIGNATURE[:7])


def test_chunk_is_the_encoders_own():
    """The helper writes chunks as the Hub's encoder does, so the comparisons above compare like with like."""
    assert built(*chunks(picture())) == picture() and chunk(b"IEND", b"") == picture()[-12:]
