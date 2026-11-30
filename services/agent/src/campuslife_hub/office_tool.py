"""The LibreOffice the Hub converts with (#59 decision 2): `serve --libreoffice PATH` names soffice, and nothing else
does; the Hub looks for no installation of its own (D23 left runtime discovery out).

At start the Hub asks soffice its version (probe), once, isolated as a conversion is and in a profile of the probe's
own that goes after it. A soffice that answers is the tool of the LibreOffice converter, whose pipeline version holds
the version it said (decision 10); one that cannot be started, fails, prints no version or does not answer in time is
not used, and the converter is not registered. Either way the registry records one line (JobRegistry.tool) that
/api/status, `campuslife-hub status` and the local UI show. A setting changed, or a LibreOffice installed or upgraded,
takes effect when the Hub starts again; the files it already holds then get the renditions they lack (catch_up).
A soffice that goes away while the Hub serves blocks each render job (needs_conversion) until it is back.
"""

from __future__ import annotations

import tempfile
from dataclasses import dataclass
from pathlib import Path

from . import isolate
from .extract import extractors, office
from .job_runner import ToolStatus

NAME = "libreoffice"
PROBE_TIMEOUT_S = 60.0
"""Not measured (측정하지 않음): a first start in an empty profile builds the profile; CI and #60 say how long it takes."""
PROBE_STDOUT_MAX_BYTES = 64 << 10
STDERR_CHARS = 200


@dataclass(frozen=True)
class OfficeTool:
    """A soffice that said its version: the argv prefix that starts it, and that version."""

    tool: tuple[str, ...]
    version: str


@dataclass(frozen=True)
class Probed:
    """What the probe found: the tool to convert with, or None, and the line status shows."""

    tool: OfficeTool | None
    said: str

    @property
    def ready(self) -> bool:
        return self.tool is not None

    def status(self) -> ToolStatus:
        return ToolStatus(self.ready, self.said)


NOT_SET = Probed(None, "LibreOffice: not set, so Office files get no PDF rendition; serve --libreoffice PATH names soffice")


def _named(tool: tuple[str, ...]) -> str:
    return " ".join(tool)


def _not_used(tool: tuple[str, ...], why: str) -> Probed:
    return Probed(None, f"LibreOffice at {_named(tool)} is not used, so Office files get no PDF rendition: {why}")


class CannotStart(Exception):
    """The tool is not there, not executable or not a program."""


async def _ask_version(tool: tuple[str, ...]) -> isolate.RunResult:
    with tempfile.TemporaryDirectory(prefix="campuslife-soffice-", ignore_cleanup_errors=True) as scratch:
        work = Path(scratch).absolute()
        try:
            return await isolate.run(
                office.version_command(tool, work / "profile"), stdin=None, timeout_s=PROBE_TIMEOUT_S,
                mem_bytes=office.LIMITS.mem_bytes, stdout_max_bytes=PROBE_STDOUT_MAX_BYTES, cwd=work, env=office.tool_env(work),
            )
        except OSError as error:
            raise CannotStart(str(error)) from error


async def probe(tool: tuple[str, ...] | None) -> Probed:
    """Ask the soffice tool starts its version; NOT_SET for no tool. The converter is optional, so whatever goes wrong
    here leaves the Hub without it, saying why, and never stops the Hub from starting."""
    if tool is None:
        return NOT_SET
    try:
        ran = await _ask_version(tool)
    except CannotStart as error:
        return _not_used(tool, f"it cannot be started: {error}")
    except Exception as error:
        return _not_used(tool, f"--version could not be run: {type(error).__name__}: {error}")
    if ran.timed_out:
        return _not_used(tool, f"--version did not answer within {PROBE_TIMEOUT_S}s")
    if ran.exit_code != 0:
        stderr = ran.stderr_tail.decode("utf-8", "replace").strip()[-STDERR_CHARS:]
        return _not_used(tool, f"--version exited {ran.exit_code}: {stderr}")
    version = office.version_of(ran.stdout)
    if version is None:
        return _not_used(tool, "--version printed no LibreOffice version")
    try:
        extractors.libreoffice(tool, version)
    except ValueError as error:
        return _not_used(tool, f"--version printed a version this Hub cannot use: {error}")
    return Probed(OfficeTool(tool, version), f"LibreOffice {version} at {_named(tool)}: renders DOCX, PPTX and XLSX as PDF")
