"""The program as the release workflow starts it, with the gh of fixtures/gh.py, which keeps a repository in a file."""

import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from hashlib import sha256
from pathlib import Path

import release

TOOLS = Path(__file__).resolve().parent
WORKFLOWS = TOOLS.parent / ".github" / "workflows"
COMMIT = "c0ffee" + "0" * 34
SETUP, APK = b"MZ a setup", b"PK an apk"
SUMS = f"{sha256(SETUP).hexdigest()}  CampusLife-Setup.exe\n{sha256(APK).hexdigest()}  CampusLife.apk\n"

GUARDED = {
    "name": "release", "can_admins_bypass": True,
    "protection_rules": [
        {"id": 1, "type": "required_reviewers", "prevent_self_review": False, "reviewers": [{"type": "User", "reviewer": {"id": 5, "type": "User"}}]},
        {"id": 2, "type": "branch_policy"},
    ],
    "deployment_branch_policy": {"protected_branches": False, "custom_branch_policies": True},
}


def published(tag: str, **more) -> dict:
    return {"id": 3, "tag_name": tag, "draft": False, "prerelease": False, "body": "", "assets": [], "html_url": f"https://github.com/r/{tag}", **more}


class ReleaseTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        (self.folder / "tools").mkdir()
        for name in ("release.py", "apk_sign.py", "apk_check.py"):
            shutil.copy(TOOLS / name, self.folder / "tools")
        (self.folder / "packaging/android").mkdir(parents=True)
        shutil.copy(release.NOTES, self.folder / "packaging")
        self.certificate = self.folder / "packaging/android/signing-certificate.sha256"
        self.certificate.write_text("ab" * 32 + "\n")
        (self.folder / "VERSION").write_text("1.2.3\n")
        (self.folder / "bin").mkdir()
        shutil.copy(TOOLS / "fixtures/gh.py", self.folder / "bin/gh")
        (self.folder / "bin/gh").chmod(0o755)
        self.state = self.folder / "bin/github.json"
        self.github()
        self.outputs = self.folder / "outputs"

    def github(self, **more) -> None:
        self.state.write_text(json.dumps({
            "releases": [], "tags": [], "environment": GUARDED, "branches": [["main", "branch"]], "fails": [], "loses": {}, "changes": {}, "calls": [], **more,
        }))

    def now(self) -> dict:
        return json.loads(self.state.read_text())

    def program(self, *arguments, **environment) -> subprocess.CompletedProcess:
        return subprocess.run(
            [sys.executable, self.folder / "tools/release.py", *map(str, arguments)], capture_output=True, text=True,
            env={**os.environ, "PATH": f"{self.folder / 'bin'}:{os.environ['PATH']}", "GITHUB_REPOSITORY": "someone/CampusLife", "GITHUB_SHA": COMMIT,
                 "GITHUB_REF": "refs/heads/main", "GITHUB_RUN_ID": "42", "GITHUB_OUTPUT": str(self.outputs), **environment},
        )

    def assertGoesOn(self, ran: subprocess.CompletedProcess) -> None:
        self.assertEqual(ran.returncode, 0, ran.stdout + ran.stderr)

    def assertStops(self, ran: subprocess.CompletedProcess, *said: str) -> None:
        self.assertEqual(ran.returncode, 1, ran.stdout + ran.stderr)
        for each in said:
            self.assertIn(each, ran.stderr)
        self.assertNotIn("Traceback", ran.stderr)


