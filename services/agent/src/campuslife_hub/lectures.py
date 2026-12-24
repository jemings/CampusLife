"""Lecture sessions (#8; decisions 1, 2, 3, 6, 7, 12, 13, 14 and 15, and PR6a–6d): what the Hub makes of the recordings,
photos and files about a lecture_session Item.

Each audio_segment Blob is transcribed by a job of its own (transcribe.segment): ffmpeg decodes it, audio.pieces cuts
it into 30-60 s pieces at its pauses, each piece goes to speech recognition, and its transcript Artifact, subject the
segment's Blob, holds one paragraph block per piece with that piece's span of the segment. Each photo Blob is
described by a job of its own (see.photo): a JPEG goes without its APP1 segments, and its image_description Artifact
holds one block resting on the whole image. Once every one of those jobs about a session has ended, the session's note
(lecture.note) is written in one call (an input whose job awaits the user's approval has not ended, #189; one held back
by its policy or a setting has): the prompt holds the blocks of their current Artifacts that the note's
provider may take, each named by an alias, the recordings' and photos' first and then the files' (PR6a decision 4), up
to NOTE_PROMPT_CHARS; the model cites aliases, and the Hub turns each it held into Locators, a
place on a recording anchored by its Capture when the Capture has a timeline. Its lecture_note Artifact and the
assignments and exams it proposes are recorded in one transaction.

plan_session converges (decision 3): it plans a job for each input that has none, reuses each input's latest job
otherwise, and plans the note from what those jobs made, so planning again plans nothing new until an input changes.
The note names each Artifact it reads by id, in its params and in its call, never by its content Blob: equal bodies
(every empty photo description) are one Blob (D2), which would tie sessions together. Its input_hashes are the Blobs
those Artifacts are about, so its policy and a purge follow the recordings and photos it was made of.
A file (role file or text) about the session is an input too (PR6a decision 3): the file pipeline reads it (Files, which
Lectures is given), and the note reads the text blocks of its current extraction, each labelled with the file's name
and page. The note waits while any file is still being read: its reading state is the file pipeline's own
(Files.status, which is files.source_status), and the end of identify or of any reader plans the session again.
A file whose extraction found pages without a text layer (a scanned PDF) has those pages read by a vision model
(ocr.pdf, decision 6; ocr_spec): the extractor child draws each page as a PNG, the Hub sends it through the gateway as
SEE, keeping each page read in the job's work directory so a retry or an approval sends only the pages left, and the
ocr Artifact, subject the PDF's Blob, holds a page block for each page read. The note waits for it while it is queued,
running or awaiting the user's approval, and reads its blocks after the file's text; one held back by the file's
policy or for want of a provider has ended, and the note reads the file's text without the pages (#189 decision 2). A file identify reads as a JPEG or a PNG is seen as a photo is (PR6c decision 7), and one
it reads as audio is heard as a recording segment is (PR6d decision 2), by the same job, anchored on its Blob: its
transcript's spans are of the file, which is no recording of the lecture, and the note labels them (audio file NAME).
It runs when a Capture is ingested and when one of its jobs ends (an end hook). A job's params name the provider and
model set when it was planned (D4: they are part of what a job is), or none when none was set, and then it uses
whatever is set when it runs; the Artifact records the one the gateway sent to.
"""

from __future__ import annotations

import asyncio
import contextlib
import enum
import functools
import hashlib
import json
import logging
import os
import re
import shutil
import stat
import unicodedata
from collections.abc import Callable, Collection, Iterable, Mapping
from dataclasses import dataclass, replace
from datetime import UTC, date, datetime, time, timedelta
from functools import partial
from pathlib import Path
from types import MappingProxyType
from typing import TYPE_CHECKING

from campuslife_contracts import canonical_json, validate
from campuslife_contracts.timeline import capture_ms, position_at, position_at_wall

from . import answers, artifacts, citations, ffmpeg_tool, jobs, jpeg, mutations, png_meta, policy, results, revisions, store, suggestions
from .audio import SHORTEST_MS, NotPcm, Piece, pieces
from .clock import DISPLAY_ZONE, EPOCH, instant
from .db import Snapshot, Tx
from .extract import formats, png
from .extract.framework import IDENTIFY, Source, attachment_source, identify_spec
from .extract.framework import PLANNER as FILES_PLANNER
from .extract.limits import Limits
from .extract.protocol import Op
from .extract.running import Answer, run_child, unsafe
from .ffmpeg_tool import CannotStart, DecodeFailed, Decoder, Window
from .image_time import LOW, image_time
from .ingest import INGEST, REPROCESS, CaptureView
from .item_form import derived
from .jobs import MAX_ATTEMPTS, Blocked, Failed, Finished, Job, JobSpec, JobState, OutcomeCode, Pipeline, Succeeded
from .providers import Audio, Capability, Cut, Image, Prompt, Route
from .providers import settings as provider_settings
from .providers.gateway import AlreadyMade, Denied, DenyReason, ProviderGateway
from .providers.spending import sent_under, unanswered_under
from .store import Entity, EntityRef

if TYPE_CHECKING:
    from .blobs import BlobStore
    from .core import Core
    from .extract.framework import Files
    from .job_runner import JobContext, JobRegistry

log = logging.getLogger(__name__)

TRANSCRIBE = "transcribe.segment"
SEE = "see.photo"
OCR = "ocr.pdf"
NOTE = "lecture.note"
TRANSCRIPT = "transcript"
IMAGE_DESCRIPTION = "image_description"
"""What a photo shows, as a model described it: an open artifact_type, its body artifact/body."""
OCR_TEXT = "ocr"
"""What a model read off the pages of a PDF that have no text layer (decision 6): its body artifact/body, a page block
for each page read, citing its pdf_page."""
LECTURE_NOTE = "lecture_note"
PLANNER = "lectures"
LECTURE_SESSION = "lecture_session"

TRANSCRIBE_PIPELINE = Pipeline("transcribe.segment-1")
SEE_PIPELINE = Pipeline("see.photo-1", prompt_version="see.photo-1")
OCR_PIPELINE = Pipeline("ocr.pdf-1", prompt_version="ocr.pdf-1")
NOTE_PIPELINE = Pipeline("lecture.note-2", prompt_version="lecture.note-2")

UPSTREAM = {"audio_segment": TRANSCRIBE, "photo": SEE}
"""The job each role of an input gets."""
FILE_ROLES = frozenset({"file", "text"})
"""The roles of a session's files, which the file pipeline reads and the note reads the extraction of (PR6a)."""
INPUT_ROLES = frozenset(UPSTREAM) | FILE_ROLES
"""The roles of the Attachments a session reads, its inputs; a web_snapshot is none (#200)."""
SEEN_IMAGES = frozenset({formats.JPEG, formats.PNG})
"""The types of a session's file (role file, by identify) that are seen as a photo is (PR6c decision 7); HEIC and WEBP
are not (needs_conversion, as for a photo)."""
HEARD_AUDIO = frozenset({formats.WAV, formats.MP3, formats.AAC, formats.M4A})
"""The types of a session's file (role file, by identify) that are transcribed as a recording segment is (PR6d decision
2): audio only, each one media.TIMED plays. A video (video/mp4, video/quicktime), its sound among it, is not: D33
leaves its frames without an owner, and #8 takes audio alone."""
LONGEST_HEARD_S = 6 * 3600
"""Not measured (측정하지 않음, [사내] #138 item 13): a long lecture day. An imported file the media extractor reads as
longer is not decoded or sent (unsafe_input); one up to it is decoded ffmpeg_tool.LONGEST_DECODED_S at a time."""
EXTRACTION = "extraction"
UNREAD_BLOCK_TYPES = frozenset({"media_info", "archive_listing"})
"""Extraction blocks that say what a file holds rather than what it says, left out of the note."""
MADE = {TRANSCRIBE: TRANSCRIPT, SEE: IMAGE_DESCRIPTION, OCR: OCR_TEXT}
CAPABILITY = {TRANSCRIBE: Capability.TRANSCRIBE, SEE: Capability.SEE, OCR: Capability.SEE}
SETTLED = frozenset({JobState.SUCCEEDED, JobState.FAILED, JobState.BLOCKED, JobState.CANCELLED})

DECODED = "decoded.wav"
DECODING = "decoding"
HEARD = "heard"
WINDOW_HEARD = "window.json"
"""Where a segment's job keeps, between its attempts, what each piece was heard to say: a piece sent before a later one
failed is not sent (and paid for) again. It goes with the job's work directory: when the job is over (the runner),
when a purge takes the recording, and when the Hub opens, so a restart sends again."""
PHOTO_MAX_BYTES = 20 << 20
"""The largest photo sent; a phone's JPEG is a few MB."""
WHOLE_IMAGE = [0, 0, 1, 1]
SEE_MAX_OUTPUT_TOKENS = 1024
SEE_PROMPT = (
    "This photo was taken during a lecture. For a study note, write out the text, formulas and diagrams it shows, "
    "such as those on a board, a slide or a handout, as they are and in the language they are written in, and say "
    "briefly what the rest shows. Do not identify or describe people."
)
OCR_MAX_PAGES = 100
"""Not measured (측정하지 않은 값): the most pages of one PDF read by a model; past it the first are read, the rest are
counted (left_out) and the job ends partial. [사내] #138 item 9 measures the cost and time of real scanned pages."""
LAST_TRY_SHARE = 0.9
"""How much of a page reading's time its last try spends on pages, leaving the rest to record what was read."""
OCR_MAX_OUTPUT_TOKENS = 4096
"""Not measured (측정하지 않은 값): a dense page of print is some 1,500 words."""
OCR_PROMPT = (
    "This is one page of a document, drawn from a scan. Write out all of its text as it is, in reading order and in the "
    "language it is written in, with each formula in its text and each table row on a line of its own. Write nothing else."
)
OCR_LIMITS = Limits()
"""The child that draws the pages runs under the extractors' default limits (not measured for drawing): 120 s, 1 GiB."""
PAGES_ENTRY = "campuslife_hub.extract.page_images:render"
READ_PAGES = "read"
"""Where a page reading keeps, between its attempts, what each page was read to say: a page read before a later one
failed, or before the budget held the rest back, is not sent (and paid for) again. It goes with the job's work
directory, as HEARD does."""
DRAWING = "drawing"
"""The child's directory under the job's, emptied before and after each attempt; the pages are drawn into DRAWN in it."""
DRAWN = "pages"
OCR_PAGE_MAX_BYTES = 8 * 1024 * 1024
"""Not measured (측정하지 않은 값): the most one page image the child drew may hold for the Hub to read and send; a
gray page of MAX_SIDE_PX a side is some 4 MB before compression. [사내] #138 item 9 measures real scanned pages."""
NOTE_MAX_OUTPUT_TOKENS = 8192
"""Not measured (측정하지 않음): a note of a 75-minute lecture; #138 measures it against a real provider."""
BLOCK_CHARS = 4000
LABEL_NAME_CHARS = 200
"""The most characters of a file's name its blocks' label holds: the name is the user's and has no bound of its own."""
NOTE_PROMPT_CHARS = 120_000
"""Not measured (측정하지 않은 값): the most characters of blocks a note's prompt lists, the recordings' and photos'
first, then the files' in session order (PR6a decision 4); what is past it is counted as inputs_truncated. A model's
context differs by route, so it is no ground for the value; [사내] #138 item 10 measures it against real cost and tokens."""
NOTE_BLOCK_TYPES = ("heading", "paragraph", "question", "quiz")
SUGGESTED_KINDS = {"assignment": "due_at", "exam": "starts_at"}
"""The Item kinds a note proposes, and the column its date goes in."""
NOTE_INSTRUCTIONS = (
    "Write a study note of a lecture from the blocks below and from nothing else, in the language of the lecture. "
    "Each block is given after its mark, such as [B:1]; a block marked (photo) describes a photo taken in the lecture, "
    "and one marked (file NAME p.N) is from page N of a file of the lecture, such as its slides. "
    "Return blocks in reading order: heading, paragraph (write a formula in its text), question (a question to review "
    "the lecture with) and quiz (a multiple-choice question: its choices, the index of the right one from 0, and why "
    "it is right). For each block, cites lists the aliases of the blocks it rests on, such as B:1, one alias to an "
    "item. Return in suggestions each assignment or exam the lecture announced: its title, its date (YYYY-MM-DD) and "
    "time (HH:MM, Korea time) when they were said, null otherwise, and the aliases it rests on. Write no mark in text."
)
_NULLABLE_TEXT = {"type": ["string", "null"]}
_CITES = {"type": "array", "items": {"type": "string"}}
NOTE_SCHEMA = {
    "type": "object",
    "additionalProperties": False,
    "required": ["blocks", "suggestions"],
    "properties": {
        "blocks": {"type": "array", "items": {
            "type": "object",
            "additionalProperties": False,
            "required": ["type", "text", "cites", "choices", "answer", "explanation"],
            "properties": {
                "type": {"type": "string", "enum": list(NOTE_BLOCK_TYPES)},
                "text": {"type": "string"},
                "cites": _CITES,
                "choices": {"type": ["array", "null"], "items": {"type": "string"}},
                "answer": {"type": ["integer", "null"]},
                "explanation": _NULLABLE_TEXT,
            },
        }},
        "suggestions": {"type": "array", "items": {
            "type": "object",
            "additionalProperties": False,
            "required": ["kind", "title", "date", "time", "cites"],
            "properties": {
                "kind": {"type": "string", "enum": list(SUGGESTED_KINDS)},
                "title": {"type": "string"},
                "date": _NULLABLE_TEXT,
                "time": _NULLABLE_TEXT,
                "cites": _CITES,
            },
        }},
    },
}
DATE = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}")
TIME = re.compile(r"[0-9]{2}:[0-9]{2}")


def block_id(job_key: str, ordinal: int) -> str:
    """A transcript's or a note's block id: sha256 of canonical_json([job_key, ordinal]), as their schemas say."""
    return hashlib.sha256(canonical_json([job_key, ordinal])).hexdigest()


def _text(value: object) -> str:
    """A text a model wrote, as the Hub stores it; empty for what is no text."""
    return unicodedata.normalize("NFC", answers.storable(value)).strip() if isinstance(value, str) else ""


def _whole(sha256: str) -> dict:
    return {"v": 1, "kind": "image_region", "blob": sha256, "box": list(WHOLE_IMAGE)}


@dataclass(frozen=True)
class Input:
    """A recording segment, a photo or a file about a session, and the Capture holding it."""

    attachment: dict
    capture: dict

    @property
    def sha256(self) -> str:
        return self.attachment["blob_sha256"]

    @property
    def is_file(self) -> bool:
        return self.attachment["role"] in FILE_ROLES

    @property
    def job_type(self) -> str | None:
        """The lecture job that reads it; None for a file, which the file pipeline reads."""
        return UPSTREAM.get(self.attachment["role"])


def session_inputs(runner: Tx | Snapshot, session_id: str) -> list[Input]:
    """The audio_segment, photo and file Attachments about the session (_about_session), a Blob once, as a segment or
    a photo when it is one, whichever Capture came first, so its place on the recording and its citation are the
    recording's (PR6d Fix 1)."""
    chosen: dict[str, tuple[int, Input]] = {}
    for position, each in enumerate(_about_session(runner, session_id)):
        kept = chosen.get(each.sha256)
        if kept is None or kept[1].is_file and each.attachment["role"] in UPSTREAM:
            chosen[each.sha256] = (position, each)
    return [each for _, each in sorted(chosen.values(), key=lambda kept: kept[0])]


def _about_session(runner: Tx | Snapshot, session_id: str) -> list[Input]:
    """Every audio_segment, photo and file Attachment about the session, linked one by one or by their Capture, the
    same bytes as often as Captures hold them: by Capture (created_at, id), a Capture's segments in seq order before
    its photos and files in the order committed."""
    sources = runner.execute(
        "SELECT json_extract(data, '$.from') FROM relations WHERE json_extract(data, '$.type') = 'about' AND json_extract(data, '$.to') = ?",
        (f"{Entity.ITEM}:{session_id}",),
    ).fetchall()
    attachment_ids = sorted({source.removeprefix("attachment:") for (source,) in sources if source.startswith("attachment:")})
    capture_ids = sorted({source.removeprefix("capture:") for (source,) in sources if source.startswith("capture:")})
    rows = runner.execute(
        "SELECT rowid, data FROM attachments WHERE id IN (SELECT value FROM json_each(?)) OR capture_id IN (SELECT value FROM json_each(?))",
        (json.dumps(attachment_ids), json.dumps(capture_ids)),
    ).fetchall()
    captures: dict[str, dict | None] = {}
    held = []
    for rowid, data in rows:
        attachment = json.loads(data)
        if attachment.get("role") not in INPUT_ROLES:
            continue
        capture_id = attachment["capture_id"]
        if capture_id not in captures:
            captures[capture_id] = store.get(runner, EntityRef(Entity.CAPTURE, capture_id))
        if captures[capture_id] is not None:
            held.append((rowid, attachment, captures[capture_id]))
    held.sort(key=lambda each: (each[2]["created_at"], each[2]["id"], each[1]["role"] != "audio_segment", each[1].get("seq", 0), each[0]))
    return [Input(attachment, capture) for _, attachment, capture in held]


