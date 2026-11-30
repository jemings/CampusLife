"""The LibreOffice the Hub converts with (#59 decision 2): `serve --libreoffice PATH` names soffice, and nothing else
does; the Hub looks for no installation of its own (D23 left runtime discovery out).

At start the Hub asks soffice its version (probe), once, isolated as a conversion is and in a profile of the probe's
own that goes after it. A soffice that answers is the tool of the LibreOffice converter, whose pipeline version holds
the version it said (decision 10); one that cannot be started, fails, prints no version or does not answer in time is
not used, and the converter is not registered. Then, the same way, it asks unopkg in soffice's folder which extensions
every user of that LibreOffice has (decision 7): with H2Orestart among them, registered, the HWP converter renders HWP
and HWPX through it, and its pipeline version holds H2Orestart's version too; without it HWP and HWPX get no
rendition. H2Orestart is Java: whether a JRE is there the probe does not ask, and a conversion without one fails.
Either way the registry records a line for each (JobRegistry.tool) that /api/status, `campuslife-hub status` and the
local UI show. A setting changed, or a LibreOffice or H2Orestart installed or upgraded, takes effect when the Hub
starts again; the files it already holds then get the renditions they lack (catch_up), and an upgrade renders again
the ones they have only on a reprocess (D26). A soffice that goes away while the Hub serves blocks each render job
(needs_conversion) until it is back.
"""

from __future__ import annotations

import tempfile
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from . import isolate
from .extract import extractors, office
from .job_runner import ToolStatus

NAME = "libreoffice"
HWP_NAME = "h2orestart"
PROBE_TIMEOUT_S = 60.0
"""Not measured (측정하지 않음): a first start in an empty profile builds the profile; CI and #60 say how long it takes."""
PROBE_STDOUT_MAX_BYTES = 64 << 10
STDERR_CHARS = 200


@dataclass(frozen=True)
class OfficeTool:
    """A soffice that said its version: the argv prefix that starts it, that version, and the version of the H2Orestart
    every user of it has, or None."""

    tool: tuple[str, ...]
    version: str
    h2orestart: str | None = None


NO_HWP = "so HWP and HWPX files get no PDF rendition"


@dataclass(frozen=True)
class Probed:
    """What the probe found: the tool to convert with, or None, and the lines status shows of it and of H2Orestart."""

    tool: OfficeTool | None
    said: str
    hwp_said: str = f"H2Orestart is not looked for without a LibreOffice the Hub uses, {NO_HWP}"

    @property
    def ready(self) -> bool:
        return self.tool is not None

    @property
    def hwp_ready(self) -> bool:
        return self.tool is not None and self.tool.h2orestart is not None

    def status(self) -> ToolStatus:
        return ToolStatus(self.ready, self.said)

    def hwp_status(self) -> ToolStatus:
        return ToolStatus(self.hwp_ready, self.hwp_said)


NOT_SET = Probed(None, "LibreOffice: not set, so Office files get no PDF rendition; serve --libreoffice PATH names soffice")


def unopkg_beside(soffice: Path) -> Path:
    """The unopkg of the LibreOffice soffice is of: in its folder, of its kind (soffice.exe, unopkg.exe)."""
    return soffice.with_name("unopkg" + soffice.suffix)


def _named(tool: tuple[str, ...]) -> str:
    return " ".join(tool)


def _not_used(tool: tuple[str, ...], why: str) -> Probed:
    return Probed(None, f"LibreOffice at {_named(tool)} is not used, so Office files get no PDF rendition: {why}")


def _no_hwp(unopkg: tuple[str, ...], why: str) -> str:
    return f"H2Orestart: {why} (unopkg at {_named(unopkg)}), {NO_HWP}"


class CannotStart(Exception):
    """The tool is not there, not executable or not a program."""


