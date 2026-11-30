"""The composition root (S10): the JobRegistry the Hub serves with.

`campuslife-hub serve` runs default_registry(): capture.ingest, the file pipeline's identify, every extractor in
extractors.ALL, the LibreOffice converter when `--libreoffice` names a soffice that answered the probe (office_tool),
and its planner, and the web snapshot fetch with its planner unless `--no-web-snapshots` turns it off. A test builds a registry with other extractors (extract.fakes) the same way.
"""

from __future__ import annotations

from collections.abc import Sequence

from .extract import extractors
from .extract.extractors import Extractor
from .extract.framework import Files
from .extract.limits import IDENTIFY_LIMITS, Limits
from . import office_tool
from .job_runner import JobRegistry
from .office_tool import NOT_SET, Probed
from .web_snapshots import WebSnapshots


def build_registry(
    extractor_list: Sequence[Extractor] = extractors.ALL, identify_limits: Limits = IDENTIFY_LIMITS, *, web_snapshots: bool = True,
) -> JobRegistry:
    """Each extractor runs under its descriptor's limits, identify under identify_limits."""
    registry = JobRegistry()
    files = Files(extractor_list, identify_limits)
    files.register(registry)
    if web_snapshots:
        WebSnapshots(files).register(registry)
    return registry


def default_registry(*, web_snapshots: bool = True, office: Probed = NOT_SET) -> JobRegistry:
    """With the LibreOffice converter when the probe found soffice (office.tool), and the line saying which."""
    found = office.tool
    converters = () if found is None else (extractors.libreoffice(found.tool, found.version),)
    registry = build_registry((*extractors.ALL, *converters), web_snapshots=web_snapshots)
    registry.tool(office_tool.NAME, office.status())
    return registry
