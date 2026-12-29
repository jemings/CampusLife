import asyncio
import hashlib
import json
import logging
import re
import secrets
import socket
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from contextlib import asynccontextmanager
from datetime import UTC, datetime, timedelta

import httpx
import pytest
from conftest import SignedAs
from fake_provider import KEY, PROMPT, imported, set_up
from sync_client import epoch_of
from sync_contract import checked
from fastapi import FastAPI
from fastapi.responses import PlainTextResponse

from campuslife_hub import backup, devices, host, jobs, mutations, purge, sync_devices, trash
from campuslife_hub.core import open_core
from campuslife_hub.db import Database
from campuslife_hub.devices import DeviceSettings, Refusal, RefusalCode
from campuslife_hub.host import HostConfig, PortTaken
from campuslife_hub.job_runner import JobRegistry, JobRunner
from campuslife_hub.jobs import JobSpec, JobState, Pipeline, Succeeded
from campuslife_hub.local_import import import_files
from campuslife_hub.pipelines import default_registry
from campuslife_hub.providers import Capability, Route
from campuslife_hub.providers.gateway import Denied, DenyReason, ProviderGateway
from campuslife_hub.providers.keys import KeyStore
from campuslife_hub.redaction import REDACTED, Redactor, file_handler
from campuslife_hub.sync import create_sync_app, refuse_every_bearer

TOKEN = secrets.token_urlsafe(32)
SIGNED = SignedAs(TOKEN)
EXTRACT = Pipeline("extract-1")
QUICK = {"admin_port": 0, "sync_port": 0, "stop_grace": timedelta(seconds=0.2), "runner_restart_delay": timedelta(seconds=0.05), "runner_idle_s": 0.05}


@asynccontextmanager
async def serving(tmp_path, *, registry=None, redactor=None, config=None, **options):
    """A Hub served on ports of the OS's choosing, a client of its admin listener, and how to stop it."""
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        stop = asyncio.Event()
        ready = asyncio.get_running_loop().create_future()
        served = asyncio.create_task(
            host.serve(
                core, registry or JobRegistry(), stop, admin_token=TOKEN, redactor=redactor or Redactor(),
                config=HostConfig(**{**QUICK, **(config or {})}), listening=ready.set_result, **options,
            )
        )
        await asyncio.wait({served, ready}, timeout=20, return_when=asyncio.FIRST_COMPLETED)
        if served.done():
            served.result()
        listening = ready.result()
        try:
            async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{listening.admin[1]}", trust_env=False) as client:
                yield core, client, listening, stop, served
        finally:
            stop.set()
            await asyncio.wait_for(served, 20)


async def until(condition, within_s=10.0):
    deadline = time.monotonic() + within_s
    while not await condition():
        assert time.monotonic() < deadline, "the condition did not come about in time"
        await asyncio.sleep(0.02)


async def test_the_admin_listener_listens_on_127_0_0_1_only_and_leaves_its_port_while_it_serves(tmp_path):
    async with serving(tmp_path) as (core, client, listening, stop, served):
        assert listening.admin[0] == "127.0.0.1"
        assert listening.sync is None
        assert core.layout.admin_port.read_text().strip() == str(listening.admin[1])
        assert (await client.get("/api/status", auth=SIGNED)).json()["hub_id"] == core.identity.hub_id
        assert (await client.get("/api/status")).status_code == 401

        stop.set()
        await asyncio.wait_for(served, 20)

        assert not core.layout.admin_port.exists()
        with pytest.raises(httpx.ConnectError):
            await client.get("/api/status", auth=SIGNED)


async def test_the_sync_app_is_plugged_in_on_its_own_127_0_0_1_port_with_the_hosted_services(tmp_path):
    hosted = []

    def create_sync_app(given):
        hosted.append(given)
        app = FastAPI(openapi_url=None)
        app.get("/v1/ping", response_class=PlainTextResponse)(lambda: "pong")
        return app

    async with serving(tmp_path, sync_app=create_sync_app) as (core, client, listening, stop, served):
        assert listening.sync[0] == "127.0.0.1"
        assert listening.sync[1] != listening.admin[1]
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{listening.sync[1]}", trust_env=False) as sync:
            assert (await sync.get("/v1/ping")).text == "pong"
            assert (await sync.get("/api/status", auth=SIGNED)).status_code == 404
        assert (await client.get((await client.post("/api/login", auth=SIGNED)).json()["url"])).status_code == 303
        assert (await client.get("/v1/ping")).status_code == 404
        [given] = hosted
        assert given.core is core


async def test_a_port_another_program_holds_refuses_to_serve_and_the_port_an_earlier_hub_left_is_gone(tmp_path):
    taken = socket.socket()
    taken.bind(("127.0.0.1", 0))
    taken.listen()
    left = tmp_path / "root" / "admin.port"
    left.parent.mkdir()
    left.write_text("9\n")
    try:
        with pytest.raises(PortTaken, match=str(taken.getsockname()[1])):
            async with serving(tmp_path, config={"admin_port": taken.getsockname()[1]}):
                pass
    finally:
        taken.close()
    assert not left.exists()


async def test_the_port_an_earlier_hub_left_is_gone_as_soon_as_the_lock_is_taken(tmp_path, monkeypatch):
    root = tmp_path / "root"
    async with open_core(root, create=True, sync_roots=[]):
        pass
    (root / "admin.port").write_text("9\n")
    opened, left = Database.open, []

    async def opening(layout, **options):
        left.append(layout.admin_port.exists())
        return await opened(layout, **options)

    monkeypatch.setattr(Database, "open", staticmethod(opening))
    async with open_core(root, create=False, sync_roots=[]):
        pass

    assert left == [False]


async def test_a_runner_that_ends_with_an_error_is_logged_counted_and_started_again(tmp_path, monkeypatch, caplog):
    registry = JobRegistry()

    async def raising(job, context):
        raise RuntimeError("provider busy")

    registry.handle("extract.text", EXTRACT, raising)
    defer, refusals = jobs.defer, []

    def refusing_once(*args, **options):
        if not refusals:
            refusals.append(True)
            raise sqlite3.OperationalError("disk I/O error")
        return defer(*args, **options)

    monkeypatch.setattr(jobs, "defer", refusing_once)
    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, registry=registry) as (core, client, *_):
            queued = await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("extract.text", "attachment:1", ("a" * 64,))))

            async def tried_twice():
                job = await core.db.read(lambda snap: jobs.get(snap, queued.id))
                return (job.state, job.attempts) == (JobState.RETRY_WAIT, 2)

            await until(tried_twice)
            status = (await client.get("/api/status", auth=SIGNED)).json()

    assert status["runner"] == {"restarts": 1, "last_error": "OperationalError"}
    assert "the job runner ended with OperationalError" in caplog.text


