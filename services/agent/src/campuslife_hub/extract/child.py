"""The extractor child (S3): `python -I -m campuslife_hub.extract.child`, one request on stdin, one result on stdout.

It reads the input file and nothing else of the Hub: no database, no network, no provider (tests/test_extract_boundary.py
holds what it may import). Before it loads a reader, main blocks the modules of BLOCKED, so that importing one fails
in any reader or library the reader loads (decision 8). A MemoryError exits with EXIT_MEMORY; any other exception
propagates and exits 1 with no result, which the Hub takes for a crash.
"""

from __future__ import annotations

import importlib
import json
import sys
from pathlib import Path

from . import sniff
from .extracted import Extracted
from .limits import Limits
from .protocol import ENTRY_PREFIX, EXIT_MEMORY, Op, Refused, Status


BLOCKED = ("sqlite3", "_sqlite3", "socket", "_socket", "ssl", "_ssl", "http.client", "urllib.request", "campuslife_contracts")
"""No database, network or contract validator in the child, the C extensions under sqlite3, socket and ssl included,
so the standard modules that import those (importlib.metadata, email.utils, xml.sax.saxutils, asyncio,
logging.handlers) cannot load here either. A library may still reach for one: on Windows, where os has no uname,
platform.uname() imports socket for the node name, and falls back to a default when it cannot."""


def _no_core_dump() -> None:
    """PR_SET_DUMPABLE 0 on Linux. Where core_pattern is a pipe collector (WSL), a child that dies by a core signal
    stalls writing its core into the pipe; RLIMIT_CORE does not help, and exec resets the flag, so the child sets it
    itself, before it reads anything. It also keeps the memory of the user's file out of a core."""
    if sys.platform == "linux":
        import ctypes

        ctypes.CDLL(None).prctl(4, 0, 0, 0, 0)


def _block_modules() -> None:
    """A None entry in sys.modules makes importing that name raise ImportError."""
    loaded = [name for name in BLOCKED if sys.modules.get(name) is not None]
    if loaded:
        raise RuntimeError(f"the child loaded {', '.join(loaded)} before it could block them")
    for name in BLOCKED:
        sys.modules[name] = None


def _entry(name: str):
    module, _, function = name.partition(":")
    if not module.startswith(ENTRY_PREFIX):
        raise ValueError(f"an entry point lives in {ENTRY_PREFIX}, not {name!r}")
    return getattr(importlib.import_module(module), function)


def respond(request: dict) -> dict:
    limits = Limits.from_json(request["limits"])
    path = Path(request["path"])
    try:
        op = Op(request["op"])
        if op is Op.IDENTIFY:
            return {"status": Status.OK, "media_type": sniff.identify(path, limits)}
        if op is Op.RENDER:
            _entry(request["entry"])(path, request["params"], limits, Path(request["out"]), tuple(request["tool"]))
            return {"status": Status.OK}
        if op is Op.PAGES:
            return _entry(request["entry"])(path, request["params"], limits, Path(request["out"]))
        extracted: Extracted = _entry(request["entry"])(path, request["params"], limits)
    except Refused as refused:
        return {"status": refused.status, "reason": refused.reason}
    status = Status.PARTIAL if extracted.partial else Status.OK
    return {"status": status, "blocks": extracted.blocks, "warnings": [{"code": code} for code in extracted.warnings]}


def main() -> int:
    _no_core_dump()
    _block_modules()
    request = json.loads(sys.stdin.buffer.read())
    try:
        output = json.dumps(respond(request), ensure_ascii=False).encode("utf-8")
    except MemoryError:
        return EXIT_MEMORY
    sys.stdout.buffer.write(output)
    sys.stdout.buffer.flush()
    return 0


if __name__ == "__main__":
    sys.exit(main())
