"""Whether two PDFs have the same pages (#17 decision 17, HARNESS "제안을 내는 때"), in the extractor child.

compare counts the pages of both and reads the size each is shown at. An editor keeps ink in the points of the page it was
written on, so ink of one PDF lies in its place on the other only where the sizes are equal; what the pages show is not
looked at.
"""

from __future__ import annotations

from collections.abc import Mapping
from pathlib import Path

from .limits import Limits
from .pdf import Pdf, open_pdf
from .protocol import Status

VERSION = "1"
SLACK_PT = 0.01
"""Two writers round one length, as 841.89 or 841.8898, and PDFium keeps a box in 32 bits."""
LIMITS = Limits(timeout_s=60.0)


def _match(one: Pdf, other: Pdf) -> bool:
    return one.page_count == other.page_count and all(
        abs(mine - its) <= SLACK_PT for size, against in zip(one.sizes(), other.sizes(), strict=True) for mine, its in zip(size, against, strict=True)
    )


def compare(path: Path, params: Mapping[str, object], limits: Limits, out: Path) -> dict:
    with open_pdf(path) as one, open_pdf(Path(params["other"])) as other:
        return {"status": Status.OK, "page_count": one.page_count, "match": _match(one, other)}