def sessions_about(runner: Tx | Snapshot, attachments: Iterable[dict]) -> list[str]:
    """The lecture sessions these Attachments are about, by a link of their own or of their Capture."""
    sources = sorted({f"attachment:{each['id']}" for each in attachments} | {f"capture:{each['capture_id']}" for each in attachments})
    rows = runner.execute(
        "SELECT DISTINCT json_extract(data, '$.to') FROM relations WHERE json_extract(data, '$.type') = 'about'"
        " AND json_extract(data, '$.from') IN (SELECT value FROM json_each(?)) ORDER BY 1",
        (json.dumps(sources),),
    ).fetchall()
    found = []
    for (target,) in rows:
        ref = EntityRef.parse(target)
        if ref is not None and ref.entity is Entity.ITEM:
            item = store.get(runner, ref)
            if item is not None and item.get("kind") == LECTURE_SESSION:
                found.append(ref.id)
    return found


def _sessions_of(runner: Tx | Snapshot, sha256s: Iterable[str]) -> list[str]:
    """The lecture sessions the Blobs are about, by any Attachment that holds one (sessions_about)."""
    rows = runner.execute("SELECT data FROM attachments WHERE blob_sha256 IN (SELECT value FROM json_each(?))", (json.dumps(list(sha256s)),))
    return sessions_about(runner, [json.loads(data) for (data,) in rows])


@functools.lru_cache(maxsize=1024)
def _textless(path: Path) -> tuple[int, ...]:
    """The pages an extraction body found without a text layer (#6: a page block citing its pdf_page, with no text),
    in order. A body is a Blob and never changes, so a process reads it once."""
    body = json.loads(path.read_bytes())
    pages = [
        ref["page"] for block in body["blocks"] if block.get("block_type") == "page" and "text" not in block
        for ref in block.get("refs", ()) if ref.get("kind") == "pdf_page" and isinstance(ref.get("page"), int)
    ]
    return tuple(dict.fromkeys(pages))


def sendable(block: Mapping) -> bool:
    """Whether a note and a classification read the block."""
    return bool((block.get("text") or "").strip()) and block.get("block_type") not in UNREAD_BLOCK_TYPES


@functools.lru_cache(maxsize=1024)
def _holds_text(path: Path) -> bool:
    """Whether a body holds a block that is sendable. A body is a Blob and never changes."""
    return any(sendable(block) for block in json.loads(path.read_bytes())["blocks"])


def holds_text(blobs: BlobStore, artifact: Mapping) -> bool:
    """Whether the Artifact is an input of a note or a classification at all (#263 decision 5). One whose Blob is
    missing is: the job that reads it says so."""
    try:
        return _holds_text(blobs.path_of(artifact["content_blob"]))
    except FileNotFoundError:
        return True


READ_SINCE = "another reading of the PDF holds these pages since, or its reading is gone; nothing is added"
READS_AGAIN = "reads_again"
"""The param of an ocr.pdf job that reads again only the pages an ocr Artifact says were not read: that Artifact's id
(read_again, #228 decision 10). What it reads is added to the pages the current Artifact holds."""


@functools.lru_cache(maxsize=1024)
def _pages_unread(path: Path) -> Mapping[int, answers.WhyUnread]:
    """answers.unread_pages of a page reading's body. A body is a Blob and never changes."""
    return MappingProxyType(answers.unread_pages(json.loads(path.read_bytes())))


@dataclass(frozen=True)
class Unread:
    """The scanned pages of a PDF its current page reading holds no answer for."""

    artifact: dict
    pages: Mapping[int, answers.WhyUnread]
    """Those it could not read: read_again sends them."""
    never_sent: tuple[int, ...]
    """Those past the OCR_MAX_PAGES one reading takes, which nothing sends."""
    latest: Job | None
    """The latest page reading job of the PDF."""

    @property
    def count(self) -> int:
        """How many pages of the PDF were not read, sent or not."""
        return len(self.pages) + len(self.never_sent)

    @property
    def stamp(self) -> str:
        """Names how the latest job stood, so a form drawn before it ran again starts nothing."""
        return "" if self.latest is None else f"{self.latest.id} {self.latest.updated_at}"

    @property
    def under_way(self) -> bool:
        """Whether a reading of the PDF has yet to end, or awaits the user's approval."""
        return self.latest is not None and (self.latest.state not in SETTLED or jobs.awaiting_approval(self.latest))


def unread_of(runner: Tx | Snapshot, blobs: BlobStore, shas: Collection[str]) -> dict[str, Unread]:
    """The pages not read, or never sent, of each Blob whose current page reading has some, by Blob, in the order given."""
    current = artifacts.current_of(runner, [f"blob:{sha256}" for sha256 in shas], OCR_TEXT)
    found = {}
    for sha256 in shas:
        artifact = current.get(f"blob:{sha256}")
        with contextlib.suppress(FileNotFoundError):
            if artifact is None:
                continue
            pages, never_sent = _pages_unread(blobs.path_of(artifact["content_blob"])), _never_sent(runner, blobs, sha256, artifact)
            if pages or never_sent:
                found[sha256] = Unread(artifact, pages, never_sent, _latest(runner, OCR, f"blob:{sha256}"))
    return found


def left_unread(runner: Tx | Snapshot, blobs: BlobStore, shas: Collection[str], read: Iterable[Mapping]) -> int:
    """How many scanned pages no model gave text for, as what is written from the Artifacts read says of them: those left
    by each page reading among read, and by the current one of each other PDF of shas when it holds no text, and so is
    no input (#263 decision 5). A page counts once: a PDF's reading among read speaks for it."""
    blank = [each.artifact for each in unread_of(runner, blobs, shas).values() if not holds_text(blobs, each.artifact)]
    readings = {each["subject_ref"]: each for each in [*blank, *read] if each["artifact_type"] == OCR_TEXT}
    return sum(len(_pages_unread(blobs.path_of(each["content_blob"]))) for each in readings.values())


def _never_sent(runner: Tx | Snapshot, blobs: BlobStore, sha256: str, reading: Mapping) -> tuple[int, ...]:
    """The pages the reading's job left out (left_out): the last ones of those ocr_spec takes the first of."""
    job = _keyed(runner, reading["job_key"])
    left_out = 0 if job is None else job.params.get("left_out", 0)
    made = artifacts.current(runner, f"blob:{sha256}", EXTRACTION) if left_out else None
    return () if made is None else _textless(blobs.path_of(made["content_blob"]))[-left_out:]


@functools.lru_cache(maxsize=1024)
def _holds_block(path: Path, named: str) -> bool:
    """Whether a page reading's body holds the block. A body is a Blob and never changes."""
    return any(block["id"] == named for block in json.loads(path.read_bytes())["blocks"])


def _added_text(runner: Tx | Snapshot, blobs: BlobStore, reading: Mapping) -> bool:
    """Whether a page reading holds text the one before it did not. _pages_body decides it as it records the reading: a
    job that reads pages again (READS_AGAIN) gives only what it read itself blocks of its own. Every other reading is
    one of the whole file, and counts as new whatever it holds."""
    job = _keyed(runner, reading["job_key"])
    if job is None or READS_AGAIN not in job.params:
        return True
    try:
        return _holds_block(blobs.path_of(reading["content_blob"]), block_id(job.job_key, 0))
    except FileNotFoundError:
        return True


def text_reading(runner: Tx | Snapshot, blobs: BlobStore, subject_ref: str) -> dict | None:
    """The page reading a PDF's notes and classification are made of (#233 decision 2): the latest that added text. The
    current one after it, if any, holds the same text and only says of more pages that they are blank."""
    rows = runner.execute(
        "SELECT data FROM artifacts WHERE artifact_type = ? AND json_extract(data, '$.subject_ref') = ?"
        " ORDER BY json_extract(data, '$.created_at') DESC, id DESC", (OCR_TEXT, subject_ref),
    ).fetchall()
    made = [json.loads(data) for (data,) in rows]
    return next((reading for reading in made if _added_text(runner, blobs, reading)), made[0] if made else None)


def _failed_unsent(runner: Tx | Snapshot, job: Job) -> bool:
    return job.state is JobState.FAILED and sent_under(runner, job.job_key) is None


def _rests(runner: Tx | Snapshot, note: Job) -> bool:
    """Whether the note job has sent nothing and nothing will send it: its policy holds it back, its provider is not set
    up, or it failed before it sent. The rest of its session can be written meanwhile, and its own text by the provider
    set since."""
    return jobs.waits(note, {OutcomeCode.POLICY_BLOCKED, OutcomeCode.NOT_SET_UP}) or _failed_unsent(runner, note)


def waits_for_another(runner: Tx | Snapshot, note: Job) -> bool:
    """Whether the note job waits for its provider to be set up while another is set for notes now: its Retry goes to its
    own, and 다시 만들기 to the one set now."""
    now, its = provider_settings.read(runner).routes.get(Capability.GENERATE), _route_of(note)
    return jobs.waits(note, {OutcomeCode.NOT_SET_UP}) and now is not None and (its is None or its.provider != now.provider)


def _was_read(runner: Tx | Snapshot, job: Job) -> bool:
    """Whether what the job reads has been read by it, or may yet be, so that no other job need read it (#233 decision
    10). What one ended for a later job was to read is not, and nor is what one that failed before it sent anything
    was, or a blocked note that rests (_rests); a classification so held is, since the one file it reads is all of
    it, and it goes once what holds it lets it (decision 15). A job the user skipped or cancelled is: the user said no to
    that send. So is one that was sent and failed: it was paid for, and its Retry sends it."""
    if jobs.is_released(job) or jobs.is_superseded(job):
        return False
    return not (_rests(runner, job) if job.job_type == NOTE else _failed_unsent(runner, job))


def _overtaken(runner: Tx | Snapshot, job: Job) -> bool:
    """Whether a later job read the whole PDF while this one, which was to, waited to be tried again: a Reprocess (#233
    decision 14)."""
    if READS_AGAIN in job.params:
        return False
    readings = [each for each in jobs.of_subject(runner, job.subject_ref) if each.job_type == OCR and READS_AGAIN not in each.params]
    later = readings[[each.id for each in readings].index(job.id) + 1:]
    return any(artifacts.made_by(runner, each.job_key, OCR_TEXT) is not None for each in later)


def _unread(runner: Tx | Snapshot, spec: JobSpec, reads: Callable[[Mapping], Iterable[str]]) -> bool:
    """Whether no job of spec's kind and subject that counts as having read (_was_read) reads, by reads of its params, all
    that spec does. The one place that says whether a note or a classification nobody asked for is sent (#263 decision
    1): the order of its inputs, what it leaves out and its model bring nothing to read."""
    wanted = set(reads(spec.params))
    return not any(job.job_type == spec.job_type and wanted.issubset(reads(job.params)) and _was_read(runner, job)
                   for job in jobs.of_subject(runner, spec.subject_ref))


@dataclass(frozen=True)
class _Press:
    """A 다시 만들기 no note has answered yet."""

    nonce: str
    owed: bool
    """Whether nothing is left to answer it: its note ended as a later reading replaced its text (_outdated)."""


def _press(runner: Tx | Snapshot, session_id: str) -> _Press | None:
    """The session's latest 다시 만들기, while every note job since has yet to write or ended for another
    (jobs.supersede): the note planned next is under its nonce too (_note_of), whatever brings it, so what the user asked
    for passes on to the note that takes the place of theirs, and goes once (_is_sent). One that was sent, that the user
    turned away, or that a purge ended answers it."""
    notes = _notes_of(runner, session_id)
    by_id = {job.id: job for job in notes}

    def nonce(job: Job) -> str | None:
        """What _note_of named the job by, in place of one with the same inputs, is that one's id."""
        while (named := job.params.get(REPROCESS)) in by_id:
            job = by_id[named]
        return named

    nonces = [nonce(job) for job in notes]
    latest = next((each for each in reversed(nonces) if each is not None), None)
    since = [] if latest is None else notes[nonces.index(latest):]
    if not since or not all(jobs.is_superseded(job) or job.state in WRITING and not jobs.is_released(job) for job in since):
        return None
    return _Press(latest, since[-1].error == jobs.OUTDATED)


def _owed(runner: Tx | Snapshot, session_id: str) -> bool:
    press = _press(runner, session_id)
    return press is not None and press.owed


def _is_sent(runner: Tx | Snapshot, note: JobSpec) -> bool:
    """Whether the note planning would write of its session now is sent, though nobody presses for it now: it is _unread,
    or the user pressed for one before, which is _owed."""
    return _owed(runner, note.params["session"]) or _unread(runner, note, _note_reads)


def follows(runner: Tx | Snapshot, blobs: BlobStore, ended: Job, note: JobSpec) -> bool:
    """Whether the note, planned as ended ended, is to be sent (_is_sent), unless ended is a note that came to rest
    (_rests) and read the same itself."""
    if ended.job_type == NOTE and _texts(runner, blobs, ended) == set(note.params["inputs"]):
        return False
    return _is_sent(runner, note)


def read_again(tx: Tx, registry: JobRegistry, blobs: BlobStore, sha256: str, stamp: str, *, now: datetime) -> Job | None:
    """The job that reads again the pages the PDF's current page reading could not, and no other, by the route set now:
    a new one, the one under way, or, when that is what it stands blocked as, the latest one tried again. Any other
    blocked one of an earlier press ends, so letting it go later sends nothing (#233 decision 5). None when nothing is
    unread any more, or a job ran since the page that drew stamp (Unread.stamp): the form sent twice sends once."""
    unread = unread_of(tx, blobs, [sha256]).get(sha256)
    if unread is None or not unread.pages:
        return None
    if unread.under_way:
        return unread.latest
    if unread.stamp != stamp:
        return None
    reader = _keyed(tx, unread.artifact["job_key"])
    left_out = None if reader is None else reader.params.get("left_out")
    params = {
        "pages": list(unread.pages), **({"left_out": left_out} if left_out else {}),
        "route": _route(provider_settings.read(tx).routes, Capability.SEE), READS_AGAIN: unread.artifact["id"],
    }
    latest = unread.latest
    same = latest is not None and latest.state is JobState.BLOCKED and {**latest.params, "after": None} == {**params, "after": None}
    for job in jobs.of_subject(tx, f"blob:{sha256}"):
        if job.job_type == OCR and READS_AGAIN in job.params and job.state is JobState.BLOCKED and not jobs.is_released(job) and not (same and job.id == latest.id):
            jobs.supersede(tx, job.id, now=now)
    if same:
        return jobs.retry(tx, latest.id, now=now)
    return registry.enqueue(tx, JobSpec(OCR, f"blob:{sha256}", (sha256,), {**params, "after": None if latest is None else latest.id}))


def ocr_spec(runner: Tx | Snapshot, blobs: BlobStore, sha256: str, *, reprocess: str | None = None) -> JobSpec | None:
    """The page reading a Blob needs (decision 6): an ocr.pdf job of the pages its current extraction found without a
    text layer, the first OCR_MAX_PAGES of them with the rest counted as left_out, under the SEE route set; None when
    it has no such page or no extraction yet. plan_session plans it for a session's files; #8 7b plans it the same way
    for the inputs of its own."""
    made = artifacts.current(runner, f"blob:{sha256}", EXTRACTION)
    if made is None:
        return None
    pages = _textless(blobs.path_of(made["content_blob"]))
    if not pages:
        return None
    taken = list(pages[:OCR_MAX_PAGES])
    params = {
        "pages": taken, **({"left_out": len(pages) - len(taken)} if len(pages) > len(taken) else {}),
        "route": _route(provider_settings.read(runner).routes, Capability.SEE), **({REPROCESS: reprocess} if reprocess is not None else {}),
    }
    return JobSpec(OCR, f"blob:{sha256}", (sha256,), params)


def _read(runner: Tx | Snapshot, registry: JobRegistry, attachment: dict) -> bool:
    """Whether the file pipeline is done reading the file: every job of its reading (identify and the readers it picks)
    has ended. Its state is the file pipeline's own, read by that pipeline's planner name from the registry
    (Files.status, which is files.source_status): plan_session is called from the Hub's pages with the registry alone,
    and the registry is how they reach a pipeline. A file the pipeline does not read has nothing to wait for."""
    found = dict(registry.statuses)[FILES_PLANNER](runner, attachment["id"])
    if found is None:
        return True
    if found.detected_mime is None and not found.jobs:
        return False
    return all(job.state in SETTLED for job in found.jobs)


def _file_job_type(runner: Tx | Snapshot, registry: JobRegistry, attachment: dict) -> str | None:
    """The lecture job that reads a session's file as it reads a photo or a recording segment, by what identify read of
    its bytes (the file pipeline's status, as _read reads it), for role file only: SEE for a JPEG or a PNG (PR6c
    decision 7), TRANSCRIBE for audio (PR6d decision 2); None for any other file, whose extraction the note reads.
    The job is the photo's or the segment's own: the same spec, anchored on the Blob, so the same bytes are seen or
    heard once whichever role brought them (D2)."""
    if attachment.get("role") != "file":
        return None
    found = dict(registry.statuses)[FILES_PLANNER](runner, attachment["id"])
    if found is None:
        return None
    if found.detected_mime in SEEN_IMAGES:
        return SEE
    if found.detected_mime in HEARD_AUDIO:
        return TRANSCRIBE
    return None


