"""strokes.v1 (#17 decision 13): the handwriting of one page, placed on the page as it is displayed."""

import pytest

from campuslife_contracts import contract_root, validate
from campuslife_contracts.jsonio import read_strict

SCHEMAS = contract_root() / "schemas"
STROKES = "annotation_layer/strokes"

PAPER, CROPPED = (0, 0, 600, 800), (50, 100, 550, 700)
MARKS = [(100, 550), (300, 400), (25, 730)]
PAGES = {
    "cropped_page_turned_0": (PAPER, CROPPED, 0, MARKS),
    "cropped_page_turned_90": (PAPER, CROPPED, 90, MARKS),
    "cropped_page_turned_180": (PAPER, CROPPED, 180, MARKS),
    "cropped_page_turned_270": (PAPER, CROPPED, 270, MARKS),
    "page_turned_by_minus_90": (PAPER, CROPPED, -90, MARKS),
    "page_whose_crop_box_passes_its_media_box": (PAPER, (-50, -50, 650, 850), 0, [(150, 600), (300, 400), (630, 400)]),
    "page_without_a_crop_box": ((10, 20, 610, 820), None, 0, [(160, 620), (310, 420), (-20, 20)]),
}
"""fixture: MediaBox and CropBox as [left, bottom, right, top], /Rotate, and where its stroke goes, in PDF user space. The
last mark of each is off the page as displayed."""


def shown_box(media, crop):
    if crop is None:
        return media
    return (max(media[0], crop[0]), max(media[1], crop[1]), min(media[2], crop[2]), min(media[3], crop[3]))


def displayed(mark, box, rotation):
    """A place in PDF user space on the page as displayed: cut to box, then turned clockwise, origin top left."""
    left, bottom, right, top = box
    across, down = (mark[0] - left) / (right - left), (top - mark[1]) / (top - bottom)
    return {0: (across, down), 90: (1 - down, across), 180: (1 - across, 1 - down), 270: (down, 1 - across)}[rotation]


@pytest.mark.parametrize(("name", "page"), PAGES.items())
def test_a_page_holds_its_marks_where_it_displays_them(name, page):
    media, crop, rotate, marks = page
    box, rotation = shown_box(media, crop), rotate % 360
    upright = (box[2] - box[0], box[3] - box[1])
    width, height = upright if rotation in (0, 180) else upright[::-1]

    strokes = read_strict(contract_root() / "fixtures" / "valid" / STROKES / f"{name}.json")

    assert strokes["page_box"] == {"w": width, "h": height, "rotation": rotation}
    points = [(point["x"], point["y"]) for point in strokes["strokes"][0]["points"]]
    assert points == [pytest.approx(displayed(mark, box, rotation)) for mark in marks]
    assert not all(0 <= place <= 1 for place in points[-1])


def test_the_known_inks_are_the_ones_listed_here():
    """Decision 13: a renderer draws any other ink as pen."""
    ink = read_strict(SCHEMAS / f"{STROKES}.json")["$defs"]["stroke"]["properties"]["ink"]
    assert ink["examples"] == ["pen", "pencil", "marker"]


@pytest.mark.parametrize("rotation", range(-90, 451, 45))
def test_a_page_is_turned_by_quarters(rotation):
    drawn = {"v": 1, "page_box": {"w": 595.2, "h": 841.8, "rotation": rotation}, "strokes": []}
    assert (validate(STROKES, drawn) == []) is (rotation in (0, 90, 180, 270))


def test_the_page_box_is_in_the_strokes_alone():
    """Decision 13: the overlay is drawn from the strokes alone, so what it needs has one owner."""
    row = read_strict(SCHEMAS / "annotation_layer/annotation_layer.json")
    assert "page_box" not in row["properties"]
