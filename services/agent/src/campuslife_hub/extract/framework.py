"""The file pipeline (decision 2, PR2 decision on identify's input): identify each Blob once, then extract or render
it with each reader refine picks for a Source.

A Source is a Blob with what was said of it: an Attachment, with its file name and declared MIME, or a web_snapshot
Artifact, the page the Hub fetched for a link Capture (#63), with the media type the page was sent as. plan is the
one planner, and it converges: it looks at a Source as the Hub holds it now and returns only the next job it lacks.
A Blob not yet identified by the current identify pipeline gets identify; an identified one gets an Attachment's
detected_mime stored and an extract job for each reader of it, or nothing. capture.ingest asks plan for each
Attachment of a Capture and its current web snapshot, and the end of identify, or of a fetch, asks it again for
every Source of the Blob, so a Capture that comes before, during or after the Blob's identify reaches the same
jobs. Jobs carry no Attachment: the same Blob read by the same extractor with the same params is one job (D2).

A Hub that starts with readings it lacked (a new extractor or converter, one that reads a type it did not, or a type
the format table gained) plans them, once, for the files it already holds (catch_up, D26): for each Source whose
Blob the current identify pipeline read, each reader refine picks for a type it did not read before is queued unless
the Blob was read so already. A reader whose version, limits or params changed for a type it read, and a Blob
identified under other identify rules, wait for a reprocess, as status says.

A reprocess's nonce goes into identify's params and every extract and render job's, so each runs again; plan treats a
Blob as identified for the reprocess only once identify ran under its nonce. The nonce never reaches an extractor or
a body, so the block ids stay those of the same Blob, extractor, version and params.

Both handlers run the child through running.run_child in work/<job id>/, which they empty before and after. The
Hub builds and validates the body (bodies) off the event loop, as the child's work is, and stores it as a Blob of its
own, staged in the Blob store and never in the child's directory; that Blob is the content of the job's Artifact. A
converter instead writes a PDF in its directory, which the Hub checks and stores with one line added (renditions): that PDF
is the content of the rendition Artifact, and no Relation is written (D1; D26).
"""

from __future__ import annotations

import asyncio
import json
import shutil
from collections.abc import Callable, Coroutine, Mapping, Sequence
from dataclasses import dataclass
from datetime import timedelta
from pathlib import Path
from typing import TYPE_CHECKING

from .. import artifacts, jobs, media, renditions, store
from ..blobs import let_go
from ..db import Snapshot, Tx
from ..identity import read_identity
from ..ingest import REPROCESS, CaptureView, FileStatus, enqueue_held
from ..jobs import Failed, Finished, Job, JobSpec, OutcomeCode, Pipeline, Succeeded
from ..artifacts import WEB_SNAPSHOT, InvalidArtifact
from ..store import Entity, EntityRef
from . import bodies, sniff
from .extractors import Extractor
from . import formats
from .formats import refine
from .limits import IDENTIFY_LIMITS, Limits
from .running import Answer, run_child, unsafe

if TYPE_CHECKING:
    from ..job_runner import JobContext, JobRegistry

IDENTIFY = "identify"
IDENTIFIER_ID = "identify"
PLANNED_ROLES = frozenset({"file", "text", "web_snapshot"})
"""S2: audio_segment and photo are #8's."""
PLANNER = "files"
RULES_CHANGED = "the Hub's processing rules changed since this file was read; reprocess it to read it under the new ones"


def can_read(job_type: str) -> str:
    return f"this Hub can now read it with {job_type}; reprocess it to read it"
HANDLER_SLACK = timedelta(seconds=60)
"""S5: a handler's time is the child's and this, for reading the Blob and storing the body."""


def _timeout(limits: Limits) -> timedelta:
    return timedelta(seconds=limits.timeout_s) + HANDLER_SLACK


RENDITION = "rendition.pdf"
"""The file a converter writes in its work directory."""
PDF_MAGIC = b"%PDF-"


def _nonce(reprocess: str | None) -> dict[str, str]:
    return {} if reprocess is None else {REPROCESS: reprocess}


def reading(params: Mapping[str, object]) -> dict[str, object]:
    """A job's params as its extractor or converter takes them: without the reprocess nonce, which only makes the
    job's key new. The body and its block ids are made of these, so a reprocess keeps the block ids."""
    return {name: value for name, value in params.items() if name != REPROCESS}


