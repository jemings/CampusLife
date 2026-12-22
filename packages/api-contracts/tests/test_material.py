import json

import pytest

from campuslife_contracts import Contract, bundled_contract, contract_root, material
from campuslife_contracts.fixtures import layout_problems
from campuslife_contracts.material import (
    RENDERED_MEDIA_TYPES, discover_material_vectors, discover_rendered_vectors, material_vector_problems, rendered_vector_problems,
)

from conftest import write_schema

SHA = "11" * 32
PDF = "application/pdf"
PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation"
FIRST = "00000000-0000-4000-8000-000000000001"
SECOND = "00000000-0000-4000-8000-000000000002"


def attachment(detected=None, declared=None):
    row = {
        "id": "00000000-0000-4000-8000-000000000021",
        "capture_id": "00000000-0000-4000-8000-000000000011",
        "blob_sha256": SHA,
        "role": "file",
        "cloud_policy": "local_only",
    }
    if detected is not None:
        row["detected_mime"] = detected
    if declared is not None:
        row["declared_mime"] = declared
    return row


def rendition(identifier, content, created_at, subject=SHA):
    return {
        "id": identifier,
        "artifact_type": "rendition",
        "subject_ref": f"blob:{subject}",
        "job_key": "33" * 32,
        "pipeline_version": "libreoffice-1_24.2",
        "input_hashes": [subject],
        "content_blob": content,
        "created_at": created_at,
    }


def test_a_pdf_opens_as_itself_even_beside_a_rendition():
    assert material(attachment(PDF), [rendition(FIRST, "44" * 32, "2026-03-02T01:00:00.000Z")], []) == {
        "material": "original", "blob": SHA,
    }


def test_another_type_opens_the_current_rendition_of_its_blob():
    renditions = [
        rendition(FIRST, "44" * 32, "2026-03-02T01:00:00.000Z"),
        rendition(SECOND, "45" * 32, "2026-03-02T00:59:59.999Z"),
        rendition("00000000-0000-4000-8000-000000000003", "46" * 32, "2026-03-03T00:00:00.000Z", subject="12" * 32),
    ]
    assert material(attachment(PPTX), renditions, []) == {"material": "rendition", "blob": "44" * 32}


def layer(target, has_ink=True):
    return {
        "id": SECOND, "target_blob_sha256": target, "page_number": 1, "author_device_id": FIRST, "rev": 7,
        "drawing_blob": "55" * 32, "strokes_blob": "56" * 32, "has_ink": has_ink,
    }


def test_a_rendition_with_handwriting_opens_over_a_newer_one_until_it_is_erased():
    """#17 decisions 4 and 13: a converter that changed must not hide what was written on the pages it made before."""
    older = rendition(FIRST, "44" * 32, "2026-03-02T01:00:00.000Z")
    newer = rendition(SECOND, "45" * 32, "2026-03-03T01:00:00.000Z")
    opened = [material(attachment(PPTX), [older, newer], layers)["blob"]
              for layers in ([], [layer("44" * 32)], [layer("44" * 32, has_ink=False)])]
    assert opened == ["45" * 32, "44" * 32, "45" * 32]


def test_the_layers_are_never_left_out_by_accident():
    """Without them a caller opens the current rendition and hides the handwriting."""
    with pytest.raises(TypeError):
        material(attachment(PPTX), [])


def test_an_attachment_the_hub_has_not_identified_is_identifying_whatever_was_declared():
    assert material(attachment(declared=PDF), [], []) == {"material": "identifying"}


def test_a_type_the_hub_renders_waits_for_its_rendition():
    assert all(material(attachment(media), [], []) == {"material": "no_rendition"} for media in RENDERED_MEDIA_TYPES)


def test_any_other_type_without_a_rendition_is_unsupported():
    assert material(attachment("image/jpeg"), [], []) == {"material": "unsupported"}


VECTORS = discover_material_vectors(contract_root())


@pytest.mark.parametrize("vector", VECTORS, ids=[f"material/{v.name}" for v in VECTORS])
def test_material_vector(vector):
    assert material_vector_problems(vector, bundled_contract()) == []


def test_the_vectors_cover_each_material_and_every_type_the_hub_renders():
    expected = [json.loads(vector.path.read_text(encoding="utf-8"))["expected"] for vector in VECTORS]
    assert {value["material"] for value in expected} == {"original", "rendition", "no_rendition", "unsupported", "identifying"}
    waiting = {
        json.loads(vector.path.read_text(encoding="utf-8"))["attachment"]["detected_mime"]
        for vector in VECTORS
        if json.loads(vector.path.read_text(encoding="utf-8"))["expected"]["material"] == "no_rendition"
    }
    assert waiting == RENDERED_MEDIA_TYPES
    assert {vector.name for vector in VECTORS} >= {
        "a_pdf_opens_itself_beside_a_rendition", "a_declared_pdf_is_identifying",
        "a_rendition_of_a_type_this_build_does_not_render", "a_rendition_opens_before_the_type_is_known",
        "unknown_bytes_are_unsupported",
        "a_rendition_written_on_opens_over_a_newer_one", "the_newest_rendition_written_on_opens",
        "an_erased_layer_does_not_hold_a_rendition", "a_layer_written_again_holds_its_rendition",
        "a_sibling_layer_holds_its_rendition", "an_adopted_layer_holds_nothing",
        "an_adopted_layer_erased_in_its_copy_holds_nothing", "the_copy_of_an_adopted_layer_holds_its_rendition",
        "a_pdf_opens_itself_beside_a_rendition_written_on",
    }


