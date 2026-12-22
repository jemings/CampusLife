"""strokes.v1 (#17 decision 13): the handwriting of one page, placed on the page as it is displayed."""

import pytest

from campuslife_contracts import contract_root, validate
from campuslife_contracts.jsonio import read_strict

SCHEMAS = contract_root() / "schemas"
STROKES = "annotation_layer/strokes"

CROP_BOX = (50, 100, 550, 700)
"""left, bottom, right, top of the page the cropped_page fixtures write on, in PDF user space."""
MARKS = [(100, 550), (300, 400), (25, 730)]
"""Where their stroke goes in PDF user space, origin bottom left. The last point is off the cropped page."""


def displayed(x, y, rotation):
    """A place in PDF user space on the page as displayed: CropBox applied, then /Rotate clockwise, origin top left."""
    left, bottom, right, top = CROP_BOX
    across, down = (x - left) / (right - left), (top - y) / (top - bottom)
    return {0: (across, down), 90: (1 - down, across), 180: (1 - across, 1 - down), 270: (down, 1 - across)}[rotation]


@pytest.mark.parametrize("rotation", [0, 90, 180, 270])
def test_a_cropped_page_holds_the_same_marks_however_it_is_turned(rotation):
    strokes = read_strict(contract_root() / "fixtures" / "valid" / STROKES / f"cropped_page_turned_{rotation}.json")
    upright = (500, 600)
    width, height = upright if rotation in (0, 180) else upright[::-1]
    assert strokes["page_box"] == {"w": width, "h": height, "rotation": rotation}
    points = [(point["x"], point["y"]) for point in strokes["strokes"][0]["points"]]
    assert points == [pytest.approx(displayed(*mark, rotation)) for mark in MARKS]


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