async def test_a_job_the_hubs_opening_failed_has_its_end_hooks_run_when_the_runner_starts(tmp_path):
    """A Hub that stopped mid-job leaves the job running; past its last attempt, the next opening fails it, before any
    runner is there, and the runner runs its end hooks once it starts (#8 decision 3)."""
    registry, seen = JobRegistry(), []

    async def handled(job, context):
        return Succeeded()

    registry.handle("extract.text", EXTRACT, handled)
    registry.on_end("extract.text", lambda tx, ended, context: seen.append((ended.id, ended.state, ended.error)))
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        queued = await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("extract.text", "attachment:1", ("a" * 64,))))

        def left_running(tx):
            jobs.claim(tx, ["extract.text"], now=datetime.now(UTC) + timedelta(hours=1), skipping=[])
            tx.execute("UPDATE processing_jobs SET attempts = ? WHERE id = ?", (jobs.MAX_ATTEMPTS, queued.id))

        await core.db.write(left_running)

    async with serving(tmp_path, registry=registry):

        async def hooked():
            return bool(seen)

        await until(hooked)

    assert seen == [(queued.id, JobState.FAILED, jobs.STOPPED_BY_RESTART)]


async def test_a_job_an_opening_without_a_runner_failed_has_its_end_hooks_run_when_the_hub_next_serves(tmp_path):
    """A command that opens the data root while the Hub does not serve (the CLI) fails the job left running past its
    last attempt; the Hub that serves next runs its end hooks."""
    registry, seen = JobRegistry(), []

    async def handled(job, context):
        return Succeeded()

    registry.handle("extract.text", EXTRACT, handled)
    registry.on_end("extract.text", lambda tx, ended, context: seen.append((ended.id, ended.state, ended.error)))
    async with open_core(tmp_path / "root", create=True, sync_roots=[]) as core:
        queued = await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("extract.text", "attachment:1", ("a" * 64,))))

        def left_running(tx):
            jobs.claim(tx, ["extract.text"], now=datetime.now(UTC) + timedelta(hours=1), skipping=[])
            tx.execute("UPDATE processing_jobs SET attempts = ? WHERE id = ?", (jobs.MAX_ATTEMPTS, queued.id))

        await core.db.write(left_running)
    async with open_core(tmp_path / "root", create=False, sync_roots=[]) as command:
        failed = await command.db.read(lambda snap: jobs.get(snap, queued.id))

    async with serving(tmp_path, registry=registry):

        async def hooked():
            return bool(seen)

        await until(hooked)

    assert (failed.state, failed.error) == (JobState.FAILED, jobs.STOPPED_BY_RESTART)
    assert seen == [(queued.id, JobState.FAILED, jobs.STOPPED_BY_RESTART)]


async def test_a_runner_that_keeps_ending_with_an_error_starts_again_only_after_the_delay(tmp_path, monkeypatch):
    starts = []

    async def ending(self, stop, *, idle_s):
        starts.append(time.monotonic())
        raise RuntimeError("the runner broke")

    monkeypatch.setattr(JobRunner, "run_forever", ending)
    async with serving(tmp_path, config={"runner_restart_delay": timedelta(seconds=0.2)}) as (core, client, *_):

        async def started_thrice():
            return len(starts) >= 3

        await until(started_thrice)
        status = (await client.get("/api/status", auth=SIGNED)).json()

    # asyncio runs a timer up to one clock tick early, and Windows' clock ticks every 15.6 ms.
    slack = 0.01 + 2 * time.get_clock_info("monotonic").resolution
    assert all(later - earlier >= 0.2 - slack for earlier, later in zip(starts, starts[1:], strict=False))
    assert status["runner"]["restarts"] >= 3 and status["runner"]["last_error"] == "RuntimeError"


async def test_maintenance_runs_every_period_with_the_hosts_clock(tmp_path):
    later = datetime.now(UTC) + timedelta(days=91)
    data = b"synthetic slide deck"
    create = {"mutation_id": "3f2504e0-4f89-41d3-9a0c-0305e82c3301", "op": "create", "entity": "tag",
              "id": "0f8fad5b-d9cb-469f-a165-70867728950e", "data": {"name": "시험", "color": "#ff8800"}}
    lonely = tmp_path / "lonely.pdf"
    lonely.write_bytes(b"synthetic blob never committed")

    async with serving(tmp_path, config={"maintenance_every": timedelta(seconds=0.05)}, clock=lambda: later) as (core, *_):
        await core.blobs.open_upload(core.hub_device, hashlib.sha256(data).hexdigest(), len(data))
        await core.blobs.put_file(lonely)
        await mutations.apply(core.db, [create], core.hub_device)

        async def all_forgotten():
            counts = await core.db.read(
                lambda snap: [snap.execute(f"SELECT count(*) FROM {table}").fetchone()[0] for table in ("upload_sessions", "blobs", "applied_mutations")]
            )
            return counts == [0, 0, 0]

        await until(all_forgotten)


async def test_maintenance_makes_a_device_unseen_for_longer_than_the_dormant_period_dormant(tmp_path):
    """Thirty days rather than the default ninety, so the round can only have used the period serve was given."""
    paired_at = datetime.now(UTC)
    settings = DeviceSettings(dormant_after=timedelta(days=30))
    config = {"maintenance_every": timedelta(seconds=0.05), "devices": settings}

    async with serving(tmp_path, config=config, clock=lambda: paired_at + timedelta(days=31)) as (core, *_):
        redactor = Redactor()
        offer = await devices.offer(core, now=paired_at, public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=redactor)
        request = devices.PairRequest(offer.secret, devices.ClientPlatform.ANDROID, "Fold8", "0.1.0")
        paired = await devices.pair(core, request, now=paired_at, limiter=devices.PairingLimiter(), redactor=redactor)

        async def dormant():
            record = await core.db.read(lambda snap: devices.device(snap, paired.device_id))
            return record.state == devices.DeviceState.DORMANT

        await until(dormant)


async def test_the_device_settings_reach_the_sync_listener(tmp_path):
    settings = DeviceSettings(public_url="https://campus-laptop.tail0a1b2c.ts.net", dormant_after=timedelta(days=30))
    given = []

    def sync_app(hosted):
        given.append(hosted.devices)
        return create_sync_app(hosted, refuse_every_bearer)

    async with serving(tmp_path, sync_app=sync_app, config={"devices": settings}):
        pass

    assert given == [settings]


async def test_the_backup_settings_reach_the_admin_listener(tmp_path):
    settings = backup.BackupSettings(keep=3, warn_after=timedelta(days=2))

    async with serving(tmp_path, config={"backup": settings}) as (core, client, *_):
        reported = (await client.get("/api/status", auth=SIGNED)).json()["backup"]

    assert (reported["keep"], reported["warn_after_days"]) == (3, 2)


