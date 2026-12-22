"""The overlay a layer's strokes are drawn as (#17 decision 3), judged by what PDFium shows of it, and a page with it on top."""

import io
import json
import re
import zlib

import pypdfium2
import pytest
from campuslife_contracts import contract_root
from test_page_images import chunks

from campuslife_hub.extract import overlay, page_view
from campuslife_hub.extract.limits import Limits
from campuslife_hub.extract.protocol import Refused, Status

FIXTURES = contract_root() / "fixtures" / "valid" / "annotation_layer" / "strokes"
WHITE, RED = (255, 255, 255), (255, 0, 0)
W, H = 200, 100
LEFT, RIGHT = {"x": 0.2, "y": 0.5}, {"x": 0.8, "y": 0.5}


def stroke(*points, color="#ff0000ff", width=10, ink="pen", **more):
    return {"ink": ink, "color": color, "width": width, "points": list(points), **more}


def strokes(*drawn, w=W, h=H, **more):
    return {"v": 1, "page_box": {"w": w, "h": h, "rotation": 0}, "strokes": list(drawn), **more}


def drawn(tmp_path, document, limits=overlay.LIMITS):
    source, out = tmp_path / "strokes.json", tmp_path / "overlay.pdf"
    source.write_text(json.dumps(document), encoding="utf-8")
    overlay.render(source, {}, limits, out, ())
    return out.read_bytes()


class Shown:
    """The one page of a PDF, a pixel a point, with y down as in strokes."""

    def __init__(self, pdf, ground=(255, 255, 255, 255)):
        document = pypdfium2.PdfDocument(pdf)
        assert len(document) == 1
        self.size = document[0].get_size()
        self.bitmap = document[0].render(scale=1, fill_color=ground, rev_byteorder=True)

    def at(self, x, y):
        start = int(y) * self.bitmap.stride + int(x) * self.bitmap.n_channels
        return tuple(self.bitmap.buffer[start:start + self.bitmap.n_channels])


def near(color, wanted, off=6):
    return all(abs(one - other) <= off for one, other in zip(color, wanted, strict=True))


def test_a_stroke_is_a_straight_line_with_round_ends_on_a_page_the_size_of_its_page_box(tmp_path):
    shown = Shown(drawn(tmp_path, strokes(stroke(LEFT, RIGHT))))
    assert shown.size == (W, H)
    assert [shown.at(100, y) for y in (43, 46, 53, 56)] == [WHITE, RED, RED, WHITE]
    assert shown.at(37, 50) == RED and shown.at(33, 50) == WHITE and shown.at(36, 46) != RED


def test_nothing_is_drawn_where_there_is_no_ink(tmp_path):
    shown = Shown(drawn(tmp_path, strokes(stroke(LEFT, RIGHT))), ground=(0, 0, 0, 0))
    assert shown.at(5, 5) == (0, 0, 0, 0) and shown.at(100, 50) == (*RED, 255)


@pytest.mark.parametrize("point", [LEFT, {**LEFT, "width": 10, "opacity": 1}])
@pytest.mark.parametrize("times", [1, 3])
def test_one_point_is_a_dot_however_often_it_is_written(tmp_path, point, times):
    shown = Shown(drawn(tmp_path, strokes(stroke(*[point] * times))))
    assert shown.at(40, 50) == shown.at(40, 46) == shown.at(36, 50) == RED
    assert shown.at(40, 43) == shown.at(33, 50) == WHITE and shown.at(36, 46) != RED


def test_width_goes_evenly_from_a_point_to_the_next(tmp_path):
    """4 wide at x 40, 20 at 160: 12 half way."""
    shown = Shown(drawn(tmp_path, strokes(stroke({**LEFT, "width": 4}, {**RIGHT, "width": 20}))))
    assert [shown.at(100, y) for y in (42, 45, 54, 57)] == [WHITE, RED, RED, WHITE]
    assert shown.at(40, 46) == WHITE and shown.at(160, 41) == RED and shown.at(168, 50) == RED


