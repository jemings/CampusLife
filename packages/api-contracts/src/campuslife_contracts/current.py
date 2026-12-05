"""Which Artifact is current for its subject and type (D9, #8 decision 4), and its golden vectors.

fixtures/current/pick/<case>.json:
    {"artifacts": [<artifact/artifact>, ...], "subject_ref": <entity_ref>, "artifact_type": <name>,
     "expected": <id> | null}
"""

from __future__ import annotations

from collections.abc import Iterable

from .contract import Contract, schema_uri
from .ecma import ecma_search
from .jsonio import NotStrictJson, read_strict
from .vector_dirs import OperationVector, discover_operation_vectors, operation_layout_problems
from .violations import describe

CURRENT_DIR = "current"
OPERATIONS = ("pick",)
MEMBERS = {"artifacts", "subject_ref", "artifact_type", "expected"}


def current_artifact(artifacts: Iterable[dict], subject_ref: str, artifact_type: str) -> dict | None:
    """Of the live Artifacts of artifact_type about subject_ref, the one whose (created_at, id) is greatest; None when
    there is none. A purged Artifact is not among them: a client drops it with its tombstone and the Hub with its row.

    created_at is an instant, whose one fixed form (YYYY-MM-DDTHH:MM:SS.sssZ) orders as text the way it orders in time,
    and an id is lowercase hex, so both compare as text.
    """
    return max(
        (artifact for artifact in artifacts
         if artifact["subject_ref"] == subject_ref and artifact["artifact_type"] == artifact_type),
        key=lambda artifact: (artifact["created_at"], artifact["id"]),
        default=None,
    )


def discover_current_vectors(root) -> list[OperationVector]:
    return discover_operation_vectors(root, CURRENT_DIR, OPERATIONS)


def current_layout_problems(root) -> dict:
    return operation_layout_problems(root, CURRENT_DIR, OPERATIONS)


def _input_problems(contract: Contract, data: dict) -> list[str]:
    artifacts = data["artifacts"]
    if not isinstance(artifacts, list):
        return ["artifacts must be a list"]
    problems = []
    seen = set()
    for index, artifact in enumerate(artifacts):
        violations = contract.validate("artifact/artifact", artifact)
        if violations:
            problems.append(f"artifacts {index} is not an Artifact: {', '.join(map(describe, violations))}")
        elif artifact["id"] in seen:
            problems.append(f"artifacts {index} repeats an id")
        else:
            seen.add(artifact["id"])
    if contract.validate("common/entity_ref", data["subject_ref"]):
        problems.append("subject_ref is not an entity_ref")
    artifact_type = contract.registry.contents(schema_uri("artifact/artifact"))["properties"]["artifact_type"]
    if not (isinstance(data["artifact_type"], str) and ecma_search(artifact_type["pattern"], data["artifact_type"])):
        problems.append("artifact_type is not an artifact_type")
    if data["expected"] is not None and contract.validate("common/uuid", data["expected"]):
        problems.append("expected is neither null nor a uuid")
    return problems


def _shown(identifier: str | None) -> str:
    return "null" if identifier is None else identifier


def current_vector_problems(vector: OperationVector, contract: Contract) -> list[str]:
    """Empty when current_artifact picks the vector's expected Artifact; contract judges the rows it picks from."""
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
    picked = current_artifact(data["artifacts"], data["subject_ref"], data["artifact_type"])
    actual = None if picked is None else picked["id"]
    if actual != data["expected"]:
        return [f"{vector.operation} gives {_shown(actual)}, the vector expects {_shown(data['expected'])}"]
    return []