def _reading_key(job_type: str, params: Mapping[str, object]) -> tuple[str, str]:
    """What a job reads a Blob as: its type and its params without the reprocess nonce."""
    return job_type, bodies.canonical_json(reading(params)).decode()


def identify_spec(sha256: str, reprocess: str | None = None) -> JobSpec:
    return JobSpec(IDENTIFY, f"blob:{sha256}", (sha256,), _nonce(reprocess))


@dataclass(frozen=True)
class Source:
    """What the pipeline plans for: a Blob and what was said of it. An Attachment's are its file name and declared
    MIME; a web_snapshot Artifact's (attachment_id None) is the media type the page was sent as."""

    sha256: str
    attachment_id: str | None
    media_type: str | None
    filename: str | None = None


def attachment_source(attachment: dict | None) -> Source | None:
    """The Source of an Attachment of a role the pipeline reads; None for another."""
    if attachment is None or attachment["role"] not in PLANNED_ROLES:
        return None
    return Source(attachment["blob_sha256"], attachment["id"], attachment.get("declared_mime"), attachment.get("original_filename"))


def snapshot_source(artifact: dict) -> Source:
    return Source(artifact["content_blob"], None, artifact["fetched"]["media_type"])


def capture_sources(runner: Tx | Snapshot, view: CaptureView) -> list[Source]:
    """The Capture's Attachments in commit order, then its current web snapshot."""
    snapshot = artifacts.current(runner, f"capture:{view.capture['id']}", WEB_SNAPSHOT)
    held = [source for source in map(attachment_source, view.attachments) if source is not None]
    return held + ([snapshot_source(snapshot)] if snapshot is not None else [])


def _sources(runner: Tx | Snapshot, attachments_where: str, snapshots_where: str, params: tuple) -> list[Source]:
    attachments = runner.execute(f"SELECT attachments.data FROM attachments {attachments_where} ORDER BY attachments.rowid", params)
    held = [source for (data,) in attachments if (source := attachment_source(json.loads(data))) is not None]
    snapshots = runner.execute(f"SELECT artifacts.data FROM artifacts {snapshots_where} AND artifact_type = ? ORDER BY artifacts.rowid", (*params, WEB_SNAPSHOT))
    return held + [snapshot_source(json.loads(data)) for (data,) in snapshots]


def blob_sources(runner: Tx | Snapshot, sha256: str) -> list[Source]:
    return _sources(runner, "WHERE blob_sha256 = ?", "WHERE content_blob = ?", (sha256,))


def identified_sources(runner: Tx | Snapshot, identify_version: str) -> list[Source]:
    """Every Source whose Blob the identify pipeline of identify_version read."""
    return _sources(
        runner,
        "JOIN blob_media ON blob_media.sha256 = attachments.blob_sha256 WHERE blob_media.pipeline_version = ?",
        "JOIN blob_media ON blob_media.sha256 = artifacts.content_blob WHERE blob_media.pipeline_version = ?",
        (identify_version,),
    )


async def _keep(context: JobContext, stored: bytes | Path, record: Callable[[Tx, str], object]) -> None:
    """Store what a job made and record it. A purge since the job read its Blob refuses the record, before it writes
    anything; then what was made of what the purge took is removed too."""
    content = await (context.blobs.put_file(stored) if isinstance(stored, Path) else context.blobs.put_bytes(stored))
    try:
        await context.db.write(lambda tx: record(tx, content.sha256))
    except InvalidArtifact:
        await context.db.write(lambda tx: let_go(tx, content.sha256))
        await context.blobs.collect_let_go(content.sha256)
        raise


async def _to_its_end(work: Coroutine[object, object, None]) -> None:
    """Await work; a handler cancelled meanwhile, as a purge cancels one, ends only after it, so that no file is left that
    nothing names."""
    task = asyncio.create_task(work)
    try:
        await asyncio.shield(task)
    except asyncio.CancelledError:
        await asyncio.wait({task})
        if not task.cancelled():
            task.exception()
        raise


