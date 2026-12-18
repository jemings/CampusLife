"""Revisions (#8 "PR6·PR7 계약" decision 9): which file of a course is a newer revision of another, found without a
provider.

Two file Attachments about lecture sessions of one course are a candidate pair when identify read them as the same
family (extract.formats: a PDF and its exported text are not one), their file name stems are alike (stem_similarity at
least STEM_SIMILARITY), both have a current extraction and their Blobs differ; the later Capture holds the newer file.
Two Captures made at the same instant (two files of one Capture) give no direction (#8 PR7a Fix 1 rule G): they are
compared, and nothing is proposed. lectures.plan_session plans a compare.revision job for each pair (candidates,
through queue_plan as every input's job is), its subject the newer Blob, its inputs (newer, older) and its params the
two extractions compared, so the same pair read the same way is one job_key whoever plans it, and a file read again is
compared again (rule H). The job reads both extractions and keeps the word shingles they share as a comparison
Artifact; when the shared ones are at least SHINGLE_OVERLAP of all and the direction is known, it proposes
`blob:<newer> supersedes blob:<older>` (D28: a Relation between Blobs), which the user accepts or dismisses as any
Suggestion.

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

from . import store, suggestions
from .db import Tx
from .extract import formats
from .jobs import Failed, Finished, Job, JobSpec, OutcomeCode, Pipeline
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .job_runner import JobContext

COMPARE = "compare.revision"
COMPARE_PIPELINE = Pipeline("compare.revision-1")
COMPARISON = "comparison"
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
    """A session file that can be compared: its Attachment, its Capture, the family identify read it as, and the id
    of its current extraction."""

    attachment: dict
    capture: dict
    family: str
    extraction: str | None = None

    @property
    def sha256(self) -> str:
        return self.attachment["blob_sha256"]


@dataclass(frozen=True)
class Pair:
    """Two files to compare. directed is false when their Captures were made at the same instant: then which is newer
    is not known, newer and older are only the order of their Blobs, and no supersedes is proposed (rule G)."""

    newer: File
    older: File
    directed: bool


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


def candidates(files: Iterable[File], of_session: Iterable[File]) -> list[Pair]:
    """The pairs with a file of the session in them, each once, in the order the session's files come."""
    files = list(files)
    pairs: dict[tuple[str, str], Pair] = {}
    for mine in of_session:
        for other in files:
            if other.sha256 == mine.sha256 or other.family != mine.family:
                continue
            if stem_similarity(mine.attachment.get("original_filename"), other.attachment.get("original_filename")) < STEM_SIMILARITY:
                continue
            directed = mine.capture["created_at"] != other.capture["created_at"]
            later = mine.capture["created_at"] > other.capture["created_at"] if directed else mine.sha256 > other.sha256
            newer, older = (mine, other) if later else (other, mine)
            pairs.setdefault((newer.sha256, older.sha256), Pair(newer, older, directed))
    return list(pairs.values())


def spec(pair: Pair) -> JobSpec:
    """The compare job of the pair: its params name the extraction of each Blob compared (rule H), and say so when
    the direction is not known."""
    extractions = {each.sha256: each.extraction for each in (pair.newer, pair.older)}
    params = {"extractions": extractions} if pair.directed else {"extractions": extractions, "undirected": True}
    return JobSpec(COMPARE, f"blob:{pair.newer.sha256}", (pair.newer.sha256, pair.older.sha256), params)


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
    """Compare the extractions its params name, keep the comparison, and propose the supersedes when the newer revises
    the older and which is newer is known."""
    from .lectures import _recorded

    newer, older = job.inputs
    named = job.params["extractions"]
    made = await context.db.read(lambda snap: [store.get(snap, EntityRef(Entity.ARTIFACT, named[sha])) for sha in (newer, older)])
    if any(each is None for each in made):
        return Failed("a file compared has no extraction any more", OutcomeCode.UNSUPPORTED)
    newer_shingles, older_shingles = (shingles(_text(context.blobs.path_of(each["content_blob"]))) for each in made)
    revision = revises(newer_shingles, older_shingles)
    known = not job.params.get("undirected", False)
    shared = len(newer_shingles & older_shingles)
    payload = {"revision": revision, "newer_known": known, "shingles_newer": len(newer_shingles), "shingles_older": len(older_shingles),
               "shingles_shared": shared}
    if known:
        text = f"The newer file {'revises the older file' if revision else 'is not a revision of the older file'}."
    else:
        said = "one revises the other" if revision else "neither revises the other"
        text = f"Both files were shared at the same instant, so which is newer is not known: {said}, and no supersedes is proposed."
    body = {"v": 1, "blocks": [{"id": _block_id(job.job_key, 0), "block_type": COMPARISON, "text": text,
                                "payload": payload, "refs": [_document(newer), _document(older)]}]}

    def propose(tx: Tx, artifact: dict) -> None:
        if not (revision and known):
            return
        relation = {"id": f"blob:{newer}|supersedes|blob:{older}", "from": f"blob:{newer}", "type": "supersedes", "to": f"blob:{older}"}
        try:
            suggestions.propose(tx, artifact["id"], "add_relation", relation, [_document(newer), _document(older)])
        except suggestions.InvalidSuggestion:
            return

    return await _recorded(context, job, COMPARISON, body, "artifact/body", route=None, then=propose)
