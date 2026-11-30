"""The LibreOffice converter (#59, O4): `soffice --headless --convert-to pdf`, started from the child (decision 1).

The only module of the extractor package that starts a program (tests/test_extract_boundary.py holds that gate).
The child already runs under the job's limits, and soffice inherits them: on POSIX it is in the child's session, which
a timeout kills whole, and under its RLIMIT_AS; on Windows it starts inside the child's Job Object. So render keeps
no clock of its own, and a conversion that runs too long fails as the child would, unsafe_input. One that needs more
memory than the limit fails so on Windows, where the Job Object sees it; on POSIX soffice dies of RLIMIT_AS with a
non-zero exit, which the child cannot tell from a crash (an accepted difference, as PDFium's in #90; the Hub that is
deployed runs on Windows).

render lays out the job's work directory, the parent of out, as soffice needs it:
- profile/: a LibreOffice profile of the job's own (-env:UserInstallation), so no lock of another run and no desktop
  LibreOffice the user opened takes the conversion; it goes with the work directory. Its registrymodifications.xcu,
  written first, turns off macros, active content and the updating of links (decision 3);
- in/source<ext>: a copy of the Blob, so soffice's lock file and its output's name stay in the work directory and the
  Blob's file keeps its attributes (decision 4);
- out/: where soffice writes source.pdf, which render moves to out;
- soffice.err: what soffice prints on stderr. Its stdout, a line per file naming both paths, is dropped: neither
  reaches the child's own stdout, which carries its result.

What soffice did maps to one result (decision 6): a tool that cannot be started (CANNOT_START) blocks the job,
needs_conversion, until the user fixes the setting and retries it; a
non-zero exit is a crash, tried once more; an exit 0 that leaves no whole PDF (its head %PDF-, %%EOF in its last
KiB) fails it, unsupported, with the tail of soffice.err. unsupported takes in damaged and encrypted files alike.
"""

from __future__ import annotations

import errno
import json
import os
import re
import shutil
import subprocess
import sys
from collections.abc import Mapping
from dataclasses import dataclass, field
from pathlib import Path

from .limits import MiB, Limits
from .protocol import Refused, Status

VERSION = "1"
LIMITS = Limits(timeout_s=120.0, mem_bytes=1024 * MiB)
"""Not measured (측정하지 않음): the bounds a conversion runs under until the real-LibreOffice CI job and #60, on the
user's own files, measure what one takes."""

PDF_MAGIC = b"%PDF-"
PDF_END = b"%%EOF"
END_WINDOW = 1024
"""The last bytes of a PDF that must hold PDF_END."""
REASON_CHARS = 200
"""How much of soffice's stderr a failure keeps."""
EXTENSION = re.compile(r"\.[a-z0-9]{1,8}")
VERSION_LINE = re.compile(rb"LibreOffice (\d+(?:\.\d+)+)")
SETTINGS = (
    ("/org.openoffice.Office.Common/Security/Scripting", "DisableMacrosExecution", "true"),
    ("/org.openoffice.Office.Common/Security/Scripting", "BlockUntrustedRefererLinks", "true"),
    ("/org.openoffice.Office.Common/Security/Scripting", "DisableActiveContent", "true"),
    ("/org.openoffice.Office.Writer/Content/Update", "Link", "2"),
    ("/org.openoffice.Office.Calc/Content/Update", "Link", "1"),
    ("/org.openoffice.Office.Calc/Formula/Load", "OOXMLRecalcMode", "1"),
)
"""What the profile sets (decision 3): no macro, no active content, never update a link (Writer's 2 and Calc's 1 both
mean never), never recalculate an OOXML workbook on load. No command-line flag does any of these. soffice can still
reach the network; PRIVACY-SECURITY names that risk."""
WINDOWS_ENV = ("SYSTEMROOT", "WINDIR")
CANNOT_START = frozenset({errno.ENOENT, errno.EACCES, errno.ENOEXEC})
"""Why starting the tool fails when it is missing, not executable, or not a program."""
ERROR_BAD_EXE_FORMAT = 193
"""Windows: the tool is not a program."""


