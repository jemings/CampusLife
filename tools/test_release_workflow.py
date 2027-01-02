"""What release.yml and the workflows it calls may do. How they run shows only on GitHub; these are the lines nobody may lose."""

import os
import re
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

WORKFLOWS = Path(__file__).resolve().parent.parent / ".github" / "workflows"
RELEASE, HUB, ANDROID = ((WORKFLOWS / f"{name}.yml").read_text(encoding="utf-8") for name in ("release", "hub", "android"))


def jobs(workflow: str) -> dict[str, str]:
    parts = re.split(r"^  ([\w-]+):\n", workflow.partition("\njobs:\n")[2], flags=re.MULTILINE)
    return dict(zip(parts[1::2], parts[2::2], strict=True))


def fields(text: str, indent: int) -> dict[str, str]:
    """The keys that stand at this depth, each with what follows it, without comments."""
    lines = [re.sub(r"(^| )#.*", "", line).rstrip() for line in text.splitlines()]
    found = re.split(rf"^ {{{indent}}}([\w-]+):", "\n".join(line for line in lines if line), flags=re.MULTILINE)
    assert not found[0].strip(), found[0]
    return {key: value.strip() for key, value in zip(found[1::2], found[2::2], strict=True)}


def steps(job: str) -> list[dict[str, str]]:
    each = job.partition("\n    steps:\n")[2].removeprefix("      - ").split("\n      - ")
    return [fields(f"        {re.sub(r'(?m)^      #.*', '', step)}", 8) for step in each]


def does(step: dict[str, str]) -> tuple:
    """Everything a step says but its id: a condition, the action without its version or the whole command, what each gets."""
    assert step.keys() <= {"id", "if", "env", "run", "uses", "with"} and ("uses" in step) != ("run" in step), step
    what = step["uses"].partition("@")[0] if "uses" in step else " ".join(step["run"].removeprefix(">").split())
    given = fields("          " + (step.get("with") or step.get("env") or ""), 10)
    assert not ("with" in step and "env" in step), step
    return (*([f"if {step['if']}"] if "if" in step else []), what, *([given] if given else []))


def having(line: str) -> set[str]:
    return {name for name, text in jobs(RELEASE).items() if re.search(line, text)}


