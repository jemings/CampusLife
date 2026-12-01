"""Extractor descriptors (decision 11): what an extractor reads and how the framework runs it.

An extractor, or a converter (kind render), is a function in this package, run in the child by its entry point; the framework owns the child,
the limits, the mapping of its result and the recording. Registering one is listing its descriptor in ALL (or, for
a test, passing it to pipelines.build_registry); nothing else changes.
"""

from __future__ import annotations

import re
from collections.abc import Mapping
from dataclasses import dataclass, field
from types import MappingProxyType

from . import archive, code, delimited, docx, formats, html, hwp, hwpx, media, notebook, office, pdf, pptx, subtitles, text, xlsx
from .formats import Reader
from .limits import DEFAULT_LIMITS, RENDITION_LIMITS, Limits
from .protocol import ENTRY_PREFIX

ID = re.compile(r"[a-z][a-z0-9_]*")
VERSION = re.compile(r"[0-9A-Za-z][0-9A-Za-z._]*")
"""No - or +: the pipeline version is <id>-<version>+L<limits hash>."""
KINDS = ("extract", "render")


@dataclass(frozen=True)
class Extractor:
    id: str
    version: str
    entry: str
    """module:function in campuslife_hub.extract. An extract function takes (path, params, limits) and returns
    Extracted; a render function takes (path, params, limits, out, tool) and writes a PDF to out."""
    accepts: Mapping[str, Mapping[str, object]] = field(default_factory=dict)
    """The params it takes for each media type it reads, as refine returns them."""
    kind: str = "extract"
    """extract makes an extraction Artifact, render a rendition Artifact holding the PDF (S5, S12)."""
    limits: Limits | None = None
    """The bounds its jobs run under; DEFAULT_LIMITS for an extractor and RENDITION_LIMITS for a converter when None.
    Their hash is part of its pipeline version and their timeout_s sets its jobs' timeout."""
    tool: tuple[str, ...] = ()
    """A converter's program, as the argv prefix that starts it, handed to its render function in the child (#59
    decision 13): where the program is installed is the Hub's setting, not part of the pipeline version."""

    def __post_init__(self) -> None:
        if not ID.fullmatch(self.id) or len(self.id) > 64:
            raise ValueError(f"an extractor id matches {ID.pattern}, not {self.id!r}")
        if not VERSION.fullmatch(self.version) or len(self.version) > 64:
            raise ValueError(f"an extractor version matches {VERSION.pattern}, not {self.version!r}")
        module, colon, function = self.entry.partition(":")
        if not (module.startswith(ENTRY_PREFIX) and colon and function.isidentifier()):
            raise ValueError(f"an entry point is {ENTRY_PREFIX}<module>:<function>, not {self.entry!r}")
        if self.kind not in KINDS:
            raise ValueError(f"an extractor's kind is one of {', '.join(KINDS)}, not {self.kind!r}")
        object.__setattr__(self, "accepts", MappingProxyType({media: MappingProxyType(dict(params)) for media, params in self.accepts.items()}))
        if self.tool and self.kind != "render":
            raise ValueError(f"only a converter runs a tool, not {self.job_type}")
        if not (isinstance(self.tool, tuple) and all(isinstance(part, str) and part for part in self.tool)):
            raise ValueError(f"a tool is an argv prefix, a tuple of strings, not {self.tool!r}")
        if self.limits is None:
            object.__setattr__(self, "limits", RENDITION_LIMITS if self.kind == "render" else DEFAULT_LIMITS)

    @property
    def job_type(self) -> str:
        return f"{self.kind}.{self.id}"

    def reader(self) -> Reader:
        return Reader(self.job_type, self.accepts)


TEXT = Extractor(
    "text", text.VERSION, "campuslife_hub.extract.text:extract",
    {formats.TEXT: {"syntax": "plain"}, "text/markdown": {"syntax": "markdown"}},
)