def vector_at(tmp_path, value):
    path = tmp_path / "fixtures" / "material" / "case.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover_material_vectors(tmp_path)
    return vector


GOOD = {"attachment": attachment(PDF), "artifacts": [], "layers": [], "expected": {"material": "original", "blob": SHA}}


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        (GOOD, None),
        ({**GOOD, "expected": {"material": "unsupported"}},
         f'gives {{"blob":"{SHA}","material":"original"}}, the vector expects {{"material":"unsupported"}}'),
        ({key: value for key, value in GOOD.items() if key != "artifacts"},
         "members must be exactly artifacts, attachment, expected, layers"),
        ({**GOOD, "attachment": {**GOOD["attachment"], "role": "File"}}, "attachment is not an Attachment: /role pattern"),
        ({**GOOD, "artifacts": [rendition(FIRST, "44" * 32, "2026-03-02T01:00:00Z")]},
         "artifacts 0 is not an Artifact: /created_at pattern"),
        ({**GOOD, "artifacts": [rendition(FIRST, "44" * 32, "2026-03-02T01:00:00.000Z")] * 2}, "artifacts 1 repeats an id"),
        ({**GOOD, "layers": [{**layer(SHA), "page_number": 0}]}, "layers 0 is not a layer: /page_number minimum"),
        ({**GOOD, "layers": [layer(SHA)] * 2}, "layers 1 repeats an id"),
        ({**GOOD, "layers": {}}, "layers must be a list"),
        ({**GOOD, "expected": {"material": "viewer"}}, "expected is not a material"),
        ({**GOOD, "expected": {"material": "original"}}, "expected is not a material"),
        ({**GOOD, "expected": {"material": "unsupported", "blob": SHA}}, "expected is not a material"),
        ({**GOOD, "expected": {"material": "original", "blob": "AB"}}, "expected is not a material"),
    ],
    ids=["passes", "disagrees", "missing-member", "not-an-attachment", "not-an-artifact", "repeated-id",
         "not-a-layer", "repeated-layer", "layers-not-a-list",
         "unknown-material", "blob-missing", "blob-extra", "blob-not-a-sha"],
)
def test_a_vector_that_disagrees_or_is_malformed_has_a_problem(tmp_path, value, problem):
    problems = material_vector_problems(vector_at(tmp_path, value), bundled_contract())
    assert problems == ([] if problem is None else [problem])


RENDERED = discover_rendered_vectors(contract_root())


def test_the_types_the_hub_renders_are_one_contract_file_and_the_reference_holds_them():
    assert [vector.name for vector in RENDERED] == ["converters"]
    assert rendered_vector_problems(RENDERED[0]) == []


def rendered_at(tmp_path, value):
    path = tmp_path / "fixtures" / "rendered_media_types" / "converters.json"
    path.parent.mkdir(parents=True)
    path.write_text(json.dumps(value), encoding="utf-8")
    (vector,) = discover_rendered_vectors(tmp_path)
    return vector


ODT = "application/vnd.oasis.opendocument.text"
HWP = "application/x-hwp"


@pytest.mark.parametrize(
    ("value", "problem"),
    [
        ({"types": sorted(RENDERED_MEDIA_TYPES)}, None),
        ({"types": sorted(RENDERED_MEDIA_TYPES | {ODT})},
         f"gives {json.dumps(sorted(RENDERED_MEDIA_TYPES), separators=(',', ':'))}, "
         f"the vector expects {json.dumps(sorted(RENDERED_MEDIA_TYPES | {ODT}), separators=(',', ':'))}"),
        ({"types": sorted(RENDERED_MEDIA_TYPES - {HWP})},
         f"gives {json.dumps(sorted(RENDERED_MEDIA_TYPES), separators=(',', ':'))}, "
         f"the vector expects {json.dumps(sorted(RENDERED_MEDIA_TYPES - {HWP}), separators=(',', ':'))}"),
        ({"types": sorted(RENDERED_MEDIA_TYPES, reverse=True)}, "types must be strings, sorted and each once"),
        ({"types": [*sorted(RENDERED_MEDIA_TYPES), ODT, ODT]}, "types must be strings, sorted and each once"),
        ({"types": [1]}, "types must be strings, sorted and each once"),
        ({"kinds": []}, "members must be exactly types"),
        ([], "a vector is a JSON object"),
    ],
    ids=["passes", "one-more-type", "one-type-fewer", "unsorted", "repeated", "not-a-string", "wrong-member", "not-an-object"],
)
def test_a_rendered_types_file_that_disagrees_or_is_malformed_has_a_problem(tmp_path, value, problem):
    assert rendered_vector_problems(rendered_at(tmp_path, value)) == ([] if problem is None else [problem])


def test_material_vectors_sit_directly_under_material(tmp_path):
    write_schema(tmp_path, "common/page", {"type": "integer"})
    for relative in (
        "material/deeper/case.json", "material/notes.txt",
        "rendered_media_types/deeper/converters.json", "rendered_media_types/notes.txt",
    ):
        path = tmp_path / "fixtures" / relative
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("{}", encoding="utf-8")
    assert layout_problems(tmp_path, Contract.load(tmp_path)) == [
        "fixtures/material/deeper: vectors sit directly under material",
        "fixtures/material/notes.txt: not a .json file",
        "fixtures/rendered_media_types/deeper: vectors sit directly under rendered_media_types",
        "fixtures/rendered_media_types/notes.txt: not a .json file",
    ]