class ReleaseWorkflowTest(unittest.TestCase):
    def test_it_runs_only_by_hand_and_one_at_a_time(self):
        self.assertIn("\non:\n  workflow_dispatch:\n\n", RELEASE)
        self.assertIn("\nconcurrency:\n  group: release\n  cancel-in-progress: false\n", RELEASE)

    def test_each_job_waits_for_what_it_relies_on(self):
        needs = {name: set(re.findall(r"\w+", found[1])) if (found := re.search(r"^    needs: (.+)$", text, re.MULTILINE)) else set() for name, text in jobs(RELEASE).items()}
        self.assertEqual(needs, {
            "start": set(), "hub": {"start"}, "android": {"start"}, "tested": {"hub", "android"}, "sign": {"android", "tested"},
            "check": {"start", "hub", "sign"}, "attest": {"check"}, "draft": {"start", "attest"},
        })
        self.assertEqual(having(r"\n    if: "), set(), "a job with a condition of its own could run after one that failed")

    def test_every_job_does_exactly_this(self):
        """A gate that is gone, that is told to go on, or that gets something else than it should lets a bad release through."""
        checkout = ("actions/checkout", {"persist-credentials": "false"})
        token = {"GH_TOKEN": "${{ github.token }}"}

        def upload(name: str, path: str) -> tuple:
            return "actions/upload-artifact", {"name": name, "path": "${{ runner.temp }}/" + path, "if-no-files-found": "error"}

        def download(path: str, **which: str) -> tuple:
            return "actions/download-artifact", {**which, "path": "${{ runner.temp }}/" + path}

        all_of_the_release = download("files", pattern="release-*", **{"merge-multiple": "true"})
        own = {name: text for name, text in jobs(RELEASE).items() if name not in ("hub", "android")}
        self.assertEqual({name: [does(step) for step in steps(text)] for name, text in own.items()}, {
            "start": [checkout, ("python3 tools/release.py start", token)],
            "tested": [checkout, ("python3 tools/release.py tested", {"RESULTS": "${{ toJSON(needs) }}"}), ("python3 tools/release.py current", token)],
            "sign": [
                checkout, download("unsigned", name="unsigned-apk"),
                ('python3 tools/apk_sign.py sign "$RUNNER_TEMP/unsigned/app-release-unsigned.apk" "$UNSIGNED_SHA256" "$RUNNER_TEMP/CampusLife.apk" "$RUNNER_TEMP/signing-key"', {
                    "KEYSTORE_BASE64": "${{ secrets.ANDROID_KEYSTORE_BASE64 }}", "KEYSTORE_PASSWORD": "${{ secrets.ANDROID_KEYSTORE_PASSWORD }}",
                    "GH_APP_CLIENT_SECRET": "${{ secrets.GH_APP_CLIENT_SECRET }}",
                    "UNSIGNED_SHA256": "${{ needs.android.outputs.unsigned_sha256 }}",
                }),
                ("if always()", 'rm -rf "$RUNNER_TEMP/signing-key"'), upload("release-apk", "CampusLife.apk"),
            ],
            "check": [
                checkout, all_of_the_release,
                ('python3 tools/apk_sign.py check "$RUNNER_TEMP/files/CampusLife.apk" "$VERSION"', {"VERSION": "${{ needs.start.outputs.version }}"}),
                ('python3 tools/release.py sums "$RUNNER_TEMP/files"', {
                    "SETUP_SHA256": "${{ needs.hub.outputs.setup_sha256 }}", "APK_SHA256": "${{ needs.sign.outputs.sha256 }}",
                }),
                upload("release-sums", "files/SHA256SUMS.txt"),
            ],
            # subject-checksums attests the files that the sums name; subject-path would attest the list of sums.
            "attest": [download("sums", name="release-sums"), ("actions/attest", {"subject-checksums": "${{ runner.temp }}/sums/SHA256SUMS.txt"})],
            "draft": [
                checkout, all_of_the_release, ('python3 tools/release.py draft "$RUNNER_TEMP/files" "$VERSION"',),
                ("if ${{ !success() }}", 'python3 tools/release.py clean "$VERSION"'),
            ],
        })
        around = {name: {key: value for key, value in fields(text, 4).items() if key not in ("needs", "permissions", "steps")} for name, text in own.items()}
        runner = {"runs-on": "ubuntu-latest"}
        self.assertEqual(around, {
            "start": {**runner, "outputs": "version: ${{ steps.start.outputs.version }}"}, "tested": runner, "check": runner, "attest": runner,
            "sign": {**runner, "environment": "release", "outputs": "sha256: ${{ steps.sign.outputs.sha256 }}"},
            "draft": {**runner, "env": "GH_TOKEN: ${{ github.token }}\n      VERSION: ${{ needs.start.outputs.version }}"},
        })
        self.assertEqual([step["id"] for text in own.values() for step in steps(text) if "id" in step], ["start", "sign"])
        self.assertEqual(set(fields(RELEASE, 0)), {"name", "on", "concurrency", "permissions", "jobs"})

    def test_only_the_signing_step_of_the_job_in_the_environment_sees_the_key(self):
        """That the two are there, the test above says. The context has other spellings, and a called workflow can inherit it."""
        self.assertEqual(having(r"\n    environment: release\n"), {"sign"})
        self.assertEqual(len(re.findall(r"\bsecrets\b", RELEASE, re.IGNORECASE)), 3)
        self.assertNotRegex(HUB + ANDROID, r"(?i)\bsecrets\b")

    def test_a_job_may_do_only_what_it_needs(self):
        self.assertIn("\npermissions: {}\n", RELEASE)
        granted = {name: re.findall(r"^      ([\w-]+): (read|write)\b", re.search(r"^    permissions:\n((?:      .+\n)+)", text, re.MULTILINE)[1], re.MULTILINE)
                   for name, text in jobs(RELEASE).items()}
        reads = [("contents", "read")]
        self.assertEqual(granted, {
            "start": [("actions", "read"), ("contents", "write")], "hub": reads, "android": reads, "tested": reads, "sign": reads, "check": reads,
            "attest": [("attestations", "write"), ("id-token", "write")], "draft": [("contents", "write")],
        })

    def test_no_expression_is_pasted_into_a_script_and_no_checkout_keeps_its_token(self):
        scripts = re.findall(r"^( +)(?:- )?run: (.*(?:\n\1  .*)*)", RELEASE, re.MULTILINE)
        self.assertGreater(len(scripts), 6)
        for _, script in scripts:
            self.assertNotIn("${{", script)
        self.assertEqual(RELEASE.count("actions/checkout@"), RELEASE.count("persist-credentials: false"))

    def test_every_action_is_pinned_to_a_commit(self):
        for file in sorted(WORKFLOWS.glob("*.yml")):
            for used in re.findall(r"uses: (\S+)", file.read_text(encoding="utf-8")):
                with self.subTest(workflow=file.name, used=used):
                    self.assertRegex(used, r"^(\./\.github/workflows/[\w-]+\.yml|[\w./-]+@[0-9a-f]{40})$")


