"""The picture of handwriting a model reads (#17 decision 16): black strokes on white, whatever their color, and no marker's."""

import json

import pytest
from test_overlay_drawing import LEFT, RIGHT, strokes, stroke
from test_page_images import pixels

from campuslife_hub.extract import ink_picture, overlay
from campuslife_hub.extract.page_images import MAX_SIDE_PX

HIGHER = [{"x": 0.2, "y": 0.2}, {"x": 0.8, "y": 0.2}]


def picture(tmp_path, document):
    """The width, height and rows of the picture, or None when the child drew none."""
    source, out = tmp_path / "strokes.json", tmp_path / "work" / "pages"
    source.write_text(json.dumps(document), encoding="utf-8")
    result = ink_picture.render(source, {}, overlay.LIMITS, out)
    if result["pages"] == []:
        assert not out.exists() or not list(out.iterdir())
        return None
    assert result["pages"] == [1] and [each.name for each in out.iterdir()] == ["1.png"]
    return pixels((out / "1.png").read_bytes())


def at(shown, x, y):
    width, height, rows = shown
    return rows[int(y * height)][int(x * width)]


@pytest.mark.parametrize("ink", ["pen", "pencil", "an ink of a later version"])
@pytest.mark.parametrize("color", ["#000000ff", "#ffffffff", "#ffff00ff", "#ff000033"])
def test_a_stroke_is_black_whatever_its_color(tmp_path, ink, color):
    shown = picture(tmp_path, strokes(stroke({**LEFT, "opacity": 0.3}, {**RIGHT, "opacity": 0.4}, ink=ink, color=color)))
    assert at(shown, 0.5, 0.5) == 0 and at(shown, 0.5, 0.9) == 255


def test_a_markers_stroke_is_left_out_and_does_not_hide_what_is_under_it(tmp_path):
    shown = picture(tmp_path, strokes(stroke(LEFT, RIGHT), stroke(*HIGHER, ink="marker"), stroke(LEFT, RIGHT, ink="marker", width=60, color="#ffff00ff")))
    assert (at(shown, 0.5, 0.5), at(shown, 0.5, 0.2), at(shown, 0.5, 0.7)) == (0, 255, 255)


@pytest.mark.parametrize("ink", [[], [stroke(LEFT, RIGHT, ink="marker")], [stroke({"x": 3, "y": 3}, {"x": 4, "y": 3})]], ids=["none", "marker", "off the page"])
def test_strokes_with_nothing_to_read_make_no_picture(tmp_path, ink):
    assert picture(tmp_path, strokes(*ink)) is None


def test_a_large_page_is_drawn_no_larger_than_a_page_reading_draws_one(tmp_path):
    width, height, _ = picture(tmp_path, strokes(stroke(LEFT, RIGHT, width=200), w=5000, h=2500))
    assert (width, height) == (MAX_SIDE_PX, MAX_SIDE_PX // 2)
