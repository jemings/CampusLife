"""The LibreOffice converter against a real LibreOffice (#59 decision 12), on files these tests make: the hidden slide
is page N, the export options' JSON is taken, the profile stays in the job's work directory, soffice starts under the
child's limits, and the settings the profile writes name real configuration items.

They need soffice on PATH, and are skipped without it; CI's ubuntu job installs LibreOffice and runs them with
CAMPUSLIFE_REQUIRE_LIBREOFFICE=1, which fails them instead. What they cannot show (Windows, H2Orestart) is #60's.
"""

import os
import shutil
from pathlib import Path
from xml.etree import ElementTree

import pypdfium2
import pytest
from extract_harness import hub_with
from office_files import cell, docx, paragraph, presentation, row, worksheet, xlsx
from test_capture_commit import blob_store, device

from campuslife_hub import office_tool, pipelines
from campuslife_hub.extract import office
from campuslife_hub.extract.extractors import ALL
from campuslife_hub.jobs import JobState

__all__ = ["blob_store", "device"]

pytestmark = pytest.mark.libreoffice
OOR = "{http://openoffice.org/2001/registry}"
DEFAULT_PROFILE = Path(".config", "libreoffice")
"""Where soffice keeps its profile under HOME on Linux when it is given none."""


@pytest.fixture
def soffice():
    found = shutil.which("soffice")
    if found is None:
        if os.environ.get("CAMPUSLIFE_REQUIRE_LIBREOFFICE"):
            pytest.fail("CAMPUSLIFE_REQUIRE_LIBREOFFICE is set and no soffice is on PATH")
        pytest.skip("no soffice on PATH")
    return found


def deck(tmp_path):
    """Three slides, the second hidden, in a whole deck: of a bare one, with no master, layout, theme or slide size,
    LibreOffice wrote no PDF (an Io Write error)."""
    return presentation(tmp_path / "deck.pptx", ["1강", "2강", "3강"], hidden={2}).read_bytes()


def pages(data):
    document = pypdfium2.PdfDocument(data)
    try:
        return len(document)
    finally:
        document.close()


async def rendition_of(db, blob_store, device, tmp_path, soffice, name, data):
    """The PDF the Hub serving the default registry with this soffice renders of the file name holds."""
    probed = await office_tool.probe((soffice,))
    assert probed.ready, probed.said
    hub = hub_with(db, blob_store, device, tmp_path, base=ALL, registry=pipelines.default_registry(web_snapshots=False, office=probed))
    await hub.capture((name, data))

    await hub.settle()

    [job] = await hub.jobs("render.libreoffice")
    assert job.state is JobState.SUCCEEDED, job.error
    [rendition] = await hub.artifacts("rendition")
    return blob_store.path_of(rendition["content_blob"]).read_bytes()


async def test_the_probe_reads_the_version_of_the_installed_libreoffice(soffice):
    probed = await office_tool.probe((soffice,))

    assert probed.ready, probed.said
    assert probed.tool.version.count(".") >= 2


async def test_a_deck_renders_one_page_a_slide_hidden_ones_too_under_the_childs_limits(db, device, blob_store, tmp_path, soffice):
    pdf = await rendition_of(db, blob_store, device, tmp_path, soffice, "deck.pptx", deck(tmp_path))

    assert pdf.startswith(b"%PDF-")
    assert pages(pdf) == 3


def test_without_the_hidden_slides_option_soffice_leaves_the_hidden_slide_out(tmp_path, soffice):
    """The deck's second slide is hidden indeed: the option above is what puts it in."""
    (tmp_path / "work").mkdir()
    source = tmp_path / "deck.pptx"
    source.write_bytes(deck(tmp_path))
    out = tmp_path / "work" / "rendition.pdf"
    without = {**office.PPTX.params(), "export_options": {}}

    office.render(source, without, office.LIMITS, out, (soffice,))

    assert pages(out.read_bytes()) == 2


