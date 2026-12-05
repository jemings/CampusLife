"""The layout every operation vector directory shares: fixtures/<dir>/<operation>/<case>.json and nothing else."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path


@dataclass(frozen=True)
class OperationVector:
    operation: str
    name: str
    path: Path


def discover_operation_vectors(root: Path, directory: str, operations: Sequence[str]) -> list[OperationVector]:
    base = Path(root) / "fixtures" / directory
    return [
        OperationVector(operation, path.stem, path)
        for operation in operations
        for path in sorted((base / operation).glob("*.json"))
    ]


def operation_layout_problems(root: Path, directory: str, operations: Sequence[str]) -> dict[Path, str]:
    base = Path(root) / "fixtures" / directory
    problems: dict[Path, str] = {}
    for entry in base.iterdir() if base.is_dir() else ():
        if entry.name not in operations or not entry.is_dir():
            problems[entry] = f"not one of {', '.join(operations)}"
            continue
        for path in entry.iterdir():
            if path.is_dir():
                problems[path] = f"vectors sit directly under {entry.name}"
            elif path.suffix != ".json":
                problems[path] = "not a .json file"
    return problems
