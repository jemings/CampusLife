"""The review vectors (#64 decision 6): how a Locator reads, and which rows make the Inbox; and the planner vectors
(#117 decision 2): on which days an Item's dates fall, and its reminders after or moved with its due time; and the card
vectors (#236 decision 4): what a note's blocks make cards of, and which of them have one.

fixtures/locator_text/<case>.json: {"locator": <locator/locator>, "text": "<what the Hub shows>"}
fixtures/inbox/<case>.json:
    {"rows": [{"entity", "id", "rev", "data"}, ...], "suggestions": [<id>, ...], "captures": [<id>, ...]}
fixtures/agenda/entries/<case>.json:
    {"items": [<item/item>, ...], "window": {"first", "last"}, "entries": [{"id", "role", "first", "last"}, ...]}
fixtures/reminders/late/<case>.json: {"due_at": <date value>|null, "reminders": <common/reminders>, "late": [...]}
fixtures/reminders/moved/<case>.json:
    {"reminders": <common/reminders>, "from": <date value>, "to": <date value>, "moved": <common/reminders>|null}
fixtures/done/progress.json: {"progress": [<common/progress>, ...]}, the progress of a done Item
fixtures/cards/<case>.json:
    {"artifact_id", "course_id": <id>|null, "blocks": [<artifact/body block>, ...], "cards": [<item/item>, ...],
     "expected": {"data": {<block id>: <the data of a create item>, ...}, "made": [<block id>, ...]}}

The Hub is the Python reference: review_admin.locator_text, inbox.compute, agenda.entries, item_form.late_reminders,
item_form.moved_with, cards.data_of and cards.made_of run over these files in its tests, and planner_admin.DONE is held to the done vector. Here the contract checks that each vector is well formed
and that its inputs are values the contract accepts.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import date
from pathlib import Path

from .contract import Contract
from .jsonio import NotStrictJson, read_strict
from .vector_dirs import OperationVector, discover_operation_vectors, operation_layout_problems
from .violations import Rule, RuleViolation, Violation, describe

LOCATOR_TEXT_DIR = "locator_text"
INBOX_DIR = "inbox"
DONE_DIR = "done"
CARDS_DIR = "cards"
FLAT_DIRS = (LOCATOR_TEXT_DIR, INBOX_DIR, DONE_DIR, CARDS_DIR)
AGENDA_DIR = "agenda"
REMINDERS_DIR = "reminders"
OPERATION_DIRS = {AGENDA_DIR: ("entries",), REMINDERS_DIR: ("late", "moved")}
REVIEW_DIRS = (*FLAT_DIRS, *OPERATION_DIRS)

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


def discover_done_vectors(root: Path) -> list[ReviewVector]:
    return _discover(root, DONE_DIR)


def discover_cards_vectors(root: Path) -> list[ReviewVector]:
    return _discover(root, CARDS_DIR)


def discover_entries_vectors(root: Path) -> list[OperationVector]:
    return discover_operation_vectors(root, AGENDA_DIR, ("entries",))


def discover_late_vectors(root: Path) -> list[OperationVector]:
    return discover_operation_vectors(root, REMINDERS_DIR, ("late",))


def discover_moved_vectors(root: Path) -> list[OperationVector]:
    return discover_operation_vectors(root, REMINDERS_DIR, ("moved",))


def review_layout_problems(root: Path) -> dict[Path, str]:
    problems: dict[Path, str] = {}
    for directory, operations in OPERATION_DIRS.items():
        problems |= operation_layout_problems(root, directory, operations)
    for directory in FLAT_DIRS:
        base = Path(root) / "fixtures" / directory
        for path in base.iterdir() if base.is_dir() else ():
            if path.is_dir():
                problems[path] = f"vectors sit directly under {directory}"
            elif path.suffix != ".json":
                problems[path] = "not a .json file"
    return problems


def _read(vector: ReviewVector | OperationVector, members: set[str]) -> tuple[dict | None, list[str]]:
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


ENTRY_ROLES = ("due", "happens", "opens", "session")
"""The roles of the Hub's agenda.Role but CLASS: a course's classes are expanded from its timetable, which the
time_rule vectors hold."""
ENTRIES_MEMBERS = {"items", "window", "entries"}
WINDOW_MEMBERS = {"first", "last"}
ENTRY_MEMBERS = {"id", "role", "first", "last"}


def _said(violations: list[Violation]) -> str:
    return ", ".join(describe(violation).strip() for violation in violations)


def _calendar_date(contract: Contract, value: object) -> date | None:
    """A calendar date YYYY-MM-DD as the contract writes a local_date's date; None for any other value."""
    if not isinstance(value, str) or contract.validate("common/local_date", {"date": value, "tz": "Asia/Seoul"}):
        return None
    return date.fromisoformat(value)