async def test_maintenance_finishes_a_purge_left_unfinished(tmp_path):
    left = tmp_path / "purged.pdf"
    left.write_bytes(b"synthetic purged slides")

    async with serving(tmp_path, config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
        sha = (await core.blobs.put_file(left)).sha256
        target = purge.PurgeTarget(blobs=(sha,))
        await core.db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (sha,)))
        await core.db.write(lambda tx: tx.execute("INSERT INTO purge_journal (id, target, registered_at) VALUES ('j', ?, '2026-03-02T00:30:00.000Z')",
                                                   (target.to_json(),)))

        async def finished():
            (done,) = await core.db.read(lambda snap: snap.execute("SELECT finished_at IS NOT NULL FROM purge_journal").fetchone())
            return bool(done)

        await until(finished)
        assert not core.blobs.path_of(sha).exists()


def created_note(title):
    return {"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "item", "id": str(uuid.uuid4()), "data": {"kind": "note", "title": title, "fields": {}}}


async def test_a_served_hub_indexes_what_changes_for_search(tmp_path):
    async with serving(tmp_path, config={"search_every": timedelta(seconds=0.05)}) as (core, *_):
        note = created_note("자료구조 정리")
        await mutations.apply(core.db, [note], core.hub_device)

        async def found():
            return [hit.source for hit in await core.search.find("자료구조")] == [f"item:{note['id']}"]

        await until(found)


async def test_the_jobs_a_served_hub_runs_reach_providers_through_its_gateway(tmp_path):
    """#8 decision 8: the gateway is in every handler's context, over the data root's provider keys and the log's redactor."""
    seen = []

    async def probe(job, context):
        seen.append(context.gateway)
        return Succeeded()

    registry = JobRegistry()
    registry.handle("probe", EXTRACT, probe)
    redactor = Redactor()
    async with serving(tmp_path, registry=registry, redactor=redactor) as (core, *_):
        await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("probe", "item:6f1e8a52-3b7c-4d2e-9a10-5c4b3a291801", ())))

        async def ran():
            return bool(seen)

        await until(ran)
        keys = core.layout.provider_keys

        [gateway] = seen
        handout = await imported(core, tmp_path, b"handout", "cloud_allowed")
        await core.db.write(lambda tx: set_up(tx, route=Route("openai", "gpt-test"), prices={}))
        unkeyed = await gateway.call(Capability.GENERATE, [handout], PROMPT)
        KeyStore(keys).store("openai", KEY)
        keyed = await gateway.call(Capability.GENERATE, [handout], PROMPT)

    assert isinstance(gateway, ProviderGateway)
    assert isinstance(unkeyed, Denied) and (unkeyed.reason, unkeyed.detail) == (DenyReason.NOT_SET_UP, "no key is stored for openai")
    assert isinstance(keyed, Denied) and keyed.reason == DenyReason.CONFIRMATION_REQUIRED, "an unknown price asks first: nothing went out"
    assert redactor.redact(f"sent {KEY}") == f"sent {REDACTED}"


async def test_a_failed_index_round_is_logged_and_the_next_one_runs(tmp_path, caplog):
    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, config={"search_every": timedelta(seconds=0.05)}) as (core, *_):
            real, rounds = core.search.catch_up, []

            async def failing_once(*args, **kwargs):
                rounds.append(1)
                if len(rounds) == 1:
                    raise OSError("disk unplugged")
                return await real(*args, **kwargs)

            core.search.catch_up = failing_once
            note = created_note("그래프 탐색")
            await mutations.apply(core.db, [note], core.hub_device)

            async def found_after_a_failure():
                return len(rounds) >= 2 and [hit.source for hit in await core.search.find("그래프")] == [f"item:{note['id']}"]

            await until(found_after_a_failure)

    assert "indexing for search failed" in caplog.text


async def test_a_failed_maintenance_round_is_logged_and_the_next_one_runs(tmp_path, caplog):
    rounds = []

    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
            async def failing_once(now):
                rounds.append(now)
                if len(rounds) == 1:
                    raise OSError("disk unplugged")
                return []

            core.blobs.collect_garbage = failing_once

            async def ran_again():
                return len(rounds) >= 2

            await until(ran_again)

    assert "maintenance failed" in caplog.text


async def test_a_failure_to_make_devices_dormant_leaves_the_rest_of_maintenance_running(tmp_path, caplog, monkeypatch):
    left = tmp_path / "purged.pdf"
    left.write_bytes(b"synthetic purged slides")

    async def overflowing(core, *, now, dormant_after):
        raise OverflowError("date value out of range")

    monkeypatch.setattr(devices, "mark_dormant", overflowing)
    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, config={"maintenance_every": timedelta(seconds=0.05)}) as (core, *_):
            sha = (await core.blobs.put_file(left)).sha256
            target = purge.PurgeTarget(blobs=(sha,))
            await core.db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (sha,)))
            await core.db.write(lambda tx: tx.execute("INSERT INTO purge_journal (id, target, registered_at) VALUES ('j', ?, '2026-03-02T00:30:00.000Z')",
                                                       (target.to_json(),)))

            async def finished():
                (done,) = await core.db.read(lambda snap: snap.execute("SELECT finished_at IS NOT NULL FROM purge_journal").fetchone())
                return bool(done)

            await until(finished)

    assert "making unseen devices dormant failed" in caplog.text


async def test_a_failure_elsewhere_in_maintenance_still_makes_unseen_devices_dormant(tmp_path, caplog):
    paired_at = datetime.now(UTC)
    config = {"maintenance_every": timedelta(seconds=0.05), "devices": DeviceSettings(dormant_after=timedelta(days=30))}

    async def unplugged(now):
        raise OSError("disk unplugged")

    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, config=config, clock=lambda: paired_at + timedelta(days=31)) as (core, *_):
            core.blobs.collect_garbage = unplugged
            redactor = Redactor()
            offer = await devices.offer(core, now=paired_at, public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=redactor)
            request = devices.PairRequest(offer.secret, devices.ClientPlatform.ANDROID, "Fold8", "0.1.0")
            paired = await devices.pair(core, request, now=paired_at, limiter=devices.PairingLimiter(), redactor=redactor)

            async def dormant():
                record = await core.db.read(lambda snap: devices.device(snap, paired.device_id))
                return record.state == devices.DeviceState.DORMANT

            await until(dormant)

    assert "maintenance failed" in caplog.text


def in_the_trash(item_id):
    return [created_note("휴지통의 메모") | {"id": item_id}, {"mutation_id": str(uuid.uuid4()), "op": "delete", "entity": "item", "id": item_id}]


async def gone_from_the_trash(core, item_id):
    """Whether the Item left the trash for good: its tombstone is on the feed."""
    row = await core.db.read(lambda snap: snap.execute("SELECT deleted FROM sync_index WHERE entity = 'item' AND id = ?", (item_id,)).fetchone())
    return row == (1,)


async def test_maintenance_lets_go_of_the_trash_after_the_period_serve_was_given(tmp_path):
    """Seven days rather than the default thirty, so the round can only have used the period serve was given."""
    config = {"maintenance_every": timedelta(seconds=0.05), "trash_after": timedelta(days=7)}
    note = str(uuid.uuid4())

    async with serving(tmp_path, config=config, clock=lambda: datetime.now(UTC) + timedelta(days=8)) as (core, *_):
        await mutations.apply(core.db, in_the_trash(note), core.hub_device)

        await until(lambda: gone_from_the_trash(core, note))


