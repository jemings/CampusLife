"""Judgements the ipados workflow makes about its own runs.

Usage:
  python3 tools/ipados_ci.py xunit FILE...
      Count the test cases in swift test's xunit reports. Exit 1 unless at
      least one passed and none failed.
  python3 tools/ipados_ci.py xcresult BUNDLE [--require-bundle NAME]...
      The same for an Xcode result bundle, read through xcresulttool. Each
      --require-bundle names a test bundle of the run (a UI test bundle, say)
      that must hold at least one passed test case of its own.
  python3 tools/ipados_ci.py simulator --name NAME --runtime RUNTIME [--timeout S] [--interval S]
      Wait until simctl lists the named simulator on the runtime as available
      and print its UDID. Exit 1 when it is not listed within the timeout.
  python3 tools/ipados_ci.py harness-summary FIXTURES STDOUT
      Read what the contract harness printed and check its summary line
      against the fixture files under FIXTURES. Exit 1 when it printed a
      problem, when a count differs or is zero, or when it ends without its
      summary.
  python3 tools/ipados_ci.py app-changed BASE HEAD
      Print true when a path that changed between the two commits of the
      repository in the working directory is one the macOS app job depends
      on, else false.
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ElementTree
from collections.abc import Callable, Iterable, Mapping
from dataclasses import astuple, dataclass
from pathlib import Path

# Of the contracts, only what the app and its kit read: the owner's tables and vectors are the phone's (D50).
APP_JOB_INPUTS = (
    "apps/ipados/",
    "packages/api-contracts/ddl/",
    "packages/api-contracts/fixtures/",
    "packages/api-contracts/schemas/",
    "packages/api-contracts/src/",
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


SCHEMA_FIXTURE_KINDS = ("valid", "forward", "invalid")
HARNESS_SUMMARY = re.compile(r"(\d+) outputs written, (\d+) forward fixtures read, (\d+) vectors run")


@dataclass(frozen=True)
class HarnessCounts:
    written: int
    forward_read: int
    vectors_run: int

    def __str__(self) -> str:
        return f"{self.written} outputs written, {self.forward_read} forward fixtures read, {self.vectors_run} vectors run"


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


TEST_BUNDLE_NODES = ("Unit test bundle", "UI test bundle")


def passed_in_bundle(tests: Mapping, bundle: str) -> int:
    """The test cases that passed in the bundle named bundle, read from xcresulttool's test-results tests tree."""
    def bundles(nodes: Iterable[Mapping]) -> Iterable[Mapping]:
        for node in nodes:
            if node.get("nodeType") in TEST_BUNDLE_NODES:
                if node.get("name") == bundle:
                    yield node
            else:
                yield from bundles(node.get("children", []))

    def passed(node: Mapping) -> int:
        if node.get("nodeType") == "Test Case":
            return 1 if node.get("result") == "Passed" else 0
        return sum(passed(child) for child in node.get("children", []))

    found = list(bundles(tests.get("testNodes", [])))
    if not found:
        raise RunRejected(f"no test bundle {bundle} ran")
    count = sum(passed(node) for node in found)
    if not count:
        raise RunRejected(f"no test of {bundle} passed")
    return count


def require_a_passing_run(counts: RunCounts) -> None:
    if counts.failed:
        raise RunRejected(f"{counts.failed} failed")
    if not counts.passed:
        raise RunRejected(f"no test passed ({counts})")


def count_fixture_files(root: Path) -> HarnessCounts:
    """What the harness must report: every valid and forward fixture, and every file of the vector directories."""

    def json_files(directory: Path) -> int:
        return sum(1 for path in directory.rglob("*.json") if path.is_file())

    vector_directories = [path for path in root.iterdir() if path.is_dir() and path.name not in SCHEMA_FIXTURE_KINDS] \
        if root.is_dir() else []
    return HarnessCounts(
        written=json_files(root / "valid"),
        forward_read=json_files(root / "forward"),
        vectors_run=sum(json_files(directory) for directory in vector_directories),
    )


def judge_harness_output(output: str, expected: HarnessCounts) -> HarnessCounts:
    """The harness prints one line per problem, then its summary; a clean run is the summary alone."""
    lines = [line for line in output.splitlines() if line.strip()]
    if not lines:
        raise RunRejected("the harness printed nothing")
    *problems, last = lines
    summary = HARNESS_SUMMARY.fullmatch(last.strip())
    if summary is None:
        raise RunRejected(f"the harness did not end with its summary: {last!r}")
    if problems:
        raise RunRejected(f"the harness printed {len(problems)} problem(s): " + "; ".join(problems))
    if 0 in astuple(expected):
        raise RunRejected(f"no fixture of some kind under the fixture root ({expected})")
    counts = HarnessCounts(*(int(group) for group in summary.groups()))
    if counts != expected:
        raise RunRejected(f"the harness reported {counts}; the fixtures hold {expected}")
    return counts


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
    return _read_xcresult(bundle, "summary")


def _read_xcresult_tests(bundle: str) -> Mapping:
    return _read_xcresult(bundle, "tests")


def _read_xcresult(bundle: str, what: str) -> Mapping:
    completed = subprocess.run(
        ["xcrun", "xcresulttool", "get", "test-results", what, "--path", bundle, "--format", "json"],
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


def _read_harness_stdout(path: str) -> str:
    try:
        return Path(path).read_text(encoding="utf-8")
    except OSError as error:
        raise RunRejected(f"cannot read the harness output: {error}") from error


def _judge(label: str, counts: RunCounts) -> None:
    print(f"{label}: {counts}")
    require_a_passing_run(counts)


def _log(line: str) -> None:
    print(line, file=sys.stderr, flush=True)


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Judgements the ipados workflow makes about its own runs.")
    commands = parser.add_subparsers(dest="command", required=True)
    commands.add_parser("xunit").add_argument("files", nargs="*")
    xcresult = commands.add_parser("xcresult")
    xcresult.add_argument("bundle")
    xcresult.add_argument("--require-bundle", action="append", default=[], metavar="NAME")
    simulator = commands.add_parser("simulator")
    simulator.add_argument("--name", required=True)
    simulator.add_argument("--runtime", required=True)
    simulator.add_argument("--timeout", type=float, default=300)
    simulator.add_argument("--interval", type=float, default=10)
    harness = commands.add_parser("harness-summary")
    harness.add_argument("fixtures")
    harness.add_argument("stdout")
    app = commands.add_parser("app-changed")
    app.add_argument("base")
    app.add_argument("head")
    args = parser.parse_args(argv)

    try:
        if args.command == "xunit":
            _judge("xunit", count_xunit(_read_xunit_reports(args.files)))
        elif args.command == "xcresult":
            _judge(args.bundle, count_xcresult(_read_xcresult_summary(args.bundle)))
            if args.require_bundle:
                tests = _read_xcresult_tests(args.bundle)
                for name in args.require_bundle:
                    print(f"{name}: {passed_in_bundle(tests, name)} passed")
        elif args.command == "simulator":
            print(find_simulator(
                args.name, args.runtime, _list_devices_with_simctl,
                timeout_s=args.timeout, interval_s=args.interval, log=_log,
            ))
        elif args.command == "harness-summary":
            print(judge_harness_output(_read_harness_stdout(args.stdout), count_fixture_files(Path(args.fixtures))))
        else:
            print("true" if app_changed(_changed_paths(args.base, args.head)) else "false")
    except (RunRejected, SimulatorNotFound) as error:
        _log(f"{args.command}: {error}")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
