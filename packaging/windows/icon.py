"""The icon of the setup, the shortcut and the entry under "설치된 앱", drawn from the Android app's launcher icon."""

from __future__ import annotations

import re
import struct
import xml.etree.ElementTree as ET
import zlib
from pathlib import Path

RES = Path(__file__).resolve().parents[2] / "apps" / "android" / "app" / "src" / "main" / "res"
ANDROID = "{http://schemas.android.com/apk/res/android}"
SIZES = (16, 20, 24, 32, 40, 48, 64, 128, 256)
SEEN = (18.0, 72.0)
"""Where an adaptive icon's part a launcher shows starts, and how wide it is, of its 108."""
CORNER = 0.18
SAMPLES = 4

type Point = tuple[float, float]
type Color = tuple[int, int, int]


def _color(text: str) -> Color:
    return tuple(bytes.fromhex(text.lstrip("#")[-6:]))


def background(res: Path = RES) -> Color:
    named = {color.get("name"): color.text for color in ET.parse(res / "values" / "colors.xml").getroot()}
    return _color(named["launcher_background"])


def shapes(res: Path = RES) -> list[tuple[Color, list[Point]]]:
    """Each path of the foreground: its colour and its corners, 0 to 1 over what a launcher shows."""
    found = []
    for path in ET.parse(res / "drawable" / "ic_launcher_foreground.xml").getroot():
        corners: list[Point] = []
        for command, numbers in re.findall(r"([A-Za-z])([^A-Za-z]*)", path.get(f"{ANDROID}pathData")):
            values = [float(number) for number in re.findall(r"-?[\d.]+", numbers)]
            match command:
                case "M" | "L":
                    corners += zip(values[::2], values[1::2], strict=True)
                case "H":
                    corners.append((values[0], corners[-1][1]))
                case "V":
                    corners.append((corners[-1][0], values[0]))
                case "Z":
                    pass
                case _:
                    raise ValueError(f"the launcher icon draws with {command!r}, which this does not")
        start, width = SEEN
        found.append((_color(path.get(f"{ANDROID}fillColor")), [((x - start) / width, (y - start) / width) for x, y in corners]))
    return found


def _inside(x: float, y: float, corners: list[Point]) -> bool:
    crossed = False
    for (x1, y1), (x2, y2) in zip(corners, corners[1:] + corners[:1], strict=True):
        if (y1 > y) != (y2 > y) and x < (x2 - x1) * (y - y1) / (y2 - y1) + x1:
            crossed = not crossed
    return crossed


def _in_the_square(x: float, y: float) -> bool:
    dx, dy = max(CORNER - x, x - (1 - CORNER), 0), max(CORNER - y, y - (1 - CORNER), 0)
    return dx * dx + dy * dy <= CORNER * CORNER


def draw(size: int, *, res: Path = RES) -> list[list[tuple[int, int, int, int]]]:
    """Rows of (red, green, blue, alpha)."""
    ground, drawn = background(res), shapes(res)

    def at(x: float, y: float) -> Color | None:
        if not _in_the_square(x, y):
            return None
        return next((color for color, corners in reversed(drawn) if _inside(x, y, corners)), ground)

    def pixel(column: int, row: int) -> tuple[int, int, int, int]:
        steps = [(step + 0.5) / SAMPLES for step in range(SAMPLES)]
        seen = [color for dy in steps for dx in steps if (color := at((column + dx) / size, (row + dy) / size))]
        if not seen:
            return 0, 0, 0, 0
        red, green, blue = (round(sum(part) / len(seen)) for part in zip(*seen, strict=True))
        return red, green, blue, round(255 * len(seen) / SAMPLES**2)

    return [[pixel(column, row) for column in range(size)] for row in range(size)]


def panel(width: int, height: int, *, res: Path = RES) -> list[list[tuple[int, int, int, int]]]:
    """The picture beside the last page: the icon in the middle of its own colour."""
    ground, size = (*background(res), 255), width * 3 // 4
    icon, left, top = draw(size, res=res), (width - size) // 2, (height - size) // 2
    rows = [[ground] * width for _ in range(height)]
    for row, drawn in enumerate(icon):
        rows[top + row][left:left + size] = [pixel if pixel[3] == 255 else ground for pixel in drawn]
    return rows


def png(rows: list[list[tuple[int, int, int, int]]]) -> bytes:
    def chunk(kind: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))

    raw = b"".join(b"\0" + b"".join(bytes(pixel) for pixel in row) for row in rows)
    header = struct.pack(">IIBBBBB", len(rows[0]), len(rows), 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(raw, 9)) + chunk(b"IEND", b"")


def _bitmap(rows: list[list[tuple[int, int, int, int]]]) -> bytes:
    """As an icon holds the sizes below 256: a bitmap of twice the height, bottom row first, then a mask nobody reads."""
    size = len(rows)
    header = struct.pack("<IiiHHIIiiII", 40, size, 2 * size, 1, 32, 0, 0, 0, 0, 0, 0)
    pixels = b"".join(bytes((blue, green, red, alpha)) for row in reversed(rows) for red, green, blue, alpha in row)
    return header + pixels + bytes((size + 31) // 32 * 4 * size)


def ico(*, res: Path = RES) -> bytes:
    drawn = {size: draw(size, res=res) for size in SIZES}
    images = [png(rows) if size == 256 else _bitmap(rows) for size, rows in drawn.items()]
    entries, offset = b"", 6 + 16 * len(images)
    for size, image in zip(SIZES, images, strict=True):
        entries += struct.pack("<BBBBHHII", size % 256, size % 256, 0, 0, 1, 32, len(image), offset)
        offset += len(image)
    return struct.pack("<HHH", 0, 1, len(images)) + entries + b"".join(images)
