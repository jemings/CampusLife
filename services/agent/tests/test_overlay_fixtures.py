"""The overlays Android's overlay-check draws are what the Hub draws of their strokes today (#17).

A renderer that writes other bytes for these strokes turns this red; what they do not have, such as ink past the page's
edge, is for test_overlay_drawing.py. `uv run python tests/test_overlay_fixtures.py` draws them anew, and the pull
request that has them runs overlay-check on real Android.
"""

from pathlib import Path

import pytest

from campuslife_hub.extract import overlay

FIXTURES = Path(__file__).resolve().parents[3] / "apps" / "android" / "overlay-check" / "fixtures"
STROKES = ".strokes.json"
NAMES = sorted(path.name.removesuffix(STROKES) for path in FIXTURES.glob("*" + STROKES))
PAGES = {"page", "turned-page"}


def drawn(name, out):
    overlay.render(FIXTURES / (name + STROKES), {}, overlay.LIMITS, out, ())
    return out.read_bytes()


def test_every_overlay_has_its_strokes():
    assert {path.stem for path in FIXTURES.glob("*.pdf")} - PAGES == set(NAMES)


@pytest.mark.parametrize("name", NAMES)
def test_an_overlay_is_what_the_hub_draws_of_its_strokes(name, tmp_path):
    assert drawn(name, tmp_path / "overlay.pdf") == (FIXTURES / f"{name}.pdf").read_bytes()


if __name__ == "__main__":
    for each in NAMES:
        drawn(each, FIXTURES / f"{each}.pdf")
