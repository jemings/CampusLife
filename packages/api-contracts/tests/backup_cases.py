"""Random questions for the writer and the reader of a backup, answered by the reference (D54): what the fixtures of backup/fixtures, being examples, leave out.

    uv run python tests/backup_cases.py <directory> [--seed N] [--cases N]

Writes next.jsonl under directory, a case a line, in the form of backup/fixtures/next with the sizes of the requests beside it, and
read.jsonl in that of backup/fixtures/read and refused. It prints the seed and how often each answer came. The android workflow has apps/android/owner replay the lines
(BackupComparisonTest). A case is made from the seed and its number alone.
"""

from __future__ import annotations

import argparse
import json
import random
from collections import Counter
from pathlib import Path

from backup_repository import BACKUP, LIMITS, MANIFEST, ROWS, Refused, bundles, files_of, folders_of, next_backup, path_of, read

from campuslife_contracts import canonical_json

SEED = 312_003
CASES = 3_000
ENTITIES = ("item", "relation", "tag", "capture", "attachment", "quiz", "a_later_entity")
CREATED = {"item", "tag", "capture"}
"""Of these a backup always has the content they were made with, as the schema of a row says."""
KNOWN = {"item", "relation", "tag", "capture", "attachment"}
WRITTEN = [json.loads(path.read_text(encoding="utf-8"))["files"] for path in sorted((BACKUP / "fixtures" / "written").glob("*.json"))]

TEXTS = ("메모", "", "\"\\/\b\f\t", "줄\n바꿈", "\U0001f4d3 공책", "\ue000", "\u2028", "\u007f", "a" * 300, "true", "0")
NUMBERS = (0, -1, 2**53 + 1, 1.5, 1e16, 1e-7, 123456789012345680.0, 5e-324, 10**21, -0.0)
COMMITS = ("a" * 40, "b" * 40)


def _id(rng: random.Random, entity: str) -> str:
    some = f"{rng.choice('0123456789abcdef')}0000000-0000-4000-8000-{rng.randrange(40):012d}"
    return {"relation": f"item:{some}|about|item:{some}", "quiz": f"../퀴즈 \"{rng.randrange(20)}\"\\"}.get(entity, some)


def _sha(rng: random.Random) -> str:
    return f"{rng.randrange(16**8):064x}"


class Phone:
    """An owner whose tables go on from one write to the next."""

    def __init__(self, rng: random.Random):
        self.rng, self.seq, self.rows, self.created = rng, 0, {}, {}

    def write(self, text: str | None = None) -> None:
        rng = self.rng
        self.seq += 1
        there = [ref for ref, row in self.rows.items() if "data" in row]
        if there and rng.random() < 0.5:
            ref = rng.choice(there)
            if rng.random() < 0.4:
                self.rows[ref] = {"rev": self.seq, "purged_at": rng.choice((None, "2026-03-02T01:00:00.000Z"))}
                return
        else:
            entity = rng.choice(ENTITIES)
            ref = (entity, _id(rng, entity))
            if entity in CREATED or rng.random() < 0.2:
                self.created.setdefault(ref, _sha(rng))
        self.rows[ref] = {"rev": self.seq, "data": {"id": ref[1], "text": text or rng.choice(TEXTS), "more": [rng.choice(NUMBERS), {rng.choice(TEXTS): None, "b": True}]}}

    def lose(self) -> None:
        """A row is gone and nothing says so."""
        if len(self.rows) > 1:
            del self.rows[self.rng.choice([ref for ref, row in self.rows.items() if row["rev"] != self.seq])]

    def store(self) -> dict:
        named = [({"entity": entity, "id": id}, row) for (entity, id), row in self.rows.items()]
        return {
            "change_seq": self.seq,
            "entity_cache": [name | row for name, row in named if "data" in row],
            "tombstone": [name | row for name, row in named if "data" not in row],
            "created_content": [{"entity": entity, "id": id, "content_sha256": sha} for (entity, id), sha in self.created.items() if (entity, id) in self.rows],
        }


def _said(rng: random.Random) -> dict:
    said = {
        "hub_id": "20000000-0000-4000-8000-000000000001", "epoch": "20000000-0000-4000-8000-000000000002",
        "backed_up_at": rng.choice(("2026-03-02T00:00:00.000Z", "2026-03-09T12:30:00.123Z")), "device_name": rng.choice(("시험용 휴대폰", "a \"phone\"")),
    }
    return said | ({"made_repository_id": rng.choice((7, 2**53 - 1))} if rng.random() < 0.3 else {})