def test_a_point_without_a_width_takes_the_strokes(tmp_path):
    shown = Shown(drawn(tmp_path, strokes(stroke({**LEFT, "width": 2}, RIGHT, width=20))))
    assert shown.at(160, 41) == RED and shown.at(40, 45) == WHITE


def test_opacity_goes_evenly_from_a_point_to_the_next_and_multiplies_the_colors_alpha(tmp_path):
    shown = Shown(drawn(tmp_path, strokes(stroke({**LEFT, "opacity": 0}, RIGHT, color="#ff000080"))))
    left_of_red = [255 - shown.at(x, 50)[1] for x in (45, 70, 100, 130, 155)]
    assert all(abs(ink - 128 * (x - 40) / 120) <= 6 for ink, x in zip(left_of_red, (45, 70, 100, 130, 155), strict=True))


@pytest.mark.parametrize("points", [
    [LEFT, RIGHT, LEFT],
    [{**LEFT, "width": 10}, {**RIGHT, "width": 10.01}, {**LEFT, "width": 10}],
    [{**LEFT, "opacity": 0.999}, RIGHT, {**LEFT, "opacity": 0.999}],
], ids=["one width", "widths", "opacities"])
def test_a_stroke_over_itself_lays_its_ink_once(tmp_path, points):
    shown = Shown(drawn(tmp_path, strokes(stroke(*points, color="#ff000080"))))
    assert near(shown.at(100, 50), (255, 127, 127), 2)


def test_an_opacity_all_points_share_multiplies_the_alpha_too(tmp_path):
    half = [{**LEFT, "opacity": 0.5}, {**RIGHT, "opacity": 0.5}]
    assert near(Shown(drawn(tmp_path, strokes(stroke(*half, color="#ff000080")))).at(100, 50), (255, 191, 191), 2)
    unseen = [{**LEFT, "opacity": 0}, {**RIGHT, "opacity": 0}]
    assert Shown(drawn(tmp_path, strokes(stroke(*unseen)))).at(100, 50) == WHITE


@pytest.mark.parametrize("more", [{}, {"width": 20.01}, {"opacity": 0.99}], ids=["line", "pieces", "masked"])
def test_a_stroke_turns_round_a_corner(tmp_path, more):
    """In from the left, turning at (100, 30) straight down: the outside of the corner is a quarter of a circle of 10."""
    shown = Shown(drawn(tmp_path, strokes(stroke({"x": 0.2, "y": 0.3, **more}, {"x": 0.5, "y": 0.3}, {"x": 0.5, "y": 0.9}, width=20))))
    assert near(shown.at(105, 25), RED) and near(shown.at(100, 22), RED) and near(shown.at(107, 30), RED)
    assert shown.at(108, 21) == WHITE


def test_the_sides_between_two_widths_touch_both_dots(tmp_path):
    """40 wide at (60, 50) and 0.2 at (100, 50): the sides leave the wide dot at 60 degrees, at (70, 32.7), not from its top."""
    shown = Shown(drawn(tmp_path, strokes(stroke({"x": 0.3, "y": 0.5, "width": 40}, {"x": 0.5, "y": 0.5, "width": 0.2}))))
    assert near(shown.at(80, 39), RED) and shown.at(80, 36) == WHITE and near(shown.at(75, 36), RED)


def test_a_stroke_from_a_thin_point_off_the_page_shows_all_of_the_wide_end(tmp_path):
    """The thin start is off the page by more than its own width and the wide end by less: only the wide reaches back."""
    shown = Shown(drawn(tmp_path, strokes(stroke({"x": -0.5, "y": -0.3, "width": 1}, {"x": 0.5, "y": -0.3, "width": 100}))))
    assert near(shown.at(100, 10), RED) and near(shown.at(60, 1), RED)


