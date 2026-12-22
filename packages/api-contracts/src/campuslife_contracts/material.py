"""What a client opens for an Attachment (#76 decision 1), and its golden vectors.

fixtures/material/<case>.json:
    {"attachment": <capture/attachment>, "artifacts": [<artifact/artifact>, ...],
     "layers": [<annotation_layer/annotation_layer>, ...], "expected": {"material": <material>, "blob": <sha256>}}
blob is there exactly for the materials that open a Blob: original and rendition.

fixtures/rendered_media_types/converters.json:
    {"types": [<detected_mime>, ...]}
the types a Hub converter renders to PDF, sorted, each once: the one list every language's constant is held to.
"""

from __future__ import annotations

from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path

from .contract import Contract
from .current import current_artifact
from .jsonio import NotStrictJson, canonical_json, read_strict
from .violations import describe

MATERIAL_DIR = "material"
RENDERED_DIR = "rendered_media_types"
MEMBERS = {"attachment", "artifacts", "layers", "expected"}

PDF = "application/pdf"
RENDITION = "rendition"
RENDERED_MEDIA_TYPES = frozenset({
    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
    "application/vnd.openxmlformats-officedocument.presentationml.presentation",
    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
    "application/msword",
    "application/vnd.ms-powerpoint",
    "application/vnd.ms-excel",
    "application/x-hwp",
    "application/hwp+zip",
})
"""The detected types a Hub converter renders to PDF (FILE-INGESTION §5, D31), as fixtures/rendered_media_types lists
them; the Hub's tests hold its converters to this set. A client tells a file of these types that waits for its rendition
from one no rendition is coming for."""

OPENING = {"original", "rendition"}
WAITING = {"no_rendition", "unsupported", "identifying"}


def _to_open(artifacts: Iterable[dict], layers: Iterable[dict], subject_ref: str) -> dict | None:
    """The rendition of subject_ref to open: the current one of those written on, or of all when none is."""
    renditions = list(artifacts)
    written_on = {layer["target_blob_sha256"] for layer in layers if layer["has_ink"] and "adopted_by" not in layer}
    with_ink = [artifact for artifact in renditions if artifact["content_blob"] in written_on]
    return current_artifact(with_ink, subject_ref, RENDITION) or current_artifact(renditions, subject_ref, RENDITION)


def material(attachment: dict, artifacts: Iterable[dict], layers: Iterable[dict]) -> dict:
    """What opens for attachment, given the Artifacts and the annotation layers a client holds.

    A PDF the Hub detected is its own original. Otherwise a rendition of the Attachment's Blob opens, whatever the type:
    a newer Hub may render more. It is the current one, as current_artifact picks it (#8 decision 4), of those a layer
    with ink is written on, so a newer rendition does not hide the handwriting (#17 decision 4); and of all of them when
    no layer has ink there. A sibling counts like any other, and an adopted layer does not: its copy is on the same PDF,
    and counts until its strokes are erased (#17 decision 14). A caller without layers says so. Without a rendition, an
    Attachment the Hub has not identified yet is identifying (a declared type is the sender's word, not the bytes), one
    of a type the Hub renders has no rendition yet, and any other is unsupported.
    """
    detected = attachment.get("detected_mime")
    sha256 = attachment["blob_sha256"]
    if detected == PDF:
        return {"material": "original", "blob": sha256}
    rendition = _to_open(artifacts, layers, f"blob:{sha256}")
    if rendition is not None:
        return {"material": "rendition", "blob": rendition["content_blob"]}
    if detected is None:
        return {"material": "identifying"}
    if detected in RENDERED_MEDIA_TYPES:
        return {"material": "no_rendition"}
    return {"material": "unsupported"}


@dataclass(frozen=True)
class MaterialVector:
    name: str
    path: Path


