"""The search index (DOMAIN-MODEL §11, D27): a cache beside the Hub database, built again from it whenever in doubt.

`<root>/cache/search.sqlite3` keeps a document for each text the Hub can show: an Item's title and body, an
Attachment's file name, each block of the current extraction, page reading (ocr) and transcript of a Blob with its
Locators and the type of the Artifact it is a block of, and each block of a lecture session's current note, which the session
Item holds beside its own texts. A source holds the documents of every Artifact of it the index reads: a scanned PDF's
extraction and the pages a model read off it are one source (#8 decision 6). A document holds the
text as stored and the folded text a LIKE scan reads; a contentless FTS5 table indexes the analyzed text.

The index follows the database's changes feed past a cursor (`catch_up`) and writes the cursor in the transaction
that writes the documents. A purge hook (`forget`) drops what a purge removed. One lock keeps a batch of the follower
and the hook apart, and a batch reads the database only once it holds the lock, so what a purge removed is never
written back after the hook ran. A search reads on a connection of its own and waits for neither (`SearchIndex`).

`query` keeps a search to the sources its filter lets through (`scope.members`) and to what the database still holds
(`scope.live`).

The meta table names the Hub, its epoch and the index version (schema, analyzer, the Artifact types indexed). When
one of them is not what the database and this code say, the file is dropped and built again from since=0; a missing
file is built the same way. A new extractor version is not a reason: its Artifact is a change like any other.

The connection runs with PRAGMA secure_delete on, and `forget` rewrites the FTS5 index and empties the write-ahead
log, so the bytes of what a purge removed leave the files (U2). FTS5's own secure-delete option is not set: it has no
effect on a contentless_delete table, and SQLite 3.55 refuses it there (#158).
"""

from __future__ import annotations

import asyncio
import contextlib
import hashlib
import json
import sqlite3
import threading
from collections.abc import Callable, Iterable
from dataclasses import dataclass
from pathlib import Path

from campuslife_contracts import canonical_json

from .. import artifacts, store
from ..blobs import BlobStore
from ..data_root import Layout
from ..db import CHECKPOINT_BUSY_TIMEOUT_MS, ReadOnlyDatabase, Snapshot
from ..identity import read_identity
from ..purge import PurgeTarget
from ..sqlite_probe import secure_delete_problems
from ..store import Entity, EntityRef
from . import scope
from .analyzer import HANGUL_BIGRAM, LIKE_ESCAPE, SearchPlan, plan_query, storable
from .scope import Filter

SCHEMA = 3
ANALYZER = HANGUL_BIGRAM
INDEXED_ARTIFACT_TYPES = ("extraction", "ocr", "transcript", "lecture_note")
"""Their blocks are documents of the Artifact's subject: a Blob's reading, the pages a model read off a scanned PDF (#8
decision 6), a segment's transcript (#8), and a lecture session's note (#8), whose subject is the session Item."""
ITEM_ARTIFACT_TYPE = "lecture_note"
INDEX_VERSION = f"{SCHEMA}:{ANALYZER.id}:{','.join(INDEXED_ARTIFACT_TYPES)}"
BATCH = 256
"""Feed rows a batch reads; a batch holds the lock, so a purge hook waits for at most one."""
FORGOTTEN = ""
"""The version of a source whose documents a purge dropped. Every batch works such a source out again, whatever the
feed says, and keeps the mark while it holds nothing: a forget retried after the follower passed the purge's
tombstones may come after the same bytes came back, with no feed row left to say so."""

_DDL = (
    "CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)",
    "CREATE TABLE sources (source TEXT PRIMARY KEY, version TEXT NOT NULL)",
    "CREATE TABLE source_artifacts (source TEXT NOT NULL, artifact_id TEXT NOT NULL)",
    "CREATE INDEX source_artifacts_by_artifact ON source_artifacts (artifact_id)",
    "CREATE TABLE docs (id INTEGER PRIMARY KEY, source TEXT NOT NULL, part TEXT NOT NULL, block_id TEXT, refs TEXT,"
    " original TEXT NOT NULL, folded TEXT NOT NULL, artifact_type TEXT)",
    "CREATE INDEX docs_by_source ON docs (source)",
    f"CREATE VIRTUAL TABLE fts USING fts5(body, content='', contentless_delete=1, tokenize='{ANALYZER.fts5_tokenize}')",
)


