import itertools
import json
import os
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import ipados_ci

from ipados_ci import (
    HarnessCounts,
    RunCounts,
    RunRejected,
    SimulatorNotFound,
    app_changed,
    count_xcresult,
    count_fixture_files,
    count_xunit,
    find_simulator,
    judge_harness_output,
    passed_in_bundle,
    require_a_passing_run,
)

SCRIPT = Path(__file__).with_name("ipados_ci.py")
IPADOS_WORKFLOW = Path(__file__).resolve().parent.parent / ".github" / "workflows" / "ipados.yml"

IPAD = "iPad Pro 13-inch (M5)"
RUNTIME = "com.apple.CoreSimulator.SimRuntime.iOS-26-5"


def xunit(*cases: str) -> str:
    return f'<testsuites><testsuite name="TestResults" tests="{len(cases)}">{"".join(cases)}</testsuite></testsuites>'


PASSED = '<testcase classname="Kit" name="passes()" time="0.001"/>'
FAILED = '<testcase classname="Kit" name="fails()"><failure message="expected"/></testcase>'
ERRORED = '<testcase classname="Kit" name="throws()"><error message="thrown"/></testcase>'
SKIPPED = '<testcase classname="Kit" name="skips()"><skipped/></testcase>'


def summary(passed=0, failed=0, skipped=0, result=None) -> dict:
    return {
        "result": result or ("Failed" if failed else "Passed"),
        "totalTestCount": passed + failed + skipped,
        "passedTests": passed,
        "failedTests": failed,
        "skippedTests": skipped,
        "expectedFailures": 0,
    }


def listing(devices_by_runtime: dict[str, list[str]]) -> str:
    return json.dumps({
        "devices": {
            runtime: [{"name": name, "udid": f"UDID-{name}", "isAvailable": True} for name in names]
            for runtime, names in devices_by_runtime.items()
        }
    })


class XunitCountTest(unittest.TestCase):
    def test_counts_every_testcase_by_outcome(self):
        counts = count_xunit([xunit(PASSED, FAILED, ERRORED, SKIPPED)])
        self.assertEqual(counts, RunCounts(passed=1, failed=2, skipped=1))

    def test_sums_the_xctest_and_swift_testing_files(self):
        counts = count_xunit([xunit(), xunit(PASSED, PASSED)])
        self.assertEqual(counts, RunCounts(passed=2, failed=0, skipped=0))


class XcresultCountTest(unittest.TestCase):
    def test_reads_the_summary_counts(self):
        self.assertEqual(count_xcresult(summary(passed=3, failed=1, skipped=2)), RunCounts(3, 1, 2))

    def test_a_failed_result_counts_as_a_failure_even_with_no_failed_test(self):
        counts = count_xcresult(summary(passed=1, result="Failed"))
        self.assertGreater(counts.failed, 0)


class RequireAPassingRunTest(unittest.TestCase):
    def test_one_passing_test_is_accepted(self):
        require_a_passing_run(RunCounts(passed=1, failed=0, skipped=0))

    def test_zero_tests_is_rejected(self):
        with self.assertRaisesRegex(RunRejected, "no test passed"):
            require_a_passing_run(RunCounts(passed=0, failed=0, skipped=0))

    def test_only_skipped_tests_is_rejected(self):
        with self.assertRaisesRegex(RunRejected, "no test passed"):
            require_a_passing_run(RunCounts(passed=0, failed=0, skipped=3))

    def test_a_failure_among_passes_is_rejected(self):
        with self.assertRaisesRegex(RunRejected, "1 failed"):
            require_a_passing_run(RunCounts(passed=5, failed=1, skipped=0))


class FakeClock:
    def __init__(self):
        self.now = 1000.0
        self.sleeps: list[float] = []
        self.timeouts: list[float] = []

    def monotonic(self) -> float:
        return self.now

    def sleep(self, seconds: float) -> None:
        self.sleeps.append(seconds)
        self.now += seconds