def _put(files: dict[str, str], path: str, text: str) -> None:
    """Puts a file in, and takes away what cannot be beside it: a file where its folder is to be, and the files of a folder at its place."""
    for other in [other for other in files if path.startswith(f"{other}/") or other.startswith(f"{path}/")]:
        del files[other]
    files[path] = text


def _touch(rng: random.Random, files: dict[str, str], whole: str) -> None:
    """What another program or a person can do to the files of a backup, whose manifest was whole."""
    rows = [path for path in files if path.startswith(ROWS)]
    manifest = files.get(MANIFEST)
    match rng.randrange(11):
        case 0 if rows:
            del files[rng.choice(rows)]
        case 1 if rows:
            files[rng.choice(rows)] += " "
        case 2:
            _put(files, ROWS + rng.choice((".DS_Store", "item/notes.txt", "item/00/a.json", "later/메모.txt", "item/00/x/y.txt")), "synthetic")
        case 3:
            _put(files, path_of(rng.choice(ENTITIES), str(rng.random())), "{}")
        case 4 if rows:  # a file where a folder is to be
            _put(files, rng.choice(rows).rsplit("/", rng.choice((1, 2)))[0], "synthetic")
        case 5 if rows:  # a folder where a file is to be
            _put(files, f"{rng.choice(rows)}/inner.txt", "synthetic")
        case 6:
            _put(files, rng.choice(("README.md", "campuslife/README.md", "campuslife/rowsy", "diary/rows/item.json", "campuslife.txt")), "synthetic")
        case 7 if manifest:
            del files[MANIFEST]
        case 8 if manifest:
            files[MANIFEST] = rng.choice((
                manifest[:-1], manifest.replace(",", ", ", 2), manifest.replace('"rows":', '"rows":0,"rows":'), manifest.replace('"format":1', '"format":1.0'), manifest.replace('"format":1', '"format":2'),
                manifest.replace('"format":1', '"format":0'), manifest.replace('"format":1', '"format":"2"'), '{"format":3}', "[]", "", manifest[:-1] + " " * LIMITS["manifest_bytes"] + "}",
                manifest[:-1] + ',"later":{"a":[1.5]}}', manifest[:-1] + ',"later":"e\u0301"}', manifest.replace("2026", "26"),
            ))
        case 9 if manifest:
            files[MANIFEST] = canonical_json(json.loads(whole) | {"change_seq": rng.randrange(60), "rows": rng.randrange(30)}).decode()
        case 10 if manifest:
            files[MANIFEST] = canonical_json(json.loads(whole) | {"epoch": "30000000-0000-4000-8000-000000000003"}).decode()