class IndexUnusable(Exception):
    """The index file cannot be kept to the rules it needs (secure_delete)."""


class WalKept(Exception):
    """forget could not empty the write-ahead log; the purge stays unfinished and runs the hook again."""


@dataclass(frozen=True)
class Document:
    """One searchable text of a source: its `title`, `body` or `filename`, or a `block` of an extraction."""

    source: str
    part: str
    text: str
    block_id: str | None = None
    refs: str | None = None
    """The block's Locators as canonical JSON."""
    artifact_type: str | None = None
    """The type of the Artifact a block is of."""


@dataclass(frozen=True)
class Hit:
    source: str
    part: str
    text: str
    block_id: str | None
    refs: list[dict] | None
    artifact_type: str | None = None
    """The type of the Artifact a block is of: a source may hold the blocks of more than one, and what a block says now
    is in the current Artifact of that type of the source (the index is a cache)."""


@dataclass(frozen=True)
class Query:
    """A search as the Hub runs it: the plan of the typed text, what it is filtered to, and how many hits it wants."""

    plan: SearchPlan | None
    terms: tuple[str, ...]
    """The typed terms folded as the original is, for marking where a hit holds them."""
    filter: Filter = Filter()
    limit: int = 20

    @classmethod
    def parse(cls, text: str, *, filter: Filter = Filter(), limit: int = 20) -> Query:
        """The query for text a user typed; raises QueryTooLong."""
        plan = plan_query(text, ANALYZER)
        return cls(plan, tuple(ANALYZER.fold_original(term) for term in storable(text).split()), filter, limit)


@dataclass(frozen=True)
class Page:
    hits: tuple[Hit, ...]
    more: bool
    """Whether the query finds more than the hits."""


@dataclass(frozen=True)
class _Source:
    """What a source holds at one snapshot: its own texts, and the Artifacts whose blocks are documents of it too."""

    name: str
    documents: tuple[Document, ...] = ()
    artifacts: tuple[dict, ...] = ()

    @property
    def version(self) -> str:
        """Equal for equal documents: an Artifact never changes, so its id stands for its blocks."""
        if len(self.artifacts) == 1 and not self.documents:
            return self.artifacts[0]["id"]
        listed = [[document.part, document.text] for document in self.documents]
        held = listed if not self.artifacts else [listed, [artifact["id"] for artifact in self.artifacts]]
        return hashlib.sha256(canonical_json(held)).hexdigest()


def _item(snap: Snapshot, name: str, item_id: str) -> _Source:
    data = store.get(snap, EntityRef(Entity.ITEM, item_id))
    if data is None or "deleted_at" in data:
        return _Source(name)
    texts = [("title", data["title"]), *([("body", data["body"])] if data.get("body") else [])]
    note = artifacts.current(snap, name, ITEM_ARTIFACT_TYPE)
    return _Source(name, tuple(Document(name, part, text) for part, text in texts), () if note is None else (note,))


def _attachment(snap: Snapshot, name: str, attachment_id: str) -> _Source:
    data = store.get(snap, EntityRef(Entity.ATTACHMENT, attachment_id))
    if data is None or not data.get("original_filename"):
        return _Source(name)
    return _Source(name, (Document(name, "filename", data["original_filename"]),))


_READERS = {Entity.ITEM.value: _item, Entity.ATTACHMENT.value: _attachment}