async def run_on_blob(
    job: Job, context: JobContext, request: dict, made: Callable[[str, dict], tuple[bytes | Path, Callable[[Tx, str], object]]],
    limits: Limits, *, whole: bool = True,
) -> Finished:
    """Run the child on the job's Blob under limits and record what made builds from its answer. A child that
    reads the whole Blob (whole) is not handed one larger than input_max_bytes; identify never holds a whole Blob
    (sniff)."""
    sha256 = job.inputs[0]
    size = await context.db.read(lambda snap: snap.execute("SELECT size FROM blobs WHERE sha256 = ?", (sha256,)).fetchone())
    if size is None:
        raise FileNotFoundError(f"the Hub holds no Blob {sha256}")
    if whole and size[0] > limits.input_max_bytes:
        return unsafe(f"the Blob holds {size[0]} bytes, more than {limits.input_max_bytes}")
    path = context.blobs.path_of(sha256)
    if not path.is_file():
        raise FileNotFoundError(f"the file of Blob {sha256} is missing")
    work = context.work_dir(job)
    shutil.rmtree(work, ignore_errors=True)
    try:
        judged = await run_child(job, {**request, "path": str(path)}, limits, work)
        if not isinstance(judged, Answer):
            return judged
        try:
            stored, record = await asyncio.to_thread(made, sha256, judged.result)
        except bodies.TooLarge as error:
            return unsafe(str(error))
        except bodies.Rejected as error:
            return Failed(f"the child's result breaks the contract: {error}")
        await _to_its_end(_keep(context, stored, record))
        return Succeeded(OutcomeCode.PARTIAL if judged.partial else None)
    finally:
        shutil.rmtree(work, ignore_errors=True)


def written_pdf(out: Path, limits: Limits) -> Path:
    """out, the file a child was to write a PDF to, once it is one: a child's word is not taken for it."""
    if out.is_symlink() or not out.is_file():
        raise bodies.Rejected(f"the converter wrote no {out.name}")
    size = out.stat().st_size
    if size > limits.rendition_max_bytes:
        raise bodies.TooLarge(f"the rendition holds {size} bytes, more than {limits.rendition_max_bytes}")
    with out.open("rb") as handle:
        if handle.read(len(PDF_MAGIC)) != PDF_MAGIC:
            raise bodies.Rejected(f"the converter's {out.name} is not a PDF")
    return out