class FindSimulatorTest(unittest.TestCase):
    def find(self, answers, timeout_s=60, interval_s=10, listing_seconds=0):
        clock = FakeClock()
        answers = iter(answers)
        lines: list[str] = []

        def list_devices(timeout_s: float) -> str:
            clock.timeouts.append(timeout_s)
            clock.now += listing_seconds
            answer = next(answers)
            if isinstance(answer, Exception):
                raise answer
            return answer

        try:
            return find_simulator(
                IPAD, RUNTIME, list_devices, timeout_s=timeout_s, interval_s=interval_s,
                clock=clock.monotonic, sleep=clock.sleep, log=lines.append,
            ), lines, clock
        except SimulatorNotFound as error:
            return error, lines, clock

    def test_returns_the_udid_found_on_the_first_attempt(self):
        udid, lines, clock = self.find([listing({RUNTIME: ["iPad (A16)", IPAD]})])
        self.assertEqual(udid, f"UDID-{IPAD}")
        self.assertEqual(len(lines), 1)
        self.assertEqual(clock.sleeps, [])

    def test_retries_while_the_runtime_lists_no_devices(self):
        udid, lines, _ = self.find([listing({}), listing({RUNTIME: []}), listing({RUNTIME: [IPAD]})])
        self.assertEqual(udid, f"UDID-{IPAD}")
        self.assertEqual(len(lines), 3)

    def test_retries_when_simctl_fails_or_prints_broken_json(self):
        answers = [
            subprocess.CalledProcessError(1, ["xcrun", "simctl"]),
            subprocess.TimeoutExpired(["xcrun", "simctl"], 5),
            "{not json",
            json.dumps({"no devices key": {}}),
            listing({RUNTIME: [IPAD]}),
        ]
        udid, lines, _ = self.find(answers)
        self.assertEqual(udid, f"UDID-{IPAD}")
        self.assertEqual(len(lines), 5)

    def test_simctl_stderr_is_in_the_log(self):
        failure = subprocess.CalledProcessError(
            1, ["xcrun", "simctl"], stderr="CoreSimulatorService connection became invalid",
        )
        _, lines, _ = self.find([failure, listing({RUNTIME: [IPAD]})])
        self.assertIn("CoreSimulatorService connection became invalid", lines[0])

    def test_devices_listed_as_an_array_is_retried(self):
        udid, lines, _ = self.find([json.dumps({"devices": []}), listing({RUNTIME: [IPAD]})])
        self.assertEqual((udid, len(lines)), (f"UDID-{IPAD}", 2))

    def test_device_without_udid_is_retried(self):
        without_udid = json.dumps({"devices": {RUNTIME: [{"name": IPAD, "isAvailable": True}]}})
        udid, lines, _ = self.find([without_udid, listing({RUNTIME: [IPAD]})])
        self.assertEqual((udid, len(lines)), (f"UDID-{IPAD}", 2))

    def test_device_without_name_then_give_up_names_runtime(self):
        without_name = json.dumps({"devices": {RUNTIME: [{"udid": "U1"}, {"name": "iPad (A16)", "udid": "U2"}]}})
        error, _, _ = self.find(itertools.repeat(without_name))
        self.assertIsInstance(error, SimulatorNotFound)
        self.assertIn(RUNTIME, str(error))
        self.assertIn("iPad (A16)", str(error))

    def test_the_wait_is_bounded_by_elapsed_time_not_by_attempts(self):
        error, lines, clock = self.find(
            itertools.repeat(listing({RUNTIME: ["iPad (A16)"]})), timeout_s=60, interval_s=10, listing_seconds=25,
        )
        self.assertIsInstance(error, SimulatorNotFound)
        self.assertEqual(len(lines), 2)
        self.assertEqual(clock.sleeps, [10])

    def test_the_last_sleep_is_cut_to_the_time_left(self):
        _, _, clock = self.find(itertools.repeat(listing({RUNTIME: []})), timeout_s=15, interval_s=10)
        self.assertEqual(clock.sleeps, [10, 5])

    def test_simctl_gets_the_time_left_as_its_timeout(self):
        _, _, clock = self.find(itertools.repeat(listing({RUNTIME: []})), timeout_s=25, interval_s=10)
        self.assertEqual(clock.timeouts, [25, 15, 5, 1])

    def test_gives_up_naming_the_devices_on_the_runtime(self):
        error, _, _ = self.find(itertools.repeat(listing({RUNTIME: ["iPad (A16)", "iPhone 17"]})))
        self.assertIsInstance(error, SimulatorNotFound)
        self.assertIn("iPad (A16)", str(error))
        self.assertIn("iPhone 17", str(error))

    def test_gives_up_naming_the_runtimes_when_the_runtime_is_missing(self):
        other = "com.apple.CoreSimulator.SimRuntime.iOS-26-4"
        error, _, _ = self.find(itertools.repeat(listing({other: [IPAD]})))
        self.assertIsInstance(error, SimulatorNotFound)
        self.assertIn(other, str(error))

    def test_gives_up_with_the_last_error_when_simctl_never_answers(self):
        error, _, _ = self.find(itertools.repeat(subprocess.CalledProcessError(1, ["xcrun", "simctl"])))
        self.assertIsInstance(error, SimulatorNotFound)
        self.assertIn("simctl", str(error))