def _subjects(snap: Snapshot, names: list[str]) -> dict[str, _Source]:
    found: dict[str, list[dict]] = {}
    for artifact_type in INDEXED_ARTIFACT_TYPES:
        if artifact_type != ITEM_ARTIFACT_TYPE:
            for name, artifact in artifacts.current_of(snap, names, artifact_type).items():
                found.setdefault(name, []).append(artifact)
    return {name: _Source(name, artifacts=tuple(found.get(name, ()))) for name in names}


def _changed(snap: Snapshot, entity: str, identifier: str, deleted: bool, indexed_from: Callable[[str], list[str]]) -> list[str]:
    """The sources a feed row changes. A row of an entity the index does not hold, or one this code does not know,
    changes none (#11 decision 6)."""
    if entity in _READERS:
        return [f"{entity}:{identifier}"]
    if entity != Entity.ARTIFACT:
        return []
    if deleted:
        return indexed_from(identifier)
    artifact = store.get(snap, EntityRef(Entity.ARTIFACT, identifier))
    return [artifact["subject_ref"]] if artifact is not None and artifact["artifact_type"] in INDEXED_ARTIFACT_TYPES else []


def _read_changes(snap: Snapshot, cursor: int, indexed_from: Callable[[str], list[str]], forgotten: list[str]) -> tuple[int, list[_Source]]:
    """The rev of the last feed row after cursor a batch takes, and what the sources those rows change, and the
    forgotten ones, hold now."""
    rows = snap.execute("SELECT entity, id, deleted, rev FROM sync_index WHERE rev > ? ORDER BY rev LIMIT ?", (cursor, BATCH)).fetchall()
    changed = (name for entity, identifier, deleted, _ in rows for name in _changed(snap, entity, identifier, bool(deleted), indexed_from))
    names = list(dict.fromkeys([*changed, *forgotten]))
    subjects = _subjects(snap, [name for name in names if name.partition(":")[0] not in _READERS])
    sources = []
    for name in names:
        kind, _, identifier = name.partition(":")
        sources.append(_READERS[kind](snap, name, identifier) if kind in _READERS else subjects[name])
    return (rows[-1][3] if rows else cursor), sources


def _expected_meta(snap: Snapshot) -> dict[str, str]:
    identity = read_identity(snap)
    return {"hub_id": identity.hub_id, "epoch": identity.epoch, "index_version": INDEX_VERSION}


def _built_now(conn: sqlite3.Connection) -> bool:
    """Whether the file was built as this Hub builds an index (INDEX_VERSION): one an older Hub built (SCHEMA 2 has no
    artifact_type) is not read, and stands for an empty index until the follower's first batch builds it again
    (_for)."""
    try:
        row = conn.execute("SELECT value FROM meta WHERE key = 'index_version'").fetchone()
    except sqlite3.OperationalError:
        return False
    return row is not None and row[0] == INDEX_VERSION


def _documents_of(source: _Source, blobs: BlobStore) -> tuple[Document, ...]:
    """The documents of source, reading the body of each of its Artifacts; the Hub checked a body when it recorded it."""
    documents = source.documents
    for artifact in source.artifacts:
        body = json.loads(blobs.path_of(artifact["content_blob"]).read_bytes())
        documents += tuple(
            Document(source.name, "block", block["text"], block["id"], canonical_json(block["refs"]).decode("utf-8"), artifact["artifact_type"])
            for block in body["blocks"]
            if block.get("text")
        )
    return documents