def _date_value_violations(contract: Contract, value: object) -> list[Violation]:
    """What an Item's date column holds: an instant, or a local_date (item/item date_value)."""
    return contract.validate("common/instant" if not isinstance(value, dict) else "common/local_date", value)


def _item_problems(contract: Contract, items: list) -> list[str]:
    problems, held = [], set()
    for index, item in enumerate(items):
        violations = contract.validate("item/item", item)
        if violations:
            problems.append(f"items {index}: not an Item: {_said(violations)}")
        elif item["kind"] == "course":
            problems.append(f"items {index}: a course's classes are the time_rule vectors', not these")
        elif item["id"] in held:
            problems.append(f"items {index} repeats {item['id']}")
        else:
            held.add(item["id"])
    return problems


def _window_problems(contract: Contract, window: object) -> list[str]:
    if not isinstance(window, dict) or set(window) != WINDOW_MEMBERS:
        return ["window members must be exactly first, last"]
    first, last = (_calendar_date(contract, window[end]) for end in ("first", "last"))
    problems = [f"window {end} must be a date YYYY-MM-DD" for end, day in (("first", first), ("last", last)) if day is None]
    if not problems and last < first:
        problems.append("window must not end before it starts")
    return problems


def _entry_problems(contract: Contract, index: int, entry: object, ids: set[str]) -> list[str]:
    if not isinstance(entry, dict) or set(entry) != ENTRY_MEMBERS:
        return [f"entries {index}: members must be exactly {', '.join(sorted(ENTRY_MEMBERS))}"]
    if entry["id"] not in ids:
        return [f"entries {index}: id {entry['id']} is not one of the items"]
    if entry["role"] not in ENTRY_ROLES:
        return [f"entries {index}: role must be one of {', '.join(ENTRY_ROLES)}"]
    first = _calendar_date(contract, entry["first"])
    if first is None:
        return [f"entries {index}: first must be a date YYYY-MM-DD"]
    last = entry["last"]
    if last is not None and ((day := _calendar_date(contract, last)) is None or day < first):
        return [f"entries {index}: last must be null or a date YYYY-MM-DD on or after first"]
    return []


def entries_vector_problems(vector: OperationVector, contract: Contract) -> list[str]:
    """Empty when the items are contract Items other than courses, once each, the window is a closed range of dates,
    and each entry is one date of one of the items: an entry's last day is null when its date has no end."""
    data, problems = _read(vector, ENTRIES_MEMBERS)
    if data is None:
        return problems
    if not isinstance(data["items"], list):
        return ["items must be a list"]
    problems = _item_problems(contract, data["items"]) + _window_problems(contract, data["window"])
    if problems:
        return problems
    if not isinstance(data["entries"], list):
        return ["entries must be a list"]
    ids, seen = {item["id"] for item in data["items"]}, set()
    for index, entry in enumerate(data["entries"]):
        entry_problems = _entry_problems(contract, index, entry, ids)
        if entry_problems:
            problems += entry_problems
        elif (entry["id"], entry["role"]) in seen:
            problems.append(f"entries {index} repeats the {entry['role']} of {entry['id']}")
        else:
            seen.add((entry["id"], entry["role"]))
    return problems


def _reminder_problems(contract: Contract, reminders: object) -> list[str]:
    violations = contract.validate("common/reminders", reminders)
    return [f"reminders are not reminders: {_said(violations)}"] if violations else []


def _in_order_of(listed: object, reminders: list) -> bool:
    """Whether listed holds some of reminders, each once, in the order reminders holds them."""
    if not isinstance(listed, list):
        return False
    remaining = iter(reminders)
    return all(any(moment == held for held in remaining) for moment in listed)