async def test_maintenance_removes_the_copy_kept_before_a_migration_after_30_days(tmp_path):
    """The Hub may run for months without a start."""
    now = datetime.now(UTC)
    async with serving(tmp_path, config={"maintenance_every": timedelta(seconds=0.05)}, clock=lambda: now) as (core, *_):
        copy = core.layout.database.with_name("campuslife-schema-1.sqlite3")
        copy.write_bytes(b"a copy")
        await asyncio.sleep(0.3)
        assert copy.exists()

        now += timedelta(days=31)

        async def gone():
            return not copy.exists()

        await until(gone)


async def test_the_trash_period_reaches_the_admin_listener(tmp_path):
    note = str(uuid.uuid4())

    async with serving(tmp_path, config={"trash_after": timedelta(days=7)}) as (core, client, *_):
        await mutations.apply(core.db, in_the_trash(note), core.hub_device)
        await client.get((await client.post("/api/login", auth=SIGNED)).json()["url"])
        page = await client.get(f"/items/{note}")

    assert "it leaves the trash for good 7 days after it was deleted at the earliest" in page.text


async def test_a_failure_to_make_devices_dormant_or_to_finish_purges_still_lets_go_of_the_trash(tmp_path, caplog, monkeypatch):
    config = {"maintenance_every": timedelta(seconds=0.05)}
    note = str(uuid.uuid4())

    async def overflowing(core, *, now, dormant_after):
        raise OverflowError("date value out of range")

    async def unplugged(now):
        raise OSError("disk unplugged")

    monkeypatch.setattr(devices, "mark_dormant", overflowing)
    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, config=config, clock=lambda: datetime.now(UTC) + timedelta(days=31)) as (core, *_):
            core.blobs.collect_garbage = unplugged
            await mutations.apply(core.db, in_the_trash(note), core.hub_device)

            await until(lambda: gone_from_the_trash(core, note))

    assert "making unseen devices dormant failed" in caplog.text
    assert "maintenance failed" in caplog.text


async def test_a_failure_to_let_go_of_the_trash_leaves_the_rest_of_maintenance_running(tmp_path, caplog, monkeypatch):
    left = tmp_path / "purged.pdf"
    left.write_bytes(b"synthetic purged slides")
    paired_at = datetime.now(UTC)
    config = {"maintenance_every": timedelta(seconds=0.05), "devices": DeviceSettings(dormant_after=timedelta(days=30))}

    async def locked(db, *, now, trash_after):
        raise sqlite3.OperationalError("database is locked")

    monkeypatch.setattr(trash, "expire", locked)
    with caplog.at_level(logging.ERROR, logger="campuslife_hub.host"):
        async with serving(tmp_path, config=config, clock=lambda: paired_at + timedelta(days=31)) as (core, *_):
            sha = (await core.blobs.put_file(left)).sha256
            target = purge.PurgeTarget(blobs=(sha,))
            await core.db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (sha,)))
            await core.db.write(lambda tx: tx.execute("INSERT INTO purge_journal (id, target, registered_at) VALUES ('j', ?, '2026-03-02T00:30:00.000Z')",
                                                       (target.to_json(),)))
            redactor = Redactor()
            offer = await devices.offer(core, now=paired_at, public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=redactor)
            request = devices.PairRequest(offer.secret, devices.ClientPlatform.ANDROID, "Fold8", "0.1.0")
            paired = await devices.pair(core, request, now=paired_at, limiter=devices.PairingLimiter(), redactor=redactor)

            async def finished_and_dormant():
                (done,) = await core.db.read(lambda snap: snap.execute("SELECT finished_at IS NOT NULL FROM purge_journal").fetchone())
                record = await core.db.read(lambda snap: devices.device(snap, paired.device_id))
                return bool(done) and record.state == devices.DeviceState.DORMANT

            await until(finished_and_dormant)

    assert "letting go of the trash failed" in caplog.text


async def test_stopping_leaves_behind_a_handler_that_will_not_end_and_its_job_running(tmp_path, caplog):
    started, released = asyncio.Event(), asyncio.Event()

    async def stubborn(job, context):
        started.set()
        while not released.is_set():
            try:
                await asyncio.sleep(0.02)
            except asyncio.CancelledError:
                pass
        return Succeeded()

    registry = JobRegistry()
    registry.handle("extract.text", EXTRACT, stubborn)
    try:
        with caplog.at_level(logging.WARNING, logger="campuslife_hub"):
            async with serving(tmp_path, registry=registry) as (core, client, listening, stop, served):
                queued = await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("extract.text", "attachment:1", ("a" * 64,))))
                await asyncio.wait_for(started.wait(), 10)
                stopping = time.monotonic()

                stop.set()
                await asyncio.wait_for(served, 20)

                assert time.monotonic() - stopping < 5
                assert (await core.db.read(lambda snap: jobs.get(snap, queued.id))).state is JobState.RUNNING
        assert f"the handler of job {queued.id} does not end" in caplog.text
    finally:
        released.set()


async def test_a_login_code_in_the_access_log_and_the_admin_token_are_masked_in_the_log_file(tmp_path):
    redactor = Redactor()
    log_file = tmp_path / "logs" / "hub.log"
    handler = file_handler(log_file, redactor)
    root = logging.getLogger()
    level = root.level
    root.addHandler(handler)
    root.setLevel(logging.INFO)
    try:
        async with serving(tmp_path, redactor=redactor) as (core, client, *_):
            url = (await client.post("/api/login", auth=SIGNED)).json()["url"]
            assert (await client.get(url)).status_code == 303
            logging.getLogger("campuslife_hub.test").warning("the token was %s", TOKEN)
    finally:
        root.removeHandler(handler)
        root.setLevel(level)
        handler.close()

    written = log_file.read_text(encoding="utf-8")
    code = url.partition("code=")[2]
    assert "GET /login?code=[redacted]" in written
    assert code not in written and TOKEN not in written


def test_run_returns_without_waiting_on_a_task_that_will_not_end():
    program = (
        "import asyncio\n"
        "from campuslife_hub import host\n"
        "async def stubborn():\n"
        "    while True:\n"
        "        try:\n"
        "            await asyncio.sleep(1)\n"
        "        except asyncio.CancelledError:\n"
        "            pass\n"
        "async def main():\n"
        "    asyncio.create_task(stubborn())\n"
        "    await asyncio.sleep(0.1)\n"
        "    return 'done'\n"
        "print(host.run(main()))\n"
    )

    finished = subprocess.run([sys.executable, "-c", program], capture_output=True, text=True, timeout=60)

    assert (finished.returncode, finished.stdout.strip()) == (0, "done")


