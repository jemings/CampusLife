"""The review vectors (#64 decision 6): how a Locator reads, and which rows make the Inbox.

fixtures/locator_text/<case>.json: {"locator": <locator/locator>, "text": "<what the Hub shows>"}
fixtures/inbox/<case>.json:
    {"rows": [{"entity", "id", "rev", "data"}, ...], "suggestions": [<id>, ...], "captures": [<id>, ...]}

The Hub is the Python reference: review_admin.locator_text and inbox.compute run over these files in its tests. Here
the contract checks that each vector is well formed and that its inputs are rows the contract accepts.
"""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path

from .contract import Contract
from .jsonio import NotStrictJson, read_strict
from .violations import describe

LOCATOR_TEXT_DIR = "locator_text"
INBOX_DIR = "inbox"
REVIEW_DIRS = (LOCATOR_TEXT_DIR, INBOX_DIR)

ROW_SCHEMAS = {
    "suggestion": "suggestion/suggestion",
    "capture": "capture/capture",
    "attachment": "capture/attachment",
    "relation": "relation/relation",
    "item": "item/item",
}
"""The entities an inbox vector's rows may hold: the four the Inbox reads, and Items beside them."""
ROW_MEMBERS = {"entity", "id", "rev", "data"}
INBOX_MEMBERS = {"rows", "suggestions", "captures"}
LISTED_ENTITY = {"suggestions": "suggestion", "captures": "capture"}


@dataclass(frozen=True)
class ReviewVector:
    name: str
    path: Path


def _discover(root: Path, directory: str) -> list[ReviewVector]:
    return [ReviewVector(path.stem, path) for path in sorted((Path(root) / "fixtures" / directory).glob("*.json"))]


def discover_locator_text_vectors(root: Path) -> list[ReviewVector]:
    return _discover(root, LOCATOR_TEXT_DIR)


def discover_inbox_vectors(root: Path) -> list[ReviewVector]:
    return _discover(root, INBOX_DIR)


def review_layout_problems(root: Path) -> dict[Path, str]:
    problems: dict[Path, str] = {}
    for directory in REVIEW_DIRS:
        base = Path(root) / "fixtures" / directory
        for path in base.iterdir() if base.is_dir() else ():
            if path.is_dir():
                problems[path] = f"vectors sit directly under {directory}"
            elif path.suffix != ".json":
                problems[path] = "not a .json file"
    return problems


def _read(vector: ReviewVector, members: set[str]) -> tuple[dict | None, list[str]]:
    try:
        data = read_strict(vector.path)
    except NotStrictJson as error:
        return None, [f"not strict JSON: {error}"]
    if not isinstance(data, dict):
        return None, ["a vector is a JSON object"]
    if set(data) != members:
        return None, [f"members must be exactly {', '.join(sorted(members))}"]
    return data, []


def locator_text_vector_problems(vector: ReviewVector, contract: Contract) -> list[str]:
    """Empty when the vector holds a Locator the contract accepts and the text it reads as."""
    data, problems = _read(vector, {"locator", "text"})
    if data is None:
        return problems
    violations = contract.validate("locator/locator", data["locator"])
    if violations:
        problems.append(f"locator is not a Locator: {', '.join(map(describe, violations))}")
    if not (isinstance(data["text"], str) and data["text"]):
        problems.append("text must be a non-empty string")
    return problems


def _row_problems(contract: Contract, index: int, row: object) -> list[str]:
    if not isinstance(row, dict) or set(row) != ROW_MEMBERS:
        return [f"rows {index}: members must be exactly {', '.join(sorted(ROW_MEMBERS))}"]
    if row["entity"] not in ROW_SCHEMAS:
        return [f"rows {index}: entity {row['entity']} is not one an Inbox reads beside"]
    rev = row["rev"]
    if not (isinstance(rev, int) and not isinstance(rev, bool) and rev >= 0):
        return [f"rows {index}: rev must be a non-negative integer"]
    violations = contract.validate(ROW_SCHEMAS[row["entity"]], row["data"])
    if violations:
        return [f"rows {index}: data is not a {row['entity']}: {', '.join(map(describe, violations))}"]
    if row["data"]["id"] != row["id"]:
        return [f"rows {index}: id is not its data's id"]
    return []


def inbox_vector_problems(vector: ReviewVector, contract: Contract) -> list[str]:
    """Empty when the rows are contract rows a cache could hold, one per (entity, id) and each at its own rev, and the
    expected lists name rows of their entity once each."""
    data, problems = _read(vector, INBOX_MEMBERS)
    if data is None:
        return problems
    rows = data["rows"]
    if not isinstance(rows, list):
        return ["rows must be a list"]
    held: set[tuple[str, str]] = set()
    revs: set[int] = set()
    for index, row in enumerate(rows):
        row_problems = _row_problems(contract, index, row)
        if row_problems:
            problems += row_problems
        elif (row["entity"], row["id"]) in held:
            problems.append(f"rows {index} repeats {row['entity']} {row['id']}")
        elif row["rev"] in revs:
            problems.append(f"rows {index} repeats rev {row['rev']}")
        else:
            held.add((row["entity"], row["id"]))
            revs.add(row["rev"])
    if problems:
        return problems
    for member, entity in LISTED_ENTITY.items():
        listed = data[member]
        if not isinstance(listed, list):
            problems.append(f"{member} must be a list")
            continue
        problems += [f"{member} names {identifier}, not a {entity} row" for identifier in listed
                     if (entity, identifier) not in held]
        problems += [f"{member} repeats {identifier}" for identifier in sorted(set(listed))
                     if isinstance(identifier, str) and listed.count(identifier) > 1]
    return problems