def late_vector_problems(vector: OperationVector, contract: Contract) -> list[str]:
    """Empty when due_at is null or a date value, reminders are reminders, and late picks some of them in their order."""
    data, problems = _read(vector, {"due_at", "reminders", "late"})
    if data is None:
        return problems
    if data["due_at"] is not None and (violations := _date_value_violations(contract, data["due_at"])):
        problems.append(f"due_at must be null or a date value: {_said(violations)}")
    problems += _reminder_problems(contract, data["reminders"])
    if not problems and not _in_order_of(data["late"], data["reminders"]):
        problems.append("late must be a list of the reminders in their order")
    return problems


def moved_vector_problems(vector: OperationVector, contract: Contract) -> list[str]:
    """Empty when from and to are date values, reminders are reminders, and moved is null or reminders, one to as many
    as reminders: two the move makes one are one."""
    data, problems = _read(vector, {"reminders", "from", "to", "moved"})
    if data is None:
        return problems
    for end in ("from", "to"):
        if violations := _date_value_violations(contract, data[end]):
            problems.append(f"{end} must be a date value: {_said(violations)}")
    problems += _reminder_problems(contract, data["reminders"])
    moved = data["moved"]
    if problems or moved is None:
        return problems
    violations = contract.validate("common/reminders", moved)
    if violations or not 1 <= len(moved) <= len(data["reminders"]):
        said = f": {_said(violations)}" if violations else ""
        problems.append(f"moved must be null or reminders, one to as many as reminders{said}")
    return problems


def done_vector_problems(vector: ReviewVector, contract: Contract) -> list[str]:
    """Empty when progress lists progress values, sorted and each once."""
    data, problems = _read(vector, {"progress"})
    if data is None:
        return problems
    progress = data["progress"]
    if (not isinstance(progress, list) or not progress or progress != sorted(set(progress), key=str)
            or any(contract.validate("common/progress", value) for value in progress)):
        return ["progress must be progress values, sorted and each once"]
    return []


CARDS_MEMBERS = {"artifact_id", "course_id", "blocks", "cards", "expected"}


def _create_violations(contract: Contract, data: object) -> list[Violation]:
    """What keeps the Hub from taking data as the data of a client's create of an Item."""
    some_id = "00000000-0000-4000-8000-000000000000"
    return contract.validate("mutation/mutation", {"mutation_id": some_id, "op": "create", "entity": "item", "id": some_id, "data": data})


def cards_vector_problems(vector: ReviewVector, contract: Contract) -> list[str]:
    """Empty when the blocks are those of an Artifact body, but for text not in NFC and payloads out of shape, which the
    rule is there to take, the cards are Items, once each, the data of each block is one a client may create, and made names blocks that make a card, in the
    order of the blocks."""
    data, problems = _read(vector, CARDS_MEMBERS)
    if data is None:
        return problems
    for member in ("artifact_id", "course_id"):
        if (member == "artifact_id" or data[member] is not None) and (violations := contract.validate("common/uuid", data[member])):
            problems.append(f"{member} is not an id: {_said(violations)}")
    violations = [each for each in contract.validate("artifact/body", {"v": 1, "blocks": data["blocks"]})
                  if not re.match(r"/blocks/\d+/payload", each.path) and each != RuleViolation(each.path, Rule.NFC)]
    if violations:
        problems.append(f"blocks are not an Artifact body's: {_said(violations)}")
    if not isinstance(data["cards"], list):
        return [*problems, "cards must be a list"]
    problems += [f"cards: {problem}" for problem in _item_problems(contract, data["cards"])]
    expected = data["expected"]
    if not isinstance(expected, dict) or set(expected) != {"data", "made"} or not isinstance(expected["data"], dict):
        return [*problems, "expected members must be exactly data, made"]
    if problems:
        return problems
    for block_id, made in expected["data"].items():
        if violations := _create_violations(contract, made):
            problems.append(f"expected data of {block_id} is not a create's: {_said(violations)}")
    offered = [block["id"] for block in data["blocks"] if block["id"] in expected["data"]]
    if len(offered) != len(expected["data"]):
        problems.append("expected data must be of the blocks, each once")
    if expected["made"] != [block_id for block_id in offered if block_id in expected["made"]]:
        problems.append("made must name blocks that make a card, in the order of the blocks")
    return problems