def test_run_returns_without_waiting_on_a_thread_a_cancelled_task_left_blocking():
    program = (
        "import asyncio, time\n"
        "from campuslife_hub import host\n"
        "async def main():\n"
        "    blocking = asyncio.create_task(asyncio.to_thread(time.sleep, 60))\n"
        "    await asyncio.sleep(0.2)\n"
        "    blocking.cancel()\n"
        "    return await asyncio.to_thread(lambda: 'done')\n"
        "print(host.run(main()))\n"
    )
    started = time.monotonic()

    finished = subprocess.run([sys.executable, "-c", program], capture_output=True, text=True, timeout=60)

    assert (finished.returncode, finished.stdout.strip()) == (0, "done")
    assert time.monotonic() - started < 30


async def test_stopping_names_the_threads_a_handler_left_blocking(tmp_path, caplog):
    started, released = threading.Event(), threading.Event()

    async def blocking(job, context):
        await asyncio.to_thread(lambda: (started.set(), released.wait(30)))
        return Succeeded()

    registry = JobRegistry()
    registry.handle("extract.text", EXTRACT, blocking)
    loop = asyncio.get_running_loop()
    loop.set_default_executor(host._DaemonThreads())
    try:
        with caplog.at_level(logging.WARNING, logger="campuslife_hub.host"):
            async with serving(tmp_path, registry=registry) as (core, client, listening, stop, served):
                await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("extract.text", "attachment:1", ("a" * 64,))))
                await asyncio.to_thread(started.wait, 10)

                stop.set()
                await asyncio.wait_for(served, 20)

        assert "1 threads a handler started still run" in caplog.text
    finally:
        released.set()


async def calls_back_to(count):
    """Wait until the calls counted are count again. Not on a thread: the loop's executor would count that thread."""
    for _ in range(1000):
        if host._DaemonThreads.unfinished_calls() == count:
            return
        await asyncio.sleep(0.01)
    raise AssertionError(f"{host._DaemonThreads.unfinished_calls()} calls are counted, not {count}")


async def test_stopping_does_not_count_a_thread_that_returned_and_is_still_ending(tmp_path, caplog):
    before = host._DaemonThreads.unfinished_calls()
    started, released = threading.Event(), threading.Event()
    result_given, may_end, add_callback = threading.Event(), threading.Event(), threading.Event()

    async def blocking(job, context):
        await asyncio.to_thread(lambda: (started.set(), released.wait(30)))
        return Succeeded()

    registry = JobRegistry()
    registry.handle("extract.text", EXTRACT, blocking)
    executor = host._DaemonThreads()
    asyncio.get_running_loop().set_default_executor(executor)
    returned = executor.submit(lambda: (add_callback.wait(10), "done")[1])
    returned.add_done_callback(lambda future: (result_given.set(), may_end.wait(30)))
    add_callback.set()
    try:
        await asyncio.to_thread(result_given.wait, 10)
        assert returned.result() == "done"
        with caplog.at_level(logging.WARNING, logger="campuslife_hub.host"):
            async with serving(tmp_path, registry=registry) as (core, client, listening, stop, served):
                await core.db.write(lambda tx: registry.enqueue(tx, JobSpec("extract.text", "attachment:1", ("a" * 64,))))
                await asyncio.to_thread(started.wait, 10)

                stop.set()
                await asyncio.wait_for(served, 20)

        assert "1 threads a handler started still run" in caplog.text
    finally:
        released.set()
        may_end.set()
        # The handler's thread ends on its own once released; one still ending would be counted by the next test (#142).
        await calls_back_to(before)


def test_a_raising_call_is_not_counted_afterwards():
    before = host._DaemonThreads.unfinished_calls()
    future = host._DaemonThreads().submit(lambda: 1 / 0)
    with pytest.raises(ZeroDivisionError):
        future.result(10)
    assert host._DaemonThreads.unfinished_calls() == before


def test_a_call_cancelled_before_it_runs_is_not_counted(monkeypatch):
    started = []
    real_start = threading.Thread.start
    monkeypatch.setattr(threading.Thread, "start", lambda self: started.append(self))
    before = host._DaemonThreads.unfinished_calls()
    future = host._DaemonThreads().submit(lambda: 1)
    assert future.cancel()
    monkeypatch.setattr(threading.Thread, "start", real_start)
    [thread] = started
    real_start(thread)
    thread.join(10)
    assert host._DaemonThreads.unfinished_calls() == before


def test_a_thread_that_cannot_start_is_not_counted(monkeypatch):
    before = host._DaemonThreads.unfinished_calls()

    def refuse(self):
        raise RuntimeError("can't start new thread")

    monkeypatch.setattr(threading.Thread, "start", refuse)
    with pytest.raises(RuntimeError):
        host._DaemonThreads().submit(lambda: 1)
    assert host._DaemonThreads.unfinished_calls() == before


SYNC_TOKEN = "phone-token-" + "y" * 40
SYNC_HEADERS = {"CampusLife-Contract": "1", "Authorization": f"Bearer {SYNC_TOKEN}"}


def sync_admitting_the_hub_device(hosted):
    """The real sync app, with an authenticator for tests: SYNC_TOKEN names the Hub's own Device row."""

    async def authenticate(bearer):
        return hosted.core.hub_device if bearer == SYNC_TOKEN else Refusal(RefusalCode.UNAUTHORIZED)

    return create_sync_app(hosted, authenticate)


def tag_batch():
    return {"mutations": [{"mutation_id": str(uuid.uuid4()), "op": "create", "entity": "tag", "id": str(uuid.uuid4()), "data": {"name": "시험", "color": "#ff8800"}}]}


@asynccontextmanager
async def sync_client(listening, core):
    async with httpx.AsyncClient(
        base_url=f"http://127.0.0.1:{listening.sync[1]}", headers={**SYNC_HEADERS, **epoch_of(core)}, trust_env=False,
        event_hooks={"response": [checked]},
    ) as client:
        yield client


async def tags(sync):
    feed = (await sync.get("/v1/changes", params={"since": "0"})).json()["changes"]
    return [change["id"] for change in feed if change["entity"] == "tag"]


async def read_response(reader):
    """One HTTP/1.1 response off a raw connection: its status line and body."""
    head = await reader.readuntil(b"\r\n\r\n")
    length = next(int(line.split(b":")[1]) for line in head.split(b"\r\n") if line.lower().startswith(b"content-length:"))
    return head.split(b"\r\n")[0], await reader.readexactly(length)


async def test_a_sync_app_whose_authenticator_refuses_every_token_answers_401_with_the_hub_headers(tmp_path):
    async with serving(tmp_path, sync_app=lambda hosted: create_sync_app(hosted, refuse_every_bearer)) as (core, client, listening, stop, served):
        async with sync_client(listening, core) as sync:
            answers = [await sync.get("/v1/hub"), await sync.post("/v1/mutations", json=tag_batch()), await sync.get("/api/status")]
        assert (await client.get("/api/status", auth=SIGNED)).status_code == 200

    assert [answer.status_code for answer in answers] == [401, 401, 401]
    assert {answer.headers["campuslife-hub-id"] for answer in answers} == {core.identity.hub_id}