DELIMITED = Extractor(
    "delimited", delimited.VERSION, "campuslife_hub.extract.delimited:extract",
    {"text/csv": {"fallback_delimiter": ","}, "text/tab-separated-values": {"fallback_delimiter": "\t"}}, limits=delimited.LIMITS,
)
DOCX = Extractor("docx", docx.VERSION, "campuslife_hub.extract.docx:extract", {formats.DOCX: {}}, limits=docx.LIMITS)
PPTX = Extractor("pptx", pptx.VERSION, "campuslife_hub.extract.pptx:extract", {formats.PPTX: {}}, limits=pptx.LIMITS)
XLSX = Extractor("xlsx", xlsx.VERSION, "campuslife_hub.extract.xlsx:extract", {formats.XLSX: {}}, limits=xlsx.LIMITS)
PDF = Extractor("pdf", pdf.VERSION, "campuslife_hub.extract.pdf:extract", {formats.PDF: {}}, limits=pdf.LIMITS)
HTML = Extractor("html", html.VERSION, "campuslife_hub.extract.html:extract", {formats.HTML: {}, formats.XHTML: {}}, limits=html.LIMITS)
HWPX = Extractor("hwpx", hwpx.VERSION, "campuslife_hub.extract.hwpx:extract", {formats.HWPX: {}}, limits=hwpx.LIMITS)
HWP = Extractor("hwp", hwp.VERSION, "campuslife_hub.extract.hwp:extract", {formats.HWP: {}}, limits=hwp.LIMITS)

CODE = Extractor(
    "code", code.VERSION, "campuslife_hub.extract.code:extract",
    {
        "text/x-python": {"syntax": "python"},
        **{media_type: {"syntax": "lines"} for media_type in (
            "text/x-c", "text/x-c++", "text/x-java", "text/javascript", "text/x-typescript", "application/json", "application/xml", "application/yaml",
        )},
    },
    limits=code.LIMITS,
)
NOTEBOOK = Extractor("notebook", notebook.VERSION, "campuslife_hub.extract.notebook:extract", {"application/x-ipynb+json": {}}, limits=notebook.LIMITS)
SUBTITLES = Extractor(
    "subtitles", subtitles.VERSION, "campuslife_hub.extract.subtitles:extract",
    {"application/x-subrip": {"format": "srt"}, "text/vtt": {"format": "vtt"}, "application/x-sami": {"format": "sami"}},
    limits=subtitles.LIMITS,
)

MEDIA = Extractor(
    "media", media.VERSION, "campuslife_hub.extract.media:extract",
    {
        **{media_type: {"format": "iso"} for media_type in (formats.ISO_MEDIA, formats.MP4, formats.M4A, formats.MOV)},
        formats.AAC: {"format": "adts"}, formats.MP3: {"format": "mp3"}, formats.WAV: {"format": "wav"},
    },
    limits=media.LIMITS,
)
ARCHIVE = Extractor("archive", archive.VERSION, "campuslife_hub.extract.archive:extract", {formats.ZIP: {}}, limits=archive.LIMITS)

ALL: tuple[Extractor, ...] = (TEXT, DELIMITED, DOCX, PPTX, XLSX, PDF, HTML, HWPX, HWP, CODE, NOTEBOOK, SUBTITLES, MEDIA, ARCHIVE)

LIBREOFFICE_ID = "libreoffice"
LIBREOFFICE_ENTRY = "campuslife_hub.extract.office:render"


LIBREOFFICE_HWP_ID = "libreoffice_hwp"


def libreoffice(tool: tuple[str, ...], tool_version: str, limits: Limits = office.LIMITS) -> Extractor:
    """The LibreOffice converter of DOCX, PPTX and XLSX and of the legacy DOC, PPT and XLS, run by tool, the soffice of
    tool_version: that version is part of its pipeline version (#59 decision 10), so another LibreOffice renders the
    files again on a reprocess."""
    if not tool:
        raise ValueError("the LibreOffice converter needs the argv prefix of soffice")
    accepts = {
        formats.DOCX: office.DOCX.params(), formats.PPTX: office.PPTX.params(), formats.XLSX: office.XLSX.params(),
        formats.DOC: office.DOC.params(), formats.PPT: office.PPT.params(), formats.XLS: office.XLS.params(),
    }
    return Extractor(LIBREOFFICE_ID, f"{office.VERSION}_{tool_version}", LIBREOFFICE_ENTRY, accepts, "render", limits, tool)


def libreoffice_hwp(tool: tuple[str, ...], tool_version: str, h2orestart_version: str, limits: Limits = office.LIMITS) -> Extractor:
    """The converter of HWP and HWPX (#59 decision 7): the same soffice, through the H2Orestart extension of
    h2orestart_version, which its pipeline version holds too."""
    if not tool:
        raise ValueError("the HWP converter needs the argv prefix of soffice")
    accepts = {formats.HWP: office.HWP.params(), formats.HWPX: office.HWPX.params()}
    version = f"{office.VERSION}_{tool_version}_h2orestart_{h2orestart_version}"
    return Extractor(LIBREOFFICE_HWP_ID, version, LIBREOFFICE_ENTRY, accepts, "render", limits, tool)
