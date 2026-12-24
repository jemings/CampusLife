"""A Hub running the recording and photo pipeline (#8 PR3) against the fake provider: a course and its lecture
sessions, synthetic recordings with or without a timeline, synthetic photos, and what the pipeline made of them.

The segments are already the 16 kHz mono PCM the Hub decodes a segment to, so the decoder here copies them; ffmpeg
itself is tested on its own (test_ffmpeg_tool). Every text the fake provider answers is made up.
"""

from __future__ import annotations

import asyncio
import html
import json
import re
import uuid
import wave
from contextlib import asynccontextmanager
from dataclasses import dataclass, field
from datetime import UTC, datetime, timedelta
from decimal import Decimal
from pathlib import Path

import httpx
from audio_files import wav
from fake_provider import FAKE, KEY, LLM, PRICES, Clock, FakeProvider, set_up
from test_admin import BASE, PORT, TOKEN, log_in

from campuslife_hub import audit, jobs, mutations, store
from campuslife_hub.admin import Admin, create_app
from campuslife_hub.admin_auth import AdminAuth
from campuslife_hub.audit import AuditEvent
from campuslife_hub.core import open_core
from campuslife_hub.extract import extractors
from campuslife_hub.extract.framework import Files
from campuslife_hub.ffmpeg_tool import DecodeFailed
from campuslife_hub.job_runner import JobContext, JobRegistry, JobRunner
from campuslife_hub.lectures import LECTURE_NOTE, Lectures, plan_session
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers.gateway import ProviderGateway
from campuslife_hub.providers.keys import KeyStore
from campuslife_hub.redaction import Redactor
from campuslife_hub.store import Entity, EntityRef

STT = Route(FAKE, "fake-stt")
VISION = Route(FAKE, "fake-vision")
STT_PRICES = {"audio_seconds": Decimal("0.0001")}
VISION_PRICES = {"images": Decimal("0.001"), **PRICES}
BOOT_NS = 1_000_000_000_000
"""The monotonic clock when a synthetic recording starts."""
WALL_MS = 1_772_411_400_000
SEGMENT_0 = [(45_000, True), (1_000, False), (54_000, True)]
"""100 s, quiet at 45 s: pieces 0-45.99 s and 45.99-100 s."""
SEGMENT_1 = [(70_000, True)]
"""70 s with no quiet place: pieces 0-40 s and 40-70 s."""
PHOTO_AT_NS = BOOT_NS + 120 * 10**9
"""120 s into a recording of SEGMENT_0 and SEGMENT_1: 20 s into its second segment."""
PHOTO_TEXT = "칠판: 이진 트리의 삽입"
QA_ANSWER = "삽입은 리프에서 시작합니다[B:1]."
WHOLE_IMAGE = [0, 0, 1, 1]


def heard(payload) -> str:
    """What the fake speech recognition hears in a piece: its length, so each piece's text says which piece it is."""
    return f"{payload.duration_ms} ms 동안 말한 내용"


def block(kind, text, *cites, choices=None, answer=None, explanation=None):
    return {"type": kind, "text": text, "cites": list(cites), "choices": choices, "answer": answer, "explanation": explanation}


def suggestion(kind, title, date=None, time=None, *cites):
    return {"kind": kind, "title": title, "date": date, "time": time, "cites": list(cites)}


NOTE_REPLY = {
    "blocks": [
        block("heading", "이진 트리"),
        block("paragraph", "삽입은 루트에서 비교하며 내려가 리프에 붙인다.", "B:3", "B:5"),
        block("question", "삽입 뒤 트리가 한쪽으로 기울면 무엇이 느려지는가?", "B:1"),
        block("quiz", "균형 잡힌 이진 탐색 트리의 탐색 시간은?", "B:2", choices=["O(1)", "O(log n)"], answer=1, explanation="높이가 log n이다."),
    ],
    "suggestions": [suggestion("assignment", "과제 3", "2026-03-09", "23:59", "B:4")],
}
"""The note the fake model writes of a session of SEGMENT_0, SEGMENT_1 and a photo: B:1-B:4 are the pieces in order,
B:5 the photo."""


def answering(note: dict = NOTE_REPLY, qa: str = QA_ANSWER):
    def answer(capability, payload) -> str:
        if capability is Capability.TRANSCRIBE:
            return heard(payload)
        if capability is Capability.SEE:
            return PHOTO_TEXT
        return json.dumps(note, ensure_ascii=False) if payload.schema is not None else qa
    return answer