async def test_tokens_paired_and_reissued_over_the_sync_listener_reach_neither_hub_log_nor_the_database(tmp_path):
    """Two of the tokens are never sent back, so only being registered when they were issued keeps them out of the log."""
    redactor = Redactor()
    log_file = tmp_path / "logs" / "hub.log"
    handler = file_handler(log_file, redactor)
    root = logging.getLogger()
    level = root.level
    root.addHandler(handler)
    root.setLevel(logging.DEBUG)
    try:
        async with serving(tmp_path, redactor=redactor, sync_app=sync_devices.sync_app) as (core, client, listening, *_):
            async with sync_client_at(listening, core) as sync:

                async def paired():
                    offer = await devices.offer(core, now=datetime.now(UTC), public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=redactor)
                    body = {"secret": offer.secret, "platform": "android", "device_name": "Fold8", "app_version": "0.1.0"}
                    return offer.secret, (await sync.post("/v1/pair", json=body)).json()["token"]

                (secret, unused), (other_secret, used) = await paired(), await paired()
                reissued = (await sync.post("/v1/devices/me/token", headers={"Authorization": f"Bearer {used}"})).json()["token"]
                synced = await sync.get("/v1/changes", params={"since": "0"}, headers={"Authorization": f"Bearer {used}"})
            texts = [secret, other_secret, unused, used, reissued]
            logging.getLogger("campuslife_hub.test").warning("issued %s", " ".join(texts))
            assert synced.status_code == 200
            assert held_by_the_database(core, texts) == []
            assert core.layout.database.with_name(core.layout.database.name + "-wal").stat().st_size > 0
    finally:
        root.removeHandler(handler)
        root.setLevel(level)
        handler.close()

    written = log_file.read_text(encoding="utf-8")
    assert "POST /v1/pair" in written
    assert [text for text in texts if text in written] == []
    assert held_by_the_database(core, texts) == []


async def test_a_token_issued_before_a_restart_is_masked_in_hub_log_once_it_authenticates_after_it(tmp_path):
    """The restarted Hub's redactor never saw the token issued, so only authenticating registers it."""
    first = Redactor()
    async with serving(tmp_path, redactor=first, sync_app=sync_devices.sync_app) as (core, client, listening, *_):
        offer = await devices.offer(core, now=datetime.now(UTC), public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=first)
        async with sync_client_at(listening, core) as sync:
            body = {"secret": offer.secret, "platform": "android", "device_name": "Fold8", "app_version": "0.1.0"}
            token = (await sync.post("/v1/pair", json=body)).json()["token"]

    restarted = Redactor()
    log_file = tmp_path / "logs" / "hub.log"
    handler = file_handler(log_file, restarted)
    root = logging.getLogger()
    level = root.level
    root.addHandler(handler)
    root.setLevel(logging.DEBUG)
    try:
        async with serving(tmp_path, redactor=restarted, sync_app=sync_devices.sync_app) as (core, client, listening, *_):
            async with sync_client_at(listening, core) as sync:
                answer = await sync.get("/v1/hub", headers={"Authorization": f"Bearer {token}"})
            logging.getLogger("campuslife_hub.test").warning("received %s", token)
    finally:
        root.removeHandler(handler)
        root.setLevel(level)
        handler.close()

    assert answer.status_code == 200
    assert token not in log_file.read_text(encoding="utf-8")


def sync_client_at(listening, core):
    """A client of the sync listener sending no token of its own and core's epoch, every response checked against sync.yaml."""
    return httpx.AsyncClient(
        base_url=f"http://127.0.0.1:{listening.sync[1]}", headers={"CampusLife-Contract": "1", **epoch_of(core)}, trust_env=False,
        event_hooks={"response": [checked]},
    )


async def test_a_paired_devices_token_opens_nothing_on_the_admin_listener(tmp_path):
    redactor = Redactor()
    async with serving(tmp_path, redactor=redactor, sync_app=sync_devices.sync_app) as (core, client, listening, *_):
        offer = await devices.offer(core, now=datetime.now(UTC), public_url="https://campus-laptop.tail0a1b2c.ts.net", redactor=redactor)
        async with httpx.AsyncClient(base_url=f"http://127.0.0.1:{listening.sync[1]}", headers={"CampusLife-Contract": "1"}, trust_env=False) as sync:
            body = {"secret": offer.secret, "platform": "android", "device_name": "Fold8", "app_version": "0.1.0"}
            token = (await sync.post("/v1/pair", json=body)).json()["token"]
            assert (await sync.get("/v1/hub", headers={"Authorization": f"Bearer {token}"})).status_code == 200

        device = {"Authorization": f"Bearer {token}"}
        answers = [await client.get("/api/status", headers=device), await client.post("/api/login", headers=device), await client.post("/api/stop", headers=device)]

    assert [answer.status_code for answer in answers] == [401, 401, 401]


def bearer(token):
    return {"Authorization": f"Bearer {token}"}


async def paired_through_the_local_ui(client, sync, listening):
    """A device paired as a person adds one: a login link, the page's manual code, then POST /v1/pair on the sync port."""
    origin = {"origin": f"http://127.0.0.1:{listening.admin[1]}"}
    login = (await client.post("/api/login", auth=SIGNED)).json()["url"]
    assert (await client.get(login)).status_code == 303
    offered = await client.post("/devices/pairing-offer", headers=origin)
    code = re.search(r"<code>([0-9a-f]{4}(?:-[0-9a-f]{4}){7})</code>", offered.text).group(1)
    body = {"secret": code.replace("-", ""), "platform": "android", "device_name": "Fold8", "app_version": "0.1.0"}
    return (await sync.post("/v1/pair", json=body)).json()


SERVED_WITH_A_PUBLIC_URL = {"devices": DeviceSettings(public_url="https://campus-laptop.tail0a1b2c.ts.net")}


async def test_a_device_added_in_the_local_ui_pairs_on_the_sync_listener_and_syncs(tmp_path):
    async with serving(tmp_path, sync_app=sync_devices.sync_app, config=SERVED_WITH_A_PUBLIC_URL) as (core, client, listening, *_):
        async with sync_client_at(listening, core) as sync:
            paired = await paired_through_the_local_ui(client, sync, listening)
            synced = await sync.get("/v1/changes", params={"since": "0"}, headers=bearer(paired["token"]))
            listed = (await client.get("/api/devices", auth=SIGNED)).json()["devices"]

    assert synced.status_code == 200
    assert [(device["id"], device["state"]) for device in listed] == [(paired["device_id"], "active")]