def test_the_file_says_where_its_objects_are_and_how_long_its_streams_are(tmp_path):
    """PDFium mends a file that does not; another viewer may not."""
    pdf = drawn(tmp_path, strokes(stroke(LEFT, RIGHT), stroke({**LEFT, "opacity": 0.5}, RIGHT)))
    at = int(re.search(rb"startxref\n(\d+)\n%%EOF\n$", pdf)[1])
    table = re.match(rb"xref\n0 (\d+)\n0000000000 65535 f \n((?:\d{10} 00000 n \n)*)trailer\n<</Size (\d+)/", pdf[at:])
    offsets = [int(entry[:10]) for entry in table[2].splitlines()]
    assert int(table[1]) == int(table[3]) == len(offsets) + 1
    assert all(pdf[offset:].startswith(b"%d 0 obj\n" % number) for number, offset in enumerate(offsets, 1))
    lengths = {int(number): int(size) for number, size in re.findall(rb"\n(\d+) 0 obj\n(\d+)\nendobj", pdf)}
    streams = list(re.finditer(rb"/Length (\d+) 0 R>>\nstream\n", pdf))
    assert len(streams) == 2 and all(pdf[each.end() + lengths[int(each[1])]:].startswith(b"\nendstream") for each in streams)


def test_no_line_of_no_length_is_asked_of_a_viewer(tmp_path):
    pdf = drawn(tmp_path, strokes(stroke(LEFT), stroke(LEFT, LEFT), stroke({**LEFT, "width": 3}, RIGHT)))
    content = b"".join(zlib.decompress(stream) for stream in re.findall(rb">>\nstream\n(.*?)\nendstream", pdf, re.DOTALL)).decode()
    lines = re.findall(r"(\S+ \S+) m\s+(\S+ \S+) l\s", content)
    assert len(lines) >= 4 and all(start != end for start, end in lines)


def test_a_later_stroke_lies_over_an_earlier_and_a_marker_lets_it_through(tmp_path):
    down = [{"x": 0.5, "y": 0.1}, {"x": 0.5, "y": 0.9}]
    shown = Shown(drawn(tmp_path, strokes(stroke(LEFT, RIGHT), stroke(*down, color="#0000ffff"), stroke(LEFT, RIGHT, color="#00ff0080", ink="marker"))))
    assert near(shown.at(100, 50), (0, 128, 127), 2) and near(shown.at(60, 50), (127, 128, 0), 2) and shown.at(100, 20) == (0, 0, 255)


@pytest.mark.parametrize("after", [{}, {"width": 12}, {"opacity": 0.99}], ids=["line", "pieces", "masked"])
def test_a_stroke_drawn_through_a_mask_leaves_the_ones_after_it_whole(tmp_path, after):
    shaded = stroke({"x": 0.1, "y": 0.2, "opacity": 0.5}, {"x": 0.3, "y": 0.2})
    shown = Shown(drawn(tmp_path, strokes(shaded, stroke({**LEFT, **after}, RIGHT))))
    assert near(shown.at(100, 50), RED) and near(shown.at(150, 50), RED)


def test_an_ink_this_hub_does_not_know_is_drawn_as_a_pen(tmp_path):
    assert drawn(tmp_path, strokes(stroke(LEFT, RIGHT, ink="hologram"))) == drawn(tmp_path, strokes(stroke(LEFT, RIGHT)))


def test_a_newer_version_and_members_it_adds_are_drawn_by_what_is_known(tmp_path):
    newer = strokes(stroke({**LEFT, "tilt": 3}, {**RIGHT, "place": {"x": 1, "y": 2}}, texture="rough", x=1, y=2), notes=[{"text": "글"}])
    assert drawn(tmp_path, {**newer, "v": 2}) == drawn(tmp_path, strokes(stroke(LEFT, RIGHT)))


def test_a_file_without_strokes_is_an_empty_page(tmp_path):
    shown = Shown(drawn(tmp_path, strokes()))
    assert shown.size == (W, H) and not set(bytes(shown.bitmap.buffer)) - {255}


