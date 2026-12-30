"""The name the local UI shows an Attachment under, and the browser saves its original as (#288).

A file that came with a name keeps it. One without, as a phone sends its photos and recordings, gets a name made of
what it is, when it was taken in DISPLAY_ZONE, and the type its bytes are of: 사진 2026-12-30 14.12.33.jpg. Of those of
one kind taken in one second the later ones are numbered, 사진 2026-12-30 14.12.33 (2).jpg, so a purge of the first, or
an earlier one that arrives late, moves the numbers: a name is not an id.

A made name is for a person to read, here and now: only the local UI's pages may call shown_name. It is not stored or
sent, and nothing a provider, a device or the search index is given holds it: a prompt with it in would be another
job, paid for again.
"""

from __future__ import annotations

import json
from collections.abc import Mapping
from weakref import WeakKeyDictionary

from . import media
from .blobs import path_in
from .db import Snapshot
from .extract import sniff
from .extract.formats import BY_MEDIA_TYPE, ISO_MEDIA
from .extract.framework import PLANNED_ROLES
from .item_form import local
from .store import Entity, EntityRef, get

BY_ROLE = {"photo": "사진", "audio_segment": "녹음", "text": "글"}
BY_TYPE = {"image": "그림", "video": "동영상", "audio": "소리"}
"""What a file of any other role is, by the type of its bytes."""
A_FILE = "파일"
NO_TIME = "시각 모름"


def shown_name(snap: Snapshot, attachment: Mapping) -> str:
    """The name to show the Attachment under. Not escaped."""
    return attachment.get("original_filename") or _made(snap, attachment)


def _made(snap: Snapshot, attachment: Mapping) -> str:
    role, media_type = attachment["role"], _media_type(snap, attachment)
    word = BY_ROLE.get(role) or BY_TYPE.get(media_type.partition("/")[0], A_FILE)
    capture = get(snap, EntityRef(Entity.CAPTURE, attachment["capture_id"])) or {}
    taken = local(attachment.get("captured_at") or capture.get("created_at"))
    when = NO_TIME if taken is None else taken.replace(tzinfo=None).isoformat(" ", "seconds").replace(":", ".")
    number = _numbered(snap).get(attachment["id"])
    return f"{word} {when}{f' ({number})' if number else ''}{_extension(media_type, role)}"


_NUMBERED: WeakKeyDictionary[Snapshot, dict[str, int]] = WeakKeyDictionary()


def _numbered(snap: Snapshot) -> dict[str, int]:
    """The number of each Attachment without a name but the first of its kind (its role in BY_ROLE, or any other) and
    second, by id. Worked out once for a Snapshot, which does not change: no index holds the times, and a page names
    many files."""
    if snap not in _NUMBERED:
        _NUMBERED[snap] = dict(snap.execute(
            "WITH unnamed AS (SELECT attachments.id, json_extract(attachments.data, '$.seq') AS seq,"
            " (SELECT value FROM json_each(?) WHERE value = json_extract(attachments.data, '$.role')) AS kind,"
            " coalesce(json_extract(attachments.data, '$.captured_at'), json_extract(captures.data, '$.created_at')) AS taken"
            " FROM attachments LEFT JOIN captures ON captures.id = attachments.capture_id"
            " WHERE json_extract(attachments.data, '$.original_filename') IS NULL),"
            " numbered AS (SELECT id, row_number() OVER (PARTITION BY kind, substr(taken, 1, 19) ORDER BY taken, seq, id) AS number FROM unnamed)"
            " SELECT id, number FROM numbered WHERE number > 1",
            (json.dumps(list(BY_ROLE)),),
        ))
    return _NUMBERED[snap]


def _media_type(snap: Snapshot, attachment: Mapping) -> str:
    """The type the bytes are of, never the one the client declared: a guess from that could name a program. Identify
    reads it, but for the roles it is not planned for, a photo's and a recording's, whose first bytes say it. Empty
    when identify has not run yet, the bytes have no signature, or the original is missing."""
    found = media.get(snap, attachment["blob_sha256"])
    if found is not None:
        return found.media_type
    if attachment["role"] in PLANNED_ROLES or snap.blobs is None:
        return ""
    try:
        with open(path_in(snap.blobs, attachment["blob_sha256"]), "rb") as original:
            return sniff.signature(original.read(sniff.HEAD_BYTES)) or ""
    except OSError:
        return ""


def _extension(media_type: str, role: str) -> str:
    if media_type == ISO_MEDIA:
        return ".m4a" if role == "audio_segment" else ".mp4"
    known = BY_MEDIA_TYPE.get(media_type)
    return known.extensions[0] if known is not None and known.extensions else ""