def _route(routes: Mapping[Capability, Route], capability: Capability) -> dict | None:
    route = routes.get(capability)
    return None if route is None else {"provider": route.provider, "model": route.model}


def _route_of(job: Job) -> Route | None:
    named = job.params.get("route")
    return None if named is None else Route(named["provider"], named["model"])


def _latest(runner: Tx | Snapshot, job_type: str, subject_ref: str) -> Job | None:
    found = [job for job in jobs.of_subject(runner, subject_ref) if job.job_type == job_type and not jobs.is_released(job)]
    return found[-1] if found else None


def _keyed(runner: Tx | Snapshot, job_key: str) -> Job | None:
    row = runner.execute("SELECT id FROM processing_jobs WHERE job_key = ?", (job_key,)).fetchone()
    return None if row is None else jobs.get(runner, row[0])


def _comparable(runner: Tx | Snapshot, registry: JobRegistry, each: Input) -> revisions.File | None:
    """A session file as revisions compares it: read, with its current extraction, and of the family identify read;
    None else."""
    if not each.is_file or not _read(runner, registry, each.attachment):
        return None
    found = dict(registry.statuses)[FILES_PLANNER](runner, each.attachment["id"])
    extraction = None if found is None or found.detected_mime is None else artifacts.current(runner, f"blob:{each.sha256}", EXTRACTION)
    if extraction is None:
        return None
    return revisions.File(each.attachment, each.capture, revisions.family(found.detected_mime), extraction["id"])


def _all_sessions(runner: Tx | Snapshot) -> list[str]:
    rows = runner.execute(
        "SELECT id FROM items WHERE json_extract(data, '$.kind') = ? AND json_extract(data, '$.deleted_at') IS NULL ORDER BY rowid",
        (LECTURE_SESSION,),
    ).fetchall()
    return [session_id for (session_id,) in rows]


def _sessions_of_course(runner: Tx | Snapshot, course_id: str) -> list[str]:
    rows = runner.execute(
        "SELECT id FROM items WHERE json_extract(data, '$.kind') = ? AND json_extract(data, '$.fields.course_id') = ?"
        " AND json_extract(data, '$.deleted_at') IS NULL ORDER BY rowid",
        (LECTURE_SESSION, course_id),
    ).fetchall()
    return [session_id for (session_id,) in rows]


def revision_specs(runner: Tx | Snapshot, registry: JobRegistry, session: dict) -> list[JobSpec]:
    """The compare.revision jobs a session's files need (decision 9): each pair of one of its files and a file of a
    session of the same course that revisions.candidates finds, not compared before as they read now (rule H)."""
    mine = [found for each in session_inputs(runner, session["id"]) if (found := _comparable(runner, registry, each)) is not None]
    course_id = session.get("fields", {}).get("course_id")
    if not mine or course_id is None:
        return []
    files = [
        found for session_id in _sessions_of_course(runner, course_id) for each in session_inputs(runner, session_id)
        if (found := _comparable(runner, registry, each)) is not None
    ]
    specs = []
    for pair in revisions.candidates(files, mine):
        spec = revisions.spec(pair)
        if _keyed(runner, jobs.job_key(spec, registry.pipeline(revisions.COMPARE))) is None:
            specs.append(spec)
    return specs


class NoNote(enum.Enum):
    """Why a session has no note to write now (#203 decision 1), found once by _survey for plan_session, why_unplanned,
    다시 만들기 and the session page."""

    READING = "reading"
    """An input has yet to be read: its job has yet to end or to be planned, or a file is still being read."""
    HELD_BY_POLICY = "held_by_policy"
    """Every input is read, and what was read is held back from the note's provider by its policy (decision 7)."""
    NO_TEXT = "no_text"
    """Every input is read, and nothing that was read of them holds any text (holds_text)."""
    NOTHING_READ = "nothing_read"
    """Every input is read and none of them made anything the note reads, or the session has none."""
    UNPLANNED = "unplanned"
    """The note would be planned now, but nothing planned it: an input left the session's note (a policy tightened or a
    move to another session, which the Mutation applier plans nothing on, or a purge of what a written note read), or a
    Cancel ended the reading that would have."""


@dataclass(frozen=True)
class _Unmade:
    """An input a step of whose reading has made nothing."""

    input: Input
    scanned: bool = False
    """Whether that step is the reading of a PDF's scanned pages, its text being extracted."""
    holds: bool = False
    """Whether the note waits for it: no job of that step has ended, so none is there or one is yet to end."""
    planned: bool = False
    """Whether planning queues that step itself (_Survey.planned), so that the next plan of the session has its provider
    read it: no job has read it, though its Capture was taken in, and nobody stopped it (_is_stopped), as when it was
    put in the session later. The one place that decides it is _survey."""


@dataclass(frozen=True)
class _Survey:
    """What planning finds of a session's inputs, before it plans the note."""

    planned: tuple[JobSpec, ...]
    """The jobs its inputs and the comparisons of its files need."""
    settled: bool
    """Whether every input's job has ended (holds_note) and every file is read."""
    read: tuple[str, ...]
    """The Artifacts the note reads, those that hold text, the recordings' and photos' first and then the files'."""
    made_of: tuple[str, ...]
    """The Blobs those Artifacts are about."""
    excluded: int
    """The inputs the note's provider may not take."""
    unprocessed: int
    """The inputs whose job ended without an Artifact."""
    blank: tuple[Input, ...]
    """The inputs that were read and hold no text."""
    unmade: tuple[_Unmade, ...]
    """Those, and the inputs with no job yet, or whose file is still being read (not_read)."""
    busy: bool
    """Whether an input's own job holds the note (holds_note)."""
    now: Mapping[str, Mapping[str, str | None]]
    """What each input the note's provider may take was last read as (_last_read), by its Blob."""

    @property
    def unwritten(self) -> NoNote | None:
        """Why no note can be written from it; None when one can."""
        if not self.settled:
            return NoNote.READING
        if self.read:
            return None
        if self.excluded > 0:
            return NoNote.HELD_BY_POLICY
        return NoNote.NO_TEXT if self.blank else NoNote.NOTHING_READ


_NOTHING_ABOUT = _Survey((), True, (), (), 0, 0, (), (), False, {})
"""What planning finds of a session not in the Hub or in the trash."""


def plan_session(
    runner: Tx | Snapshot, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore,
    reprocess: str | None = None, captures: Collection[str] = frozenset(), regenerate: str | None = None,
) -> list[JobSpec]:
    """What the session needs (decision 3): a job for each input that has none, or, under a reprocess, for each input
    of captures, a file's page reading among them once it is read (ocr_spec, PR6b decision 6, from its extraction in
    blobs), and the SEE job of a file identify reads as a JPEG or a PNG, a photo's own (PR6c decision 7), or the
    transcription of one it reads as audio, a recording segment's own (PR6d decision 2); and once every input's job has ended and every file is read (PR6a decision 3), the note of what they made
    that the note's provider takes (its policies are takes) and that holds text, the recordings' and photos' Artifacts
    first and then each file's extraction and the pages read off it in session order. An
    input's job is planned whatever its policy, so one the policy blocks says so and can be retried when the policy
    changes (decision 10). Blocked is an end, but for a job awaiting the user's approval (jobs.awaiting_approval): the
    note waits for that input, which ends once approved and run or skipped, so each approval does not plan another note
    (#189 decision 1). The policy is read first: an input the note may not take is excluded whatever its job waits for
    (#189 decision 4). Under regenerate, a nonce, the note is another job of the same inputs (decision 24); no
    input's job is. The comparisons of its files with the course's (revision_specs, PR7a decision 9) come first; the
    note does not wait for them."""
    survey = _survey(runner, registry, session_id, takes=takes, blobs=blobs, reprocess=reprocess, captures=captures)
    note = _note_of(runner, session_id, survey, regenerate)
    return [*survey.planned, *([note] if isinstance(note, JobSpec) else [])]


def _last_read(runner: Tx | Snapshot, blobs: BlobStore, sha256: str, job_type: str | None) -> dict[str, str | None]:
    """The Artifact planning reads of each kind of the Blob's readings, by its artifact_type, though another reading may
    have begun since: it replaced every earlier one of its kind, whether it holds text or not. job_type is the job that
    sees or hears the Blob, None for a file that is extracted. An extraction is not among them until the scanned pages it
    found have been read too: a file read again in part replaced nothing yet."""
    subject = f"blob:{sha256}"
    if job_type is not None:
        made = artifacts.current(runner, subject, MADE[job_type])
        return {} if made is None else {MADE[job_type]: made["id"]}
    made = artifacts.current(runner, subject, EXTRACTION)
    if made is None:
        return {}
    if ocr_spec(runner, blobs, sha256) is None:
        return {EXTRACTION: made["id"], OCR_TEXT: None}
    pages, job = text_reading(runner, blobs, subject), _latest(runner, OCR, subject)
    ended = job is not None and job.state in SETTLED and not jobs.awaiting_approval(job)
    return ({OCR_TEXT: pages["id"]} if pages is not None else {}) | ({EXTRACTION: made["id"]} if ended else {})


def _yet_to_reprocess(job: Job) -> bool:
    """Whether it is the ingest of a Reprocess, yet to end: it may still be cancelled, or fail. So is that of the one that
    plans now, which leaves nothing to itself (_survey)."""
    return job.state in jobs.UNFINISHED and REPROCESS in job.params


def _ingests(runner: Tx | Snapshot, captures: Collection[str]) -> list[Job]:
    return [job for each in captures for job in jobs.of_subject(runner, f"capture:{each}") if job.job_type == INGEST]


def _is_stopped(runner: Tx | Snapshot, registry: JobRegistry, each: Input, captures: Collection[str]) -> bool:
    """Whether the user cancelled what was to bring the input to the job that sees or hears it, or reads its scanned
    pages, every time it was to be read: every ingest of its Captures (captures, those of the session that hold its
    Blob) but for one _yet_to_reprocess, or a job of every reading by the file pipeline, a Reprocess's being one of its
    own, whether its result was recorded or not. Only a Reprocess of its Capture reads it then (#263 decision 6)."""
    found = dict(registry.statuses)[FILES_PLANNER](runner, each.attachment["id"]) if each.is_file else None
    types = {job.job_type for job in found.jobs} if found is not None else set()
    reads = [job for job in jobs.of_subject(runner, f"blob:{each.sha256}") if job.job_type in types and not jobs.is_released(job)]
    if any(job.state in jobs.UNFINISHED for job in reads):
        return False
    ingests = [job for job in _ingests(runner, captures) if not _yet_to_reprocess(job)]
    readings, stopped = ({job.params.get(REPROCESS) for job in some} for some in (reads, filter(jobs.was_cancelled, reads)))
    return bool(ingests) and all(map(jobs.was_cancelled, ingests)) or bool(readings) and readings == stopped


def _is_over(runner: Tx | Snapshot, registry: JobRegistry, each: Input, captures: Collection[str]) -> bool:
    """Whether the input _is_stopped and nothing is to read it, not a Reprocess of its Captures either (_yet_to_reprocess):
    the note does not wait for it, as for one whose job that sees or hears it was cancelled."""
    return _is_stopped(runner, registry, each, captures) and not any(map(_yet_to_reprocess, _ingests(runner, captures)))


def _survey(
    runner: Tx | Snapshot, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore,
    reprocess: str | None = None, captures: Collection[str] = frozenset(), in_trash: bool = False,
) -> _Survey:
    """in_trash surveys a session in the trash as any other, for a note of it that is sent all the same."""
    session = store.get(runner, EntityRef(Entity.ITEM, session_id))
    if session is None or session.get("kind") != LECTURE_SESSION or session.get("deleted_at") is not None and not in_trash:
        return _NOTHING_ABOUT
    routes = provider_settings.read(runner).routes
    planned: list[JobSpec] = revision_specs(runner, registry, session)
    settled = True
    read: list[str] = []
    made_of: list[str] = []
    files_read: list[str] = []
    files_of: list[str] = []
    excluded = unprocessed = 0
    blank: list[Input] = []
    unmade: list[_Unmade] = []
    now: dict[str, Mapping[str, str | None]] = {}
    busy = False
    holders: dict[str, list[str]] = {}
    for each in _about_session(runner, session_id):
        holders.setdefault(each.sha256, []).append(each.capture["id"])
    for each in session_inputs(runner, session_id):
        subject = f"blob:{each.sha256}"
        nonce = reprocess if reprocess is not None and each.capture["id"] in captures else None
        # This plan is of the Reprocess that reads it, also where the session has the Blob by an earlier Capture.
        reprocessed = reprocess is not None and not set(captures).isdisjoint(holders[each.sha256])
        job_type = _file_job_type(runner, registry, each.attachment) if each.is_file else each.job_type
        taken = policy.effective_policy(runner, [subject]) in takes
        if taken:
            now[each.sha256] = _last_read(runner, blobs, each.sha256, job_type)
        if each.is_file and not _read(runner, registry, each.attachment) and not _is_over(runner, registry, each, holders[each.sha256]):
            settled = False
            unmade.append(_Unmade(each, holds=True))
            continue
        if job_type is None:
            reading = ocr_spec(runner, blobs, each.sha256, reprocess=nonce)
            job = None
            if reading is not None:
                job = _latest(runner, OCR, subject) if nonce is None else None
                if job is None:
                    job = _keyed(runner, jobs.job_key(reading, registry.pipeline(OCR)))
                    if job is None and not _is_over(runner, registry, each, holders[each.sha256]):
                        queues = reprocessed or not _is_stopped(runner, registry, each, holders[each.sha256])
                        if queues:
                            planned.append(reading)
                        settled = False
                        unmade.append(_Unmade(each, scanned=True, holds=True, planned=queues))
                        continue
                if job is not None and holds_note(runner, job, takes):
                    settled, busy = False, True
                    continue
            if not taken:
                excluded += 1
                continue
            made = artifacts.current(runner, subject, EXTRACTION)
            if made is None:
                unprocessed += 1
                unmade.append(_Unmade(each))
                continue
            pages_read = None if reading is None else text_reading(runner, blobs, subject)
            parts = [part for part in (made, pages_read) if part is not None]
            holding = [part["id"] for part in parts if holds_text(blobs, part)]
            if holding:
                files_read += holding
                files_of.append(each.sha256)
            if reading is not None and pages_read is None:
                unprocessed += 1
                unmade.append(_Unmade(each, scanned=True))
            elif not holding:
                blank.append(each)
            continue
        job = _latest(runner, job_type, subject) if nonce is None else None
        if job is None:
            params = {"route": _route(routes, CAPABILITY[job_type]), **({REPROCESS: nonce} if nonce is not None else {})}
            spec = JobSpec(job_type, subject, (each.sha256,), params)
            job = _keyed(runner, jobs.job_key(spec, registry.pipeline(job_type)))
            if job is None and not _is_over(runner, registry, each, holders[each.sha256]):
                queues = reprocessed or not _is_stopped(runner, registry, each, holders[each.sha256])
                if queues:
                    planned.append(spec)
                settled = False
                unmade.append(_Unmade(each, holds=True, planned=queues))
                continue
        if job is not None and holds_note(runner, job, takes):
            settled, busy = False, True
            continue
        if not taken:
            excluded += 1
            continue
        made = artifacts.current(runner, subject, MADE[job_type])
        if made is None:
            unprocessed += 1
            unmade.append(_Unmade(each))
            continue
        if not holds_text(blobs, made):
            blank.append(each)
            continue
        (files_read if each.is_file else read).append(made["id"])
        (files_of if each.is_file else made_of).append(each.sha256)
    return _Survey(tuple(planned), settled, (*read, *files_read), (*made_of, *files_of), excluded, unprocessed, tuple(blank), tuple(unmade), busy, now)


def _note_of(runner: Tx | Snapshot, session_id: str, survey: _Survey, regenerate: str | None) -> JobSpec | NoNote:
    """The note of what the survey found, or why there is none, under regenerate or the nonce of the user's _press. One
    whose job ended for a later note's (jobs.supersede) is another job, under that job's id as its nonce (#233 decision
    12)."""
    if (unwritten := survey.unwritten) is not None:
        return unwritten
    if regenerate is None and (press := _press(runner, session_id)) is not None:
        regenerate = press.nonce
    params = {
        "session": session_id, "inputs": list(survey.read),
        "route": _route(provider_settings.read(runner).routes, Capability.GENERATE), **({REPROCESS: regenerate} if regenerate is not None else {}),
    }
    subject = f"{Entity.ITEM}:{session_id}"
    note = JobSpec(NOTE, subject, survey.made_of, params)
    while (ended := _keyed(runner, jobs.job_key(note, NOTE_PIPELINE))) is not None and jobs.is_superseded(ended):
        note = JobSpec(NOTE, subject, survey.made_of, {**params, REPROCESS: ended.id})
    return note


def holds_note(runner: Tx | Snapshot, job: Job, takes: Collection[str]) -> bool:
    """Whether an input's job holds its sessions' notes back (#189): it has yet to end (queued, running, waiting to try
    again), or it awaits the user's approval (jobs.awaiting_approval) for an input the note's provider may take. An
    input the note may not take holds nothing, whatever its job waits for: it is left out (decision 4). Blocked
    otherwise (a policy, a setting, a conversion) is an end (decision 2). plan_session, 다시 만들기 and the session
    page's count all ask this."""
    if job.state not in SETTLED:
        return True
    return jobs.awaiting_approval(job) and policy.effective_policy(runner, [job.subject_ref]) in takes


