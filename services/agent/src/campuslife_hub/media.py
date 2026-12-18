"""Media types (decision 7): blob_media, what identify read from each Blob's bytes, and the detected_mime of an
Attachment refined from it.

Only this module writes either. blob_media is filled when an identify job ends and leaves with its Blob's row
(migration 0009). detected_mime is the Hub's member of an Attachment and holds refine's value: it is written by
planning, through set_detected_mime, whenever the value it computes differs from the stored one.

shown_type is the one judge of whether the local UI lets a browser play or show an original (#8 decision 21).
"""

from __future__ import annotations

from collections.abc import Mapping
from dataclasses import dataclass

from . import store
from .db import Snapshot, Tx
from .store import Entity, EntityRef


TIMED = frozenset({"audio/mp4", "audio/mpeg", "audio/aac", "audio/wav", "audio/ogg", "audio/webm", "audio/flac", "video/mp4", "video/webm"})
"""What the local UI plays from a place in it."""
STILL = frozenset({"image/jpeg", "image/png", "image/gif", "image/webp"})
"""What the local UI shows as a picture. Neither list holds a type a browser runs as a page, such as svg or html."""


def shown_type(attachment: Mapping) -> str | None:
    """The type a browser is given the Attachment's original as, to play or show it: the one the Hub read of its bytes,
    or else the one it was sent as, when TIMED or STILL holds it; None for any other."""
    named = attachment.get("detected_mime") or attachment.get("declared_mime") or ""
    media_type = named.split(";")[0].strip().lower()
    return media_type if media_type in TIMED | STILL else None


@dataclass(frozen=True)
class Media:
    sha256: str
    media_type: str
    pipeline_version: str
    """The identify pipeline that read it; another one reads the Blob again when it is next planned."""
    artifact_id: str


def get(runner: Tx | Snapshot, sha256: str) -> Media | None:
    row = runner.execute("SELECT sha256, media_type, pipeline_version, artifact_id FROM blob_media WHERE sha256 = ?", (sha256,)).fetchone()
    return None if row is None else Media(*row)


def put(tx: Tx, media: Media) -> None:
    tx.execute(
        "INSERT INTO blob_media (sha256, media_type, pipeline_version, artifact_id) VALUES (?, ?, ?, ?)"
        " ON CONFLICT (sha256) DO UPDATE SET media_type = excluded.media_type, pipeline_version = excluded.pipeline_version,"
        " artifact_id = excluded.artifact_id",
        (media.sha256, media.media_type, media.pipeline_version, media.artifact_id),
    )


def set_detected_mime(tx: Tx, attachment: dict, detected_mime: str) -> None:
    """Store detected_mime on the Attachment when it differs; the feed sends the Attachment out again then."""
    if attachment.get("detected_mime") != detected_mime:
        store.write(tx, EntityRef(Entity.ATTACHMENT, attachment["id"]), {**attachment, "detected_mime": detected_mime})