class Files:
    """The identify and extract handlers and the planner, for one set of extractors, each under its own limits, and
    identify under identify_limits."""

    def __init__(self, extractors: Sequence[Extractor], identify_limits: Limits = IDENTIFY_LIMITS):
        types = [extractor.job_type for extractor in extractors]
        if len(set(types)) != len(types):
            raise ValueError(f"two extractors share a job type: {types}")
        for extractor in extractors:
            if any(REPROCESS in params for params in extractor.accepts.values()):
                raise ValueError(f"{extractor.job_type} takes a param named {REPROCESS}, which a reprocess uses for its nonce")
        self.extractors = {extractor.job_type: extractor for extractor in extractors}
        self.readers = tuple(extractor.reader() for extractor in extractors)
        self.identify_limits = identify_limits
        self.identify_pipeline = Pipeline(f"{IDENTIFIER_ID}-{sniff.VERSION}+L{identify_limits.hash8()}")

    @staticmethod
    def pipeline(extractor: Extractor) -> Pipeline:
        return Pipeline(f"{extractor.id}-{extractor.version}+L{extractor.limits.hash8()}")

    def register(self, registry: JobRegistry) -> None:
        registry.handle(IDENTIFY, self.identify_pipeline, self.identify, timeout=_timeout(self.identify_limits))
        for extractor in self.extractors.values():
            handler = self.render if extractor.kind == "render" else self.extract
            registry.handle(extractor.job_type, self.pipeline(extractor), handler, timeout=_timeout(extractor.limits))
        registry.plan(PLANNER, self.planner, status=self.status, catch_up=self.catch_up)

    def _identified(self, runner: Tx | Snapshot, sha256: str, reprocess: str | None) -> media.Media | None:
        """What identify read from the Blob, when the current identify pipeline read it, and, for a reprocess, read it
        again under the reprocess's nonce; None while identify is still to run."""
        found = media.get(runner, sha256)
        if found is None or found.pipeline_version != self.identify_pipeline.version:
            return None
        if reprocess is not None and artifacts.made_by(runner, jobs.job_key(identify_spec(sha256, reprocess), self.identify_pipeline), IDENTIFY) is None:
            return None
        return found

    def plan(self, tx: Tx, attachment_id: str, reprocess: str | None = None) -> list[JobSpec]:
        """The next jobs the Attachment lacks; with a reprocess nonce, those of the reprocess, identify first."""
        source = attachment_source(store.get(tx, EntityRef(Entity.ATTACHMENT, attachment_id)))
        return [] if source is None else self.plan_source(tx, source, reprocess)

    def plan_source(self, tx: Tx, source: Source, reprocess: str | None = None) -> list[JobSpec]:
        """The next jobs the Source lacks: identify, or a job for each reader of the type refine finds, which an
        Attachment keeps as its detected_mime."""
        found = self._identified(tx, source.sha256, reprocess)
        if found is None:
            return [identify_spec(source.sha256, reprocess)]
        refined = self._refine(source, found)
        if source.attachment_id is not None:
            media.set_detected_mime(tx, store.get(tx, EntityRef(Entity.ATTACHMENT, source.attachment_id)), refined.detected_mime)
        return [JobSpec(job_type, f"blob:{source.sha256}", (source.sha256,), {**params, **_nonce(reprocess)}) for job_type, params in refined.jobs]

    def _refine(self, source: Source, found: media.Media) -> formats.Refined:
        return refine(found.media_type, source.filename, source.media_type, self.readers)

    async def planner(self, view: CaptureView, context: JobContext) -> list[JobSpec]:
        def planned(tx: Tx) -> list[JobSpec]:
            return [spec for source in capture_sources(tx, view) for spec in self.plan_source(tx, source, view.reprocess)]

        return await context.db.write(planned)

    def plan_blob(self, tx: Tx, registry: JobRegistry, sha256: str, reprocess: str | None) -> None:
        """Queue the next jobs of every Source of the Blob: once it is identified, or stored as a web snapshot."""
        enqueue_held(tx, registry, [(PLANNER, spec) for source in blob_sources(tx, sha256) for spec in self.plan_source(tx, source, reprocess)])

    def readings(self) -> dict[str, list[str]]:
        """The types each reader reads that refine can pick, by the format table: what catch_up records."""
        reachable = {*formats.BY_MEDIA_TYPE, formats.UNKNOWN}
        return {job_type: sorted(set(extractor.accepts) & reachable) for job_type, extractor in self.extractors.items()}

    async def catch_up(self, context: JobContext) -> int:
        """Queue the readings the Hub gained, a reader of a type refine picks that no reader of it read before, for the
        files identified under the current identify pipeline; nothing when the readings are those it last recorded.
        A reader whose params or version changed for a type it read waits for a reprocess (D26 decision 5)."""
        return await context.db.write(lambda tx: self._catch_up(tx, context.registry))

    def _catch_up(self, tx: Tx, registry: JobRegistry) -> int:
        readings = self.readings()
        row = tx.execute("SELECT readings FROM planner_rules WHERE planner = ?", (PLANNER,)).fetchone()
        last = {} if row is None else json.loads(row[0])
        if last == readings:
            return 0
        known = {(job_type, media_type) for job_type, media_types in last.items() for media_type in media_types}
        planned = []
        for source in identified_sources(tx, self.identify_pipeline.version):
            specs = self.plan_source(tx, source)
            if not specs:
                continue
            detected = self._refine(source, media.get(tx, source.sha256)).detected_mime
            read = {_reading_key(job.job_type, job.params) for job in jobs.of_subject(tx, f"blob:{source.sha256}")}
            planned += [
                (PLANNER, spec) for spec in specs
                if (spec.job_type, detected) not in known and _reading_key(spec.job_type, spec.params) not in read
            ]
        (before,) = tx.execute("SELECT count(*) FROM processing_jobs").fetchone()
        enqueue_held(tx, registry, planned)
        tx.execute(
            "INSERT INTO planner_rules (planner, readings) VALUES (?, ?) ON CONFLICT (planner) DO UPDATE SET readings = excluded.readings",
            (PLANNER, json.dumps(readings, sort_keys=True)),
        )
        (after,) = tx.execute("SELECT count(*) FROM processing_jobs").fetchone()
        return after - before

    def status(self, snap: Snapshot, attachment_id: str) -> FileStatus | None:
        """Where the Attachment stands (source_status); None for one the pipeline does not read."""
        source = attachment_source(store.get(snap, EntityRef(Entity.ATTACHMENT, attachment_id)))
        return None if source is None else self.source_status(snap, source)

    def source_status(self, snap: Snapshot, source: Source) -> FileStatus:
        """Where the Source stands: the latest identify job of its Blob and, once identified, the latest job of
        each reader refine picks, with what refine found that no job holds (the PR2 decision on identify's input).
        A Blob last identified under other rules (another identify pipeline) is shown as that reading left it, with
        RULES_CHANGED alone, which one reprocess answers with every other fact: nothing replans it until the user
        reprocesses (decision 5). So is a reader with no job under
        its current pipeline (an extractor added or upgraded since), with can_read; RULES_CHANGED, which a reprocess
        also answers, stands for those."""
        sha256 = source.sha256
        latest: dict[tuple[str, str], Job] = {}
        current: set[tuple[str, str]] = set()
        for job in jobs.of_subject(snap, f"blob:{sha256}"):
            key = _reading_key(job.job_type, job.params)
            latest[key] = job
            extractor = self.extractors.get(job.job_type)
            if extractor is not None and job.pipeline.version == self.pipeline(extractor).version:
                current.add(key)
        identified = latest.get((IDENTIFY, "{}"))
        found = media.get(snap, sha256)
        if found is None:
            return FileStatus(None, (), (identified,) if identified else ())
        refined = self._refine(source, found)
        keys = [_reading_key(job_type, params) for job_type, params in refined.jobs]
        facts = []
        if found.pipeline_version != self.identify_pipeline.version:
            facts.append(RULES_CHANGED)
        else:
            if refined.mismatch:
                facts.append(f"its name or declared type says another kind of file than its bytes, which are {found.media_type}")
            if not refined.jobs:
                facts.append(f"no extractor reads {refined.detected_mime}")
            facts.extend(can_read(job_type) for job_type, key in keys if (job_type, key) not in current)
        wanted = [latest.get(key) for key in keys]
        return FileStatus(refined.detected_mime, tuple(facts), tuple(job for job in (identified, *wanted) if job is not None))

    async def identify(self, job: Job, context: JobContext) -> Finished:
        identifier = {"id": IDENTIFIER_ID, "version": sniff.VERSION}

        def made(sha256: str, result: dict):
            media_type, stored = bodies.identification(sha256, identifier, result, self.identify_limits)

            def record(tx: Tx, content: str) -> None:
                artifact = artifacts.record(tx, job, "identify", content)
                media.put(tx, media.Media(sha256, media_type, job.pipeline.version, artifact["id"]))
                self.plan_blob(tx, context.registry, sha256, job.params.get(REPROCESS))

            return stored, record

        return await run_on_blob(job, context, {"op": "identify"}, made, self.identify_limits, whole=False)

    async def extract(self, job: Job, context: JobContext) -> Finished:
        extractor = self.extractors[job.job_type]
        params = reading(job.params)
        named = {"id": extractor.id, "version": extractor.version, "params": params}

        def made(sha256: str, result: dict):
            stored = bodies.extraction(sha256, named, result, extractor.limits)
            return stored, lambda tx, content: artifacts.record(tx, job, "extraction", content)

        return await run_on_blob(job, context, {"op": "extract", "entry": extractor.entry, "params": params}, made, extractor.limits)

    async def render(self, job: Job, context: JobContext) -> Finished:
        """The converter writes a PDF in the work directory; that file, with a line naming its document (renditions), is
        the content of the job's rendition Artifact (D12 and the PR1 decision: no body, no Relation)."""
        converter = self.extractors[job.job_type]
        hub_id = (await context.db.read(read_identity)).hub_id
        out = context.work_dir(job) / RENDITION

        def made(sha256: str, result: dict):
            written_pdf(out, converter.limits)
            renditions.add_line(out, sha256, hub_id)
            return out, lambda tx, content: artifacts.record(tx, job, "rendition", content)

        request = {"op": "render", "entry": converter.entry, "params": reading(job.params), "out": str(out), "tool": list(converter.tool)}
        return await run_on_blob(job, context, request, made, converter.limits)

