"""Serve a Hub for a client's sync e2e, run one command against it, then stop the Hub.

The Android app (#3 decision 4) and the iPad app (#16 decision 9) both run their e2e under it:

    uv run --project services/agent python services/agent/e2e/hub_session.py -- COMMAND...

The Hub gets a fresh data root, one open Suggestion and a pairing offer before it serves. COMMAND runs with
CAMPUSLIFE_E2E_URL, the Hub's sync listener on 127.0.0.1, and CAMPUSLIFE_E2E_OFFER, a file holding that offer
(device/pairing_offer); the offer pairs one Device within devices.OFFER_LIFETIME. The Suggestion proposes a note titled
SEEDED_TITLE from a recorded Artifact about the synthetic Capture SEEDED_CAPTURE, with one Locator on that Capture as
evidence, as a job's would (#64 decision 9), so a client's accept is judged by the Hub's own suggestion.accept. The
exit code is COMMAND's.
"""

from __future__ import annotations

import asyncio
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from datetime import UTC, datetime
from pathlib import Path

from campuslife_hub import artifacts, devices, jobs, store, suggestions
from campuslife_hub.core import Core, open_core
from campuslife_hub.jobs import JobSpec, Pipeline
from campuslife_hub.redaction import Redactor
from campuslife_hub.store import Entity, EntityRef

PUBLIC_URL = "https://e2e-hub.tail0a1b2c.ts.net"
"""The hub_url the offer names. No tailscale serve runs here, so COMMAND reaches the Hub at CAMPUSLIFE_E2E_URL."""
READY_SECONDS = 60
STOP_SECONDS = 30
HUB_ID_HEADER = "CampusLife-Hub-Id"
SEEDED_TITLE = "e2e 검토 메모"
SEEDED_CAPTURE = "9b2e4c1a-7d3f-4e8b-a6c5-1f0d2e3c4b5a"
"""The synthetic Capture the seeded job was about; the Suggestion's one Locator rests on it."""


async def _seed(core: Core) -> None:
    content = (await core.blobs.put_bytes(b"synthetic e2e suggestions")).sha256
    capture = {"id": SEEDED_CAPTURE, "device_id": core.hub_device, "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "manual"}}
    spoken = {"v": 1, "kind": "media_time", "capture": SEEDED_CAPTURE, "start_ms": 1930000, "end_ms": 1985000}

    def propose(tx) -> None:
        store.write(tx, EntityRef(Entity.CAPTURE, SEEDED_CAPTURE), capture)
        job = jobs.enqueue(tx, JobSpec("suggest", f"capture:{SEEDED_CAPTURE}", (content,)), Pipeline("e2e-seed-1"))
        artifact = artifacts.record(tx, job, "suggestions", content)
        suggestions.propose(tx, artifact["id"], "create_item", {"kind": "note", "title": SEEDED_TITLE, "fields": {}}, [spoken])

    await core.db.write(propose)


async def _offer(root: Path) -> dict:
    async with open_core(root, create=True, sync_roots=[]) as core:
        await _seed(core)
        offer = await devices.offer(core, now=datetime.now(UTC), public_url=PUBLIC_URL, redactor=Redactor())
    return offer.wire()


def _free_port() -> int:
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def _hub(root: Path, *arguments: str) -> list[str]:
    return [sys.executable, "-m", "campuslife_hub.cli", "--root", str(root), *arguments]


def _answers(url: str) -> bool:
    """Whether the Hub answers at url: any answer it stamps with its id, here a 400 for the missing contract header."""
    direct = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with direct.open(f"{url}/v1/hub", timeout=5) as answer:
            return answer.headers.get(HUB_ID_HEADER) is not None
    except urllib.error.HTTPError as refused:
        return refused.headers.get(HUB_ID_HEADER) is not None
    except OSError:
        return False


def _serve(root: Path, port: int, log: Path) -> subprocess.Popen:
    with log.open("wb") as output:
        served = subprocess.Popen(
            _hub(root, "serve", "--public-url", PUBLIC_URL, "--sync-port", str(port), "--admin-port", "0"),
            stdout=output, stderr=subprocess.STDOUT,
        )
    deadline = time.monotonic() + READY_SECONDS
    while not _answers(f"http://127.0.0.1:{port}"):
        if served.poll() is not None or time.monotonic() > deadline:
            _stop(root, served)
            raise SystemExit(f"the Hub did not serve on port {port}:\n{log.read_text(errors='replace')}")
        time.sleep(0.2)
    return served


def _stop(root: Path, served: subprocess.Popen) -> None:
    if served.poll() is None:
        subprocess.run(_hub(root, "stop"), timeout=STOP_SECONDS, check=False)
    try:
        served.wait(timeout=STOP_SECONDS)
    except subprocess.TimeoutExpired:
        served.kill()
        served.wait()


def main(argv: list[str]) -> int:
    if "--" not in argv or argv.index("--") == len(argv) - 1:
        print(__doc__, file=sys.stderr)
        return 2
    command = argv[argv.index("--") + 1:]
    with tempfile.TemporaryDirectory(prefix="campuslife-e2e-") as scratch:
        root, offer, log = Path(scratch) / "CampusLife", Path(scratch) / "offer.json", Path(scratch) / "serve.out"
        offer.write_text(json.dumps(asyncio.run(_offer(root))), encoding="utf-8")
        port = _free_port()
        served = _serve(root, port, log)
        try:
            env = os.environ | {"CAMPUSLIFE_E2E_URL": f"http://127.0.0.1:{port}", "CAMPUSLIFE_E2E_OFFER": str(offer)}
            code = subprocess.run(command, env=env, check=False).returncode
        finally:
            _stop(root, served)
        if code != 0:
            print(f"--- the Hub's output ---\n{log.read_text(errors='replace')}", file=sys.stderr)
        return code


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