class AppChangedTest(unittest.TestCase):
    def test_paths_the_app_job_depends_on(self):
        for path in [
            "apps/ipados/project.yml",
            "packages/api-contracts/fixtures/valid/common/instant/utc_millis.json",
            "packages/api-contracts/ddl/client.sql",
            "packages/api-contracts/schemas/item/item.json",
            "packages/api-contracts/src/campuslife_contracts/__init__.py",
            ".github/workflows/ipados.yml",
            "tools/ipados_ci.py",
        ]:
            with self.subTest(path=path):
                self.assertTrue(app_changed([path]))

    def test_paths_the_app_job_does_not_depend_on(self):
        self.assertFalse(app_changed([
            "services/agent/src/campuslife_hub/app.py",
            "apps/android/app/build.gradle.kts",
            "apps/ipados-notes.md",
            "tools/repo_guard.py",
            "docs/DECISIONS.md",
            "packages/api-contracts/owner/owner.sql",
            "packages/api-contracts/owner/vectors/expire/three.json",
            "packages/api-contracts/tests/test_owner.py",
            "packages/api-contracts/HARNESS.md",
        ]))

    def test_every_folder_of_the_contracts_the_ipad_names_is_an_input(self):
        """A test of the app or the kit that reads another folder must add it to APP_JOB_INPUTS."""
        named = set()
        for file in (Path(__file__).resolve().parents[1] / "apps/ipados").rglob("*.swift"):
            named.update(re.findall(r"packages/api-contracts/(\w+)/", file.read_text(encoding="utf-8")))
        self.assertLessEqual({"fixtures", "ddl"}, named)
        # A comment names the Python test beside a value it shares; no Swift reads it.
        for folder in named - {"tests"}:
            with self.subTest(folder=folder):
                self.assertTrue(app_changed([f"packages/api-contracts/{folder}/any"]))

    def test_no_change_runs_nothing(self):
        self.assertFalse(app_changed([]))


def fixture_tree(root: Path) -> Path:
    """Two valid fixtures (one nested two levels), one forward, one invalid and two vectors."""
    for relative in (
        "valid/common/instant/a.json",
        "valid/item/fields/task/b.json",
        "forward/common/error/c.json",
        "invalid/common/instant/d.json",
        "policy/min/e.json",
        "text_hash/f.json",
    ):
        (root / relative).parent.mkdir(parents=True, exist_ok=True)
        (root / relative).write_text("{}")
    (root / "valid/common/instant/notes.txt").write_text("not a fixture")
    return root


SUMMARY = "2 outputs written, 1 forward fixtures read, 2 vectors run"


class HarnessSummaryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = fixture_tree(Path(tmp.name))
        self.expected = count_fixture_files(self.root)

    def test_counts_the_json_files_of_each_kind_and_every_vector_directory(self):
        self.assertEqual(self.expected, HarnessCounts(written=2, forward_read=1, vectors_run=2))

    def test_a_summary_that_matches_the_fixtures_is_accepted(self):
        self.assertEqual(judge_harness_output(f"{SUMMARY}\n", self.expected), self.expected)

    def test_a_problem_line_is_rejected_although_every_count_matches(self):
        output = f"time_rule/expand/x.json: gives [], the vector expects [...]\n{SUMMARY}\n"
        with self.assertRaisesRegex(RunRejected, "time_rule/expand/x.json"):
            judge_harness_output(output, self.expected)

    def test_each_count_short_of_the_fixtures_is_rejected(self):
        for summary in (
            "1 outputs written, 1 forward fixtures read, 2 vectors run",
            "2 outputs written, 0 forward fixtures read, 2 vectors run",
            "2 outputs written, 1 forward fixtures read, 1 vectors run",
        ):
            with self.subTest(summary), self.assertRaisesRegex(RunRejected, "fixtures hold"):
                judge_harness_output(summary, self.expected)

    def test_output_without_a_summary_last_is_rejected(self):
        for output in ("", "\n", f"{SUMMARY}\nvalid/x.json: late problem\n", "Building for debugging...\n"):
            with self.subTest(output), self.assertRaises(RunRejected):
                judge_harness_output(output, self.expected)

    def test_a_fixture_root_without_fixtures_is_rejected(self):
        empty = count_fixture_files(self.root / "missing")
        with self.assertRaisesRegex(RunRejected, "no fixture"):
            judge_harness_output("0 outputs written, 0 forward fixtures read, 0 vectors run", empty)