@dataclass(frozen=True)
class Conversion:
    """How soffice reads one kind of file and writes it as PDF: a converter's params for a media type."""

    ext: str
    """The extension of the input's copy, by which soffice also knows the file."""
    infilter: str
    """The import filter soffice must use, rather than one it guesses."""
    export: str
    """The PDF export filter of the document's kind."""
    export_options: Mapping[str, bool] = field(default_factory=dict)
    """Options of the export filter, passed as its JSON."""

    def __post_init__(self) -> None:
        if not EXTENSION.fullmatch(self.ext):
            raise ValueError(f"a conversion's ext matches {EXTENSION.pattern}, not {self.ext!r}")
        if not (self.infilter and self.export):
            raise ValueError("a conversion names its import and export filters")
        if not all(isinstance(value, bool) for value in self.export_options.values()):
            raise ValueError(f"an export option is true or false: {dict(self.export_options)!r}")

    def params(self) -> dict[str, object]:
        return {"ext": self.ext, "infilter": self.infilter, "export": self.export, "export_options": dict(self.export_options)}

    @staticmethod
    def from_params(params: Mapping[str, object]) -> Conversion:
        return Conversion(str(params["ext"]), str(params["infilter"]), str(params["export"]), dict(params["export_options"]))

    def convert_to(self) -> str:
        if not self.export_options:
            return f"pdf:{self.export}"
        typed = {name: {"type": "boolean", "value": "true" if value else "false"} for name, value in self.export_options.items()}
        return f"pdf:{self.export}:{json.dumps(typed, separators=(',', ':'))}"


PPTX = Conversion(".pptx", "Impress MS PowerPoint 2007 XML", "impress_pdf_Export", {"ExportHiddenSlides": True})
"""Hidden slides too, so that slide N is page N of the rendition (decision 5)."""
DOCX = Conversion(".docx", "MS Word 2007 XML", "writer_pdf_Export")
XLSX = Conversion(".xlsx", "Calc MS Excel 2007 XML", "calc_pdf_Export")
PPT = Conversion(".ppt", "MS PowerPoint 97", "impress_pdf_Export", {"ExportHiddenSlides": True})
"""The legacy formats (decision 8) may hold VBA, which the profile's settings keep from running."""
DOC = Conversion(".doc", "MS Word 97", "writer_pdf_Export")
XLS = Conversion(".xls", "MS Excel 97", "calc_pdf_Export")
HWP_FILTER = "Hwp2002_Reader"
"""H2Orestart's import filter, for HWP 5 and HWPX alike (decision 7). soffice drops an --infilter that names no filter
it has and detects the type itself, so this is the filter's name (H2Orestart's type is Hwp2002_File), and soffice
without H2Orestart would read the file by what it detects: the Hub runs these only when the probe found H2Orestart."""
HWP = Conversion(".hwp", HWP_FILTER, "writer_pdf_Export")
HWPX = Conversion(".hwpx", HWP_FILTER, "writer_pdf_Export")
H2ORESTART = "ebandal.libreoffice.H2Orestart"
"""The identifier H2Orestart's description.xml declares, which unopkg list prints."""


class SofficeFailed(Exception):
    """soffice exited non-zero: the child ends without a result, and the Hub tries the job once more."""


@dataclass(frozen=True)
class Workspace:
    """The job's work directory as render lays it out for soffice."""

    root: Path

    @property
    def profile(self) -> Path:
        return self.root / "profile"

    @property
    def settings(self) -> Path:
        return self.profile / "user" / "registrymodifications.xcu"

    @property
    def outdir(self) -> Path:
        return self.root / "out"

    @property
    def stderr(self) -> Path:
        return self.root / "soffice.err"

    def source(self, conversion: Conversion) -> Path:
        return self.root / "in" / f"source{conversion.ext}"

    def pdf(self, conversion: Conversion) -> Path:
        return self.outdir / f"{self.source(conversion).stem}.pdf"


def settings_xcu() -> str:
    items = "".join(
        f'<item oor:path="{path}"><prop oor:name="{name}" oor:op="fuse"><value>{value}</value></prop></item>\n'
        for path, name, value in SETTINGS
    )
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<oor:items xmlns:oor="http://openoffice.org/2001/registry" xmlns:xs="http://www.w3.org/2001/XMLSchema"'
        ' xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance">\n'
        f"{items}</oor:items>\n"
    )


def tool_env(work: Path) -> dict[str, str]:
    """All of the env soffice gets: its home and temporary files in the work directory, and on Windows what a
    program needs to start."""
    if sys.platform == "win32":
        return {**{name: os.environ[name] for name in WINDOWS_ENV if name in os.environ}, "TEMP": str(work), "TMP": str(work)}
    return {"HOME": str(work), "TMPDIR": str(work)}


