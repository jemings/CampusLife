"""#8 PR6b decision 6: a PDF page drawn as a grayscale PNG in the extractor child, the image a model reads a scanned
page from. The child's entry is called in this process here; test_page_ocr runs it in the child."""

import struct
import zlib

import pytest
from pdf_files import IMAGE, Page, pdf_bytes

from campuslife_hub.extract import page_images, png
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.protocol import Refused, Status


def chunks(data: bytes) -> list[tuple[bytes, bytes]]:
    """A PNG's chunks as (type, data), each CRC checked."""
    assert data[:8] == b"\x89PNG\r\n\x1a\n"
    found, at = [], 8
    while at < len(data):
        (length,) = struct.unpack(">I", data[at:at + 4])
        kind, body = data[at + 4:at + 8], data[at + 8:at + 8 + length]
        (crc,) = struct.unpack(">I", data[at + 8 + length:at + 12 + length])
        assert crc == zlib.crc32(kind + body)
        found.append((kind, body))
        at += 12 + length
    return found


def pixels(data: bytes) -> tuple[int, int, list[bytes]]:
    """A grayscale PNG's width, height and rows, each row's filter byte 0 (none)."""
    found = chunks(data)
    assert [kind for kind, _ in found] == [b"IHDR", b"IDAT", b"IEND"]
    width, height, depth, color, compression, filtering, interlace = struct.unpack(">IIBBBBB", found[0][1])
    assert (depth, color, compression, filtering, interlace) == (8, 0, 0, 0, 0)
    raw = zlib.decompress(found[1][1])
    rows = [raw[index * (width + 1):(index + 1) * (width + 1)] for index in range(height)]
    assert len(raw) == height * (width + 1) and all(row[0] == 0 for row in rows)
    return width, height, [row[1:] for row in rows]


def test_a_grayscale_png_holds_each_row_once_without_the_bitmaps_padding():
    stride_padded = bytes([0, 64, 128, 9, 9]) + bytes([255, 1, 2, 9, 9])
    made = png.grayscale(3, 2, stride_padded, stride=5)

    assert pixels(made) == (3, 2, [bytes([0, 64, 128]), bytes([255, 1, 2])])


@pytest.mark.parametrize(("width", "height", "stride", "size"), [(0, 1, 1, 1), (2, 2, 1, 4), (2, 2, 2, 3)])
def test_a_bitmap_that_does_not_hold_its_rows_is_refused(width, height, stride, size):
    with pytest.raises(ValueError):
        png.grayscale(width, height, bytes(size), stride=stride)


def test_the_pages_asked_for_are_drawn_each_as_a_png_no_larger_than_the_side_bound(tmp_path):
    path = tmp_path / "scan.pdf"
    path.write_bytes(pdf_bytes([Page(text="글"), IMAGE, IMAGE]))
    out = tmp_path / "pages"

    result = page_images.render(path, {"pages": [3, 2]}, Limits(), out)

    assert result == {"status": Status.OK, "pages": [3, 2]}
    assert sorted(each.name for each in out.iterdir()) == ["2.png", "3.png"]
    width, height, rows = pixels((out / "2.png").read_bytes())
    assert max(width, height) <= page_images.MAX_SIDE_PX and min(width, height) > 0
    assert any(value < 255 for row in rows for value in row), "the page's image is drawn"


def test_a_tall_page_is_drawn_down_to_the_side_bound(tmp_path, monkeypatch):
    monkeypatch.setattr(page_images, "MAX_SIDE_PX", 100)
    path = tmp_path / "scan.pdf"
    path.write_bytes(pdf_bytes([IMAGE]))

    page_images.render(path, {"pages": [1]}, Limits(), tmp_path / "pages")
    width, height, _ = pixels((tmp_path / "pages" / "1.png").read_bytes())

    assert max(width, height) == 100


@pytest.mark.parametrize(("data", "pages"), [(b"%PDF-1.4\n" + b"\x00" * 64, [1]), (pdf_bytes([IMAGE]), [2]), (pdf_bytes([IMAGE]), [0])])
def test_a_pdf_or_a_page_that_cannot_be_drawn_is_corrupt(tmp_path, data, pages):
    path = tmp_path / "scan.pdf"
    path.write_bytes(data)

    with pytest.raises(Refused) as refused:
        page_images.render(path, {"pages": pages}, Limits(), tmp_path / "pages")

    assert refused.value.status is Status.CORRUPT