class CalledWorkflowsTest(unittest.TestCase):
    def test_a_call_shares_no_concurrency_group(self):
        groups = [re.search(r"^  group: (.+)$", text, re.MULTILINE)[1] for text in (HUB, ANDROID)]
        self.assertEqual(groups, [f"{name}-${{{{ {alone} && github.run_id || github.event.pull_request.number || github.ref }}}}" for name, alone in (
            ("hub", "inputs.whole"), ("android", "(inputs.whole || github.event_name == 'workflow_dispatch')"),
        )])

    def test_only_a_release_leaves_the_tested_files_behind(self):
        kept = {
            "installer": (HUB, "release-setup", "${{ runner.temp }}/tested/CampusLife-Setup.exe"),
            "android": (ANDROID, "unsigned-apk", "apps/android/app/build/outputs/apk/release/app-release-unsigned.apk"),
        }
        for job, (workflow, name, path) in kept.items():
            with self.subTest(job=job):
                (upload,) = [step for step in re.split(r"\n      - ", workflow) if "actions/upload-artifact@" in step]
                self.assertIn(f"\n        if: inputs.whole\n        with:\n          name: {name}\n          path: {path}\n          if-no-files-found: error", upload)
                (hashed,) = [step for step in re.split(r"\n      - ", workflow) if "sha256sum" in step]
                self.assertIn("\n        if: inputs.whole\n", hashed)

    def test_the_android_job_goes_by_what_the_check_of_the_apk_says(self):
        (check,) = [step for step in steps(jobs(ANDROID)["android"]) if "apk_check.py" in step.get("run", "")]
        self.assertEqual(check["if"], "${{ !cancelled() && steps.build.outcome == 'success' }}")
        self.assertEqual(check["run"].splitlines()[-1].strip(), 'python3 ../../tools/apk_check.py app/build/outputs/apk/release/app-release-unsigned.apk "$version"')
        self.assertEqual(check.keys(), {"name", "if", "run"})

    def test_only_a_newer_push_to_a_pull_request_cancels_a_run(self):
        for workflow in (HUB, ANDROID):
            self.assertIn("\n  cancel-in-progress: ${{ github.event_name == 'pull_request' }}\n", workflow)

    def test_the_release_asks_for_the_whole_of_both(self):
        for name in ("hub", "android"):
            self.assertIn(f"uses: ./.github/workflows/{name}.yml\n    with:\n      whole: true\n", jobs(RELEASE)[name])

    def test_a_call_runs_every_job_whatever_changed(self):
        script = textwrap.dedent(re.search(r"^ +WHOLE: .+\n +run: \|\n((?: {10}.*\n)+)", HUB, re.MULTILINE)[1])
        with tempfile.TemporaryDirectory() as folder:
            repository = Path(folder)
            git = ["git", "-C", folder, "-c", "user.name=t", "-c", "user.email=t@t"]
            for command in (["init", "-q"], ["commit", "-q", "--allow-empty", "-m", "a"]):
                subprocess.run([*git, *command], check=True)
            head = subprocess.run([*git, "rev-parse", "HEAD"], check=True, capture_output=True, text=True).stdout.strip()
            said = {}
            for whole in ("true", ""):
                output = repository / f"output-{whole}"
                subprocess.run(["bash", "-e", "-c", script], cwd=folder, check=True, capture_output=True,
                               env={**os.environ, "WHOLE": whole, "BASE": head, "GITHUB_SHA": head, "GITHUB_OUTPUT": str(output), "RUNNER_TEMP": folder})
                said[whole] = output.read_text().split()
        self.assertEqual(said, {"true": ["hub=true", "installer=true"], "": ["hub=false", "installer=false"]})


if __name__ == "__main__":
    unittest.main()
