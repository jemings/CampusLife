"""Judgements the ipados workflow makes about its own runs.

Usage:
  python3 tools/ipados_ci.py xunit FILE...
      Count the test cases in swift test's xunit reports. Exit 1 unless at
      least one passed and none failed.
  python3 tools/ipados_ci.py xcresult BUNDLE
      The same for an Xcode result bundle, read through xcresulttool.
  python3 tools/ipados_ci.py simulator --name NAME --runtime RUNTIME [--timeout S] [--interval S]
      Wait until simctl lists the named simulator on the runtime as available
      and print its UDID. Exit 1 when it is not listed within the timeout.
  python3 tools/ipados_ci.py app-changed BASE HEAD
      Print true when a path that changed between the two commits of the
      repository in the working directory is one the macOS app job depends
      on, else false.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import time
import xml.etree.ElementTree as ElementTree
from collections.abc import Callable, Iterable, Mapping
from dataclasses import dataclass

APP_JOB_INPUTS = (
    "apps/ipados/",
    "packages/api-contracts/",
    ".github/workflows/ipados.yml",
    "tools/ipados_ci.py",
)


@dataclass(frozen=True)
class RunCounts:
    passed: int
    failed: int
    skipped: int

    def __str__(self) -> str:
        return f"{self.passed} passed, {self.failed} failed, {self.skipped} skipped"


class RunRejected(Exception):
    pass


class SimulatorNotFound(Exception):
    pass


def count_xunit(documents: Iterable[str]) -> RunCounts:
    passed = failed = skipped = 0
    for document in documents:
        for case in ElementTree.fromstring(document).iter("testcase"):
            if case.find("failure") is not None or case.find("error") is not None:
                failed += 1
            elif case.find("skipped") is not None:
                skipped += 1
            else:
                passed += 1
    return RunCounts(passed, failed, skipped)


def count_xcresult(summary: Mapping) -> RunCounts:
    failed = summary["failedTests"]
    if summary["result"] != "Passed":
        failed = max(failed, 1)
    return RunCounts(summary["passedTests"], failed, summary["skippedTests"])


def require_a_passing_run(counts: RunCounts) -> None:
    if counts.failed:
        raise RunRejected(f"{counts.failed} failed")
    if not counts.passed:
        raise RunRejected(f"no test passed ({counts})")


def find_simulator(
    name: str,
    runtime: str,
    list_devices: Callable[[float], str],
    *,
    timeout_s: float,
    interval_s: float,
    clock: Callable[[], float] = time.monotonic,
    sleep: Callable[[float], None] = time.sleep,
    log: Callable[[str], None] = print,
) -> str:
    """Return the UDID of the available simulator `name` on `runtime`.

    `list_devices(timeout_s)` returns the output of `simctl list devices available --json`.
    """
    started = clock()
    deadline = started + timeout_s
    attempt = 0
    while True:
        attempt += 1
        try:
            devices = json.loads(list_devices(max(deadline - clock(), 1)))["devices"]
            on_runtime = devices.get(runtime)
            listed = [(str(device.get("name")), device.get("udid")) for device in on_runtime or []]
        except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError, AttributeError) as error:
            seen = f"simctl failed: {_describe(error)}"
        else:
            matches = [udid for listed_name, udid in listed if listed_name == name and udid]
            if matches:
                log(f"attempt {attempt} at {clock() - started:.0f} s: {name} on {runtime} is {matches[0]}")
                return matches[0]
            if on_runtime is None:
                seen = f"{runtime} is not listed; runtimes: {sorted(devices)}"
            else:
                seen = f"devices on {runtime}: {sorted(listed_name for listed_name, _ in listed)}"
        log(f"attempt {attempt} at {clock() - started:.0f} s: no {name}; {seen}")
        remaining = deadline - clock()
        if remaining <= 0:
            raise SimulatorNotFound(f"no available {name} on {runtime} after {timeout_s:.0f} s; {seen}")
        sleep(min(interval_s, remaining))


def _describe(error: Exception) -> str:
    stderr = getattr(error, "stderr", None)
    if isinstance(stderr, bytes):
        stderr = stderr.decode(errors="replace")
    return f"{error!r}: {stderr.strip()}" if stderr and stderr.strip() else repr(error)


def app_changed(paths: Iterable[str]) -> bool:
    return any(path.startswith(APP_JOB_INPUTS) for path in paths)


def _changed_paths(base: str, head: str) -> list[str]:
    return subprocess.run(
        ["git", "-c", "core.quotepath=false", "diff", "--name-only", "--no-renames", "-z", base, head],
        check=True, capture_output=True, text=True,
    ).stdout.split("\0")


def _list_devices_with_simctl(timeout_s: float) -> str:
    return subprocess.run(
        ["xcrun", "simctl", "list", "devices", "available", "--json"],
        check=True, capture_output=True, text=True, timeout=timeout_s,
    ).stdout


def _read_xcresult_summary(bundle: str) -> Mapping:
    completed = subprocess.run(
        ["xcrun", "xcresulttool", "get", "test-results", "summary", "--path", bundle, "--format", "json"],
        capture_output=True, text=True,
    )
    if completed.returncode:
        raise RunRejected(f"xcresulttool could not read {bundle}: {completed.stderr.strip()}")
    return json.loads(completed.stdout)


def _read_xunit_reports(paths: list[str]) -> list[str]:
    if not paths:
        raise RunRejected("no xunit report given")
    try:
        return [open(path, encoding="utf-8").read() for path in paths]
    except OSError as error:
        raise RunRejected(f"cannot read the xunit report: {error}") from error


def _judge(label: str, counts: RunCounts) -> None:
    print(f"{label}: {counts}")
    require_a_passing_run(counts)


def _log(line: str) -> None:
    print(line, file=sys.stderr, flush=True)


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Judgements the ipados workflow makes about its own runs.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("xunit").add_argument("files", nargs="*")
    commands.add_parser("xcresult").add_argument("bundle")
    simulator = commands.add_parser("simulator")
    simulator.add_argument("--name", required=True)
    simulator.add_argument("--runtime", required=True)
    simulator.add_argument("--timeout", type=float, default=300)
    simulator.add_argument("--interval", type=float, default=10)
    app = commands.add_parser("app-changed")
    app.add_argument("base")
    app.add_argument("head")
    args = parser.parse_args(argv)

    try:
        if args.command == "xunit":
            _judge("xunit", count_xunit(_read_xunit_reports(args.files)))
        elif args.command == "xcresult":
            _judge(args.bundle, count_xcresult(_read_xcresult_summary(args.bundle)))
        elif args.command == "simulator":
            print(find_simulator(
                args.name, args.runtime, _list_devices_with_simctl,
                timeout_s=args.timeout, interval_s=args.interval, log=_log,
            ))
        else:
            print("true" if app_changed(_changed_paths(args.base, args.head)) else "false")
    except (RunRejected, SimulatorNotFound) as error:
        _log(f"{args.command}: {error}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
