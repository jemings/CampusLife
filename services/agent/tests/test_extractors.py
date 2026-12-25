from dataclasses import replace

import pytest

from campuslife_contracts.material import RENDERED_MEDIA_TYPES
from campuslife_hub.extract import sniff
from campuslife_hub.extract.extractors import ALL, TEXT, Extractor
from campuslife_hub.extract.fakes import PagedLimits, fake
from campuslife_hub.extract.limits import DEFAULT_LIMITS, IDENTIFY_LIMITS, RENDITION_LIMITS, Limits
from campuslife_hub import pipelines
from campuslife_hub.office_tool import OfficeTool, Probed
from campuslife_hub.pipelines import build_registry, default_registry


@pytest.mark.parametrize(
    "arguments",
    [
        ("Text", "1", "campuslife_hub.extract.text:extract"),
        ("text", "1-2", "campuslife_hub.extract.text:extract"),
        ("text", "1+L00", "campuslife_hub.extract.text:extract"),
        ("text", ".1", "campuslife_hub.extract.text:extract"),
        ("text", "1", "os:system"),
        ("text", "1", "campuslife_hub.extract.text"),
        ("text", "1", "campuslife_hub.db:extract"),
    ],
)
def test_a_descriptor_refuses_what_would_break_a_job_type_a_pipeline_version_or_the_child(arguments):
    with pytest.raises(ValueError):
        Extractor(*arguments)


def test_the_default_registry_serves_identify_every_extractor_the_web_snapshot_fetch_the_lecture_jobs_the_rejoin_the_overlay_the_reading_of_ink_and_the_comparison_of_pages_and_plans_them():
    registry = default_registry()

    assert registry.job_types == {
        "capture.ingest", "identify", *(extractor.job_type for extractor in ALL), "fetch.web_snapshot", "transcribe.segment", "see.photo", "ocr.pdf", "lecture.note", "compare.revision",
        "classify.inbox", "rendition.rejoin", "overlay", "ocr.ink", "compare.pages",
    }
    assert [name for name, _ in registry.planners] == ["files", "web_snapshots", "lectures", "inbox"]
    assert registry.pipeline("extract.text").version == f"text-{TEXT.version}+L{DEFAULT_LIMITS.hash8()}"
    assert registry.timeout("extract.text").total_seconds() == DEFAULT_LIMITS.timeout_s + 60


def test_an_extractor_registers_by_its_descriptor_alone():
    registry = build_registry((*ALL, fake("echo", {"text/csv": {}})))

    assert "extract.fake_echo" in registry.job_types


def test_two_extractors_cannot_share_a_job_type():
    with pytest.raises(ValueError):
        build_registry((TEXT, TEXT))


def test_any_change_of_a_limit_changes_the_pipeline_versions():
    changed = Limits(zip_max_depth=DEFAULT_LIMITS.zip_max_depth + 1)

    assert changed.hash8() != DEFAULT_LIMITS.hash8()
    assert build_registry(identify_limits=changed).pipeline("identify") != default_registry().pipeline("identify")
    assert Limits.from_json(changed.to_json()) == changed


def test_an_extractors_limits_change_its_pipeline_and_timeout_and_nothing_elses():
    """The common decision: a bound of one extractor retires that extractor's pipeline only, identify's included."""
    other = fake("echo", {"text/csv": {}})
    slower = replace(TEXT, limits=replace(DEFAULT_LIMITS, timeout_s=DEFAULT_LIMITS.timeout_s * 3))
    before, after = build_registry((TEXT, other)), build_registry((slower, other))

    assert before.pipeline("extract.text") != after.pipeline("extract.text")
    assert after.pipeline("extract.text").version == f"text-{TEXT.version}+L{slower.limits.hash8()}"
    assert after.timeout("extract.text").total_seconds() == DEFAULT_LIMITS.timeout_s * 3 + 60
    assert before.pipeline("identify") == after.pipeline("identify")
    assert before.pipeline("extract.fake_echo") == after.pipeline("extract.fake_echo")
    assert before.timeout("identify") == after.timeout("identify") == before.timeout("extract.fake_echo")


def test_identify_runs_under_its_own_limits():
    registry = build_registry(identify_limits=replace(IDENTIFY_LIMITS, timeout_s=7.0))

    assert registry.pipeline("identify").version.endswith(f"+L{replace(IDENTIFY_LIMITS, timeout_s=7.0).hash8()}")
    assert registry.timeout("identify").total_seconds() == 7.0 + 60
    assert registry.pipeline("extract.text") == default_registry().pipeline("extract.text")


def test_an_extractor_and_a_converter_start_from_their_own_default_limits():
    assert fake("echo", {"text/csv": {}}).limits is DEFAULT_LIMITS
    assert fake("pdf", {"text/csv": {}}, kind="render").limits is RENDITION_LIMITS


def test_identify_reads_by_the_third_version_of_its_rules():
    """Version 2: a compound file by its root entries, a PDF header within 1024 bytes. Version 3 (#13): an ISO base
    media file as application/mp4 whatever its brand, ADTS as audio/aac, a ZIP member name as it is shown."""
    assert sniff.VERSION == "3"
    assert default_registry().pipeline("identify").version == f"identify-3+L{IDENTIFY_LIMITS.hash8()}"


def test_the_default_table_keeps_the_hash_it_had_before_tables_had_types():
    """A table's type is not hashed, so a reader's pipeline changes with its bounds and its version alone."""
    assert DEFAULT_LIMITS.hash8() == IDENTIFY_LIMITS.hash8() == "92874ddf"


def test_an_extractors_own_limits_type_keeps_its_bounds_through_json():
    limits = PagedLimits(max_pages=7, timeout_s=9.0)

    assert Limits.from_json(limits.to_json()) == limits
    assert limits.hash8() != PagedLimits(max_pages=8, timeout_s=9.0).hash8()


@pytest.mark.parametrize(
    "type_name",
    [
        "os:PathLike", "campuslife_hub.extract.extractors:Extractor", "campuslife_hub.extract.limits:nothing", "campuslife_hub.pipelines:Limits",
        "campuslife_hub.extract.extractors:Limits", "campuslife_hub.extract.no_such_module:Limits", "",
    ],
)
def test_limits_from_json_take_only_a_limits_type_of_the_extractor_package(type_name):
    with pytest.raises(ValueError):
        Limits.from_json({**DEFAULT_LIMITS.to_json(), "type": type_name})


def test_the_contract_names_every_type_a_converter_renders(monkeypatch):
    """A client says a file waits for its rendition only of these types (contract fixtures/rendered_media_types, #76).

    The converters are the render extractors default_registry hands build_registry when the probe found soffice and
    H2Orestart, so one added to the registry, or to ALL, is held to the list as well.
    """
    handed = []

    def recording(extractor_list, *args, **kwargs):
        handed.extend(extractor_list)
        return build_registry(extractor_list, *args, **kwargs)

    monkeypatch.setattr(pipelines, "build_registry", recording)
    found = Probed(OfficeTool(("/opt/soffice",), "7.6.4.1", "0.8.1"), "LibreOffice 7.6.4.1 at /opt/soffice", "H2Orestart 0.8.1")
    default_registry(web_snapshots=False, office=found)

    rendered = {media for converter in handed if converter.kind == "render" for media in converter.accepts}
    assert {converter.id for converter in handed if converter.kind == "render"} >= {"libreoffice", "libreoffice_hwp"}
    assert rendered == RENDERED_MEDIA_TYPES
