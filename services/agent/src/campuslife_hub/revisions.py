"""Revisions (#8 "PR6·PR7 계약" decision 9): which file of a course is a newer revision of another, found without a
provider.

Two file Attachments about lecture sessions of one course are a candidate pair when identify read them as the same
family (extract.formats: a PDF and its exported text are not one), their file name stems are alike (stem_similarity at
least STEM_SIMILARITY), both have a current extraction and their Blobs differ; the later Capture holds the newer file.
lectures.plan_session plans a compare.revision job for each pair (candidates, through queue_plan as every input's job
is), its subject the newer Blob and its inputs (newer, older), so the same pair is one job_key whoever plans it. The
job reads both extractions and keeps the word shingles they share as a comparison Artifact; when the shared ones are
at least SHINGLE_OVERLAP of all, it proposes `blob:<newer> supersedes blob:<older>` (D28: a Relation between Blobs),
which the user accepts or dismisses as any Suggestion.

The thresholds are not measured (측정하지 않음): how often they find a revision that is not one, or miss one, is
[사내] #138 item 12.
"""

from __future__ import annotations

import difflib
import hashlib
import json
import unicodedata
from collections.abc import Iterable
from dataclasses import dataclass
from pathlib import Path
from typing import TYPE_CHECKING

from campuslife_contracts import canonical_json

from . import artifacts, suggestions
from .db import Tx
from .extract import formats
from .jobs import Failed, Finished, Job, JobSpec, OutcomeCode, Pipeline

if TYPE_CHECKING:
    from .job_runner import JobContext

COMPARE = "compare.revision"
COMPARE_PIPELINE = Pipeline("compare.revision-1")
COMPARISON = "comparison"
EXTRACTION = "extraction"
UNREAD_BLOCK_TYPES = frozenset({"media_info", "archive_listing"})
"""Blocks that say what a file holds rather than what it says (as the note leaves them out)."""

STEM_SIMILARITY = 0.6
"""Not measured: how alike two file name stems are (difflib's ratio of the folded stems) to compare the files."""
SHINGLE_WORDS = 3
"""Not measured: the words of one shingle."""
SHINGLE_OVERLAP = 0.5
"""Not measured: the shingles two extractions share, of all either has, for the newer to revise the older."""
SHINGLE_TEXT_CHARS = 200_000
"""Not measured: the text of an extraction read for its shingles, so a long file costs no more than this."""


@dataclass(frozen=True)
class File:
    """A session file that can be compared: its Attachment, its Capture, and the family identify read it as."""

    attachment: dict
    capture: dict
    family: str

    @property
    def sha256(self) -> str:
        return self.attachment["blob_sha256"]

    @property
    def order(self) -> tuple[str, str, str]:
        return (self.capture["created_at"], self.capture["id"], self.attachment["id"])


def family(detected_mime: str) -> str:
    """The family identify reports for a type (extract.formats), the type itself for one the table does not know."""
    known = formats.BY_MEDIA_TYPE.get(detected_mime)
    return detected_mime if known is None else known.family


def stem(filename: str | None) -> str:
    """The file name without its extension, NFC and casefolded, its letters and digits only."""
    name = unicodedata.normalize("NFC", filename or "").replace("\\", "/").rsplit("/", 1)[-1]
    base, dot, _ = name.rpartition(".")
    folded = (base if dot and base else name).casefold()
    return "".join(char for char in folded if unicodedata.category(char)[0] in "LN")


def stem_similarity(one: str | None, other: str | None) -> float:
    first, second = stem(one), stem(other)
    if not first or not second:
        return 0.0
    return difflib.SequenceMatcher(None, first, second, autojunk=False).ratio()


def candidates(files: Iterable[File], of_session: Iterable[File]) -> list[tuple[File, File]]:
    """The (newer, older) pairs with a file of the session in them, each once, in the order the session's files come."""
    files = list(files)
    pairs: dict[tuple[str, str], tuple[File, File]] = {}
    for mine in of_session:
        for other in files:
            if other.sha256 == mine.sha256 or other.family != mine.family:
                continue
            if stem_similarity(mine.attachment.get("original_filename"), other.attachment.get("original_filename")) < STEM_SIMILARITY:
                continue
            newer, older = (mine, other) if mine.order > other.order else (other, mine)
            pairs.setdefault((newer.sha256, older.sha256), (newer, older))
    return list(pairs.values())


def spec(newer: str, older: str) -> JobSpec:
    return JobSpec(COMPARE, f"blob:{newer}", (newer, older), {})


def _text(path: Path) -> str:
    body = json.loads(path.read_bytes())
    text = "\n".join(
        block["text"] for block in body.get("blocks", ())
        if isinstance(block.get("text"), str) and block.get("block_type") not in UNREAD_BLOCK_TYPES
    )
    return text[:SHINGLE_TEXT_CHARS]


def shingles(text: str) -> frozenset[tuple[str, ...]]:
    """The runs of SHINGLE_WORDS words of the text, NFC and casefolded; a shorter text is one shingle of its words."""
    words = unicodedata.normalize("NFC", text).casefold().split()
    if len(words) < SHINGLE_WORDS:
        return frozenset({tuple(words)}) if words else frozenset()
    return frozenset(tuple(words[at:at + SHINGLE_WORDS]) for at in range(len(words) - SHINGLE_WORDS + 1))


def revises(newer: frozenset, older: frozenset) -> bool:
    union = len(newer | older)
    return union > 0 and len(newer & older) >= SHINGLE_OVERLAP * union


def _document(sha256: str) -> dict:
    return {"v": 1, "kind": "document", "blob": sha256}


def _block_id(job_key: str, ordinal: int) -> str:
    return hashlib.sha256(canonical_json([job_key, ordinal])).hexdigest()


async def compare(job: Job, context: JobContext) -> Finished:
    """Compare the newer file's extraction with the older's, keep the comparison, and propose the supersedes when the
    newer revises the older."""
    from .lectures import _recorded

    newer, older = job.inputs
    made = await context.db.read(lambda snap: [artifacts.current(snap, f"blob:{sha}", EXTRACTION) for sha in (newer, older)])
    if any(each is None for each in made):
        return Failed("a file compared has no extraction any more", OutcomeCode.UNSUPPORTED)
    newer_shingles, older_shingles = (shingles(_text(context.blobs.path_of(each["content_blob"]))) for each in made)
    revision = revises(newer_shingles, older_shingles)
    shared = len(newer_shingles & older_shingles)
    payload = {"revision": revision, "shingles_newer": len(newer_shingles), "shingles_older": len(older_shingles), "shingles_shared": shared}
    said = "revises the older file" if revision else "is not a revision of the older file"
    body = {"v": 1, "blocks": [{"id": _block_id(job.job_key, 0), "block_type": COMPARISON, "text": f"The newer file {said}.",
                                "payload": payload, "refs": [_document(newer), _document(older)]}]}

    def propose(tx: Tx, artifact: dict) -> None:
        if not revision:
            return
        relation = {"id": f"blob:{newer}|supersedes|blob:{older}", "from": f"blob:{newer}", "type": "supersedes", "to": f"blob:{older}"}
        try:
            suggestions.propose(tx, artifact["id"], "add_relation", relation, [_document(newer), _document(older)])
        except suggestions.InvalidSuggestion:
            return

    return await _recorded(context, job, COMPARISON, body, "artifact/body", route=None, then=propose)