WRITING = frozenset({JobState.PENDING, JobState.RUNNING, JobState.RETRY_WAIT, JobState.BLOCKED})
"""A note job in these states has yet to write its note or to be let go on (an approval, a retry), so another one is
not started beside it."""


def input_job(runner: Tx | Snapshot, each: Input) -> Job | None:
    """The latest job of an input of a session: a recording segment's or photo's, or a file's page reading (decision 6),
    the seeing of an image file (PR6c decision 7) or the hearing of an audio file (PR6d decision 2), None for a file
    with none of those, which the file pipeline alone reads."""
    subject = f"blob:{each.sha256}"
    if each.job_type is not None:
        return _latest(runner, each.job_type, subject)
    return _latest(runner, OCR, subject) or _latest(runner, SEE, subject) or _latest(runner, TRANSCRIBE, subject)


def seen_images(runner: Tx | Snapshot, session_id: str) -> list[Input]:
    """The session's inputs the note sees as images: its photos, and its files a SEE job sees (PR6c decision 7)."""
    return [each for each in session_inputs(runner, session_id)
            if each.attachment["role"] == "photo" or each.is_file and (job := input_job(runner, each)) is not None and job.job_type == SEE]


def _notes_of(runner: Tx | Snapshot, session_id: str) -> list[Job]:
    """The session's note jobs, the first planned first."""
    return [job for job in jobs.of_subject(runner, f"{Entity.ITEM}:{session_id}") if job.job_type == NOTE]


def _will_send(job: Job) -> bool:
    """Whether the job sends without another plan or a Retry: queued, running, to be tried again, or once approved."""
    return job.state in jobs.UNFINISHED or jobs.awaiting_approval(job)


def _written(runner: Tx | Snapshot, job: Job) -> bool:
    """Whether the note job wrote a note the Hub still has: a purge takes one with what it read."""
    return artifacts.made_by(runner, job.job_key, LECTURE_NOTE) is not None


def _standing(runner: Tx | Snapshot, note: JobSpec) -> Job | None:
    """The job by which note, the one planning would write of its session now, is there or coming, and None when it is
    not (#233 decision 16, #245). Every question of which note of a session stands is this one: what the others give
    way to (_settle, _give_way), what a note about to be sent gives way to (_takes_turn), and whether what the
    session's note lacks is on its way (lacking). It is, of the note jobs that read all that note does, the one that will
    send, note's own first, else one that wrote a note. One the user turned away, or that was sent and failed, is
    neither there nor coming, so nothing gives way to it."""
    own, wanted = _keyed(runner, jobs.job_key(note, NOTE_PIPELINE)), set(note.params["inputs"])
    whole = [job for job in _notes_of(runner, note.params["session"]) if wanted.issubset(job.params["inputs"])]
    if own is not None and _will_send(own):
        return own
    return next((job for job in reversed(whole) if _will_send(job)), None) or next((job for job in reversed(whole) if _written(runner, job)), None)


def note_job(runner: Tx | Snapshot, session_id: str, takes: Collection[str]) -> Job | None:
    """The note job of the session that its page, the summaries and 다시 만들기 speak of: the one that will send,
    however old, else the latest. One that rests over an input the note leaves out now (its policy is not one the note's
    provider takes, or it left the session) is that only when there is no other. One that gave way to another
    (jobs.supersede) is none, even when no other is left. It does not ask _standing, which knows no job over a note
    that is neither there nor coming, one failed or turned away among them, and the page says how that one ended."""
    standing = [job for job in _notes_of(runner, session_id) if not jobs.is_released(job) and not jobs.is_superseded(job)]
    if sending := [job for job in standing if _will_send(job)]:
        return sending[-1]
    here = {each.sha256 for each in session_inputs(runner, session_id)}
    of_now = [job for job in standing if not _rests(runner, job)
              or all(sha256 in here and policy.effective_policy(runner, [f"blob:{sha256}"]) in takes for sha256 in job.inputs)]
    return next(reversed(of_now or standing), None)


def note_writing(runner: Tx | Snapshot, session_id: str, takes: Collection[str]) -> bool:
    """Whether the session's note job is WRITING."""
    job = note_job(runner, session_id, takes)
    return job is not None and job.state in WRITING


def _settle(tx: Tx, blobs: BlobStore, note: JobSpec, *, sends: bool, now: datetime | None = None) -> Job | None:
    """Make note, the one planning would write of the session now, the one that stands (#233 decision 16), and say which
    job that started. When it is to be sent (sends) its job is queued, or run again when it rests (_rests). The other
    note jobs give way to it (_give_way) once it is there or coming (_standing). Every path that plans a note ends here."""
    job, started = _keyed(tx, jobs.job_key(note, NOTE_PIPELINE)), None
    if sends and job is None:
        started = jobs.enqueue(tx, note, NOTE_PIPELINE)
    elif sends and _rests(tx, job):
        started = jobs.retry(tx, job.id, now=now or datetime.now(UTC))
    if (stands := _standing(tx, note)) is not None:
        _give_way(tx, blobs, note, stands)
    return started


def _texts(runner: Tx | Snapshot, blobs: BlobStore, job: Job) -> set[str]:
    """The Artifacts the note job reads that hold text: a note planned before #263 names the others too. One the Hub has
    no more counts."""
    named = {each: store.get(runner, EntityRef(Entity.ARTIFACT, each)) for each in job.params["inputs"]}
    return {each for each, artifact in named.items() if artifact is None or holds_text(blobs, artifact)}


def _give_way(tx: Tx, blobs: BlobStore, note: JobSpec, stands: Job) -> None:
    """End the session's other note jobs for stands, the job by which note is there or coming (_standing). Each other
    that would send ends: beside one that will send it is a second, and after one that is written it lacks something
    that note reads, and would put a note without it in its place. When stands will send, so does each blocked one of
    which note reads all. One blocked over what note leaves out stays: once that is allowed it is the note to write,
    under the approval it may have."""
    for job in _notes_of(tx, note.params["session"]):
        if job.id == stands.id:
            continue
        if _will_send(job) or _will_send(stands) and job.state is JobState.BLOCKED and _texts(tx, blobs, job).issubset(note.params["inputs"]):
            jobs.supersede(tx, job.id)


def _is_vacant(runner: Tx | Snapshot, session_id: str) -> bool:
    """Whether a note of the session that waited ended for its text (_outdated) and none has taken its place yet."""
    notes = _notes_of(runner, session_id)
    return bool(notes) and notes[-1].error == jobs.OUTDATED


def _outdated(runner: Tx | Snapshot, blobs: BlobStore, job: Job, survey: _Survey) -> bool:
    """Whether the note job reads text that a later reading of its file replaced, with other text or with none, so that
    planning does not read it now (_Survey.now). It is then never sent, whatever it waited for and whatever runs it:
    every plan of its session ends it (queue_plan), and one that no plan ends, having failed or being run just then, ends
    as it is about to be sent (_takes_turn). A reading that made nothing, or has yet to end, replaced nothing, and of a
    file that left the session, was purged or is not for the note's provider this says nothing."""
    read = [artifact for each in _texts(runner, blobs, job) if (artifact := store.get(runner, EntityRef(Entity.ARTIFACT, each))) is not None]
    return any(survey.now.get(each["subject_ref"].removeprefix("blob:"), {}).get(each["artifact_type"], each["id"]) != each["id"] for each in read)


def _about(runner: Tx | Snapshot, artifact_id: str) -> str | None:
    """The Blob the Artifact is about; None when the Hub has it no more."""
    artifact = store.get(runner, EntityRef(Entity.ARTIFACT, artifact_id))
    return None if artifact is None else artifact["subject_ref"].removeprefix("blob:")


def _takes_turn(tx: Tx, context: JobContext, job: Job) -> bool:
    """Whether the note, about to be sent, is still the one that stands, whatever ran it: its turn, an approval or a
    Retry (#233 decision 16). One that is _outdated ends here, whether or not there is another to write. One that lacks
    something planning would read now ends here when the note with it is there (_standing) or comes as this one ends
    (follows); when neither, as the user turned that one away, this one is sent (#245). One whose inputs a later job
    wrote a note of, or will, ends too: _standing is not asked there, as it would name this job itself, or an older
    note, over which the user may have run this one again. One that reads more than the session's note may now is sent on
    to the gateway, which says why not."""
    session_id, mine = job.params["session"], _texts(tx, context.blobs, job)
    gateway, survey = _gateway(context), partial(_survey, tx, context.registry, session_id, blobs=context.blobs)
    note = _note_of(tx, session_id, survey(takes=gateway.takes_in(tx, Capability.GENERATE)), None)
    outdated = _outdated(tx, context.blobs, job, survey(takes=gateway.takes_in(tx, Capability.GENERATE, _route_of(job)), in_trash=True))
    if outdated:
        ends = True
    elif isinstance(note, NoNote):
        return True
    elif (wanted := set(note.params["inputs"])) <= mine:
        notes = _notes_of(tx, session_id)
        later = notes[[each.id for each in notes].index(job.id) + 1:]
        ends = any((_will_send(each) or each.state is JobState.SUCCEEDED) and _texts(tx, context.blobs, each) == mine for each in later)
    else:
        ends = _standing(tx, note) is not None or follows(tx, context.blobs, job, note)
    if ends:
        jobs.supersede(tx, job.id, why=jobs.OUTDATED if outdated else jobs.SUPERSEDED, itself=True)
        _plan_again(tx, [session_id], job, context)
    elif wanted == mine:
        _give_way(tx, context.blobs, note, job)
    return not ends


@dataclass(frozen=True)
class Regenerated:
    job: Job


@dataclass(frozen=True)
class NotRegenerated:
    reason: str
    not_read: tuple[NotRead, ...] = ()
    """What the note waits for, when nothing reads it."""


def queue_plan(tx: Tx, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore, regenerate: str | None = None) -> JobSpec | NoNote:
    """Plan the session and queue every job its inputs need (enqueue lands on a job its job_key names already), such
    as the page reading of a file that came before the Hub read pages; the note's spec, if one is planned, is returned
    unqueued, and otherwise why there is none, as planning found it before it queued anything. The end hooks, 다시 만들기
    and the cloud permission all plan through here, so none of them leaves an input's job unplanned, nor a note waiting
    that is _outdated: it ends before anything asks which note stands or what has been read. A session in the trash is
    planned for one thing: the note that takes the place of one that waited and ended so, which would have gone from
    there; nothing more of it is read."""
    survey = _survey(tx, registry, session_id, takes=takes, blobs=blobs)
    if survey is _NOTHING_ABOUT and _is_vacant(tx, session_id):
        survey = replace(_survey(tx, registry, session_id, takes=takes, blobs=blobs, in_trash=True), planned=())
    for spec in survey.planned:
        registry.enqueue(tx, spec)
    for job in _notes_of(tx, session_id):
        if job.state in WRITING and _outdated(tx, blobs, job, survey):
            jobs.supersede(tx, job.id, why=jobs.OUTDATED)
    return _note_of(tx, session_id, survey, regenerate)


@dataclass(frozen=True)
class NotRead:
    """An input of a session of which the Hub read nothing, or nothing of its scanned pages, while nothing reads it."""

    input: Input
    why: str
    job: Job | None
    """The job its reading stopped at; None when none did, there being no reader for it, or nothing having asked for one."""
    holds: bool
    """Whether no new note is written until it is read."""
    planned: bool
    """Whether the next plan of the session, whatever brings it, queues its reading: its provider reads it, which costs.
    Only a Reprocess of its Capture reads any other."""
    partly: bool
    """Whether the rest of it is read: a PDF with text and scanned pages."""


def not_read(runner: Tx | Snapshot, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore) -> tuple[NotRead, ...]:
    """The session's inputs nothing was read of and nothing reads, as when the user cancelled their reading at any step
    of it, or it failed: the one place that knows them, for the session's page and 다시 만들기 (#245). A Reprocess of
    their Capture has them read, and for those planned so does what comes next (NotRead.planned). One the note leaves
    out by its policy is not among them: the page names those held back."""
    survey = _survey(runner, registry, session_id, takes=takes, blobs=blobs)
    return tuple(found for each in survey.unmade if (found := _not_read(runner, registry, blobs, each)) is not None)


def _not_read(runner: Tx | Snapshot, registry: JobRegistry, blobs: BlobStore, unmade: _Unmade) -> NotRead | None:
    """None while any job of its reading, or any ingest of a Capture that holds it, has yet to end: the first reading may
    still wait as a later one is cancelled. One that awaits approval then is why, for the note does not wait for it."""
    each = unmade.input
    subject = f"blob:{each.sha256}"
    found = dict(registry.statuses)[FILES_PLANNER](runner, each.attachment["id"]) if each.is_file else None
    own = [job for job_type in (OCR, SEE, TRANSCRIBE) if (job := _latest(runner, job_type, subject)) is not None]
    read_by = [*(found.jobs if found is not None else ()), *own]
    holders = runner.execute("SELECT DISTINCT capture_id FROM attachments WHERE blob_sha256 = ?", (each.sha256,)).fetchall()
    ingests = [job for (capture_id,) in holders for job in jobs.of_subject(runner, f"capture:{capture_id}") if job.job_type == INGEST]
    types = {job.job_type for job in read_by}
    readings = [job for job in jobs.of_subject(runner, subject) if job.job_type in types]
    if any(job.state in jobs.UNFINISHED for job in [*readings, *ingests]):
        return None
    awaits = next((job for job in readings if jobs.awaiting_approval(job)), None)
    stopped = awaits or next((job for job in reversed(read_by or ingests) if jobs.was_cancelled(job) or job.state is not JobState.SUCCEEDED), None)
    reading = "the reading of its scanned pages" if unmade.scanned else "its reading"
    if stopped is None:
        why = "nothing has asked for it to be read" if unmade.holds else "; ".join(found.facts if found is not None else ()) or "the Hub found nothing to read in it"
    elif stopped is awaits:
        why = "an earlier reading of it waits for your approval on the Approvals page"
    elif stopped.state is JobState.FAILED:
        why = f"{reading} failed"
    elif stopped.state is JobState.BLOCKED:
        why = f"{reading} is blocked: {stopped.outcome_code}"
    else:
        why = f"you skipped {reading}" if stopped.error == jobs.SKIPPED else f"{reading} was cancelled"
    text = artifacts.current(runner, subject, EXTRACTION) if unmade.scanned else None
    return NotRead(each, why, stopped, unmade.holds, unmade.planned, text is not None and holds_text(blobs, text))


def awaiting_inputs(runner: Tx | Snapshot, session_id: str, *, takes: Collection[str]) -> int:
    """How many of the session's inputs hold its note back because their latest job awaits the user's approval
    (holds_note, #189 decision 6)."""
    return sum(
        1 for each in session_inputs(runner, session_id)
        if (job := input_job(runner, each)) is not None and jobs.awaiting_approval(job) and holds_note(runner, job, takes)
    )


def why_unplanned(runner: Tx | Snapshot, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore) -> NoNote | None:
    """Why the session has no note job: why planning writes no note now (NoNote), or UNPLANNED when it would write one
    but nothing planned it, as when an input left the note by a policy tightened, a move to another session or a purge.
    None when a job of the note planning would write stands."""
    note = _note_of(runner, session_id, _survey(runner, registry, session_id, takes=takes, blobs=blobs), None)
    if isinstance(note, NoNote):
        return note
    return None if _keyed(runner, jobs.job_key(note, registry.pipeline(NOTE))) is not None else NoNote.UNPLANNED


@dataclass(frozen=True)
class Lacking:
    """The session's inputs planning would read something of now that its current note did not: at least one."""

    files: tuple[Input, ...]
    """Those the note reads nothing of."""
    read_again: tuple[Input, ...]
    """Those it read, of which more or something else has been read since."""


def _writer(runner: Tx | Snapshot, session_id: str) -> Job | None:
    """The job that wrote the session's current note; None without one."""
    current = artifacts.current(runner, f"{Entity.ITEM}:{session_id}", LECTURE_NOTE)
    return None if current is None else _keyed(runner, current["job_key"])


def emptied(runner: Tx | Snapshot, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore) -> tuple[Input, ...]:
    """The inputs whose text the session's current note was written from, while what was read of them since holds none: it
    brings no other note (_unread), so that one stays (#263 decision 5)."""
    writer = _writer(runner, session_id)
    if writer is None:
        return ()
    read = {_about(runner, each) for each in _texts(runner, blobs, writer)}
    return tuple(each for each in _survey(runner, registry, session_id, takes=takes, blobs=blobs).blank if each.sha256 in read)