@pytest.mark.parametrize("name", ["notes.docx", "data.xlsx"])
async def test_a_document_and_a_workbook_render_with_no_export_options(db, device, blob_store, tmp_path, soffice, name):
    made = {
        "notes.docx": lambda: docx(tmp_path / "notes.docx", paragraph("1장", "Heading1") + paragraph("트리")),
        "data.xlsx": lambda: xlsx(tmp_path / "data.xlsx", [("결과", worksheet(row(1, cell("A1", "1"), cell("B1", "2", formula="A1*2"))))]),
    }[name]().read_bytes()

    pdf = await rendition_of(db, blob_store, device, tmp_path, soffice, name, made)

    assert pages(pdf) >= 1


def converted(tmp_path, soffice):
    """The work directory office.render leaves after converting the deck: render is the child's, and the Hub empties
    the directory after it."""
    work = tmp_path / "work"
    work.mkdir()
    source = tmp_path / "deck.pptx"
    source.write_bytes(deck(tmp_path))
    office.render(source, office.PPTX.params(), office.LIMITS, work / "rendition.pdf", (soffice,))
    return work


def profile_items(work):
    """(path, name) of each item of the job's profile, as LibreOffice left registrymodifications.xcu."""
    xcu = work / "profile" / "user" / "registrymodifications.xcu"
    return {(item.get(f"{OOR}path"), prop.get(f"{OOR}name")) for item in ElementTree.parse(xcu).getroot().iter("item") for prop in item.iter("prop")}


def test_soffice_keeps_its_profile_in_the_jobs_profile_directory_with_the_settings_written_first(tmp_path, soffice):
    """LibreOffice rewrites the profile it ran in: items it added sit beside ours, which it kept. Its default profile,
    under HOME (the work directory), is never made. Other programs it loads may still write under HOME/.config, which
    goes with the work directory: what they wrote is printed."""
    work = converted(tmp_path, soffice)

    items = profile_items(work)
    ours = {(path, name) for path, name, _ in office.SETTINGS}
    assert ours <= items
    assert items - ours
    print("under HOME/.config:", sorted(path.relative_to(work).as_posix() for path in (work / ".config").rglob("*")))
    assert not (work / DEFAULT_PROFILE).exists()


def test_without_the_profile_argument_soffice_makes_its_default_profile_under_home(tmp_path, soffice, monkeypatch):
    """The test above can tell: with no -env:UserInstallation soffice ignores the profile render wrote."""
    command = office.command
    monkeypatch.setattr(office, "command", lambda *given: [part for part in command(*given) if not part.startswith("-env:UserInstallation=")])

    work = converted(tmp_path, soffice)

    assert profile_items(work) == {(path, name) for path, name, _ in office.SETTINGS}
    assert (work / DEFAULT_PROFILE).is_dir()


def schema_items(soffice):
    """(path, name) of every property the installed LibreOffice's configuration schema declares."""
    registry = Path(soffice).resolve().parent.parent / "share" / "registry"
    found = set()

    def walk(node, path):
        for child in node:
            name = child.get(f"{OOR}name")
            if child.tag == "prop":
                found.add((path, name))
            elif child.tag in ("group", "set"):
                walk(child, f"{path}/{name}")

    for xcd in sorted(registry.glob("*.xcd")):
        for schema in ElementTree.parse(xcd).getroot().iter(f"{OOR}component-schema"):
            for component in schema.iter("component"):
                walk(component, f"/{schema.get(f'{OOR}package')}.{schema.get(f'{OOR}name')}")
    return found


def test_each_setting_the_profile_writes_is_an_item_of_the_installed_libreoffice(soffice):
    """A setting at a path LibreOffice does not declare would be dropped without a word."""
    declared = schema_items(soffice)

    assert declared
    assert {(path, name) for path, name, _ in office.SETTINGS} - declared == set()