@pytest.mark.parametrize("more", [{}, {"width": 4.01}, {"opacity": 0.99}], ids=["line", "pieces", "masked"])
def test_ink_off_the_page_is_cut_and_what_is_left_stays_in_its_place(tmp_path, more):
    """From 100 pages to the left to 100 to the right, falling half a page a page: y = 0.4 + x / 2."""
    far = strokes(stroke({"x": -100, "y": -49.6, **more}, {"x": 100, "y": 50.4}, width=4), w=1000, h=1000)
    shown = Shown(drawn(tmp_path, far))
    assert all(near(shown.at(x, 400 + x / 2), RED) for x in (2, 100, 500, 990))
    assert all(shown.at(x, 400 + x / 2 + away) == WHITE for x in (2, 100, 500, 990) for away in (-6, 6))


@pytest.mark.parametrize("more", [{}, {"width": 400}, {"opacity": 0.5}], ids=["line", "pieces", "masked"])
def test_a_wide_stroke_whose_middle_is_off_the_page_still_shows_its_edge(tmp_path, more):
    above = [{"x": -1, "y": -1, **more}, {"x": 2, "y": -1}]
    shown = Shown(drawn(tmp_path, strokes(stroke(*above, width=240))))
    assert shown.at(100, 15) != WHITE and shown.at(100, 25 if "width" not in more else 99) == WHITE


@pytest.mark.parametrize("name", [path.stem for path in sorted(FIXTURES.glob("*.json"))])
def test_the_same_strokes_give_the_same_bytes(tmp_path, name):
    document = json.loads((FIXTURES / f"{name}.json").read_text(encoding="utf-8"))
    pdf = drawn(tmp_path, document)
    assert pdf == drawn(tmp_path, document)
    box = document["page_box"]
    assert pypdfium2.PdfDocument(pdf)[0].get_size() == pytest.approx((box["w"], box["h"]), rel=1e-4)


def test_an_overlay_past_its_bound_and_a_page_too_small_to_draw_on_are_refused(tmp_path):
    many = strokes(*[stroke({"x": at / 997, "y": 0.5}, RIGHT) for at in range(900)])
    with pytest.raises(Refused) as past:
        drawn(tmp_path, many, Limits(rendition_max_bytes=2000))
    with pytest.raises(Refused) as small:
        drawn(tmp_path, strokes(w=1e-9))
    assert (past.value.status, small.value.status) == (Status.UNSAFE_INPUT, Status.UNSUPPORTED)


def paper(media, crop, rotate, mark):
    """A PDF page with a blue square of 12 points around mark, in its user space."""
    content = f"0 0 1 rg {mark[0] - 6} {mark[1] - 6} 12 12 re f".encode()
    boxes = f"/MediaBox[{' '.join(map(str, media))}]" + (f"/CropBox[{' '.join(map(str, crop))}]" if crop else "")
    objects = [
        b"<</Type/Catalog/Pages 2 0 R>>", b"<</Type/Pages/Kids[3 0 R]/Count 1>>",
        f"<</Type/Page/Parent 2 0 R{boxes}/Rotate {rotate}/Resources<<>>/Contents 4 0 R>>".encode(),
        b"<</Length %d>>\nstream\n%s\nendstream" % (len(content), content),
    ]
    out, offsets = io.BytesIO(b""), []
    out.write(b"%PDF-1.7\n")
    for number, body in enumerate(objects, 1):
        offsets.append(out.tell())
        out.write(b"%d 0 obj\n%s\nendobj\n" % (number, body))
    at = out.tell()
    out.write(b"xref\n0 5\n0000000000 65535 f \n" + b"".join(b"%010d 00000 n \n" % each for each in offsets))
    out.write(b"trailer\n<</Size 5/Root 1 0 R>>\nstartxref\n%d\n%%%%EOF\n" % at)
    return out.getvalue()