class GitScenario:
    def __init__(self, path: Path):
        self.path = path
        path.mkdir()
        self.git("init", "-q")

    def git(self, *args: str) -> str:
        return subprocess.run(
            ["git", "-c", "user.name=t", "-c", "user.email=t@example.invalid", "-c", "commit.gpgsign=false", *args],
            cwd=self.path, check=True, capture_output=True, text=True,
        ).stdout

    def commit(self, files: dict[str, str], moves: dict[str, str] | None = None) -> str:
        for source, target in (moves or {}).items():
            (self.path / target).parent.mkdir(parents=True, exist_ok=True)
            self.git("mv", source, target)
        for name, content in files.items():
            (self.path / name).parent.mkdir(parents=True, exist_ok=True)
            (self.path / name).write_text(content)
        self.git("add", "-A")
        self.git("commit", "-q", "--allow-empty", "-m", "change")
        return self.git("rev-parse", "HEAD").strip()


class CommandLineTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.dir = Path(tmp.name)
        self.bin = self.dir / "bin"
        self.bin.mkdir()

    def fake_xcrun(self, expected_args: str, body: str) -> None:
        xcrun = self.bin / "xcrun"
        xcrun.write_text(
            "#!/bin/sh\n"
            f'[ "$*" = "{expected_args}" ] || {{ echo "unexpected arguments: xcrun $*" >&2; exit 2; }}\n'
            f"{body}\n"
        )
        xcrun.chmod(0o755)

    def fake_xcresulttool(self, bundle: Path, body: str) -> None:
        self.fake_xcrun(f"xcresulttool get test-results summary --path {bundle} --format json", body)

    def fake_simctl(self, body: str) -> None:
        self.fake_xcrun("simctl list devices available --json", body)

    def run_script(self, *args: str, cwd: Path | None = None) -> subprocess.CompletedProcess:
        env = {**os.environ, "PATH": f"{self.bin}{os.pathsep}{os.environ['PATH']}"}
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args], capture_output=True, text=True, env=env, cwd=cwd,
        )

    def test_xunit_accepts_a_passing_run(self):
        report = self.dir / "xunit-swift-testing.xml"
        report.write_text(xunit(PASSED))
        result = self.run_script("xunit", str(report))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("1 passed, 0 failed, 0 skipped", result.stdout)

    def test_xunit_sums_every_report_given(self):
        xctest = self.dir / "xunit.xml"
        xctest.write_text(xunit())
        swift_testing = self.dir / "xunit-swift-testing.xml"
        swift_testing.write_text(xunit(PASSED))
        for order in ((xctest, swift_testing), (swift_testing, xctest)):
            with self.subTest(first=order[0].name):
                result = self.run_script("xunit", *map(str, order))
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertIn("1 passed", result.stdout)

    def test_xunit_rejects_a_missing_file(self):
        result = self.run_script("xunit", str(self.dir / "xunit*.xml"))
        self.assertEqual(result.returncode, 1)
        self.assertIn("xunit*.xml", result.stderr)

    def test_xunit_rejects_zero_tests(self):
        report = self.dir / "xunit.xml"
        report.write_text(xunit())
        self.assertEqual(self.run_script("xunit", str(report)).returncode, 1)

    def test_xcresult_reads_the_summary_through_xcresulttool(self):
        bundle = self.dir / "CampusLife.xcresult"
        self.fake_xcresulttool(bundle, f"echo '{json.dumps(summary(passed=2))}'")
        result = self.run_script("xcresult", str(bundle))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("2 passed, 0 failed, 0 skipped", result.stdout)

    def test_xcresult_rejects_a_bundle_xcresulttool_cannot_read(self):
        bundle = self.dir / "missing.xcresult"
        self.fake_xcresulttool(bundle, "echo 'no such bundle' >&2; exit 1")
        result = self.run_script("xcresult", str(bundle))
        self.assertEqual(result.returncode, 1)
        self.assertIn("no such bundle", result.stderr)

    def test_simulator_prints_only_the_udid_on_stdout(self):
        self.fake_simctl(f"echo '{listing({RUNTIME: [IPAD]})}'")
        result = self.run_script("simulator", "--name", IPAD, "--runtime", RUNTIME, "--timeout", "5")
        self.assertEqual((result.returncode, result.stdout), (0, f"UDID-{IPAD}\n"), result.stderr)

    def test_simulator_fails_when_the_device_never_appears(self):
        self.fake_simctl("exit 1")
        result = self.run_script(
            "simulator", "--name", IPAD, "--runtime", RUNTIME, "--timeout", "0", "--interval", "0",
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn(IPAD, result.stderr)

    def test_app_changed_compares_two_commits(self):
        repo = GitScenario(self.dir / "repo")
        base = repo.commit({"apps/ipados/a.swift": "a", "docs/d.md": "d"})
        docs_only = repo.commit({"docs/d.md": "d2"})
        app_too = repo.commit({"apps/ipados/a.swift": "a2"})
        self.assertEqual(
            [self.run_script("app-changed", base, head, cwd=repo.path).stdout for head in (docs_only, app_too)],
            ["false\n", "true\n"],
        )

    def test_app_changed_sees_a_file_moved_out_of_the_app(self):
        repo = GitScenario(self.dir / "repo")
        base = repo.commit({"apps/ipados/Notes.swift": "struct Notes {}\n" * 20})
        head = repo.commit({}, moves={"apps/ipados/Notes.swift": "docs/Notes.swift"})
        self.assertEqual(self.run_script("app-changed", base, head, cwd=repo.path).stdout, "true\n")

    def test_app_changed_sees_a_non_ascii_path_in_the_app(self):
        repo = GitScenario(self.dir / "repo")
        base = repo.commit({"docs/d.md": "d"})
        head = repo.commit({"apps/ipados/강의.swift": "a"})
        self.assertEqual(self.run_script("app-changed", base, head, cwd=repo.path).stdout, "true\n")

if __name__ == "__main__":
    unittest.main()

    def test_harness_summary_accepts_a_summary_of_every_fixture(self):
        root = fixture_tree(self.dir / "fixtures")
        stdout = self.dir / "harness.txt"
        stdout.write_text(f"{SUMMARY}\n")
        result = self.run_script("harness-summary", str(root), str(stdout))
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("2 outputs written, 1 forward fixtures read, 2 vectors run", result.stdout)

    def test_harness_summary_rejects_a_problem_the_harness_printed(self):
        root = fixture_tree(self.dir / "fixtures")
        stdout = self.dir / "harness.txt"
        stdout.write_text(f"forward/common/error/c.json: dataCorrupted\n{SUMMARY}\n")
        result = self.run_script("harness-summary", str(root), str(stdout))
        self.assertEqual(result.returncode, 1)
        self.assertIn("forward/common/error/c.json", result.stderr)

    def test_harness_summary_rejects_a_missing_stdout_file(self):
        root = fixture_tree(self.dir / "fixtures")
        result = self.run_script("harness-summary", str(root), str(self.dir / "harness.txt"))
        self.assertEqual(result.returncode, 1)
        self.assertIn("harness.txt", result.stderr)


class SimulatorSigningTest(unittest.TestCase):
    """The simulator build is signed ad-hoc, which needs no Apple signing material, and CI holds none (#16 PR5)."""

    def setUp(self):
        self.text = IPADOS_WORKFLOW.read_text(encoding="utf-8")

    def test_the_simulator_build_is_signed_ad_hoc_with_no_team(self):
        builds = re.findall(r"xcodebuild build-for-testing\b.*?(?=\n\s*- |\Z)", self.text, re.S)
        self.assertEqual(len(builds), 1)
        settings = dict(re.findall(r"\b([A-Z_]+)=(\S*)", builds[0]))
        self.assertEqual(settings.get("CODE_SIGNING_ALLOWED"), "YES")
        self.assertEqual(settings.get("CODE_SIGN_IDENTITY"), "-")
        self.assertEqual(settings.get("DEVELOPMENT_TEAM"), "")

    def test_the_workflow_holds_no_signing_material(self):
        for pattern in (
            r"secrets\.",
            r"PROVISIONING_PROFILE",
            r"CODE_SIGN_IDENTITY=(?!-(\s|$))",
            r"DEVELOPMENT_TEAM=\S",
            r"Apple (Development|Distribution)",
            r"iPhone (Developer|Distribution)",
            r"\.(p12|mobileprovision|cer)\b",
        ):
            with self.subTest(pattern=pattern):
                self.assertIsNone(re.search(pattern, self.text, re.M))


XCRESULT_TESTS = Path(__file__).with_name("fixtures") / "xcresult_tests.json"


def xcresult_tests() -> dict:
    """xcresulttool's test-results tests tree of a run of the iPad app job, cut down to a suite per bundle."""
    return json.loads(XCRESULT_TESTS.read_text(encoding="utf-8"))


def bundle_node(tree: dict, name: str) -> dict:
    plan = tree["testNodes"][0]
    return next(node for node in plan["children"] if node["name"] == name)


def set_results(node: dict, result: str) -> None:
    if node.get("nodeType") == "Test Case":
        node["result"] = result
    for child in node.get("children", []):
        set_results(child, result)


class RequireBundleTest(unittest.TestCase):
    def test_counts_the_passed_test_cases_of_the_named_bundle(self):
        self.assertEqual(passed_in_bundle(xcresult_tests(), "CampusLifeUITests"), 3)

    def test_counts_each_bundle_apart(self):
        tree = xcresult_tests()
        self.assertEqual(passed_in_bundle(tree, "CampusLifeTests"), 5)

    def test_a_bundle_whose_tests_all_failed_is_rejected(self):
        tree = xcresult_tests()
        set_results(bundle_node(tree, "CampusLifeUITests"), "Failed")
        with self.assertRaisesRegex(RunRejected, "CampusLifeUITests"):
            passed_in_bundle(tree, "CampusLifeUITests")

    def test_a_bundle_whose_tests_were_skipped_is_rejected(self):
        tree = xcresult_tests()
        set_results(bundle_node(tree, "CampusLifeUITests"), "Skipped")
        with self.assertRaises(RunRejected):
            passed_in_bundle(tree, "CampusLifeUITests")

    def test_a_bundle_that_did_not_run_is_rejected(self):
        tree = xcresult_tests()
        plan = tree["testNodes"][0]
        plan["children"] = [node for node in plan["children"] if node["name"] != "CampusLifeUITests"]
        with self.assertRaisesRegex(RunRejected, "CampusLifeUITests"):
            passed_in_bundle(tree, "CampusLifeUITests")

    def test_passes_of_another_bundle_do_not_count(self):
        tree = xcresult_tests()
        bundle_node(tree, "CampusLifeUITests")["children"] = []
        with self.assertRaises(RunRejected):
            passed_in_bundle(tree, "CampusLifeUITests")

    def test_the_command_judges_each_bundle_named(self):
        tree = xcresult_tests()
        with mock.patch.object(ipados_ci, "_read_xcresult_summary", return_value=summary(passed=4)), \
                mock.patch.object(ipados_ci, "_read_xcresult_tests", return_value=tree):
            self.assertEqual(ipados_ci.main(["xcresult", "run.xcresult", "--require-bundle", "CampusLifeUITests"]), 0)
            self.assertEqual(ipados_ci.main(["xcresult", "run.xcresult", "--require-bundle", "Missing"]), 1)
        set_results(bundle_node(tree, "CampusLifeUITests"), "Failed")
        with mock.patch.object(ipados_ci, "_read_xcresult_summary", return_value=summary(passed=4)), \
                mock.patch.object(ipados_ci, "_read_xcresult_tests", return_value=tree):
            self.assertEqual(ipados_ci.main(["xcresult", "run.xcresult", "--require-bundle", "CampusLifeUITests"]), 1)

    def test_a_run_whose_hosted_bundle_never_started_is_rejected(self):
        tree = xcresult_tests()
        plan = tree["testNodes"][0]
        plan["children"] = [node for node in plan["children"] if node["name"] != "CampusLifeTests"]
        with mock.patch.object(ipados_ci, "_read_xcresult_summary", return_value=summary(passed=4)), \
                mock.patch.object(ipados_ci, "_read_xcresult_tests", return_value=tree):
            self.assertEqual(ipados_ci.main(["xcresult", "run.xcresult", "--require-bundle", "CampusLifeUITests"]), 0)
            self.assertEqual(ipados_ci.main([
                "xcresult", "run.xcresult", "--require-bundle", "CampusLifeUITests", "--require-bundle", "CampusLifeTests",
            ]), 1)

    def test_a_run_whose_ui_bundle_never_started_is_rejected(self):
        tree = xcresult_tests()
        plan = tree["testNodes"][0]
        plan["children"] = [node for node in plan["children"] if node["name"] != "CampusLifeUITests"]
        with mock.patch.object(ipados_ci, "_read_xcresult_summary", return_value=summary(passed=4)), \
                mock.patch.object(ipados_ci, "_read_xcresult_tests", return_value=tree):
            self.assertEqual(ipados_ci.main([
                "xcresult", "run.xcresult", "--require-bundle", "CampusLifeUITests", "--require-bundle", "CampusLifeTests",
            ]), 1)


UI_TESTS = Path(__file__).resolve().parent.parent / "apps" / "ipados" / "CampusLifeUITests"


def simulator_job() -> str:
    text = IPADOS_WORKFLOW.read_text(encoding="utf-8")
    return re.search(r"^  app:\n.*?(?=^  \S|\Z)", text, re.S | re.M).group(0)


def halves() -> list[dict[str, str]]:
    """The entries of the simulator job's matrix."""
    include = re.search(r"^        include:\n((?:^          .*\n)+)", simulator_job(), re.M)
    entries = re.split(r"^          - ", include.group(1), flags=re.M)[1:] if include else []
    return [dict(re.findall(r"^\s*(\w+): (.+)$", entry, re.M)) for entry in entries]


# What may stand before "class", "extension" or "func" on its line.
SWIFT_MODIFIERS = r"(?:(?:@\w+(?:\([^()]*\))?|public|internal|private|fileprivate|open|final|nonisolated)\s+)*"


def ui_test_classes(root: Path = UI_TESTS) -> dict[str, int]:
    """The test methods of each class of the UI test bundle."""
    classes: dict[str, int] = {}
    for source in sorted(root.rglob("*.swift")):
        name = None
        for number, line in enumerate(source.read_text(encoding="utf-8").splitlines(), 1):
            declared = re.match(SWIFT_MODIFIERS + r"(?:class|extension)\s+(\w+)", line)
            if declared:
                name = declared.group(1)
                classes.setdefault(name, 0)
            elif re.match(r"\s*" + SWIFT_MODIFIERS + r"func test\w*\(\)", line):
                if name is None:
                    raise AssertionError(f"{source.name}:{number}: a test in a class this reading cannot name")
                classes[name] += 1
            elif line.startswith("}") or (line[:1].strip() and "{" in line):
                # Whatever else opens or closes at the margin ends the class before it.
                name = None
    return classes


class SimulatorHalvesTest(unittest.TestCase):
    """The simulator job runs in two halves (#178): the UI test classes one names, everything else in the other."""

    def setUp(self):
        self.job = simulator_job()
        self.halves = halves()
        self.assertEqual(len(self.halves), 2, "the simulator job is not split in two")
        by_flag = {flag: half for half in self.halves for flag, _ in self.named(half)}
        self.assertEqual(sorted(by_flag), ["-only-testing", "-skip-testing"])
        self.assertEqual([len({flag for flag, _ in self.named(half)}) for half in self.halves], [1, 1])
        self.only, self.rest = by_flag["-only-testing"], by_flag["-skip-testing"]

    @staticmethod
    def named(half: dict[str, str]) -> list[tuple[str, str]]:
        """The flag and the bundle/class of each argument of the half."""
        return [tuple(argument.split(":")) for argument in half["tests"].split()]

    def test_one_half_skips_exactly_what_the_other_runs(self):
        only, rest = ([name for _, name in self.named(half)] for half in (self.only, self.rest))
        self.assertEqual(sorted(only), sorted(rest))
        self.assertEqual(len(set(only)), len(only))

    def test_each_half_has_ui_tests_of_its_own(self):
        classes, left = ui_test_classes(), sum(ui_test_classes().values())
        for _, named in self.named(self.only):
            bundle, name = named.split("/")
            self.assertEqual(bundle, "CampusLifeUITests")
            self.assertGreater(classes.get(name, 0), 0, f"{name} holds no test")
            left -= classes[name]
        self.assertGreater(left, 0, "no UI test is left for the other half")

    def test_a_half_that_gets_no_runner_does_not_cancel_the_other(self):
        self.assertRegex(self.job, r"(?m)^      fail-fast: false$")

    def test_each_half_is_judged_on_the_bundles_it_runs(self):
        of_the_class = xcresult_tests()
        plan = of_the_class["testNodes"][0]
        plan["children"] = [node for node in plan["children"] if node["name"] == "CampusLifeUITests"]
        nothing = {"testNodes": []}

        def judged(half: dict[str, str], tree: dict) -> int:
            with mock.patch.object(ipados_ci, "_read_xcresult_summary", return_value=summary(passed=4)), \
                    mock.patch.object(ipados_ci, "_read_xcresult_tests", return_value=tree):
                return ipados_ci.main(["xcresult", "run.xcresult", *half["bundles"].split()])

        self.assertEqual([judged(self.only, of_the_class), judged(self.only, nothing)], [0, 1])
        self.assertEqual([judged(self.rest, xcresult_tests()), judged(self.rest, of_the_class)], [0, 1])

    def test_the_macos_harness_runs_in_the_half_with_the_app_tests(self):
        self.assertEqual((self.only["harness"], self.rest["harness"]), ("false", "true"))
        steps = re.split(r"^      - ", self.job, flags=re.M)
        harness = [step for step in steps if re.search(r"contract-harness|setup-uv", step)]
        self.assertEqual(len(harness), 5)
        for step in harness:
            self.assertIn("if: ${{ !cancelled() && matrix.harness }}", step)

    def test_each_half_is_limited_to_the_55_minutes_it_must_stay_under(self):
        limit = re.search(r"(?m)^    timeout-minutes: (\d+)$", self.job)
        self.assertLessEqual(int(limit.group(1)), 55)


class SimulatorStepsTest(unittest.TestCase):
    """The two steps that decide what a half runs and whether that was counted, line by line: nothing beside the half's
    own entry filters the tests, and nothing skips a step or lets it pass."""

    def step(self, name: str) -> list[str]:
        steps = [
            [line.strip() for line in step.splitlines() if line.strip() and not line.strip().startswith("#")]
            for step in re.split(r"^      - ", simulator_job(), flags=re.M)
        ]
        found = [step for step in steps if f"name: {name}" in step]
        self.assertEqual(len(found), 1, f"not one step named {name}")
        return found[0]

    def test_the_test_step_has_no_filter_but_the_half_s(self):
        self.assertEqual(self.step("Test on the iPad simulator"), [
            "name: Test on the iPad simulator",
            "run: >-",
            "xcodebuild test-without-building",
            "-project CampusLife.xcodeproj -scheme CampusLife",
            '-destination "$DESTINATION"',
            '-derivedDataPath "$RUNNER_TEMP/DerivedData"',
            '-resultBundlePath "$RUNNER_TEMP/CampusLife.xcresult"',
            "${{ matrix.tests }}",
        ])

    def test_each_half_always_counts_what_it_ran(self):
        self.assertEqual(self.step("Count the tests that ran"), [
            "name: Count the tests that ran",
            'run: python3 ../../tools/ipados_ci.py xcresult "$RUNNER_TEMP/CampusLife.xcresult" ${{ matrix.bundles }}',
        ])
        self.assertNotIn("continue-on-error", simulator_job())


class UiTestClassesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

    def write(self, name: str, *lines: str) -> None:
        (self.root / name).parent.mkdir(parents=True, exist_ok=True)
        (self.root / name).write_text("\n".join(lines) + "\n", encoding="utf-8")

    def test_reads_attributes_access_words_extensions_and_subfolders(self):
        self.write("A.swift", "final class A: UITestCase {", "}", "@MainActor final class B: UITestCase {",
                   "    @MainActor public func testOne() {", "    }", "}")
        self.write("More/C.swift", "extension A {", "    func testTwo() {", "    }", "}",
                   "@available(iOS 18, *) private class C: UITestCase {", "    func testThree() throws {", "    }", "}")
        self.assertEqual(ui_test_classes(self.root), {"A": 1, "B": 1, "C": 1})

    def test_a_test_in_a_class_it_cannot_name_fails_and_is_not_counted_for_the_one_before(self):
        self.write("A.swift", "final class A: UITestCase {", "}", "@Odd(f(1)) final class B: UITestCase {",
                   "    func testOne() {", "    }", "}")
        with self.assertRaisesRegex(AssertionError, "A.swift:4: a test in a class this reading cannot name"):
            ui_test_classes(self.root)