def lacking(runner: Tx | Snapshot, registry: JobRegistry, session_id: str, *, takes: Collection[str], blobs: BlobStore) -> Lacking | None:
    """What the session's current note lacks of the one planning would write now, when that one is not coming (_standing)
    and so only 다시 만들기 brings it (#245 decision 4): a purge took the note that read it all, a Mutation let a file go,
    or the user turned the note away. None when it lacks nothing, and while there is no note."""
    writer = _writer(runner, session_id)
    if writer is None:
        return None
    note = _note_of(runner, session_id, _survey(runner, registry, session_id, takes=takes, blobs=blobs), None)
    if isinstance(note, NoNote) or (stands := _standing(runner, note)) is not None and _will_send(stands):
        return None
    lacks = set(note.params["inputs"]).difference(writer.params["inputs"])
    if not lacks:
        return None
    unread, read = {_about(runner, each) for each in lacks}, {_about(runner, each) for each in writer.params["inputs"]}
    found = [each for each in session_inputs(runner, session_id) if each.sha256 in unread]
    files, read_again = tuple(each for each in found if each.sha256 not in read), tuple(each for each in found if each.sha256 in read)
    return Lacking(files, read_again)


def regenerate(tx: Tx, registry: JobRegistry, session_id: str, nonce: str, *, takes: Collection[str], blobs: BlobStore) -> Regenerated | NotRegenerated:
    """다시 만들기 (decision 24): the session's note written again, under nonce, from what its inputs' jobs made; the
    recordings are not heard again (a Reprocess of their Capture does that). The same nonce again names the job it
    started. A session no note job stands for (note_job) gets the note planning would queue itself, under no nonce, so
    an input's end later plans no second one (why_unplanned). An input's job the session still needs
    is queued (queue_plan); nothing is started while the session's note job is WRITING, unless that rests
    (_rests) and so gives way, or while an input is still being read (NoNote.READING), the job just queued among them,
    or holds the note while nothing reads it (NotRead.holds); and the answer says why, as the session page does."""
    standing = note_job(tx, session_id, takes)
    note = queue_plan(tx, registry, session_id, takes=takes, blobs=blobs, regenerate=None if standing is None else nonce)
    if note is NoNote.READING:
        waiting = awaiting_inputs(tx, session_id, takes=takes)
        if waiting:
            return NotRegenerated(f"its recordings, photos and files are still being read: {waiting} wait for your approval on the "
                                  "Approvals page; the note comes by itself once each is approved or skipped, so press again only if it does not")
        survey = _survey(tx, registry, session_id, takes=takes, blobs=blobs)
        held = [_not_read(tx, registry, blobs, each) for each in survey.unmade if each.holds]
        if not survey.busy and None not in held:
            return NotRegenerated("it waits for what nothing reads", tuple(held))
        return NotRegenerated("its recordings, photos and files are still being read; the note comes by itself once they are, so press again only if it does not")
    if note is NoNote.NO_TEXT:
        if unread := sum(each.count for each in unread_of(tx, blobs, [each.sha256 for each in session_inputs(tx, session_id)]).values()):
            return NotRegenerated("what was read of its recordings, photos and files holds no text to write a note from, and "
                                  f"{unread} scanned {'page was' if unread == 1 else 'pages were'} not read, as the session's page says")
        return NotRegenerated("none of its recordings, photos and files holds any text to write a note from")
    if isinstance(note, NoNote):
        return NotRegenerated("none of what was made of its recordings, photos and files may go to the note's provider")
    started = _keyed(tx, jobs.job_key(note, NOTE_PIPELINE))
    if started is not None:
        return Regenerated(started)
    if standing is not None and (stands := jobs.get(tx, standing.id)).state in WRITING and not _rests(tx, stands):
        return NotRegenerated(f"its note job is {stands.state}")
    return Regenerated(_settle(tx, blobs, note, sends=True))


CLOUD = "cloud_allowed"
LOOSENED_FROM = ("blocked", "local_only")
"""The policies 클라우드 처리 허용 changes to cloud_allowed: of a recording, a photo or a file of a session, of the
web_snapshot Attachment of its Capture, or of the own value of its Capture."""
SNAPSHOT_ROLE = "web_snapshot"
"""The role of the Attachment a share sends its page in: no session reads it (INPUT_ROLES), but it is in the policy of
its Capture and of the Capture's page."""
LET_GO = ("applied", "duplicate")


@dataclass(frozen=True)
class Target:
    """What 클라우드 처리 허용 patches (#197 decision 2): an input Attachment of a lecture Capture, its web_snapshot
    Attachment (#203 decision 6: the Captures page refuses the Capture whole, so the session page lets go every holder
    of it), or the Capture itself while it has a cloud_policy of its own, which is in the minimum over each of its
    Attachments (#187 decision 2)."""

    ref: EntityRef
    policy: str
    """Its cloud_policy, as the applier compares it."""
    attachments: tuple[dict, ...]
    """The Attachments whose Blobs it lets go: the Attachment itself, or each of the Capture's inputs and web_snapshot
    Attachments, the minimum over each of which its own value is in (#203 Fix 1)."""

    @property
    def blobs(self) -> tuple[str, ...]:
        return tuple(dict.fromkeys(each["blob_sha256"] for each in self.attachments))

    @property
    def is_snapshot(self) -> bool:
        return self.ref.entity is Entity.ATTACHMENT and self.attachments[0].get("role") == SNAPSHOT_ROLE


@dataclass(frozen=True)
class Release:
    """The lecture Captures of a session one 클라우드 처리 허용 form lets go (#197 decision 5): those that hold the same
    bytes, directly or through another of them, since the session reads those bytes once; and what it patches."""

    captures: tuple[str, ...]
    """Their ids in the session's order (_about_session); the first is the one the form names."""
    targets: Mapping[str, Target]
    """Each Target by id: a Capture's input Attachments (inputs_of), its web_snapshot Attachments, then the Capture
    when it has a value of its own."""

    def holding(self, sha256: str) -> list[Target]:
        """The targets whose policy is in the minimum over the Blob."""
        return [target for target in self.targets.values() if sha256 in target.blobs]


class NotAllowable(ValueError):
    """The form names what is not a Target of the Capture's Release (another Capture's file, or the Capture once its own
    value is removed), or a policy not below cloud_allowed: the page is to be drawn again."""


@dataclass(frozen=True)
class Allowed:
    results: tuple[dict, ...]
    """The applier's result of each patch, in the order of the ids the form named."""
    patched: tuple[Target, ...]
    """What each of results patched."""
    retried: tuple[str, ...]
    """The jobs held back by a policy that run again: the Blobs', their Captures' pages' and their sessions' notes'."""
    regenerated: tuple[str, ...]
    """The notes planned again, under a nonce when planning lands on an earlier note."""
    still_blocked: tuple[tuple[str, str], ...]
    """Each Blob a stricter policy still holds back, with why."""

    @property
    def lost(self) -> list[Target]:
        """What changed since the page was drawn: its patch lost the compare-and-set."""
        return [target for target, result in zip(self.patched, self.results) if result["result"] == "conflict"]


def _attachments_of(runner: Tx | Snapshot, capture_id: str) -> list[dict]:
    return [json.loads(data) for (data,) in runner.execute("SELECT data FROM attachments WHERE capture_id = ? ORDER BY rowid", (capture_id,))]


def inputs_of(runner: Tx | Snapshot, capture_id: str) -> list[dict]:
    """The Attachments of a Capture a session reads: its audio_segment, photo and file (role file or text) ones."""
    return [attachment for attachment in _attachments_of(runner, capture_id) if attachment.get("role") in INPUT_ROLES]


def releases(runner: Tx | Snapshot, session_id: str) -> list[Release]:
    """Each lecture Capture of the session in one Release, with the others of the session that hold the same bytes."""
    about = _about_session(runner, session_id)
    captures = {each.capture["id"]: each.capture for each in about}
    blobs = {capture_id: {each.sha256 for each in about if each.capture["id"] == capture_id} for capture_id in captures}
    found: list[Release] = []
    placed: set[str] = set()
    for capture_id in captures:
        if capture_id in placed:
            continue
        group, shared = {capture_id}, set(blobs[capture_id])
        while joined := {other for other in captures if other not in group and blobs[other] & shared}:
            group |= joined
            shared.update(*(blobs[other] for other in joined))
        placed |= group
        found.append(_release(runner, [capture for each, capture in captures.items() if each in group]))
    return found


def _release(runner: Tx | Snapshot, captures: list[dict]) -> Release:
    targets: dict[str, Target] = {}
    for capture in captures:
        held = _attachments_of(runner, capture["id"])
        patched = (*(each for each in held if each.get("role") in INPUT_ROLES), *(each for each in held if each.get("role") == SNAPSHOT_ROLE))
        targets |= {each["id"]: Target(EntityRef(Entity.ATTACHMENT, each["id"]), each["cloud_policy"], (each,)) for each in patched}
        if (own := capture.get("cloud_policy")) is not None:
            targets[capture["id"]] = Target(EntityRef(Entity.CAPTURE, capture["id"]), own, patched)
    return Release(tuple(capture["id"] for capture in captures), targets)


def release_of(runner: Tx | Snapshot, session_id: str, capture_id: str) -> Release | None:
    """The Release of the session the Capture is in; None for a Capture that is not the session's."""
    return next((release for release in releases(runner, session_id) if capture_id in release.captures), None)


async def allow_cloud(
    core: Core, context: JobContext, session_id: str, capture_id: str, seen: Mapping[str, str], seed: str, *, now: datetime | None = None,
) -> Allowed:
    """클라우드 처리 허용 (decisions 10 and 23, PR6b for files, #197 for a Capture's own value, #203 for its page): the
    Targets in seen of the session's Release of the Capture (its recordings, photos and files, its web_snapshot
    Attachment, its own value while it has one, and the same of the other Captures of the session holding the same
    bytes), each patched from the policy the page showed (D18) to cloud_allowed through the applier; then, in one
    transaction, the jobs that policy held back run again: the BLOCKED policy_blocked jobs of each Blob a let-go Target
    is in (a Capture's: each of its inputs and web_snapshot Attachments; a file's page reading among them), of the
    current snapshot of each Capture a Target of which was let go (its page reading and classify.inbox planned in the
    Inbox, as the Captures page runs them, capture_policy.covered). The notes they held back do not run again; the note
    of what each session that has one of those Blobs holds now, whichever Capture it has it by (#245 decision 5), is
    planned, and stands in their place (_note_let_go, #233 decision 16): a job
    retried is no sign a note is coming, since one may end without planning any (a classify.inbox of a
    Capture filed since, #203 decision 4). The caller wakes the runner.

    A patch that lost its compare-and-set (conflict) lets nothing go; a Blob an open conflict or anything outside the
    Release holds stricter stays blocked and is named in still_blocked, with why (policy.held_stricter). The patch and
    the retry are not one transaction: sent again, the same seed makes the patches duplicates and the retry happens."""
    release = await core.db.read(lambda snap: release_of(snap, session_id, capture_id))
    if (release is None or not seen or any(each not in release.targets for each in seen)
            or any(policy not in LOOSENED_FROM for policy in seen.values())):
        raise NotAllowable("Allow from the session's page, drawn again: it names the recordings, photos and files of the Captures it lets go, "
                           "each Capture's own cloud_policy while it has one, and what each is now.")
    targets = [release.targets[each] for each in sorted(seen)]
    patches = [
        {"mutation_id": derived(seed, "allow_cloud", index), "op": "patch", "entity": target.ref.entity.value, "id": target.ref.id,
         "set": {"cloud_policy": {"from": seen[target.ref.id], "to": CLOUD}}}
        for index, target in enumerate(targets)
    ]
    results = await mutations.apply(core.db, patches, core.hub_device)
    let_go = list({each["id"]: each for target, result in zip(targets, results) if result["result"] in LET_GO for each in target.attachments}.values())
    at = now or datetime.now(UTC)
    gateway, registry = context.gateway, context.registry

    def run_again(tx: Tx) -> Allowed:
        retried: list[str] = []
        still: list[tuple[str, str]] = []
        loose = []
        held_by: dict[str, str] = {}
        for each in let_go:
            held_by.setdefault(each["blob_sha256"], each["capture_id"])
        for capture_id in dict.fromkeys(each["capture_id"] for each in let_go):
            if (page := _page_of(tx, capture_id)) is not None:
                held_by.setdefault(page, capture_id)
        for sha256, holder in held_by.items():
            if policy.effective_policy(tx, [f"blob:{sha256}"]) != CLOUD:
                still.append((sha256, policy.held_stricter(tx, sha256, holder, CLOUD).said))
                continue
            loose.append(sha256)
            retried += _retried(tx, f"blob:{sha256}", at)
        pressed = sessions_about(tx, [attachment for attachment in let_go if attachment["blob_sha256"] in loose])
        regenerated: list[str] = []
        if gateway is not None:
            takes = gateway.takes_in(tx, Capability.GENERATE)
            for noted in _sessions_of(tx, loose):
                before = {job.id for job in _notes_of(tx, noted)}
                nonce = derived(seed, f"note:{noted}", 0) if noted in pressed else None
                started = _note_let_go(tx, registry, noted, takes, nonce, core.blobs, at)
                if started is not None:
                    (retried if started.id in before else regenerated).append(started.id)
        return Allowed(tuple(results), tuple(targets), tuple(retried), tuple(regenerated), tuple(still))

    return await core.db.write(run_again)


def _page_of(runner: Tx | Snapshot, capture_id: str) -> str | None:
    """The content Blob of the Capture's current web_snapshot; None before its page was fetched or without a url."""
    snapshot = artifacts.current(runner, f"{Entity.CAPTURE}:{capture_id}", artifacts.WEB_SNAPSHOT)
    return None if snapshot is None else snapshot["content_blob"]


def _retried(tx: Tx, subject_ref: str, at: datetime) -> list[str]:
    """The ids of the subject's jobs blocked by a policy, each retried."""
    found = [job for job in jobs.of_subject(tx, subject_ref) if jobs.waits(job, {OutcomeCode.POLICY_BLOCKED})]
    return [jobs.retry(tx, job.id, now=at).id for job in found]


def _note_let_go(tx: Tx, registry: JobRegistry, session_id: str, takes: Collection[str], nonce: str | None, blobs: BlobStore, at: datetime) -> Job | None:
    """The note job started for the session now that more may go to its provider, once the jobs its inputs still need are
    queued (queue_plan, such as a file's page reading never planned): that of the note planning would write now, which
    every other gives way to (_settle), and none when its current note, or one being written this moment, reads all that
    note would, or while an input is being read, whose end plans it. Its own job runs again when it rests, a policy
    having held it back (fact A of #8 PR4); one that is over makes way for the same note under nonce, as the current
    note is another (fact B). nonce is None for a session that only holds the same bytes as what was let go: the user
    asked for no note of it, so nothing that was sent there, or turned away, is sent again (_is_sent); its page says what
    its note lacks (lacking). Whether to send is not asked of _standing, for which any note there would do: the user who
    pressed wants the current one to read what was let go."""
    note = queue_plan(tx, registry, session_id, takes=takes, blobs=blobs)
    if isinstance(note, NoNote):
        return None
    if nonce is None:
        return _settle(tx, blobs, note, sends=_is_sent(tx, note), now=at)
    current = artifacts.current(tx, note.subject_ref, LECTURE_NOTE)
    written = [each for each in _notes_of(tx, session_id) if each.state is JobState.RUNNING or current is not None and each.job_key == current["job_key"]]
    sends = _owed(tx, session_id) or not any(set(note.params["inputs"]) <= set(each.params["inputs"]) for each in written)
    job = _keyed(tx, jobs.job_key(note, NOTE_PIPELINE))
    if sends and job is not None and job.state not in WRITING and not _rests(tx, job):
        again = queue_plan(tx, registry, session_id, takes=takes, blobs=blobs, regenerate=nonce)
        assert isinstance(again, JobSpec)
        note = again
    return _settle(tx, blobs, note, sends=sends, now=at)


@dataclass(frozen=True)
class _Source:
    """An Artifact the note reads, the input it was made of and that input's Capture."""

    artifact: dict
    input: Input
    segments: int
    """How many audio_segment Attachments the Capture has."""

    def refs(self, block: Mapping, places: Iterable[dict] = ()) -> list[dict]:
        """The block's refs as the note cites them: a segment's span on the Capture's recording when its timeline
        places it, then places, an image's places on the session's recordings (image_places)."""
        timeline = self.input.capture.get("timeline")
        refs = []
        for ref in block.get("refs", ()):
            if timeline is not None and ref.get("kind") == "media_time" and "blob" in ref and self.input.attachment["role"] == "audio_segment":
                seq = self.input.attachment.get("seq", 0)
                start = capture_ms(timeline, self.segments, seq, ref["start_ms"])
                end = capture_ms(timeline, self.segments, seq, ref["end_ms"])
                if start is not None and end is not None:
                    ref = {"v": 1, "kind": "media_time", "capture": self.input.capture["id"], "start_ms": start, "end_ms": end}
            refs.append(dict(ref))
        return refs + [dict(place) for place in places]


IMAGE_HEAD_BYTES = 1 << 20
"""What of an image is read for its EXIF time: a JPEG's APP1 is at most 64 KiB and comes before its picture."""


def _head(blobs: BlobStore, sha256: str) -> bytes:
    try:
        with blobs.path_of(sha256).open("rb") as handle:
            return handle.read(IMAGE_HEAD_BYTES)
    except OSError:
        return b""


def when_taken(blobs: BlobStore, each: Input) -> tuple[datetime, str] | None:
    """When the image of a session input was taken and how exact that is (image_time, PR6c decision 8): worked out
    each time from the Attachment, its Capture's recording and its bytes, never stored."""
    return image_time(each.attachment, _head(blobs, each.sha256), each.capture.get("timeline"))