PAPER, CROPPED = (0, 0, 600, 800), (50, 100, 550, 700)
PAGES = {
    "cropped_page_turned_0": (PAPER, CROPPED, 0), "cropped_page_turned_90": (PAPER, CROPPED, 90),
    "cropped_page_turned_180": (PAPER, CROPPED, 180), "cropped_page_turned_270": (PAPER, CROPPED, 270),
    "page_turned_by_minus_90": (PAPER, CROPPED, -90), "page_whose_crop_box_passes_its_media_box": (PAPER, (-50, -50, 650, 850), 0),
    "page_without_a_crop_box": ((10, 20, 610, 820), None, 0),
}
FIRST_MARK = {"page_whose_crop_box_passes_its_media_box": (150, 600), "page_without_a_crop_box": (160, 620)}
"""Where the first point of each fixture lies in user space (packages/api-contracts/tests/test_strokes.py); (100, 550) else."""


@pytest.mark.parametrize("name", PAGES)
def test_ink_lies_on_the_page_where_it_was_written_whatever_its_boxes_and_rotation(tmp_path, name):
    """A dot at the fixture's first point covers the middle of a square the PDF has at that place, and nothing beside it."""
    fixture = json.loads((FIXTURES / f"{name}.json").read_text(encoding="utf-8"))
    point = fixture["strokes"][0]["points"][0]
    pdf, over = tmp_path / "paper.pdf", tmp_path / "over.pdf"
    pdf.write_bytes(paper(*PAGES[name], FIRST_MARK.get(name, (100, 550))))
    over.write_bytes(drawn(tmp_path, {**fixture, "strokes": [stroke({"x": point["x"], "y": point["y"]}, width=6)]}))

    result = page_view.render(pdf, {"page": 1, "overlays": [str(over)]}, page_view.LIMITS, tmp_path / "out")
    width, height, at = picture((tmp_path / "out" / page_view.IMAGE).read_bytes())

    assert result == {"status": Status.OK, "page_count": 1}
    scale = width / fixture["page_box"]["w"]
    assert height == pytest.approx(fixture["page_box"]["h"] * scale, abs=1.5)
    x, y = point["x"] * width, point["y"] * height
    assert at(x, y) == RED
    for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1)):
        assert [at(x + dx * away * scale, y + dy * away * scale) for away in (2, 4.5, 8)] == [RED, (0, 0, 255), WHITE]


def picture(data):
    """An RGB PNG's width, height and the color at a place."""
    found = dict(chunks(data))
    width, height = int.from_bytes(found[b"IHDR"][:4]), int.from_bytes(found[b"IHDR"][4:8])
    assert found[b"IHDR"][8:] == bytes([8, 2, 0, 0, 0])
    raw = zlib.decompress(found[b"IDAT"])
    assert len(raw) == height * (1 + 3 * width)

    def at(x, y):
        start = int(y) * (1 + 3 * width) + 1 + 3 * int(x)
        return tuple(raw[start:start + 3])

    return width, height, at


def test_overlays_are_drawn_in_order_and_a_page_past_the_last_is_refused(tmp_path):
    (tmp_path / "paper.pdf").write_bytes(paper((0, 0, W, H), None, 0, (10, 10)))
    paths = []
    for color in ("#ff0000ff", "#0000ffff"):
        paths.append(str(tmp_path / f"{color[1:]}.pdf"))
        (tmp_path / f"{color[1:]}.pdf").write_bytes(drawn(tmp_path, strokes(stroke(LEFT, RIGHT, color=color))))
    page_view.render(tmp_path / "paper.pdf", {"page": 1, "overlays": paths}, page_view.LIMITS, tmp_path / "out")
    width, height, at = picture((tmp_path / "out" / page_view.IMAGE).read_bytes())
    assert at(width / 2, height / 2) == (0, 0, 255)
    with pytest.raises(Refused) as past:
        page_view.render(tmp_path / "paper.pdf", {"page": 2, "overlays": []}, page_view.LIMITS, tmp_path / "out")
    assert past.value.status is Status.CORRUPT and "has 1 pages" in past.value.reason