async def test_a_device_revoked_through_the_admin_api_is_refused_on_its_next_request_and_no_other_is(tmp_path):
    async with serving(tmp_path, sync_app=sync_devices.sync_app, config=SERVED_WITH_A_PUBLIC_URL) as (core, client, listening, *_):
        async with sync_client_at(listening, core) as sync:
            lost = await paired_through_the_local_ui(client, sync, listening)
            kept = await paired_through_the_local_ui(client, sync, listening)
            assert (await sync.post("/v1/mutations", json=tag_batch(), headers=bearer(lost["token"]))).status_code == 200

            revoked = await client.post(f"/api/devices/{lost['device_id']}/revoke", auth=SIGNED)
            refused = await sync.get("/v1/changes", params={"since": "0"}, headers=bearer(lost["token"]))
            others = await sync.get("/v1/changes", params={"since": "0"}, headers=bearer(kept["token"]))

    assert revoked.json()["changed"] is True
    assert (refused.status_code, refused.json()["code"]) == (401, "device_revoked")
    assert others.status_code == 200 and len([change for change in others.json()["changes"] if change["entity"] == "tag"]) == 1


async def test_a_dormant_device_approved_through_the_admin_api_syncs_on_from_its_cursor_and_stays_active(tmp_path):
    async with serving(tmp_path, sync_app=sync_devices.sync_app, config=SERVED_WITH_A_PUBLIC_URL) as (core, client, listening, *_):
        async with sync_client_at(listening, core) as sync:
            phone = await paired_through_the_local_ui(client, sync, listening)
            assert (await sync.post("/v1/mutations", json=tag_batch(), headers=bearer(phone["token"]))).status_code == 200
            cursor = (await sync.get("/v1/changes", params={"since": "0"}, headers=bearer(phone["token"]))).json()["next_since"]
            assert await devices.mark_dormant(core, now=datetime.now(UTC) + timedelta(days=91)) == [phone["device_id"]]
            dormant = await sync.get("/v1/changes", params={"since": str(cursor)}, headers=bearer(phone["token"]))
            later = tag_batch()
            await mutations.apply(core.db, later["mutations"], core.hub_device)

            approved = await client.post(f"/api/devices/{phone['device_id']}/approve", auth=SIGNED)
            resumed = await sync.get("/v1/changes", params={"since": str(cursor)}, headers=bearer(phone["token"]))
            assert await devices.mark_dormant(core, now=datetime.now(UTC)) == []
            again = await sync.get("/v1/hub", headers=bearer(phone["token"]))

    assert (dormant.status_code, dormant.json()["code"]) == (401, "device_dormant")
    assert approved.json() == {"id": phone["device_id"], "state": "active", "changed": True}
    assert [change["id"] for change in resumed.json()["changes"]] == [later["mutations"][0]["id"]]
    assert again.status_code == 200


def held_by_the_database(core, texts):
    """Which texts the database file, its WAL or its shared memory file holds, as UTF-8 or UTF-16."""
    data = b"".join(path.read_bytes() for path in core.layout.database.parent.iterdir() if path.name.startswith(core.layout.database.name))
    return [text for text in texts if text.encode() in data or text.encode("utf-16-le") in data]


async def test_a_chunked_body_reaches_the_sync_app_whole(tmp_path):
    body = json.dumps(tag_batch()).encode()

    async def pieces():
        for start in range(0, len(body), 7):
            yield body[start:start + 7]

    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device) as (core, client, listening, stop, served):
        async with sync_client(listening, core) as sync:
            answer = await sync.post("/v1/mutations", content=pieces(), headers={"Content-Type": "application/json"})
            stored = await tags(sync)

    assert answer.request.headers["transfer-encoding"] == "chunked"
    assert answer.json()["results"][0]["result"] == "applied"
    assert stored == [json.loads(body)["mutations"][0]["id"]]


@pytest.mark.parametrize("framing", ["content-length", "chunked"])
async def test_a_body_cut_off_midway_applies_nothing_logs_no_failure_and_the_listener_goes_on(tmp_path, caplog, framing):
    body = json.dumps(tag_batch()).encode()
    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device) as (core, client, listening, stop, served):
        reader, writer = await asyncio.open_connection("127.0.0.1", listening.sync[1])
        framed = f"Content-Length: {len(body)}" if framing == "content-length" else "Transfer-Encoding: chunked"
        half = body[: len(body) // 2]
        sent = half if framing == "content-length" else f"{len(half):x}\r\n".encode() + half + b"\r\n"
        writer.write(
            f"POST /v1/mutations HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\nAuthorization: Bearer {SYNC_TOKEN}\r\n"
            f"CampusLife-Epoch: {core.identity.epoch}\r\nContent-Type: application/json\r\n{framed}\r\n\r\n".encode() + sent
        )
        await writer.drain()
        await asyncio.sleep(0.2)
        writer.close()
        await asyncio.sleep(0.3)
        async with sync_client(listening, core) as sync:
            assert await tags(sync) == []
            assert (await sync.post("/v1/mutations", json=tag_batch())).json()["results"][0]["result"] == "applied"

    assert [record.getMessage() for record in caplog.records if record.exc_info or record.levelno >= logging.ERROR] == []


async def test_only_the_sync_listener_keeps_an_idle_connection_for_the_time_the_host_config_gives(tmp_path):
    request = b"GET /v1/hub HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\n\r\n"
    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device, config={"sync_keep_alive": timedelta(seconds=1)}) as (core, client, listening, *_):
        connections = {}
        for name, port in (("sync", listening.sync[1]), ("admin", listening.admin[1])):
            reader, writer = await asyncio.open_connection("127.0.0.1", port)
            writer.write(request.replace(b"Host: 127.0.0.1", f"Host: 127.0.0.1:{port}".encode()))
            await writer.drain()
            await read_response(reader)
            connections[name] = (reader, writer)
        await asyncio.sleep(2)
        closed = {name: await asyncio.wait_for(reader.read(1), 1) == b"" for name, (reader, writer) in connections.items() if name == "sync"}
        with pytest.raises(TimeoutError):
            await asyncio.wait_for(connections["admin"][0].read(1), 0.5)
        for reader, writer in connections.values():
            writer.close()

    assert closed == {"sync": True}
    assert host.HostConfig().sync_keep_alive == timedelta(seconds=120)


UPLOADED = b"a synthetic lecture photo"
UPLOADED_SHA = hashlib.sha256(UPLOADED).hexdigest()


async def raw_request(reader, writer, head: str, body: bytes = b""):
    writer.write(head.encode() + body)
    await writer.drain()
    return await asyncio.wait_for(read_response(reader), 10)


async def test_an_upload_cut_off_mid_chunk_is_finished_over_another_connection(tmp_path):
    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device) as (core, client, listening, stop, served):
        async with sync_client(listening, core) as sync:
            assert (await sync.post("/v1/blobs/uploads", json={"sha256": UPLOADED_SHA, "size": len(UPLOADED)})).status_code == 201
        reader, writer = await asyncio.open_connection("127.0.0.1", listening.sync[1])
        writer.write(
            f"PUT /v1/blobs/uploads/{UPLOADED_SHA}/chunks/0 HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\n"
            f"Authorization: Bearer {SYNC_TOKEN}\r\nContent-Length: {len(UPLOADED)}\r\n\r\n".encode() + UPLOADED[:5]
        )
        await writer.drain()
        await asyncio.sleep(0.2)
        writer.close()
        await asyncio.sleep(0.3)
        async with sync_client(listening, core) as sync:
            resumed = await sync.post("/v1/blobs/uploads", json={"sha256": UPLOADED_SHA, "size": len(UPLOADED)})
            sent = await sync.put(f"/v1/blobs/uploads/{UPLOADED_SHA}/chunks/0", content=UPLOADED)
            finalized = await sync.post(f"/v1/blobs/uploads/{UPLOADED_SHA}/finalize")

    assert resumed.json()["received"] == []
    assert sent.status_code == 204
    assert finalized.json() == {"sha256": UPLOADED_SHA, "size": len(UPLOADED)}
    assert core.blobs.path_of(UPLOADED_SHA).read_bytes() == UPLOADED