def image_places(each: Input, when: tuple[datetime, str] | None, recordings: Iterable[dict]) -> list[dict]:
    """Where an image is on the session's recordings, as a point (PR6c decision 8): a shutter on its own Capture's
    recording places it there alone, as the recording's own clock says (position_at), so a wall clock set back while
    recording does not move it; else its time (when_taken) places it on each recording it falls in
    (position_at_wall). A time outside a recording places it on none, and no time on none.

    A photo's captured_mono_ns is read on its Capture's timeline as if from the same boot (PR1 wire 7: the caller
    states it). It holds because Android puts a photo only in the recording Capture under way; the timeline's boot_id
    is not compared, since a photo carries none."""
    own, taken = each.capture.get("timeline"), each.attachment.get("captured_mono_ns")
    if own is not None and isinstance(taken, int):
        found = [(each.capture["id"], position_at(own, taken))]
    elif when is None:
        found = []
    else:
        wall_ms = (when[0] - EPOCH) // timedelta(milliseconds=1)
        found = [(capture["id"], position_at_wall(capture["timeline"], wall_ms)) for capture in recordings]
    return [{"v": 1, "kind": "media_time", "capture": capture_id, "start_ms": at, "end_ms": at} for capture_id, at in found if at is not None]


def recordings_of(inputs: Iterable[Input]) -> tuple[dict, ...]:
    """The Captures of a session's recordings that have a timeline, in session order, once each."""
    return tuple({each.capture["id"]: each.capture for each in inputs
                  if each.attachment["role"] == "audio_segment" and each.capture.get("timeline") is not None}.values())


def placed_inexactly(blobs: BlobStore, each: Input, recordings: Iterable[dict]) -> bool:
    """Whether an image has a place on a recording that comes from a time that is not exact (EXIF, or a captured_at
    its device marked low): what the session page's 시각이 부정확 names (PR6c decision 8, review row 6)."""
    when = when_taken(blobs, each)
    return when is not None and when[1] == LOW and bool(image_places(each, when, recordings))


@dataclass(frozen=True)
class _Session:
    title: str
    date: str
    course_id: str
    course_title: str
    sources: tuple[_Source, ...]
    recordings: tuple[dict, ...]
    """The Captures of the session's recordings that have a timeline, in session order."""

    def heading(self, named: bool) -> str:
        """What a note's prompt says the lecture is: its course's name and its own, or its date alone."""
        return f"Course: {citations.unmarked(self.course_title)}\nLecture: {citations.unmarked(self.title)}" if named else f"Lecture: {self.date}"


def _note_sources(snap: Snapshot, job: Job) -> _Session | str:
    """What the note job reads, or why it cannot be written."""
    session_id = job.params["session"]
    session = store.get(snap, EntityRef(Entity.ITEM, session_id))
    if session is None:
        return f"lecture session {session_id} is not in the Hub"
    course_id = session["fields"]["course_id"]
    course = store.get(snap, EntityRef(Entity.ITEM, course_id)) or {}
    inputs = session_inputs(snap, session_id)
    by_blob = {each.sha256: each for each in inputs}
    recordings = recordings_of(inputs)
    sources = []
    for artifact_id in job.params["inputs"]:
        artifact = store.get(snap, EntityRef(Entity.ARTIFACT, artifact_id))
        if artifact is None:
            return f"Artifact {artifact_id} the note reads is no longer in the Hub"
        made_of = by_blob.get(artifact["subject_ref"].removeprefix("blob:"))
        if made_of is None:
            return f"{artifact['subject_ref']} is no longer about lecture session {session_id}"
        (segments,) = snap.execute(
            "SELECT count(*) FROM attachments WHERE capture_id = ? AND json_extract(data, '$.role') = 'audio_segment'", (made_of.capture["id"],),
        ).fetchone()
        sources.append(_Source(artifact, made_of, segments))
    return _Session(session.get("title", ""), session["fields"]["date"]["date"], course_id, course.get("title", ""), tuple(sources), recordings)


def _label(each: Input, block: Mapping, heard: bool) -> str:
    """How the prompt names where a block comes from: (photo); nothing for a recording's transcript; or (file NAME p.N)
    with the file's name, which is the user's text and so cannot pass for a mark (citations.unmarked), and the page of
    a PDF page block, or (audio file NAME) when the block was heard, the transcript of an imported audio file (PR6d
    decision 2), which is no recording of the lecture and has no place on one. A subtitle file's cues cite spans of
    the file too, so what the input is decides, not the block's refs."""
    if each.attachment["role"] == "photo":
        return "(photo) "
    if not each.is_file:
        return ""
    name = each.attachment.get("original_filename")
    if name and len(name) > LABEL_NAME_CHARS:
        name = name[:LABEL_NAME_CHARS] + "…"
    page = next((ref["page"] for ref in block.get("refs", ()) if ref.get("kind") == "pdf_page" and isinstance(ref.get("page"), int)), None)
    parts = [*(["audio"] if heard else []), "file", *([citations.unmarked(name)] if name else []), *([f"p.{page}"] if page is not None else [])]
    return f"({' '.join(parts)}) "


def bounded(blocks: list[tuple[str, dict, str]], bound: int | None = None) -> tuple[list[tuple[str, dict, str]], int]:
    """The blocks a prompt lists, in order, while their lines stay within bound, a note's NOTE_PROMPT_CHARS by default,
    and how many are left out past it (PR6a decision 4). A line is a block's mark and its labelled text; the lines are
    joined by a blank line."""
    total = 0
    for index, (_, _, text) in enumerate(blocks):
        total += len(text) + len("[B:] ") + len(str(index + 1)) + (2 if index else 0)
        if total > (NOTE_PROMPT_CHARS if bound is None else bound):
            return blocks[:index], len(blocks) - index
    return blocks, 0


def shown(block: Mapping, cut: bool) -> str:
    """A block's text as a prompt lists it: its first BLOCK_CHARS, nothing in it to be read as a mark, and after it
    that it was cut, when a model's answer was."""
    text = block["text"] if len(block["text"]) <= BLOCK_CHARS else block["text"][:BLOCK_CHARS] + "…"
    return citations.unmarked(text) + (answers.CUT_IN_PROMPT if cut else "")


def _note_block(written: object) -> tuple[str, str, dict | None] | None:
    """A block the model wrote as (block_type, text, payload), or None when it is not one a note holds."""
    if not isinstance(written, Mapping) or written.get("type") not in NOTE_BLOCK_TYPES:
        return None
    text = _text(written.get("text"))
    if not text:
        return None
    if written["type"] != "quiz":
        return written["type"], text, None
    choices, answer = written.get("choices"), written.get("answer")
    if not isinstance(choices, list) or not all(isinstance(choice, str) for choice in choices):
        return None
    choices = [_text(choice) for choice in choices]
    if len(choices) < 2 or not all(choices):
        return None
    if isinstance(answer, bool) or not isinstance(answer, int) or not 0 <= answer < len(choices):
        return None
    payload = {"choices": choices, "answer": answer}
    explanation = _text(written.get("explanation"))
    return "quiz", text, payload | ({"explanation": explanation} if explanation else {})


def _cited(cites: object, held: citations.Allowed) -> tuple[list[dict], int]:
    """The Locators of the aliases cited that the prompt held, each once, and how many cited were not."""
    locators: list[dict] = []
    refused = 0
    for alias in cites if isinstance(cites, list) else ():
        try:
            found = citations.resolve([alias], held)
        except citations.CitationRefused:
            refused += 1
            continue
        locators += [locator for locator in found if locator not in locators]
    return locators, refused


def _when(day: object, at: object) -> tuple[str | dict, bool] | None:
    """The date the model gave, as an instant of that time in Korea, or as a local_date there when no time was given,
    and whether it is all day."""
    if not isinstance(day, str) or not DATE.fullmatch(day):
        return None
    try:
        parsed = date.fromisoformat(day)
    except ValueError:
        return None
    if isinstance(at, str) and TIME.fullmatch(at):
        try:
            clock = time.fromisoformat(at)
        except ValueError:
            clock = None
        if clock is not None:
            return instant(datetime.combine(parsed, clock, tzinfo=DISPLAY_ZONE)), False
    return {"date": parsed.isoformat(), "tz": DISPLAY_ZONE.key}, True


def _proposal(written: object, course_id: str, held: citations.Allowed) -> tuple[dict | None, list[dict], int]:
    """A create_item the model suggested, its evidence and how many of its citations were refused; None for one that
    names no known kind or no title."""
    if not isinstance(written, Mapping):
        return None, [], 0
    evidence, refused = _cited(written.get("cites"), held)
    title = _text(written.get("title"))
    kind = written.get("kind")
    if kind not in SUGGESTED_KINDS or not title:
        return None, evidence, refused
    proposed = {"kind": kind, "title": title, "fields": {"course_id": course_id}}
    when = _when(written.get("date"), written.get("time"))
    if when is not None:
        proposed[SUGGESTED_KINDS[kind]], proposed["all_day"] = when
    return proposed, evidence, refused


def _gateway(context: JobContext) -> ProviderGateway:
    if context.gateway is None:
        raise RuntimeError("a lecture job sends to a provider and the runner has no gateway")
    return context.gateway


@dataclass(frozen=True)
class _Heard:
    text: str
    route: Route | None