class StartTest(ReleaseTest):
    def test_a_free_version_on_main_goes_on(self):
        self.github(releases=[published("v1.2.2"), published("v1.2.30")], tags=["v1.2.2", "v1.2.30"])
        self.assertGoesOn(self.program("start"))
        self.assertEqual(self.outputs.read_text(), "version=1.2.3\n")

    def test_another_branch_or_a_tag_stops(self):
        for ref in ("refs/heads/fix", "refs/tags/main", "refs/heads/release/main", ""):
            with self.subTest(ref=ref):
                self.assertStops(self.program("start", GITHUB_REF=ref), "Branch: main")

    def test_without_a_key_it_stops_and_names_the_issue(self):
        self.certificate.write_text("# why\nnone\n")
        self.assertStops(self.program("start"), "#289", "signing_key.py make")

    def test_a_published_version_stops_and_says_to_raise_it(self):
        self.github(releases=[published("v1.2.3")], tags=["v1.2.3"])
        self.assertStops(self.program("start"), "게시했습니다", "VERSION을 올려")

    def test_a_tag_without_a_release_stops(self):
        self.github(tags=["v1.2.3"])
        self.assertStops(self.program("start"), "tag v1.2.3", "VERSION을 올려")

    def test_a_draft_stops_and_says_to_delete_it(self):
        self.github(releases=[published("v1.2.3", draft=True, body=None)])
        self.assertStops(self.program("start"), "draft v1.2.3", "지우고", "https://github.com/r/v1.2.3")

    def test_an_environment_that_does_not_guard_the_key_stops(self):
        no_reviewer = {**GUARDED, "protection_rules": GUARDED["protection_rules"][1:]}
        nobody = {**GUARDED, "protection_rules": [{**GUARDED["protection_rules"][0], "reviewers": []}]}
        cases = {
            "없습니다": {"environment": None},
            "승인자": {"environment": no_reviewer},
            "Required reviewers": {"environment": nobody},
            "main 하나": {"environment": {**GUARDED, "deployment_branch_policy": None}},
            "브랜치가 main": {"environment": {**GUARDED, "deployment_branch_policy": {"protected_branches": True, "custom_branch_policies": False}}},
            "제한되어": {"branches": [["main", "branch"], ["fix", "branch"]]},
            "제한되어 있지": {"branches": [["main", "tag"]]},
        }
        for said, state in cases.items():
            with self.subTest(said=said):
                self.github(**state)
                self.assertStops(self.program("start"), said, "docs/RELEASE.md")

    def test_a_github_that_does_not_answer_is_not_taken_for_a_free_version(self):
        for path in ("matching-refs", "releases", "environments"):
            with self.subTest(path=path):
                self.github(fails=[path])
                self.assertStops(self.program("start"), "HTTP 502", "다시 실행")

    def test_a_version_the_builds_would_refuse_stops(self):
        (self.folder / "VERSION").write_text("1.2.3-rc1\n")
        self.assertStops(self.program("start"), "VERSION", "M.m.p")


class TestedTest(ReleaseTest):
    PASSED = {
        "hub": {"result": "success", "outputs": {"changes": "success", "ubuntu": "success", "windows": "success", "installer": "success", "setup_sha256": "x"}},
        "android": {"result": "success", "outputs": {"android": "success"}},
    }

    def results(self, workflow: str, **more) -> str:
        return json.dumps({**self.PASSED, workflow: {**self.PASSED[workflow], **more}})

    def test_all_jobs_passed(self):
        self.assertGoesOn(self.program("tested", RESULTS=json.dumps(self.PASSED)))

    def test_a_job_that_failed_or_was_skipped_stops(self):
        for how in ("failure", "skipped", "cancelled", ""):
            with self.subTest(how=how):
                outputs = {**self.PASSED["hub"]["outputs"], "windows": how}
                self.assertStops(self.program("tested", RESULTS=self.results("hub", outputs=outputs)), f"hub / windows: {how}", "runner")
        self.assertStops(self.program("tested", RESULTS=self.results("android", result="skipped", outputs={})), "android / android: 결과 없음")
        self.assertStops(self.program("tested", RESULTS=json.dumps({"hub": self.PASSED["hub"]})), "android / (전체)")

    def test_it_knows_every_job_of_the_two_workflows_and_they_say_how_each_ended(self):
        for name, known in release.JOBS.items():
            text = (WORKFLOWS / f"{name}.yml").read_text(encoding="utf-8")
            jobs = re.findall(r"^  ([\w-]+):$", text.partition("\njobs:\n")[2], re.MULTILINE)
            self.assertEqual(sorted(jobs), sorted(known), name)
            said = dict(re.findall(r"^      (\w+):\n        value: \$\{\{ jobs\.([\w-]+)\.result \}\}$", text, re.MULTILINE))
            self.assertEqual(said, {job: job for job in jobs}, name)