def command(tool: tuple[str, ...], conversion: Conversion, work: Workspace) -> list[str]:
    return [
        *tool, "--headless", "--norestore", "--nolockcheck", "--nodefault", "--nologo",
        f"-env:UserInstallation={work.profile.as_uri()}", f"--infilter={conversion.infilter}",
        "--convert-to", conversion.convert_to(), "--outdir", str(work.outdir), str(work.source(conversion)),
    ]


def cannot_start(error: OSError) -> bool:
    return error.errno in CANNOT_START or getattr(error, "winerror", None) == ERROR_BAD_EXE_FORMAT


def version_command(tool: tuple[str, ...], profile: Path) -> list[str]:
    """soffice asked its version, in profile, a directory of the probe's own (#59 decision 2)."""
    return [*tool, "--headless", "--norestore", "--nolockcheck", f"-env:UserInstallation={profile.as_uri()}", "--version"]


def version_of(printed: bytes) -> str | None:
    """The version in what soffice --version printed: "LibreOffice 7.6.4.1 60(Build:1)" says 7.6.4.1."""
    found = VERSION_LINE.search(printed)
    return None if found is None else found.group(1).decode("ascii")


def extensions_command(unopkg: tuple[str, ...], profile: Path) -> list[str]:
    """unopkg asked which extensions every user of the LibreOffice has (shared), in profile, a directory of the
    probe's own: a job's profile is new, so an extension only one user added never reaches a conversion."""
    return [*unopkg, "list", "--shared", f"-env:UserInstallation={profile.as_uri()}"]


UNOPKG_LEVEL = "  "
"""What unopkg list indents a line by for each level under an extension's "Identifier:" line."""


def listed(printed: bytes, identifier: str) -> Mapping[str, str] | None:
    """The fields unopkg list printed of the extension identifier itself ("Version", "is registered", ...); None when
    it lists none of that identifier.

    unopkg prints an extension (printf_package in LibreOffice's unopkg_misc.cxx) as an "Identifier: <id>" line, its
    own fields one level under it, and, for a bundle, a "bundled Packages: {" block of its items two levels under it,
    each with a registered state of its own. Only the lines one level under the identifier are its own: an item's
    "is registered: yes" says nothing of a bundle that is "unknown" because its items disagree."""
    fields = None
    for line in printed.decode("utf-8", "replace").splitlines():
        if fields is None:
            if line.rstrip() == f"Identifier: {identifier}":
                fields = {}
        elif line.strip() and not line.startswith(UNOPKG_LEVEL):
            break
        elif line.startswith(UNOPKG_LEVEL) and not line.startswith(UNOPKG_LEVEL * 2) and ": " in line:
            name, value = line.strip().split(": ", 1)
            fields[name] = value
    return fields


def is_whole_pdf(path: Path) -> bool:
    if path.is_symlink() or not path.is_file():
        return False
    with path.open("rb") as handle:
        head = handle.read(len(PDF_MAGIC))
        handle.seek(max(0, path.stat().st_size - END_WINDOW))
        return head == PDF_MAGIC and PDF_END in handle.read(END_WINDOW)


def stderr_tail(stderr: Path) -> str:
    with stderr.open("rb") as handle:
        handle.seek(max(0, stderr.stat().st_size - 4 * REASON_CHARS))
        return handle.read().decode("utf-8", "replace").strip()[-REASON_CHARS:]


def render(path: Path, params: Mapping[str, object], limits: Limits, out: Path, tool: tuple[str, ...]) -> None:
    """Convert the file at path to the PDF out with the program tool starts, soffice (decision 13: an argv prefix)."""
    conversion = Conversion.from_params(params)
    work = Workspace(out.parent.absolute())
    source = work.source(conversion)
    source.parent.mkdir(parents=True)
    shutil.copyfile(path, source)
    work.settings.parent.mkdir(parents=True)
    work.settings.write_text(settings_xcu(), encoding="utf-8")
    work.outdir.mkdir()
    with work.stderr.open("wb") as stderr:
        try:
            ran = subprocess.run(
                command(tool, conversion, work), stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=stderr,
                cwd=work.root, env=tool_env(work.root),
            )
        except OSError as error:
            if not cannot_start(error):
                raise
            raise Refused(Status.NEEDS_CONVERSION, f"the converter's tool {tool[0]!r} cannot be started: {error}") from error
    if ran.returncode != 0:
        raise SofficeFailed(f"soffice exited {ran.returncode}: {stderr_tail(work.stderr)}")
    if not is_whole_pdf(work.pdf(conversion)):
        raise Refused(Status.UNSUPPORTED, f"soffice exited 0 and wrote no whole PDF: {stderr_tail(work.stderr)}")
    os.replace(work.pdf(conversion), out)