class SearchIndex:
    """The index file at `path`. Nothing is opened until it is first used, so the Core makes it before it finishes the
    purges a stopped Hub left, with its `forget` among the purge hooks.

    Two connections and two locks:
    - the writing connection, under `_lock`: a batch of the follower, `forget`, and the tests' `_documents`, one at a
      time, as a batch must not write back what a purge hook dropped;
    - the reading connection, under `_reading`: searches, one at a time, each a single statement read to its end, so
      a search never waits for a batch or forget's optimize and keeps no read transaction open that would keep forget
      from emptying the write-ahead log.
    Making the file and dropping it take `_reading` inside `_lock`, so a search never opens a file being made nor
    keeps one open that is being dropped (Windows does not delete an open file)."""

    def __init__(self, path: Path):
        self._path = path
        self._lock = threading.Lock()
        self._reading = threading.Lock()
        self._conn: sqlite3.Connection | None = None
        self._reader: sqlite3.Connection | None = None

    @classmethod
    def open(cls, layout: Layout) -> SearchIndex:
        return cls(layout.search_index)

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self._path, isolation_level=None, check_same_thread=False, timeout=CHECKPOINT_BUSY_TIMEOUT_MS / 1000)
        if problems := secure_delete_problems(conn):
            conn.close()
            raise IndexUnusable("; ".join(problems))
        return conn

    # Under self._lock, on a worker thread.

    def _open(self) -> sqlite3.Connection:
        if self._conn is None:
            with self._reading:
                self._path.parent.mkdir(parents=True, exist_ok=True)
                conn = self._connect()
                try:
                    conn.execute("PRAGMA journal_mode = WAL")
                    if conn.execute("SELECT 1 FROM sqlite_master WHERE name = 'meta'").fetchone() is None:
                        for statement in _DDL:
                            conn.execute(statement)
                except BaseException:
                    conn.close()
                    raise
            self._conn = conn
        return self._conn

    def _held(self) -> sqlite3.Connection | None:
        """The connection, or None when there is no index yet."""
        return None if self._conn is None and not self._path.exists() else self._open()

    def _drop(self) -> None:
        with self._reading:
            self._close_reader()
            if self._conn is not None:
                self._conn.close()
                self._conn = None
            for suffix in ("", "-wal", "-shm"):
                with contextlib.suppress(FileNotFoundError):
                    self._path.with_name(self._path.name + suffix).unlink()

    # Under self._reading, on a worker thread.

    def _read_connection(self) -> sqlite3.Connection | None:
        """The reading connection, or None when there is no index to read yet."""
        if self._reader is None and self._path.exists():
            conn = self._connect()
            try:
                conn.execute("PRAGMA query_only = ON")
                tables = conn.execute("SELECT count(*) FROM sqlite_master WHERE name IN ('docs', 'fts')").fetchone()[0]
            except BaseException:
                conn.close()
                raise
            if tables != 2 or not _built_now(conn):
                conn.close()
                return None
            self._reader = conn
        return self._reader

    def _close_reader(self) -> None:
        if self._reader is not None:
            self._reader.close()
            self._reader = None

    def _for(self, expected: dict[str, str]) -> tuple[sqlite3.Connection, int]:
        """The connection to an index built for expected, and its cursor; a file built for anything else starts again."""
        conn = self._open()
        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if {key: meta.get(key) for key in expected} == expected:
            return conn, int(meta["cursor"])
        self._drop()
        conn = self._open()
        with _transaction(conn):
            conn.executemany("INSERT INTO meta (key, value) VALUES (?, ?)", [*expected.items(), ("cursor", "0")])
        return conn, 0

    def _indexed_from(self, conn: sqlite3.Connection) -> Callable[[str], list[str]]:
        return lambda artifact_id: [name for (name,) in conn.execute("SELECT DISTINCT source FROM source_artifacts WHERE artifact_id = ?", (artifact_id,))]

    @staticmethod
    def _holds(conn: sqlite3.Connection, source: _Source) -> bool:
        return conn.execute("SELECT 1 FROM sources WHERE source = ? AND version = ?", (source.name, source.version)).fetchone() is not None

    @staticmethod
    def _drop_documents(conn: sqlite3.Connection, name: str) -> None:
        conn.execute("DELETE FROM fts WHERE rowid IN (SELECT id FROM docs WHERE source = ?)", (name,))
        conn.execute("DELETE FROM docs WHERE source = ?", (name,))

    @classmethod
    def _replace(cls, conn: sqlite3.Connection, source: _Source, documents: Iterable[Document]) -> None:
        cls._drop_documents(conn, source.name)
        conn.execute("DELETE FROM sources WHERE source = ?", (source.name,))
        conn.execute("DELETE FROM source_artifacts WHERE source = ?", (source.name,))
        if not source.artifacts and not source.documents:
            return
        conn.execute("INSERT INTO sources (source, version) VALUES (?, ?)", (source.name, source.version))
        conn.executemany("INSERT INTO source_artifacts (source, artifact_id) VALUES (?, ?)", [(source.name, artifact["id"]) for artifact in source.artifacts])
        for document in documents:
            text = storable(document.text)
            (doc_id,) = conn.execute(
                "INSERT INTO docs (source, part, block_id, refs, original, folded, artifact_type) VALUES (?, ?, ?, ?, ?, ?, ?) RETURNING id",
                (source.name, document.part, document.block_id, document.refs, text, ANALYZER.fold_original(text), document.artifact_type),
            ).fetchone()
            conn.execute("INSERT INTO fts (rowid, body) VALUES (?, ?)", (doc_id, ANALYZER.analyze(text)))

    def _batch(self, read: Callable[[Callable[[Snapshot], object]], object], blobs: BlobStore) -> int:
        with self._lock:
            conn, cursor = self._for(read(_expected_meta))
            forgotten = [name for (name,) in conn.execute("SELECT source FROM sources WHERE version = ?", (FORGOTTEN,))]
            last_rev, sources = read(lambda snap: _read_changes(snap, cursor, self._indexed_from(conn), forgotten))
            still_gone = set(forgotten)
            changed = [
                (source, _documents_of(source, blobs))
                for source in sources
                if not self._holds(conn, source) and not (source.name in still_gone and not source.artifacts and not source.documents)
            ]
            if not changed and last_rev == cursor:
                return 0
            with _transaction(conn):
                for source, documents in changed:
                    self._replace(conn, source, documents)
                conn.execute("UPDATE meta SET value = ? WHERE key = 'cursor'", (str(last_rev),))
            return last_rev - cursor

    def _find(self, query: str, limit: int) -> list[Hit]:
        plan = plan_query(query, ANALYZER)
        return [] if plan is None else self._search(plan, None, 0, limit)

    def _search(self, plan: SearchPlan, within: set[str] | None, offset: int, limit: int) -> list[Hit]:
        """The documents plan finds, best first, of the sources within (all with None), from offset on."""
        with self._reading:
            conn = self._read_connection()
            if conn is None:
                return []
            narrowed = "" if within is None else " AND docs.source IN (SELECT value FROM json_each(?))"
            scans = "".join(f" AND docs.folded LIKE ? ESCAPE '{LIKE_ESCAPE}'" for _ in plan.like)
            kept = () if within is None else (json.dumps(sorted(within)),)
            if plan.match is None:
                sql = f"SELECT source, part, original, block_id, refs, artifact_type FROM docs WHERE 1{scans}{narrowed} ORDER BY id LIMIT ? OFFSET ?"
                params = (*plan.like, *kept, limit, offset)
            else:
                sql = (
                    "SELECT source, part, original, block_id, refs, artifact_type FROM fts JOIN docs ON docs.id = fts.rowid"
                    f" WHERE fts MATCH ?{scans}{narrowed} ORDER BY rank LIMIT ? OFFSET ?"
                )
                params = (plan.match, *plan.like, *kept, limit, offset)
            rows = conn.execute(sql, params).fetchall()
        return [
            Hit(source, part, text, block_id, None if refs is None else json.loads(refs), artifact_type)
            for source, part, text, block_id, refs, artifact_type in rows
        ]

    def _documents(self) -> list[Document]:
        with self._lock:
            conn = self._held()
            return [] if conn is None or not _built_now(conn) else [Document(*row) for row in conn.execute("SELECT source, part, original, block_id, refs, artifact_type FROM docs ORDER BY source, id")]

    def close(self) -> None:
        with self._lock, self._reading:
            self._close_reader()
            if self._conn is not None:
                self._conn.close()
                self._conn = None

    def forget(self, target: PurgeTarget) -> None:
        """Drop every document of what the purge removed, rewrite the FTS5 index, and empty the write-ahead log (U2);
        a purge hook, so it runs on a worker thread and again until it ends.

        A source keeps its row, marked forgotten, so the follower works it out again when the purge's tombstones
        come: purging the newer extraction of a Blob leaves the older one current. A delete from a contentless_delete
        table only marks the rowid in a tombstone, leaving its terms in the index; 'optimize' writes the index again
        without them, and secure_delete clears the pages it frees (D27). A file an older Hub built (not _built_now)
        is dropped whole, as the follower's next batch would drop it, since its tables are not the ones read here."""
        with self._lock:
            conn = self._held()
            if conn is None:
                return
            if not _built_now(conn):
                self._drop()
                return
            names = {
                *(f"blob:{sha}" for sha in target.blobs),
                *(f"attachment:{identifier}" for identifier in target.attachments),
                *(f"item:{identifier}" for identifier in target.items),
                *(name for artifact_id in target.artifacts for name in self._indexed_from(conn)(artifact_id)),
            }
            with _transaction(conn):
                for name in sorted(names):
                    self._drop_documents(conn, name)
                conn.executemany("UPDATE sources SET version = ? WHERE source = ?", [(FORGOTTEN, name) for name in names])
            conn.execute("INSERT INTO fts (fts) VALUES ('optimize')")
            (busy, _, _) = conn.execute("PRAGMA wal_checkpoint(TRUNCATE)").fetchone()
            if busy:
                raise WalKept(f"the write-ahead log of {self._path} could not be emptied")

    # On the event loop; the work runs on worker threads.

    async def catch_up(self, db: ReadOnlyDatabase, blobs: BlobStore, *, stop: asyncio.Event | None = None) -> int:
        """Index what changed in db since the cursor, batch by batch, until the feed or stop ends it; the feed revs it passed."""
        loop = asyncio.get_running_loop()

        def read(fn):
            return asyncio.run_coroutine_threadsafe(db.read(fn), loop).result()

        passed = 0
        while not (stop is not None and stop.is_set()) and (advanced := await asyncio.to_thread(self._batch, read, blobs)):
            passed += advanced
        return passed

    async def find(self, query: str, limit: int = 20) -> list[Hit]:
        """The documents query finds in the whole index, best first; a query with nothing to search for finds none."""
        return await asyncio.to_thread(self._find, query, limit)

    async def query(self, db: ReadOnlyDatabase, query: Query) -> Page:
        """The hits of query the database still holds, best first: of the sources its filter lets through, and of
        those, the ones scope.live keeps, so what left the database is not shown before the follower catches up."""
        if query.plan is None:
            return Page((), more=False)
        within = await db.read(lambda snap: scope.members(snap, query.filter)) if query.filter.narrows else None
        kept: list[Hit] = []
        offset = 0
        while True:
            wanted = query.limit + 1 - len(kept)
            found = await asyncio.to_thread(self._search, query.plan, within, offset, wanted)
            offset += len(found)
            there = await db.read(lambda snap: scope.live(snap, [hit.source for hit in found]))
            kept += [hit for hit in found if hit.source in there]
            if len(kept) > query.limit or len(found) < wanted:
                return Page(tuple(kept[: query.limit]), more=len(kept) > query.limit)

    async def documents(self) -> list[Document]:
        """Every document the index holds, by source: what an index built from scratch holds too."""
        return await asyncio.to_thread(self._documents)


@contextlib.contextmanager
def _transaction(conn: sqlite3.Connection):
    conn.execute("BEGIN IMMEDIATE")
    try:
        yield
    except BaseException:
        conn.execute("ROLLBACK")
        raise
    conn.execute("COMMIT")