class SumsTest(ReleaseTest):
    def setUp(self):
        super().setUp()
        self.files = self.folder / "files"
        self.files.mkdir()
        (self.files / "CampusLife-Setup.exe").write_bytes(SETUP)
        (self.files / "CampusLife.apk").write_bytes(APK)
        self.told = {"SETUP_SHA256": sha256(SETUP).hexdigest(), "APK_SHA256": sha256(APK).hexdigest()}

    def test_the_sums_are_those_of_the_files(self):
        self.assertGoesOn(self.program("sums", self.files, **self.told))
        self.assertEqual((self.files / "SHA256SUMS.txt").read_text(), SUMS)
        subprocess.run(["sha256sum", "--check", "--strict", "SHA256SUMS.txt"], cwd=self.files, check=True, capture_output=True)

    def test_another_file_than_the_one_that_was_tested_stops(self):
        for variable, value in (("SETUP_SHA256", "0" * 64), ("APK_SHA256", "0" * 64), ("SETUP_SHA256", "")):
            with self.subTest(variable=variable, value=value):
                self.assertStops(self.program("sums", self.files, **{**self.told, variable: value}), "올리지 않았습니다")
                self.assertFalse((self.files / "SHA256SUMS.txt").exists())


class DraftTest(ReleaseTest):
    def setUp(self):
        super().setUp()
        self.files = self.folder / "files"
        self.files.mkdir()
        for name, held in {"CampusLife-Setup.exe": SETUP, "CampusLife.apk": APK, "SHA256SUMS.txt": SUMS.encode()}.items():
            (self.files / name).write_bytes(held)

    def draft(self) -> subprocess.CompletedProcess:
        return self.program("draft", self.files, "1.2.3")

    def test_the_draft_holds_the_three_files_of_the_commit(self):
        self.assertGoesOn(self.draft())
        (made,) = self.now()["releases"]
        self.assertEqual((made["tag_name"], made["target_commitish"], made["draft"], made["prerelease"], made["name"]), ("v1.2.3", COMMIT, True, False, "v1.2.3"))
        self.assertEqual(sorted(asset["name"] for asset in made["assets"]), ["CampusLife-Setup.exe", "CampusLife.apk", "SHA256SUMS.txt"])
        self.assertIn("1.2.3", made["body"])
        self.assertNotIn("{version}", made["body"])
        self.assertNotIn("make_latest", made)
        self.assertEqual(self.now()["tags"], [])

    def test_a_finished_draft_is_not_cleaned_away(self):
        self.assertGoesOn(self.draft())
        self.assertGoesOn(self.program("clean", "1.2.3"))
        self.assertEqual(len(self.now()["releases"]), 1)

    def assertUnfinishedUntilCleaned(self) -> None:
        """It does not look finished, the next run says what it is, and the same run removes it, and nothing else."""
        (left,) = self.now()["releases"]
        self.assertTrue(left["draft"])
        self.assertIn("게시하지 마세요", left["name"])
        self.assertStops(self.program("start"), "미완성 draft", "지우고 다시 실행", left["html_url"])
        state = self.now()
        others = [published("v1.2.2"), {**left, "id": 8, "body": left["body"].replace("run 42", "run 41")}]
        self.state.write_text(json.dumps({**state, "fails": [], "releases": [left, *others]}))
        self.assertGoesOn(self.program("clean", "1.2.3"))
        self.assertEqual(self.now()["releases"], others)

    def test_an_upload_that_breaks_off_leaves_nothing_that_looks_finished(self):
        self.github(fails=["name=CampusLife.apk"])
        self.assertStops(self.draft(), "HTTP 502")
        self.assertUnfinishedUntilCleaned()

    def test_a_file_that_github_holds_otherwise_stops(self):
        for name in ("CampusLife-Setup.exe", "CampusLife.apk", "SHA256SUMS.txt"):
            with self.subTest(name=name):
                self.github(loses={name: "half"})
                self.assertStops(self.draft(), name, "보낸 파일과 다릅니다")
                self.assertUnfinishedUntilCleaned()

    def test_a_version_that_was_taken_while_the_tests_ran_stops_before_anything_is_made(self):
        self.github(tags=["v1.2.3"])
        self.assertStops(self.draft(), "tag v1.2.3")
        self.assertEqual(self.now()["releases"], [])

    def test_files_other_than_those_of_the_sums_stop_before_anything_is_made(self):
        (self.files / "CampusLife.apk").write_bytes(b"another")
        self.assertStops(self.draft(), "SHA256SUMS.txt")
        (self.files / "CampusLife.apk").unlink()
        self.assertStops(self.draft(), "올릴 파일")
        self.assertEqual(self.now()["calls"], [])

    def test_a_draft_that_ended_as_something_else_stops(self):
        for changes in ({"draft": False}, {"prerelease": True}, {"target_commitish": "main"}):
            with self.subTest(changes=changes):
                self.github(changes=changes)
                self.assertStops(self.draft(), "지우고 다시 실행")


if __name__ == "__main__":
    unittest.main()