def _heard_before(kept: Path, cut: list[Piece], route: Route) -> dict[int, _Heard]:
    """What earlier attempts heard of the pieces cut now, by index, through route: a piece whose kept span differs,
    which another route heard, or whose file does not read, is sent again, so a transcript is one model's."""
    heard = {}
    for index, piece in enumerate(cut):
        try:
            kept_piece = json.loads((kept / f"{index}.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if not isinstance(kept_piece, dict) or [kept_piece.get("start_ms"), kept_piece.get("end_ms")] != [piece.start_ms, piece.end_ms]:
            continue
        named = kept_piece.get("route")
        if named != {"provider": route.provider, "model": route.model}:
            continue
        heard[index] = _Heard(kept_piece.get("text", ""), route)
    return heard


def _keep_heard(kept: Path, index: int, piece: Piece, heard: _Heard) -> None:
    kept.mkdir(parents=True, exist_ok=True)
    route = None if heard.route is None else {"provider": heard.route.provider, "model": heard.route.model}
    written = kept / f"{index}.json.part"
    written.write_text(json.dumps({"start_ms": piece.start_ms, "end_ms": piece.end_ms, "text": heard.text, "route": route}, ensure_ascii=False), encoding="utf-8")
    written.replace(kept / f"{index}.json")


@functools.lru_cache(maxsize=1024)
def _stated_ms(path: Path) -> int | None:
    """How long the media extractor read an audio file to play (its media_info block's duration), from the extraction
    body at path; None when it states none. A body is a Blob and never changes, so a process reads it once."""
    body = json.loads(path.read_bytes())
    for block in body["blocks"]:
        if block.get("block_type") == "media_info":
            duration = (block.get("payload") or {}).get("duration_ms")
            return duration if isinstance(duration, int) and not isinstance(duration, bool) and duration > 0 else None
    return None


def _windows(length_ms: int | None) -> list[Window | None]:
    """The windows a Blob is decoded in: the whole of it (None) when its length is not known, as a recording's
    segment's is not; else ffmpeg_tool.LONGEST_DECODED_S each, the last running to the end, so a length the extractor
    read short (an MP3's, estimated from its first frames) loses nothing."""
    if length_ms is None:
        return [None]
    step = ffmpeg_tool.LONGEST_DECODED_S * 1000
    return [(start, step if start + step < length_ms else None) for start in range(0, length_ms, step)]


def _kept(heard: Path, window: Window | None) -> Path:
    return heard if window is None else heard / str(window[0])


def _left(heard: Path, window: Window, length_ms: int, route: Route) -> Audio:
    """What is left to send of a window, judged before it is decoded: its length less the pieces route heard of it,
    and a second for the rounding up of each piece past the first it may be cut into (pieces are at least
    audio.SHORTEST_MS), so the estimate covers what its pieces are judged at once cut. No bytes are read for it."""
    start, length = window
    whole = (length_ms - start) if length is None else length
    heard_ms = 0
    for kept_piece in _kept(heard, window).glob("[0-9]*.json"):
        try:
            read = json.loads(kept_piece.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            continue
        if isinstance(read, dict) and read.get("route") == {"provider": route.provider, "model": route.model}:
            span = read.get("end_ms", 0) - read.get("start_ms", 0)
            heard_ms += span if isinstance(span, int) and span > 0 else 0
    left = max(0, whole - heard_ms)
    return Audio(b"", "audio/wav", left + 1000 * (max(1, left // SHORTEST_MS) - 1))


def _window_heard(heard: Path, window: Window | None, route: Route) -> list[tuple[int, int, str]] | None:
    """The spans and text of a window route heard whole on an earlier attempt, or None."""
    if window is None:
        return None
    try:
        kept = json.loads((_kept(heard, window) / WINDOW_HEARD).read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    if not isinstance(kept, dict) or kept.get("route") != {"provider": route.provider, "model": route.model}:
        return None
    return [(start, end, text) for start, end, text in kept["spans"]]


def _keep_window(kept: Path, spans: list[tuple[int, int, str]], route: Route) -> None:
    kept.mkdir(parents=True, exist_ok=True)
    written = kept / f"{WINDOW_HEARD}.part"
    written.write_text(json.dumps({"spans": spans, "route": {"provider": route.provider, "model": route.model}}, ensure_ascii=False), encoding="utf-8")
    written.replace(kept / WINDOW_HEARD)


def _sendable(data: bytes) -> Image | Failed:
    """What of an image goes to the provider: a JPEG with only the segments a decoder reads (jpeg.without_metadata), or
    a PNG with only the chunks that draw it (png_meta), each checked whole; a Failed for anything else. CPU work over
    up to PHOTO_MAX_BYTES, so the caller runs it in a thread (PR6c review row 3)."""
    try:
        if jpeg.is_jpeg(data):
            return Image(jpeg.without_metadata(data), "image/jpeg", SEE_PROMPT, SEE_MAX_OUTPUT_TOKENS)
        if png_meta.is_png(data):
            return Image(png_meta.without_metadata(data), "image/png", SEE_PROMPT, SEE_MAX_OUTPUT_TOKENS)
    except (jpeg.NotJpeg, png_meta.NotPng) as error:
        return Failed(f"the photo is not a whole JPEG or PNG: {error}", OutcomeCode.CORRUPT)
    return Failed("the photo is neither a JPEG nor a PNG", OutcomeCode.UNSUPPORTED)


def _page_image(work: Path, page: int) -> bytes | Failed:
    """The PNG the child drew of page, checked before the Hub reads it as the rendition path checks the converter's
    PDF, since a hostile PDF would take over the child: a regular file in the job's DRAWN directory and not a link
    (nor the directory one), within OCR_PAGE_MAX_BYTES, starting with the PNG signature. Else the job fails (past the
    bound, as unsafe) and nothing is sent."""
    drawn = work / DRAWING / DRAWN
    path = drawn / f"{page}.png"
    broken = Failed(f"the child's result breaks the contract: page {page} is not a PNG it drew in {DRAWN}")
    if drawn.resolve() != work.resolve() / DRAWING / DRAWN or path.is_symlink():
        return broken
    try:
        fd = os.open(path, os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_BINARY", 0))
    except OSError:
        return broken
    held = os.fstat(fd)
    if not stat.S_ISREG(held.st_mode):
        os.close(fd)
        return broken
    with os.fdopen(fd, "rb") as handle:
        data = handle.read(OCR_PAGE_MAX_BYTES + 1)
    if len(data) > OCR_PAGE_MAX_BYTES:
        return unsafe(f"the child's image of page {page} holds more than {OCR_PAGE_MAX_BYTES} bytes")
    if not data.startswith(png.SIGNATURE):
        return broken
    return data


@dataclass(frozen=True)
class _PageRead:
    text: str
    cut: answers.WhyUnread | None
    """Why the text ends early, or there is none; None: it is the whole page."""

    @property
    def unread(self) -> bool:
        """Its answer ended before any text; a page whose whole answer is empty is blank."""
        return self.cut is not None and not self.text


SENT_IN_TURN = {answers.NOT_SENT: 0, answers.TRIES_RAN_OUT: 2}
"""Which unread pages are sent first when they are read again: those never sent, then those a model gave no text for,
then those that failed."""


def _failures_since(runner: Tx | Snapshot, job: Job, reading: str | None) -> int:
    """How many sends got no answer in the job, and, for one that reads again the unread pages of reading, in each such
    job: since every attempt starts that many pages on, a later one goes on behind the pages that failed however the
    jobs before it ended, the Hub's stop among them. Read from the audit log, which outlives a job's work directory."""
    keys = {job.job_key} | {each.job_key for each in jobs.of_subject(runner, job.subject_ref) if reading is not None and each.params.get(READS_AGAIN) == reading}
    return sum(unanswered_under(runner, key) for key in keys)


def _is_current(runner: Tx | Snapshot, reading: Mapping) -> bool:
    current = artifacts.current(runner, reading["subject_ref"], reading["artifact_type"])
    return current is not None and current["id"] == reading["id"]


def _any_read(read: Mapping[int, _PageRead]) -> bool:
    return any(not each.unread for each in read.values())


def _read_before(kept: Path, pages: list[int], route: Route, *, mixed: bool) -> dict[int, _PageRead]:
    """What earlier attempts read off the pages, by page, through route, with whether it was cut: a page another route
    read, or whose file does not read, is sent again, so a reading is one model's. Under mixed, for a reading that adds
    to another, a page any route read is kept, and one another route gave no text for is asked again."""
    read = {}
    for page in pages:
        try:
            kept_page = json.loads((kept / f"{page}.json").read_text(encoding="utf-8"))
            found = _PageRead(str(kept_page["text"]), None if kept_page["cut"] is None else Cut(kept_page["cut"]))
            if kept_page["route"] == {"provider": route.provider, "model": route.model} or mixed and not found.unread:
                read[page] = found
        except (OSError, ValueError, KeyError, TypeError):
            continue
    return read


def _keep_read(kept: Path, page: int, read: _PageRead, route: Route) -> None:
    kept.mkdir(parents=True, exist_ok=True)
    written = kept / f"{page}.json.part"
    written.write_text(json.dumps({"page": page, "text": read.text, "cut": read.cut, "route": {"provider": route.provider, "model": route.model}}, ensure_ascii=False), encoding="utf-8")
    written.replace(kept / f"{page}.json")


async def take_over(context: JobContext, job: Job) -> bool:
    """Keep, in the work directory of a job that reads pages again, the pages read by each such job that ended for a
    later one, then remove those jobs' directories, as a job's end removes its own (#233 decisions 11 and 13). One a
    page of which could not be copied (a full disk) stays, and False is returned: it is copied the next time (decision
    18). Run as the later one is asked for and again as it starts, since it may start first; the pages a blocked
    reading of the whole file holds are copied then too, and stay its own."""
    if context.work_root is None or READS_AGAIN not in job.params:
        return True
    ended = await context.db.read(lambda snap: [
        each for each in jobs.of_subject(snap, job.subject_ref) if each.job_type == OCR and jobs.is_superseded(each) and each.id != job.id])

    def moved() -> bool:
        whole = True
        for each in ended:
            if not (earlier := context.work_dir(each)).is_dir():
                continue
            if _copy_read(earlier / READ_PAGES, context.work_dir(job) / READ_PAGES):
                shutil.rmtree(earlier, ignore_errors=True)
            else:
                whole = False
        return whole
    return await asyncio.to_thread(moved)


def _copy_read(earlier: Path, kept: Path) -> bool:
    """Copy each page with an answer to keep that kept lacks, and say whether none is left to copy. A page that ended
    without text is not copied: the model set now is asked. Nor is a file that holds no page."""
    copied = True
    for path in sorted(earlier.glob("*.json")):
        try:
            page = json.loads(path.read_text(encoding="utf-8"))
            if (page["cut"] is None or page["text"]) and not (kept / path.name).exists():
                _keep_read(kept, page["page"], _PageRead(page["text"], page["cut"]), Route(page["route"]["provider"], page["route"]["model"]))
        except OSError as error:
            log.warning("a page read before could not be kept: %s", type(error).__name__)
            copied = False
        except (ValueError, KeyError, TypeError):
            continue
    return copied


def _held(context: JobContext, sha256: str) -> Path:
    path = context.blobs.path_of(sha256)
    if not path.is_file():
        raise FileNotFoundError(f"the file of Blob {sha256} is missing")
    return path


async def _recorded(
    context: JobContext, job: Job, artifact_type: str, body: dict, schema: str, *, route: Route | None, then=None,
    stands: Callable[[Tx], bool] | None = None,
) -> Finished | None:
    """Record body as the job's Artifact, and in the same transaction what then does with it. Nothing is recorded and
    None returned when stands, asked there, says that what body was made for no longer does."""
    violations = validate(schema, body)
    if violations:
        return Failed(f"the {artifact_type} body breaks the contract: {violations}")

    def record(tx: Tx, content: str) -> bool:
        if stands is not None and not stands(tx):
            return False
        artifact = artifacts.record(tx, job, artifact_type, content, route=route)
        if _ended(job, body).outcome_code is OutcomeCode.PARTIAL:
            jobs.partly_made(tx, job.id)
        if then is not None:
            then(tx, artifact)
        return True

    try:
        if not await results.keep(context, canonical_json(body), record):
            return None
    except artifacts.BreaksContract as error:
        return Failed(str(error), OutcomeCode.UNSUPPORTED)
    return Succeeded()


async def _recorded_before(context: JobContext, job: Job, artifact_type: str) -> Succeeded | None:
    """How a job that recorded its Artifact already ends, as it would have when it did, partial for one marked cut or
    with pages left out: the Hub stopped before it wrote the end down. None while there is no Artifact."""
    made = await context.db.read(lambda snap: artifacts.made_by(snap, job.job_key, artifact_type))
    if made is None:
        return None
    try:
        body = json.loads(await asyncio.to_thread(context.blobs.path_of(made["content_blob"]).read_bytes))
    except OSError:
        body = {}
    return _ended(job, body)


async def _reading_now(context: JobContext, subject_ref: str) -> tuple[dict, dict] | None:
    """The PDF's current page reading and its body; None when it has none any more."""
    current = await context.db.read(lambda snap: artifacts.current(snap, subject_ref, OCR_TEXT))
    if current is None:
        return None
    try:
        return current, json.loads(await asyncio.to_thread(context.blobs.path_of(current["content_blob"]).read_bytes))
    except FileNotFoundError:
        return None


def _page_number(block: Mapping) -> int:
    return next((ref["page"] for ref in block.get("refs", ()) if ref.get("kind") == "pdf_page"), 0)


def _pages_body(job: Job, sha256: str, read: Mapping[int, _PageRead], held: Mapping | None = None) -> dict:
    """The body of a page reading: a block for each page of read with text, and the marks of those that were cut or not
    read; under held, the body of an earlier reading, its blocks as they are, its marks and what read adds, by page."""
    blocks = [] if held is None else list(held["blocks"])
    cut = set() if held is None else set(answers.cut_blocks(held))
    unread = {} if held is None else answers.unread_pages(held)
    added = 0
    for page, each in read.items():
        if each.text:
            blocks.append({"id": block_id(job.job_key, added), "block_type": "page", "text": each.text,
                           "refs": [{"v": 1, "kind": "pdf_page", "blob": sha256, "page": page}]})
            added += 1
            if each.cut is not None:
                cut.add(blocks[-1]["id"])
        if each.unread:
            unread[page] = each.cut
        else:
            unread.pop(page, None)
    blocks.sort(key=_page_number)
    return _marked({"v": 1, "blocks": blocks}, answers.cut_warnings([block["id"] for block in blocks if block["id"] in cut], dict(sorted(unread.items()))))


def _marked(body: dict, warnings: list[dict]) -> dict:
    return body | ({"warnings": warnings} if warnings else {})


def _ended(job: Job, body: Mapping) -> Succeeded:
    part = job.params.get("left_out") or answers.warned(body, answers.OUTPUT_CUT) or answers.warned(body, answers.PAGES_UNREAD)
    return Succeeded(OutcomeCode.PARTIAL) if part else Succeeded()


def _note_reads(params: Mapping) -> Iterable[str]:
    return params["inputs"]


def _plan_again(tx: Tx, session_ids: Iterable[str], ended: Job, context: JobContext) -> None:
    """Plan each session again as ended ended: what its inputs need is queued, and the note planning would write now is
    the one that stands (_settle), sent when it follows (follows). Nothing on a Hub without a provider gateway."""
    if context.gateway is None:
        return
    takes = context.gateway.takes_in(tx, Capability.GENERATE)
    for session_id in session_ids:
        note = queue_plan(tx, context.registry, session_id, takes=takes, blobs=context.blobs)
        if isinstance(note, JobSpec):
            _settle(tx, context.blobs, note, sends=follows(tx, context.blobs, ended, note))


def rereads(tx: Tx | Snapshot, files: Files, view: CaptureView, source: Source) -> bool:
    """Whether this ingest, a Reprocess, queues the identify of the Source. The end of that, or of the reading it picks,
    plans the sessions the Blob is about and its classification, so that one Reprocess sends one of each, of what was
    read again; a Cancel of it plans nothing, and a session's page says what its note lacks (lacking, why_unplanned). No
    such end comes for a photo or a segment whose job stands, being in an earlier Capture too, nor for a file that
    another Capture had this Reprocess read before."""
    return view.reprocess is not None and _keyed(tx, jobs.job_key(identify_spec(source.sha256, view.reprocess), files.identify_pipeline)) is None


class Lectures:
    """The lecture pipeline's handlers, planner and end hooks; decoder is the ffmpeg the probe found, or None, and files
    the file pipeline that reads a session's files, whose identify and readers end by planning their sessions again."""

    def __init__(self, decoder: Decoder | None, files: Files) -> None:
        self.decoder = decoder
        self.files = files

    def register(self, registry: JobRegistry) -> None:
        registry.handle(TRANSCRIBE, TRANSCRIBE_PIPELINE, self.transcribe)
        registry.handle(SEE, SEE_PIPELINE, self.see)
        registry.handle(OCR, OCR_PIPELINE, self.read_pages)
        registry.handle(NOTE, NOTE_PIPELINE, self.note)
        registry.handle(revisions.COMPARE, revisions.COMPARE_PIPELINE, revisions.compare)
        registry.plan(PLANNER, self.plan)
        for job_type in (TRANSCRIBE, SEE, OCR, IDENTIFY, *self.files.extractors):
            registry.on_end(job_type, self.ended)
        registry.on_end(NOTE, self.note_ended)

    async def plan(self, view: CaptureView, context: JobContext) -> list[JobSpec]:
        """What the sessions the Capture is about need, but for the note: one that waits for nothing, every input being
        read already, is made the one that stands here (_settle, #245 decision 3), sent as _is_sent says, unless a file
        of its session is to be read again (rereads), whose end plans it then. Nothing on a Hub without a provider
        gateway."""
        gateway = context.gateway
        if gateway is None:
            return []

        def planned(tx: Tx) -> list[JobSpec]:
            takes, needed = gateway.takes_in(tx, Capability.GENERATE), []
            for session_id in sessions_about(tx, view.attachments):
                for spec in plan_session(tx, context.registry, session_id, takes=takes, blobs=context.blobs, reprocess=view.reprocess, captures={view.capture["id"]}):
                    if spec.job_type == NOTE:
                        again = any(rereads(tx, self.files, view, source) for each in view.attachments
                                    if (source := attachment_source(each)) is not None and session_id in sessions_about(tx, [each]))
                        _settle(tx, context.blobs, spec, sends=not again and _is_sent(tx, spec))
                    else:
                        needed.append(spec)
            return needed

        return await context.db.write(planned)

    def ended(self, tx: Tx, job: Job, context: JobContext) -> None:
        """A segment's or photo's job ended, or a file's identify, reading or page reading, a restart's failure among those (its hook
        runs when the runner starts): plan again each session its Blob is about, or was before a purge took its
        Attachments and their links with it (jobs.WAS_ABOUT). A job that awaited approval as it was purged (#189) had held
        the note, so that is planned as after an approval; one that had yet to end sends no more than the note a session is
        left without (_is_vacant). Of a job an earlier build released the sessions are not known: every one is planned for
        the first kind, which plans nothing new where nothing changed (#189 decision 3), and none for the second."""
        if not jobs.is_released(job):
            sessions = _sessions_of(tx, [job.subject_ref.removeprefix("blob:")])
        elif job.state is JobState.CANCELLED:
            sessions = [each for each in job.params.get(jobs.WAS_ABOUT, ()) if _is_vacant(tx, each)]
        else:
            sessions = job.params[jobs.WAS_ABOUT] if jobs.WAS_ABOUT in job.params else _all_sessions(tx)
        _plan_again(tx, sessions, job, context)

    def note_ended(self, tx: Tx, job: Job, context: JobContext) -> None:
        """A note came to rest without sending anything (_rests), as when an input's policy became stricter after it was
        planned (decision 7: "그사이 정책이 엄격해졌으면 Blocked이고, 다시 계획합니다"), or a purge took one of its
        files while it waited (#233 decisions 12 and 16): plan its session again, which writes the note of the rest. One
        that waits for its provider to be set up leaves no rest to write, and a plan has what else the session was given
        since read, which costs."""
        if jobs.is_released(job) or _rests(tx, job) and not jobs.waits(job, {OutcomeCode.NOT_SET_UP}):
            _plan_again(tx, [job.params["session"]], job, context)

    async def transcribe(self, job: Job, context: JobContext) -> Finished:
        """Decode the segment, cut it and send each piece to one route: the job's, or, for a job planned before one was
        set, the one set as this attempt starts; with neither, the job waits as not set up and sends nothing. A piece
        that route heard before (kept in the job's work directory between its attempts) is not sent again. A decode that ran out of time (DecodeTimedOut) is raised, so the runner
        tries the job again later rather than failing the segment as corrupt.

        A Blob the media extractor read the length of, an imported audio file (PR6d Fix 1), is judged whole from that
        length before anything is decoded, refused as unsafe_input past LONGEST_HEARD_S, and decoded a window of
        ffmpeg_tool.LONGEST_DECODED_S at a time (_windows); a window heard whole is neither decoded nor sent again."""
        if await context.db.read(lambda snap: artifacts.made_by(snap, job.job_key, TRANSCRIPT)) is not None:
            return Succeeded()
        if self.decoder is None:
            return Blocked(OutcomeCode.NEEDS_CONVERSION, "ffmpeg is not set, so the segment cannot be decoded: serve --ffmpeg PATH names it, then retry")
        gateway = _gateway(context)
        route = _route_of(job) or await context.db.read(lambda snap: provider_settings.read(snap).routes.get(Capability.TRANSCRIBE))
        if route is None:
            return Blocked(OutcomeCode.NOT_SET_UP, f"no provider is set for {Capability.TRANSCRIBE}; set one, then retry")
        sha256 = job.inputs[0]
        source = _held(context, sha256)
        work = context.work_dir(job)
        inputs = [f"blob:{sha256}"]
        extracted = await context.db.read(lambda snap: artifacts.current(snap, f"blob:{sha256}", EXTRACTION))
        length_ms = None if extracted is None else await asyncio.to_thread(_stated_ms, context.blobs.path_of(extracted["content_blob"]))
        if length_ms is not None and length_ms > LONGEST_HEARD_S * 1000:
            return Failed(f"the file plays {length_ms // 1000} s, longer than the {LONGEST_HEARD_S} s the Hub transcribes", OutcomeCode.UNSAFE_INPUT)
        windows = _windows(length_ms)
        done = await asyncio.to_thread(lambda: {index: _window_heard(work / HEARD, window, route) for index, window in enumerate(windows)})
        if length_ms is not None:
            left = [_left(work / HEARD, window, length_ms, route) for index, window in enumerate(windows) if done[index] is None]
            if left:
                judged = await gateway.judge(Capability.TRANSCRIBE, inputs, left, job_key=job.job_key, route=route)
                if isinstance(judged, Denied):
                    return judged.blocked()
                if isinstance(judged, AlreadyMade):
                    return Succeeded()
        spans: list[tuple[int, int, str]] = []
        for index, window in enumerate(windows):
            heard = done[index]
            if heard is None:
                heard = await self._hear(job, context, gateway, route, source, work, window)
                if not isinstance(heard, list):
                    return heard
            spans += heard
        blocks = []
        for start_ms, end_ms, text in spans:
            if text:
                ref = {"v": 1, "kind": "media_time", "blob": sha256, "start_ms": start_ms, "end_ms": end_ms}
                blocks.append({"id": block_id(job.job_key, len(blocks)), "block_type": "paragraph", "text": text, "refs": [ref]})
        used = route if spans else None
        body = {"v": 1, "blob": sha256, "blocks": blocks}
        return await _recorded(context, job, TRANSCRIPT, body, "artifact/transcript", route=used)

    async def _hear(
        self, job: Job, context: JobContext, gateway: ProviderGateway, route: Route, source: Path, work: Path, window: Window | None,
    ) -> list[tuple[int, int, str]] | Finished:
        """Decode the window (the whole segment for None), cut it and send each piece not heard before: the spans, on
        the whole file, and text of its pieces, or how the job ends."""
        assert self.decoder is not None
        offset = 0 if window is None else window[0]
        kept = _kept(work / HEARD, window)
        decoding = work / DECODING
        shutil.rmtree(decoding, ignore_errors=True)
        decoding.mkdir(parents=True)
        try:
            await self.decoder.decode(source, decoding / DECODED, decoding, *([] if window is None else [window]))
            cut = await asyncio.to_thread(pieces, decoding / DECODED)
        except CannotStart as error:
            return Blocked(OutcomeCode.NEEDS_CONVERSION, f"{error}; once it is back, retry")
        except (DecodeFailed, NotPcm) as error:
            return Failed(f"the segment could not be decoded: {error}", OutcomeCode.CORRUPT)
        finally:
            shutil.rmtree(decoding, ignore_errors=True)
        inputs = [f"blob:{job.inputs[0]}"]
        heard = await asyncio.to_thread(_heard_before, kept, cut, route)
        unheard = [(index, piece, Audio(piece.wav, "audio/wav", piece.duration_ms)) for index, piece in enumerate(cut) if index not in heard]
        if unheard:
            judged = await gateway.judge(Capability.TRANSCRIBE, inputs, [audio for _, _, audio in unheard], job_key=job.job_key, route=route)
            if isinstance(judged, Denied):
                return judged.blocked()
            if isinstance(judged, AlreadyMade):
                return Succeeded()
        for index, piece, audio in unheard:
            answered = await gateway.transcribe(inputs, audio, job_key=job.job_key, route=route)
            if isinstance(answered, Denied):
                return answered.blocked()
            if isinstance(answered, AlreadyMade):
                return Succeeded()
            if answered.reply.cut is not None:
                return Failed(f"{answers.why_cut(answered.reply.cut)} in a piece of the recording; a cut transcript is not kept")
            heard[index] = _Heard(_text(answered.reply.text), answered.route)
            await asyncio.to_thread(_keep_heard, kept, index, piece, heard[index])
        spans = [(offset + piece.start_ms, offset + piece.end_ms, heard[index].text) for index, piece in enumerate(cut)]
        if window is not None:
            await asyncio.to_thread(_keep_window, kept, spans, route)
        return spans

    async def see(self, job: Job, context: JobContext) -> Finished:
        """Describe a photo, or an image file of a session (PR6c decision 7): a JPEG with only the segments a decoder
        reads, or a PNG with only the chunks that draw it, checked whole before it goes (_sendable); HEIC and its kin
        wait for a conversion, and anything else is unsupported. A description that was cut is kept and marked, the job
        ending partial; one cut before any text fails the job, which sends once (#228 decisions 8 and 10)."""
        if (before := await _recorded_before(context, job, IMAGE_DESCRIPTION)) is not None:
            return before
        gateway = _gateway(context)
        sha256 = job.inputs[0]
        source = _held(context, sha256)
        if source.stat().st_size > PHOTO_MAX_BYTES:
            return Failed(f"the photo is larger than {PHOTO_MAX_BYTES} bytes", OutcomeCode.UNSAFE_INPUT)
        data = await asyncio.to_thread(source.read_bytes)
        if data[4:8] == b"ftyp":
            return Blocked(OutcomeCode.NEEDS_CONVERSION, "a HEIC, HEIF or AVIF photo is not sent; only a JPEG or a PNG is, without its metadata")
        image = await asyncio.to_thread(_sendable, data)
        if isinstance(image, Failed):
            return image
        answered = await gateway.see([f"blob:{sha256}"], image, job_key=job.job_key, route=_route_of(job))
        if isinstance(answered, Denied):
            return answered.blocked()
        if isinstance(answered, AlreadyMade):
            return await _recorded_before(context, job, IMAGE_DESCRIPTION) or Succeeded()
        text, cut = _text(answered.reply.text), answered.reply.cut
        if cut is not None and not text:
            return Failed(f"{answers.why_cut(cut, SEE_MAX_OUTPUT_TOKENS)} without any text")
        blocks = [{"id": block_id(job.job_key, 0), "block_type": "paragraph", "text": text, "refs": [_whole(sha256)]}] if text else []
        body = _marked({"v": 1, "blocks": blocks}, answers.cut_warnings([blocks[0]["id"]] if cut is not None else []))
        made = await _recorded(context, job, IMAGE_DESCRIPTION, body, "artifact/body", route=answered.route)
        return _ended(job, body) if isinstance(made, Succeeded) else made

    async def read_pages(self, job: Job, context: JobContext) -> Finished:
        """Read the pages job.params names off the PDF (decision 6) through one route: the job's, or, for a job planned
        before one was set, the one set as this attempt starts; with neither, it waits as not set up. The child draws
        each page that route has not read yet (kept in the job's work directory between attempts, READ_PAGES) as a PNG;
        the user confirms, or the budget turns down, those pages as one send (judge), and each goes as an image. Its
        ocr Artifact holds a page block for each page read with text, citing its pdf_page; a job that left pages out
        (left_out) ends partial, and so does one with a page whose answer was cut: its text is kept and marked, or, when
        it ended before any text, the page is named as unread, so that the pages paid for beside it are kept; a reading
        that read no page fails (#228 decisions 8 and 10). A page the child cannot draw fails the job as the child says
        (corrupt), and so does an image the Hub does not take for a page drawn (_page_image), before anything is sent.

        A page that got no answer is unread too (answers.TRIES_RAN_OUT, NOT_SENT) when the job read another: the pages
        paid for are recorded (#233 decision 7). An attempt stops at the first page that fails, the last one at two in
        a row, and the next starts at the page after them (_failures_since), so a bad page keeps no other from being
        sent and a provider that is down gets few sends (decision 9).

        A job that reads pages again (READS_AGAIN) sends those the PDF's current Artifact still names as unread, the
        ones never sent first and the ones that failed last, but those the requests it took the place of had read
        (take_over; an attempt that cannot copy them sends nothing, unless it is the last), and records that Artifact's blocks and marks with what it read; one that reads none of them fails,
        and the current Artifact stands. A job that waited while a Reprocess read the file sends and records nothing
        (_overtaken)."""
        if (before := await _recorded_before(context, job, OCR_TEXT)) is not None:
            return before
        if await context.db.read(lambda snap: _overtaken(snap, job)):
            return Failed(READ_SINCE)
        if not await take_over(context, job) and job.attempts < MAX_ATTEMPTS:
            raise OSError("the pages an earlier request read could not be copied yet")
        last_try = asyncio.timeout(context.registry.timeout(OCR).total_seconds() * LAST_TRY_SHARE) if job.attempts >= MAX_ATTEMPTS else None
        route = _route_of(job) or await context.db.read(lambda snap: provider_settings.read(snap).routes.get(Capability.SEE))
        if route is None:
            return Blocked(OutcomeCode.NOT_SET_UP, f"no provider is set for {Capability.SEE}; set one, then retry")
        sha256 = job.inputs[0]
        source = _held(context, sha256)
        if source.stat().st_size > OCR_LIMITS.input_max_bytes:
            return Failed(f"the PDF holds more than {OCR_LIMITS.input_max_bytes} bytes", OutcomeCode.UNSAFE_INPUT)
        pages = [int(page) for page in job.params["pages"]]
        again = READS_AGAIN in job.params
        if again:
            held = await _reading_now(context, job.subject_ref)
            unread = {} if held is None else answers.unread_pages(held[1])
            pages = [page for page in pages if page in unread]
            if not pages:
                return Failed(READ_SINCE)
        work = context.work_dir(job)
        if again and job.params.get("after") is not None:
            await asyncio.to_thread(_copy_read, context.work_root / job.params["after"] / READ_PAGES, work / READ_PAGES)
        read = await asyncio.to_thread(partial(_read_before, work / READ_PAGES, pages, route, mixed=again))
        left = sorted((page for page in pages if page not in read), key=lambda page: SENT_IN_TURN.get(unread.get(page), 1) if again else 0)
        if left:
            failures = await context.db.read(lambda snap: _failures_since(snap, job, held[0]["id"] if again else None))
            tried, turn = set(left[:failures]), failures % len(left)
            try:
                async with last_try or contextlib.nullcontext():
                    stopped = await self._send_pages(job, context, source, [*left[turn:], *left[:turn]], read, tried, route, last=last_try is not None)
            except Exception as error:
                if last_try is None or not _any_read(read):
                    raise
                log.warning("the last try of job %s ended before all its pages were read: %s", job.id, type(error).__name__)
                stopped = None
            if stopped is not None:
                return stopped
            for page in left:
                read.setdefault(page, _PageRead("", answers.TRIES_RAN_OUT if page in tried else answers.NOT_SENT))
        if all(read[page].unread for page in pages):
            return Failed(f"{answers.why_cut(read[pages[0]].cut, OCR_MAX_OUTPUT_TOKENS)} without any text, on page {pages[0]}"
                          + (f" and {len(pages) - 1} more" if len(pages) > 1 else "")
                          + ("; the pages read before stay as they are" if again else "; no page of the PDF was read"))
        if not again:
            body = _pages_body(job, sha256, {page: read[page] for page in pages})
            made = await _recorded(context, job, OCR_TEXT, body, "artifact/body", route=route, stands=lambda tx: not _overtaken(tx, job))
            return _ended(job, body) if isinstance(made, Succeeded) else made or Failed(READ_SINCE)
        made = None
        while made is None:
            held = await _reading_now(context, job.subject_ref)
            unread = {} if held is None else answers.unread_pages(held[1])
            if not any(page in unread and not read[page].unread for page in pages):
                return Failed(READ_SINCE)
            body = _pages_body(job, sha256, {page: read[page] for page in pages if page in unread}, held[1])
            made = await _recorded(context, job, OCR_TEXT, body, "artifact/body", route=route, stands=partial(_is_current, reading=held[0]))
        return _ended(job, body) if isinstance(made, Succeeded) else made

    async def _send_pages(
        self, job: Job, context: JobContext, source: Path, left: list[int], read: dict[int, _PageRead], tried: set[int], route: Route, *, last: bool,
    ) -> Finished | None:
        """Draw the pages of left and send each in that order, naming it in tried and putting what it read in read and
        in the job's work directory; how the job ends when it is to stop there. The last try passes over a page that
        fails, and stops at the second in a row: then it is the provider that fails, not a page (#233 decision 9)."""
        gateway, inputs, work = _gateway(context), [job.subject_ref], context.work_dir(job)
        drawing = work / DRAWING
        shutil.rmtree(drawing, ignore_errors=True)
        try:
            request = {"op": Op.PAGES, "entry": PAGES_ENTRY, "path": str(source), "params": {"pages": left}, "out": str(drawing / DRAWN)}
            drawn = await run_child(job, request, OCR_LIMITS, drawing)
            if not isinstance(drawn, Answer):
                return drawn
            if drawn.result.get("pages") != left:
                return Failed(f"the child drew pages {drawn.result.get('pages')}, not {left}")
            images = []
            for page in left:
                image = await asyncio.to_thread(_page_image, work, page)
                if isinstance(image, Failed):
                    return image
                images.append((page, Image(image, "image/png", OCR_PROMPT, OCR_MAX_OUTPUT_TOKENS)))
            judged = await gateway.judge(Capability.SEE, inputs, [image for _, image in images], job_key=job.job_key, route=route)
            if isinstance(judged, Denied):
                return judged.blocked()
            if isinstance(judged, AlreadyMade):
                return await _recorded_before(context, job, OCR_TEXT) or Succeeded()
            failed, failure = 0, None
            for page, image in images:
                tried.add(page)
                try:
                    answered = await gateway.see(inputs, image, job_key=job.job_key, route=route)
                except Exception as error:
                    failed += 1
                    if not last or failed > 1:
                        raise
                    log.warning("page %d of job %s failed at its last try: %s", page, job.id, type(error).__name__)
                    failure = error
                    continue
                failed = 0
                if isinstance(answered, Denied):
                    return answered.blocked()
                if isinstance(answered, AlreadyMade):
                    return await _recorded_before(context, job, OCR_TEXT) or Succeeded()
                read[page] = _PageRead(_text(answered.reply.text), answered.reply.cut)
                await asyncio.to_thread(_keep_read, work / READ_PAGES, page, read[page], route)
            if failure is not None and not _any_read(read):
                raise failure
            return None
        finally:
            shutil.rmtree(drawing, ignore_errors=True)

    async def note(self, job: Job, context: JobContext) -> Finished:
        """Write the session's note of the Artifacts job.params names, unless it is no longer the note that stands
        (_takes_turn), which has ended the job by then."""
        if await context.db.read(lambda snap: artifacts.made_by(snap, job.job_key, LECTURE_NOTE)) is not None:
            return Succeeded()
        gateway = _gateway(context)
        if not await context.db.write(lambda tx: _takes_turn(tx, context, job)):
            return Failed(jobs.SUPERSEDED)
        session = await context.db.read(lambda snap: _note_sources(snap, job))
        if isinstance(session, str):
            return Failed(session)

        def without(snap: Snapshot) -> tuple[_Survey, int]:
            takes, session_id = gateway.takes_in(snap, Capability.GENERATE, _route_of(job)), job.params["session"]
            taken = [each.sha256 for each in session_inputs(snap, session_id) if policy.effective_policy(snap, [f"blob:{each.sha256}"]) in takes]
            return (_survey(snap, context.registry, session_id, takes=takes, blobs=context.blobs, in_trash=True),
                    left_unread(snap, context.blobs, taken, [source.artifact for source in session.sources]))

        left_out, unread = await context.db.read(without)

        def read_blocks() -> tuple[list[tuple[str, dict, str]], set[tuple[str, str]]]:
            held, cut = [], set()
            for source in session.sources:
                body = json.loads(context.blobs.path_of(source.artifact["content_blob"]).read_bytes())
                cut |= {(source.artifact["id"], each) for each in answers.cut_blocks(body)}
                places = []
                if source.artifact["artifact_type"] == IMAGE_DESCRIPTION:
                    places = image_places(source.input, when_taken(context.blobs, source.input), session.recordings)
                held += [(source.artifact["id"], {**block, "refs": source.refs(block, places)}, _label(source.input, block, source.artifact["artifact_type"] == TRANSCRIPT)) for block in body["blocks"]
                         if sendable(block)]
            return held, cut

        blocks, cut = await asyncio.to_thread(read_blocks)
        if not blocks:
            return Failed("no transcript, photo description or file of the session holds any text to write a note from")

        blocks, truncated = bounded([(artifact_id, block, f"{label}{shown(block, (artifact_id, block['id']) in cut)}") for artifact_id, block, label in blocks])
        if not blocks:
            return Failed(f"not even the first block fits the bound of a note's prompt ({NOTE_PROMPT_CHARS} characters), so nothing is sent")
        held = citations.allowed((artifact_id, block) for artifact_id, block, _ in blocks)
        listed = "\n\n".join(f"{held.mark(artifact_id, block['id'])} {text}" for artifact_id, block, text in blocks)
        read = [f"{Entity.ARTIFACT}:{artifact_id}" for artifact_id in job.params["inputs"]]
        route = _route_of(job) or await context.db.read(lambda snap: provider_settings.read(snap).routes.get(Capability.GENERATE))

        names = [f"{Entity.ITEM}:{session.course_id}", f"{Entity.ITEM}:{job.params['session']}"]

        async def written_by(named: bool):
            prompt = Prompt(NOTE_INSTRUCTIONS, f"{session.heading(named)}\n\nBlocks:\n\n{listed}", NOTE_MAX_OUTPUT_TOKENS, NOTE_SCHEMA)
            return await gateway.generate([*read, *names] if named else read, prompt, job_key=job.job_key, route=route)

        answered = None
        if route is not None and await context.db.read(lambda snap: gateway.names_go(snap, names, route)):
            with contextlib.suppress(policy.Untraced):
                answered = await written_by(named=True)
        if answered is None or isinstance(answered, Denied) and answered.reason is DenyReason.POLICY_BLOCKED:
            answered = await written_by(named=False)
        if isinstance(answered, Denied):
            return answered.blocked()
        if isinstance(answered, AlreadyMade):
            return Succeeded()
        if answered.reply.cut is not None:
            return Failed(f"{answers.why_cut(answered.reply.cut, NOTE_MAX_OUTPUT_TOKENS)}; a cut note is not kept")
        try:
            written = json.loads(answered.reply.text, strict=False)
        except ValueError:
            return Failed("the model's note is not JSON")
        if not isinstance(written, Mapping) or not isinstance(written.get("blocks"), list) or not isinstance(written.get("suggestions"), list):
            return Failed("the model's note is not the shape asked for")
        note_blocks, refused_citations, refused_blocks = [], 0, 0
        for each in written["blocks"]:
            made = _note_block(each)
            if made is None:
                refused_blocks += 1
                continue
            block_type, text, payload = made
            refs, refused = _cited(each.get("cites"), held)
            refused_citations += refused
            block = {"id": block_id(job.job_key, len(note_blocks)), "block_type": block_type, "text": text, "refs": refs}
            note_blocks.append(block | ({"payload": payload} if payload is not None else {}))
        proposals = []
        for each in written["suggestions"]:
            proposed, evidence, refused = _proposal(each, session.course_id, held)
            refused_citations += refused
            if proposed is not None:
                proposals.append((proposed, evidence))
        counted = [
            ("inputs_excluded", left_out.excluded), ("inputs_unprocessed", left_out.unprocessed),
            ("citations_refused", refused_citations), ("blocks_refused", refused_blocks), ("inputs_truncated", truncated),
            (answers.INPUTS_CUT, unread + sum((artifact_id, block["id"]) in cut for artifact_id, block, _ in blocks)),
        ]
        warnings = [{"code": code, "payload": {"count": count}} for code, count in counted if count]
        body = {"v": 1, "blocks": note_blocks, **({"warnings": warnings} if warnings else {})}

        def propose(tx: Tx, artifact: dict) -> None:
            for proposed, evidence in proposals:
                try:
                    suggestions.propose(tx, artifact["id"], "create_item", proposed, evidence)
                except suggestions.InvalidSuggestion as error:
                    log.warning("the note of job %s proposed what cannot be a Suggestion: %s", job.id, error)

        return await _recorded(context, job, LECTURE_NOTE, body, "artifact/lecture_note", route=answered.route, then=propose)