@pytest.mark.parametrize(
    ("token", "length", "status"),
    [
        ("someone-else", len(UPLOADED), b"401"),
        (SYNC_TOKEN, len(UPLOADED) + 1, b"400"),
        (SYNC_TOKEN, len(UPLOADED) - 1, b"400"),
    ],
    ids=["unknown token", "longer length", "shorter length"],
)
async def test_a_chunk_refused_before_its_body_is_answered_at_once_and_the_connection_goes_on(tmp_path, token, length, status):
    """The refusal comes before the client sends the body; the server then reads and drops that body, so the same
    connection takes the next request (#4 decision 5)."""
    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device) as (core, client, listening, stop, served):
        async with sync_client(listening, core) as sync:
            await sync.post("/v1/blobs/uploads", json={"sha256": UPLOADED_SHA, "size": len(UPLOADED)})
        reader, writer = await asyncio.open_connection("127.0.0.1", listening.sync[1])
        head = (
            f"PUT /v1/blobs/uploads/{UPLOADED_SHA}/chunks/0 HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\n"
            f"Authorization: Bearer {token}\r\nContent-Length: {length}\r\n\r\n"
        )
        refused, _ = await raw_request(reader, writer, head)
        writer.write(b"x" * length)
        after, body = await raw_request(reader, writer, "GET /v1/hub HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\n"
                                        f"Authorization: Bearer {SYNC_TOKEN}\r\n\r\n")
        writer.close()

    assert refused.split()[1] == status
    assert after.split()[1] == b"200"
    assert json.loads(body)["hub_id"] == core.identity.hub_id


async def test_a_push_of_another_epoch_is_answered_409_before_its_body_and_the_connection_goes_on(tmp_path):
    """D24 decision 4: the Hub judges the base epoch before it reads the body, so nothing of the batch is applied."""
    body = json.dumps(tag_batch()).encode()
    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device) as (core, client, listening, stop, served):
        reader, writer = await asyncio.open_connection("127.0.0.1", listening.sync[1])
        head = (
            f"POST /v1/mutations HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\nAuthorization: Bearer {SYNC_TOKEN}\r\n"
            f"CampusLife-Epoch: {uuid.uuid4()}\r\nContent-Type: application/json\r\nContent-Length: {len(body)}\r\n\r\n"
        )
        refused, answer = await raw_request(reader, writer, head)
        writer.write(body)
        after, _ = await raw_request(reader, writer, "GET /v1/hub HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\n"
                                     f"Authorization: Bearer {SYNC_TOKEN}\r\n\r\n")
        writer.close()
        async with sync_client(listening, core) as sync:
            stored = await tags(sync)

    assert refused.split()[1] == b"409"
    assert (json.loads(answer)["code"], json.loads(answer)["details"]) == ("epoch_changed", {"epoch": core.identity.epoch})
    assert after.split()[1] == b"200"
    assert stored == []


DOWNLOADED = bytes(range(256)) * 32768
DOWNLOADED_SHA = hashlib.sha256(DOWNLOADED).hexdigest()


async def test_a_download_cut_off_mid_body_resumes_by_range_over_another_connection_and_lets_go_of_the_file(tmp_path):
    async with serving(tmp_path, sync_app=sync_admitting_the_hub_device) as (core, client, listening, stop, served):
        source = tmp_path / "recording"
        source.write_bytes(DOWNLOADED)
        await core.blobs.put_file(source)
        reader, writer = await asyncio.open_connection("127.0.0.1", listening.sync[1])
        writer.write(
            f"GET /v1/blobs/{DOWNLOADED_SHA} HTTP/1.1\r\nHost: 127.0.0.1\r\nCampusLife-Contract: 1\r\nAuthorization: Bearer {SYNC_TOKEN}\r\n\r\n".encode()
        )
        await writer.drain()
        head = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 10)
        reached = await asyncio.wait_for(reader.readexactly(100_000), 10)
        writer.close()
        async with sync_client(listening, core) as sync:
            rest = await sync.get(f"/v1/blobs/{DOWNLOADED_SHA}", headers={"Range": f"bytes={len(reached)}-"})
        finished = (await purge.purge_blob(core.db, core.blobs, DOWNLOADED_SHA, hooks=purge.PurgeHooks())).finished
        for _ in range(50):
            if finished:
                break
            await asyncio.sleep(0.1)
            finished = all(finish.finished for finish in await purge.finish_unfinished(core.db, core.blobs, purge.PurgeHooks()))

    assert head.split(b"\r\n")[0] == b"HTTP/1.1 200 OK"
    assert rest.status_code == 206
    assert rest.headers["content-range"] == f"bytes {len(reached)}-{len(DOWNLOADED) - 1}/{len(DOWNLOADED)}"
    assert hashlib.sha256(reached + rest.content).hexdigest() == DOWNLOADED_SHA
    assert finished
    assert not core.blobs.path_of(DOWNLOADED_SHA).exists()


async def test_serve_with_the_default_registry_identifies_and_extracts_an_imported_text_file(tmp_path):
    source = tmp_path / "자료구조 1주차.md"
    source.write_text("# 트리\n\n트리는 계층 구조입니다.\n", encoding="utf-8")

    async with serving(tmp_path, registry=default_registry()) as (core, client, listening, stop, served):
        await import_files(core, [source])

        async def jobs_states():
            return await core.db.read(lambda snap: snap.execute("SELECT job_type, state FROM processing_jobs ORDER BY rowid").fetchall())

        async def extract_finished():
            return any(job_type == "extract.text" and state not in ("pending", "running", "retry_wait") for job_type, state in await jobs_states())

        await until(extract_finished, within_s=60)
        states = await jobs_states()
        (data,) = await core.db.read(lambda snap: snap.execute("SELECT data FROM artifacts WHERE artifact_type = 'extraction'").fetchone())

    assert states[:3] == [("capture.ingest", "succeeded"), ("identify", "succeeded"), ("extract.text", "succeeded")]
    assert [job_type for job_type, _ in states[3:]] == ["classify.inbox"], "an unfiled file once read is classified (#8 decision 11)"
    assert json.loads(data)["pipeline_version"].startswith("text-")
    assert list((tmp_path / "root" / "work").iterdir()) == []