def timeline(durations_ms) -> dict:
    """The timeline of a recording of segments of durations_ms played one after another without a pause."""
    events = [{"type": "start", "mono_ns": BOOT_NS, "media_pos_ms": 0}]
    position = 0
    for index, duration in enumerate(durations_ms):
        at = BOOT_NS + position * 10**6
        if index:
            events.append({"type": "segment_close", "mono_ns": at, "media_pos_ms": position})
        events.append({"type": "segment_open", "mono_ns": at, "media_pos_ms": position})
        position += duration
    end = BOOT_NS + position * 10**6
    events += [{"type": "stop", "mono_ns": end, "media_pos_ms": position}, {"type": "segment_close", "mono_ns": end, "media_pos_ms": position}]
    return {"boot_id": "b-test-1", "anchors": [{"wall_ms": WALL_MS, "mono_ns": BOOT_NS}], "events": events}


@dataclass
class CopyDecoder:
    """Decodes a segment by copying it: the tests' segments are already what the decoder makes. A window (start_ms,
    length_ms) copies that span of the WAV's samples, as ffmpeg's -ss and -t would; bytes that are no WAV do not decode
    then, as they would not in ffmpeg. A window of no length runs to the end."""

    calls: list[Path] = field(default_factory=list)
    windows: list[tuple[int, int] | None] = field(default_factory=list)

    async def decode(self, source: Path, out: Path, work: Path, window: tuple[int, int | None] | None = None) -> None:
        self.calls.append(source)
        self.windows.append(window)
        if window is None:
            out.write_bytes(source.read_bytes())
            return
        try:
            with wave.open(str(source), "rb") as reader:
                rate = reader.getframerate()
                reader.setpos(min(reader.getnframes(), window[0] * rate // 1000))
                frames = reader.readframes(reader.getnframes() if window[1] is None else window[1] * rate // 1000)
                shape = (reader.getnchannels(), reader.getsampwidth(), rate)
        except (wave.Error, EOFError) as error:
            raise DecodeFailed(f"no WAV: {error}") from None
        with wave.open(str(out), "wb") as writer:
            writer.setnchannels(shape[0])
            writer.setsampwidth(shape[1])
            writer.setframerate(shape[2])
            writer.writeframes(frames)


@dataclass
class RunnerClock:
    ahead: timedelta = timedelta()

    def __call__(self) -> datetime:
        return datetime.now(UTC) + self.ahead


def set_up_all(tx, *, confirm_each_send=False, monthly_usd=Decimal("100"), stt: Route = STT) -> None:
    """Every capability routed to the fake provider, priced, within a budget."""
    set_up(tx, route=stt, capability=Capability.TRANSCRIBE, prices=STT_PRICES, monthly_usd=monthly_usd, confirm_each_send=confirm_each_send)
    set_up(tx, route=VISION, capability=Capability.SEE, prices=VISION_PRICES, monthly_usd=monthly_usd, confirm_each_send=confirm_each_send)
    set_up(tx, route=LLM, capability=Capability.GENERATE, prices=PRICES, monthly_usd=monthly_usd, confirm_each_send=confirm_each_send)


def new_id() -> str:
    return str(uuid.uuid4())


@dataclass
class LectureHub:
    core: object
    gateway: ProviderGateway
    registry: JobRegistry
    runner: JobRunner
    provider: FakeProvider
    decoder: CopyDecoder | None
    clock: RunnerClock

    async def _created(self, data: dict) -> str:
        item_id = new_id()
        [result] = await mutations.apply(self.core.db, [{"mutation_id": new_id(), "op": "create", "entity": "item", "id": item_id, "data": data}], self.core.hub_device)
        assert result["result"] == "applied", result
        return item_id

    async def course(self, title="자료구조") -> str:
        return await self._created({"kind": "course", "title": title, "fields": {}})

    async def session(self, course_id: str | None = None, title="3주차", date="2026-03-02") -> str:
        course_id = course_id or await self.course()
        return await self._created({"kind": "lecture_session", "title": title, "fields": {"course_id": course_id, "date": {"date": date, "tz": "Asia/Seoul"}}})

    async def _put(self, data: bytes) -> str:
        return (await self.core.blobs.put_bytes(data)).sha256

    async def _committed(self, capture: dict) -> dict:
        [result] = await mutations.apply(self.core.db, [{"mutation_id": new_id(), "op": "capture.commit", "capture": capture}], self.core.hub_device)
        assert result["result"] == "applied", result
        return capture

    async def _photo(self, data: bytes, mono_ns: int | None, policy: str) -> dict:
        photo = {"id": new_id(), "blob_sha256": await self._put(data), "role": "photo", "declared_mime": "image/jpeg",
                 "captured_at": "2026-03-02T00:32:00.000Z", "captured_at_precision": "exact", "cloud_policy": policy}
        return photo if mono_ns is None else {**photo, "captured_mono_ns": mono_ns}

    async def recording(self, session_id: str, segments=(SEGMENT_0, SEGMENT_1), *, with_timeline=True, photos=(), policy="cloud_allowed",
                        anchors=None) -> dict:
        """A recording Capture about the session: its segments in seq order and the photos taken during it, each
        (bytes, shutter mono_ns), with its timeline unless with_timeline is false (a journal that could not be read),
        whose anchors are the given ones if any."""
        attachments = [
            {"id": new_id(), "blob_sha256": await self._put(wav(spans)), "role": "audio_segment", "seq": seq, "declared_mime": "audio/wav", "cloud_policy": policy}
            for seq, spans in enumerate(segments)
        ]
        attachments += [await self._photo(data, mono_ns, policy) for data, mono_ns in photos]
        capture = {"id": new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "record"},
                   "links": [{"type": "about", "to": f"item:{session_id}"}], "attachments": attachments}
        if with_timeline:
            capture["timeline"] = timeline([sum(ms for ms, _ in spans) for spans in segments])
            if anchors is not None:
                capture["timeline"]["anchors"] = anchors
        return await self._committed(capture)

    async def document(self, session_id: str, data: bytes, *, name="slides.pdf", mime="application/pdf", role="file", policy="cloud_allowed",
                       created_at="2026-03-02T00:20:00.000Z") -> dict:
        """An imported file Capture about the session (lecture material), made before the lecture by default."""
        attachment = {"id": new_id(), "blob_sha256": await self._put(data), "role": role, "declared_mime": mime, "original_filename": name,
                      "cloud_policy": policy}
        capture = {"id": new_id(), "created_at": created_at, "origin": {"type": "import"},
                   "links": [{"type": "about", "to": f"item:{session_id}"}], "attachments": [attachment]}
        return await self._committed(capture)

    async def unfiled(self, data: bytes, *, name="notice.txt", mime="text/plain", policy="cloud_allowed") -> dict:
        """An imported file Capture about nothing: unclassified, in the Inbox (#8 decision 11)."""
        attachment = {"id": new_id(), "blob_sha256": await self._put(data), "role": "file", "declared_mime": mime, "original_filename": name,
                      "cloud_policy": policy}
        capture = {"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "import"}, "links": [], "attachments": [attachment]}
        return await self._committed(capture)

    async def link(self, url: str) -> dict:
        """A shared link Capture about nothing: no Attachment, so its policy is D8's default."""
        return await self._committed({"id": new_id(), "created_at": "2026-03-02T00:20:00.000Z", "origin": {"type": "share"}, "url": url, "links": [], "attachments": []})

    async def photos(self, session_id: str, *photos: bytes, policy="cloud_allowed") -> dict:
        """A camera Capture of photos about the session, taken with no recording going on."""
        capture = {"id": new_id(), "created_at": "2026-03-02T00:40:00.000Z", "origin": {"type": "camera"},
                   "links": [{"type": "about", "to": f"item:{session_id}"}], "attachments": [await self._photo(data, None, policy) for data in photos]}
        return await self._committed(capture)

    async def settle(self, *, retries: int = 0) -> None:
        """Run every due job, then, retries times, move the clock past the retry delays and run again."""
        await self.runner.run_due()
        for _ in range(retries):
            self.clock.ahead += timedelta(hours=2)
            await self.runner.run_due()

    async def start(self) -> None:
        """Start the runner as the Hub does (run_forever), and stop it once it has run what was due after its start."""
        stop = asyncio.Event()
        run_due = self.runner.run_due

        async def then_stop() -> int:
            try:
                return await run_due()
            finally:
                stop.set()

        self.runner.run_due = then_stop
        try:
            await asyncio.wait_for(self.runner.run_forever(stop, idle_s=30), 20)
        finally:
            del self.runner.run_due

    async def jobs(self, job_type: str | None = None) -> list[jobs.Job]:
        rows = await self.core.db.read(lambda snap: [jobs.get(snap, row[0]) for row in snap.execute("SELECT id FROM processing_jobs ORDER BY rowid")])
        return [job for job in rows if job_type is None or job.job_type == job_type]

    async def artifacts(self, artifact_type: str | None = None) -> list[dict]:
        rows = await self.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM artifacts ORDER BY rowid")])
        return [row for row in rows if artifact_type is None or row["artifact_type"] == artifact_type]

    async def body(self, artifact: dict) -> dict:
        return json.loads(self.core.blobs.path_of(artifact["content_blob"]).read_bytes())

    async def left_out(self, note: jobs.Job) -> tuple[int, int]:
        """What the note the job wrote says it was written without: the inputs its provider may not take, and those the
        Hub could read nothing of."""
        [made] = [each for each in await self.artifacts(LECTURE_NOTE) if each["job_key"] == note.job_key]
        counts = {warning["code"]: warning["payload"]["count"] for warning in (await self.body(made)).get("warnings", [])}
        return counts.get("inputs_excluded", 0), counts.get("inputs_unprocessed", 0)

    async def suggestions(self) -> list[dict]:
        return await self.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM suggestions ORDER BY rowid")])

    async def items(self) -> list[dict]:
        return await self.core.db.read(lambda snap: [json.loads(data) for (data,) in snap.execute("SELECT data FROM items ORDER BY rowid")])

    async def item(self, item_id: str) -> dict:
        return await self.core.db.read(lambda snap: store.get(snap, EntityRef(Entity.ITEM, item_id)))

    def sent(self, capability: Capability) -> list:
        """The payloads the fake provider got for capability, in order."""
        return [payload for called, _, payload, _ in self.provider.calls if called is capability]

    async def sends(self, capability: Capability) -> list[dict]:
        """The provider_send audit entries of capability, in order."""
        entries = await self.core.db.read(audit.entries)
        return [entry.details for entry in entries if entry.event is AuditEvent.PROVIDER_SEND and entry.details["capability"] == capability.value]

    async def plan(self, session_id: str) -> list[jobs.JobSpec]:
        return await self.core.db.read(lambda snap: plan_session(snap, self.registry, session_id, takes=self.gateway.takes_in(snap, Capability.GENERATE), blobs=self.core.blobs))

    def store_key(self) -> None:
        KeyStore(self.core.layout.provider_keys).store(FAKE, KEY)


@asynccontextmanager
async def lecture_hub(tmp_path, *, answer=None, ffmpeg=True, key=True, routes=True, confirm_each_send=False, monthly_usd=Decimal("100"),
                      others=(), stt: Route = STT, inbox=False, web=None):
    """A Hub whose job runner runs the pipeline over the fake provider (answering as answer, by default NOTE_REPLY's
    session), with a decoder unless ffmpeg is false, its key stored unless key is false, and every capability set up
    unless routes is false. others are more providers, such as a local one. With inbox, it also proposes from the
    Inbox's files (#8 decision 11), and with web, which makes the WebSnapshots of its Files, it fetches links."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        if key:
            KeyStore(core.layout.provider_keys).store(FAKE, KEY)
        provider = FakeProvider(answer=answer or answering())
        gateway = ProviderGateway(core.db, providers={each.name: each for each in (provider, *others)}, keys=KeyStore(core.layout.provider_keys), clock=Clock())
        decoder = CopyDecoder() if ffmpeg else None
        registry = JobRegistry()
        files = Files(extractors.ALL)
        files.register(registry)
        if web is not None:
            web(files).register(registry)
        Lectures(decoder, files).register(registry)
        if inbox:
            from campuslife_hub.classify import Classify

            Classify(files).register(registry)
        clock = RunnerClock()
        runner = JobRunner(JobContext(core.db, core.blobs, registry, core.layout.work, gateway=gateway), clock=clock)
        if routes:
            await core.db.write(lambda tx: set_up_all(tx, confirm_each_send=confirm_each_send, monthly_usd=monthly_usd, stt=stt))
        yield LectureHub(core, gateway, registry, runner, provider, decoder, clock)


@asynccontextmanager
async def admin_client(hub: LectureHub, *, logged_in: bool = True):
    """The local UI over the hub's Core, runner and gateway, and a browser on this machine talking to it, logged in
    unless logged_in is false (test_admin's TOKEN, log_in and ORIGIN)."""
    redactor = Redactor()
    admin = Admin(hub.core, hub.runner, AdminAuth(TOKEN, redactor), redactor, gateway=hub.gateway)
    transport = httpx.ASGITransport(app=create_app(admin, port=PORT))
    async with httpx.AsyncClient(transport=transport, base_url=BASE) as client:
        if logged_in:
            await log_in(client)
        yield client


def form_of(page, action: str) -> dict[str, str]:
    """The hidden fields of the form on page that posts to action."""
    found = re.search(rf'<form method="post" action="{re.escape(action)}">(.*?)</form>', page.text, re.S)
    assert found, page.text
    return {html.unescape(name): html.unescape(value) for name, value in re.findall(r'<input type="hidden" name="([^"]*)" value="([^"]*)">', found.group(1))}