def discover_material_vectors(root: Path) -> list[MaterialVector]:
    return [MaterialVector(path.stem, path) for path in sorted((Path(root) / "fixtures" / MATERIAL_DIR).glob("*.json"))]


def discover_rendered_vectors(root: Path) -> list[MaterialVector]:
    return [MaterialVector(path.stem, path) for path in sorted((Path(root) / "fixtures" / RENDERED_DIR).glob("*.json"))]


def material_layout_problems(root: Path) -> dict[Path, str]:
    problems: dict[Path, str] = {}
    for directory in (MATERIAL_DIR, RENDERED_DIR):
        base = Path(root) / "fixtures" / directory
        for path in base.iterdir() if base.is_dir() else ():
            if path.is_dir():
                problems[path] = f"vectors sit directly under {directory}"
            elif path.suffix != ".json":
                problems[path] = "not a .json file"
    return problems


def _is_material(contract: Contract, expected: object) -> bool:
    if not isinstance(expected, dict):
        return False
    kind = expected.get("material")
    if kind in OPENING:
        return set(expected) == {"material", "blob"} and not contract.validate("common/sha256", expected["blob"])
    return kind in WAITING and set(expected) == {"material"}


def _row_problems(contract: Contract, rows: object, member: str, schema_id: str, name: str) -> list[str]:
    if not isinstance(rows, list):
        return [f"{member} must be a list"]
    problems, seen = [], set()
    for index, row in enumerate(rows):
        violations = contract.validate(schema_id, row)
        if violations:
            problems.append(f"{member} {index} is not {name}: {', '.join(map(describe, violations))}")
        elif row["id"] in seen:
            problems.append(f"{member} {index} repeats an id")
        else:
            seen.add(row["id"])
    return problems


def _input_problems(contract: Contract, data: dict) -> list[str]:
    problems = []
    violations = contract.validate("capture/attachment", data["attachment"])
    if violations:
        problems.append(f"attachment is not an Attachment: {', '.join(map(describe, violations))}")
    problems += _row_problems(contract, data["artifacts"], "artifacts", "artifact/artifact", "an Artifact")
    problems += _row_problems(contract, data["layers"], "layers", "annotation_layer/annotation_layer", "a layer")
    if not _is_material(contract, data["expected"]):
        problems.append("expected is not a material")
    return problems


def material_vector_problems(vector: MaterialVector, contract: Contract) -> list[str]:
    """Empty when material gives what the vector expects; contract judges the rows it reads."""
    try:
        data = read_strict(vector.path)
    except NotStrictJson as error:
        return [f"not strict JSON: {error}"]
    if not isinstance(data, dict):
        return ["a vector is a JSON object"]
    if set(data) != MEMBERS:
        return [f"members must be exactly {', '.join(sorted(MEMBERS))}"]
    problems = _input_problems(contract, data)
    if problems:
        return problems
    actual = material(data["attachment"], data["artifacts"], data["layers"])
    if actual != data["expected"]:
        shown = canonical_json(actual).decode()
        return [f"gives {shown}, the vector expects {canonical_json(data['expected']).decode()}"]
    return []


def rendered_vector_problems(vector: MaterialVector) -> list[str]:
    """Empty when RENDERED_MEDIA_TYPES holds exactly the types the file lists."""
    try:
        data = read_strict(vector.path)
    except NotStrictJson as error:
        return [f"not strict JSON: {error}"]
    if not isinstance(data, dict):
        return ["a vector is a JSON object"]
    if set(data) != {"types"}:
        return ["members must be exactly types"]
    types = data["types"]
    if not isinstance(types, list) or not all(isinstance(value, str) for value in types) or types != sorted(set(types)):
        return ["types must be strings, sorted and each once"]
    if set(types) != RENDERED_MEDIA_TYPES:
        shown = canonical_json(sorted(RENDERED_MEDIA_TYPES)).decode()
        return [f"gives {shown}, the vector expects {canonical_json(types).decode()}"]
    return []