async def _ask(command: Callable[[Path], list[str]]) -> isolate.RunResult:
    """Run the command a work directory gives, isolated as a conversion is, in that directory, which goes after it."""
    with tempfile.TemporaryDirectory(prefix="campuslife-soffice-", ignore_cleanup_errors=True) as scratch:
        work = Path(scratch).absolute()
        try:
            return await isolate.run(
                command(work), stdin=None, timeout_s=PROBE_TIMEOUT_S,
                mem_bytes=office.LIMITS.mem_bytes, stdout_max_bytes=PROBE_STDOUT_MAX_BYTES, cwd=work, env=office.tool_env(work),
            )
        except OSError as error:
            raise CannotStart(str(error)) from error


def _failed(asked: str, ran: isolate.RunResult) -> str | None:
    """Why the run of what was asked gave no answer to read; None when it did."""
    if ran.timed_out:
        return f"{asked} did not answer within {PROBE_TIMEOUT_S}s"
    if ran.exit_code != 0:
        stderr = ran.stderr_tail.decode("utf-8", "replace").strip()[-STDERR_CHARS:]
        return f"{asked} exited {ran.exit_code}: {stderr}"
    return None


async def probe_installed(soffice: Path | None) -> Probed:
    """The probe of the soffice `serve --libreoffice` names, with the unopkg beside it; NOT_SET for none."""
    return NOT_SET if soffice is None else await probe((str(soffice),), (str(unopkg_beside(soffice)),))


async def probe(tool: tuple[str, ...] | None, unopkg: tuple[str, ...]) -> Probed:
    """Ask the soffice tool starts its version, and then unopkg for H2Orestart; NOT_SET for no tool. The converters
    are optional, so whatever goes wrong here leaves the Hub without them, saying why, and never stops it starting."""
    if tool is None:
        return NOT_SET
    try:
        ran = await _ask(lambda work: office.version_command(tool, work / "profile"))
    except CannotStart as error:
        return _not_used(tool, f"it cannot be started: {error}")
    except Exception as error:
        return _not_used(tool, f"--version could not be run: {type(error).__name__}: {error}")
    failed = _failed("--version", ran)
    if failed is not None:
        return _not_used(tool, failed)
    version = office.version_of(ran.stdout)
    if version is None:
        return _not_used(tool, "--version printed no LibreOffice version")
    try:
        extractors.libreoffice(tool, version)
    except ValueError as error:
        return _not_used(tool, f"--version printed a version this Hub cannot use: {error}")
    said = f"LibreOffice {version} at {_named(tool)}: renders DOCX, PPTX, XLSX, DOC, PPT and XLS as PDF"
    h2orestart, hwp_said = await _h2orestart(tool, version, unopkg)
    return Probed(OfficeTool(tool, version, h2orestart), said, hwp_said)


async def _h2orestart(tool: tuple[str, ...], version: str, unopkg: tuple[str, ...]) -> tuple[str | None, str]:
    """The version of the H2Orestart unopkg lists as every user's, registered, and the line status shows of it."""
    asked = "unopkg list --shared"
    try:
        ran = await _ask(lambda work: office.extensions_command(unopkg, work / "profile"))
    except CannotStart as error:
        return None, _no_hwp(unopkg, f"it cannot be started: {error}")
    except Exception as error:
        return None, _no_hwp(unopkg, f"{asked} could not be run: {type(error).__name__}: {error}")
    failed = _failed(asked, ran)
    if failed is not None:
        return None, _no_hwp(unopkg, failed)
    fields = office.listed(ran.stdout, office.H2ORESTART)
    if fields is None:
        return None, _no_hwp(unopkg, f"{asked} does not list {office.H2ORESTART}")
    registered = fields.get("is registered")
    if registered != "yes":
        return None, _no_hwp(unopkg, f"{asked} lists it with is registered: {registered}")
    found = fields.get("Version")
    if not found:
        return None, _no_hwp(unopkg, f"{asked} printed no version of H2Orestart")
    try:
        extractors.libreoffice_hwp(tool, version, found)
    except ValueError as error:
        return None, _no_hwp(unopkg, f"{asked} printed a version of H2Orestart this Hub cannot use: {error}")
    return found, f"H2Orestart {found} in LibreOffice {version}: renders HWP and HWPX as PDF, given a Java runtime"