def case(seed: int, number: int) -> dict:
    rng = random.Random(f"{seed}/{number}")
    phone, said = Phone(rng), _said(rng)
    for _ in range(rng.choice((0, 1, 3, 10, 40))):
        phone.write()
    backed = {path: data.decode() for path, data in files_of(phone.store(), said).items()}
    head = {} if rng.random() < 0.1 else dict(backed)
    if rng.random() < 0.1:
        head = {"README.md": "synthetic"}
    large = number % 500
    for _ in range(rng.choice((0, 0, 0, 1, 2, 4)) if large > 1 else 0):
        _touch(rng, head, backed[MANIFEST])
    for _ in range(rng.choice((0, 0, 1, 2, 12))):
        phone.write()
    if large > 1 and rng.random() < 0.15:
        phone.lose()
    if large == 0:
        for _ in range(1_300):
            phone.write()
    if large == 1:
        for length in rng.choices((1_000, 300_000, 600_000, 1_100_000), k=9):
            phone.write("가" * (length // 3))
    manifest = said | ({"device_name": "새 이름", "backed_up_at": "2026-04-01T00:00:00.000Z"} if rng.random() < 0.5 else {})
    commit, over = rng.choice(COMMITS) if head else None, rng.choice((None, None, *COMMITS))
    asked = {"about": f"next/{number}", "commit": commit, "head": head, "over": over, "store": phone.store(), "manifest": manifest}
    store = phone.store()
    try:
        sent = next_backup(commit, {path: text.encode() for path, text in head.items()}, store, manifest, over) if head else next_backup("", {}, store, manifest)
    except Refused as why:
        return asked | {"reason": why.reason}
    rows = folders_of(files_of(store, manifest)).get("campuslife", {}).get("rows")
    return asked | {
        "sent": sent and {path: data if data is None else data.decode() for path, data in sent.items()}, "rows_tree": rows and rows[1],
        "bundles": [len(bundle) for bundle in bundles(sent or {})],
    }


def _rows_in(files: dict[str, str]) -> list[str]:
    return [path for path, text in files.items() if path.startswith(ROWS) and path.endswith(".json") and text.startswith('{"') and text.endswith("}")]


def _break(rng: random.Random, files: dict[str, str]) -> None:
    """What makes one row another than its phone wrote."""
    path = rng.choice(_rows_in(files))
    text = files[path]
    row = json.loads(text)
    match rng.randrange(9):
        case 0:
            files[path] = canonical_json(row | {"rev": rng.randrange(60)}).decode()
        case 1:
            files[path] = canonical_json({name: value for name, value in row.items() if name != rng.choice(sorted(row))}).decode()
        case 2:
            files[path] = text.replace('"deleted":', '"deleted":true,"deleted":')
        case 3:
            files[path] = text.replace("메모", "메\n모").replace('"rev":', '"rev": ')
        case 4:
            files[path] = canonical_json(row | {"data": row.get("data", {}) | {"rev": rng.choice((row["rev"], float(row["rev"]), str(row["rev"]), 0))}}).decode()
        case 5:
            files[path] = canonical_json(row | {"later": [1.5], "purged_at": "2026-03-02T01:00:00.000Z"}).decode()
        case 6:
            files[path] = canonical_json(row | {"id": rng.choice(("e\u0301", "é", "x" * 251, ""))}).decode()
        case 7:
            del files[path]
            files[rng.choice((path.replace("/rows/", "/rows/later/"), path.replace(".json", ".txt"), f"{path}.json", path.replace("/rows/", "/rows/../rows/")))] = text
        case 8:
            files[path] = json.dumps(row, ensure_ascii=rng.random() < 0.5, indent=rng.choice((None, 1)))


def read_case(seed: int, number: int) -> dict:
    rng = random.Random(f"read/{seed}/{number}")
    phone = Phone(rng)
    for _ in range(rng.choice((0, 1, 3, 10, 40))):
        phone.write(rng.choice((None, "메모")))
    for entity, id in phone.rows:
        if entity in KNOWN:  # the data of these has a schema, which one of this generator does not fit
            phone.rows[entity, id].pop("data", None)
            phone.rows[entity, id].setdefault("purged_at", None)
    # Of the entities with a schema the rows are those of the fixtures.
    files = dict(rng.choice(WRITTEN)) if rng.random() < 0.3 else {path: data.decode() for path, data in files_of(phone.store(), _said(rng)).items()}
    whole = files[MANIFEST]
    for _ in range(rng.choice((0, 0, 0, 0, 0, 1, 2))):
        _touch(rng, files, whole)
    if rng.random() < 0.4 and _rows_in(files):
        _break(rng, files)
    asked = {"about": f"read/{number}", "files": files}
    try:
        return asked | {"store": read({path: text.encode() for path, text in files.items()})}
    except Refused as why:
        return asked | {"reason": why.reason, "path": why.path}


def answer(asked: dict) -> str:
    if "store" in asked and "files" in asked:
        return "read"
    if "reason" in asked:
        return asked["reason"]
    if asked["sent"] is None:
        return "nothing"
    return "takes away" if None in asked["sent"].values() else "writes"


def main(arguments: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--seed", type=int, default=SEED)
    parser.add_argument("--cases", type=int, default=CASES)
    given = parser.parse_args(arguments)
    given.directory.mkdir(parents=True, exist_ok=True)
    counts: Counter[str] = Counter()
    for name, make in (("next", case), ("read", read_case)):
        with (given.directory / f"{name}.jsonl").open("w", encoding="utf-8", newline="\n") as out:
            for number in range(given.cases):
                asked = make(given.seed, number)
                counts[f"{name}: {answer(asked)}"] += 1
                out.write(json.dumps(asked, ensure_ascii=False) + "\n")
    print(f"seed {given.seed}")
    print(dict(sorted(counts.items())))


if __name__ == "__main__":
    main()
