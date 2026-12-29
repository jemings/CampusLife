import os
import re
import subprocess
import tempfile
import unittest
from pathlib import Path

WORKFLOWS = Path(__file__).resolve().parent.parent / ".github" / "workflows"
NAME_ONLY_DIFF = re.compile(r"\bgit\b[^|\n]*\bdiff\b[^|\n]*--name-only[^|\n]*")


def name_only_diffs(workflow: Path) -> list[str]:
    return [m.group(0).strip() for m in NAME_ONLY_DIFF.finditer(workflow.read_text(encoding="utf-8"))]


def git(repo: str, *args: str) -> str:
    env = {**os.environ, "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_SYSTEM": os.devnull}
    result = subprocess.run(
        ["git", "-C", repo, "-c", "user.name=t", "-c", "user.email=t@t", *args],
        check=True, capture_output=True, text=True, env=env,
    )
    return result.stdout.strip()


class NameOnlyDiffFlagsTest(unittest.TestCase):
    def test_every_workflow_diff_disables_rename_detection_and_path_quoting(self):
        found = {w.name: name_only_diffs(w) for w in sorted(WORKFLOWS.glob("*.yml"))}
        self.assertTrue(any(found.values()), "no workflow lists changed files with git diff --name-only")
        for name, commands in found.items():
            for command in commands:
                with self.subTest(workflow=name, command=command):
                    self.assertIn("--no-renames", command)
                    self.assertIn("core.quotepath=false", command)


class HubChangeFilterTest(unittest.TestCase):
    def setUp(self):
        commands = name_only_diffs(WORKFLOWS / "hub.yml")
        self.assertEqual(len(commands), 1)
        self.command = commands[0]
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.repo = tmp.name

    def changed_paths(self, base: str, head: str) -> list[str]:
        env = {**os.environ, "BASE": base, "GITHUB_SHA": head,
               "GIT_CONFIG_GLOBAL": os.devnull, "GIT_CONFIG_SYSTEM": os.devnull}
        result = subprocess.run(["bash", "-c", self.command], cwd=self.repo, env=env,
                                check=True, capture_output=True, text=True)
        return result.stdout.splitlines()

    def commit(self, message: str) -> str:
        git(self.repo, "add", "-A")
        git(self.repo, "commit", "-qm", message)
        return git(self.repo, "rev-parse", "HEAD")

    def test_file_moved_out_of_a_watched_path_still_lists_its_old_path(self):
        git(self.repo, "init", "-q")
        (Path(self.repo) / "services/agent").mkdir(parents=True)
        (Path(self.repo) / "docs").mkdir()
        (Path(self.repo) / "services/agent/a.py").write_text("x\n")
        base = self.commit("base")
        git(self.repo, "mv", "services/agent/a.py", "docs/a.py")
        head = self.commit("move")
        self.assertIn("services/agent/a.py", self.changed_paths(base, head))

    def test_non_ascii_path_is_listed_unquoted(self):
        git(self.repo, "init", "-q")
        (Path(self.repo) / "README").write_text("x\n")
        base = self.commit("base")
        (Path(self.repo) / "services/agent").mkdir(parents=True)
        (Path(self.repo) / "services/agent/강의.py").write_text("x\n")
        head = self.commit("add")
        self.assertIn("services/agent/강의.py", self.changed_paths(base, head))

    def test_what_changed_runs_the_jobs_it_can_break(self):
        text = (WORKFLOWS / "hub.yml").read_text(encoding="utf-8")
        watched = dict(re.findall(r"^ +says (hub|installer) grep -qE '([^']+)'$", text, re.MULTILINE))
        jobs = {path: {job for job, pattern in watched.items() if re.search(pattern, path)} for path in (
            "VERSION", "docs/VERSION.md", "services/agent/uv.lock", "packages/api-contracts/schemas/a.json", "packaging/windows/campuslife.iss",
            "apps/android/app/src/main/res/drawable/ic_launcher_foreground.xml", "apps/android/app/src/main/res/values/colors.xml",
            "apps/android/app/src/main/res/values/strings.xml",
        )}
        both, setup, neither = {"hub", "installer"}, {"installer"}, set()
        self.assertEqual(list(jobs.values()), [both, neither, both, both, setup, setup, setup, neither])
        said = dict(re.findall(r"^      (\w+): \$\{\{ steps\.filter\.outputs\.(\w+) \}\}$", text, re.MULTILINE))
        self.assertEqual(said, {name: name for name in both})
        needs = re.findall(r"^    needs: changes\n    if: needs\.changes\.outputs\.(\w+) == 'true'$", text, re.MULTILINE)
        self.assertEqual(set(needs), both)
        self.assertRegex(text, r"(?m)^  installer:\n    needs: changes\n    if: needs\.changes\.outputs\.installer == 'true'$")


class AndroidPathsTest(unittest.TestCase):
    def test_a_change_of_the_version_alone_runs_the_android_workflow(self):
        text = (WORKFLOWS / "android.yml").read_text(encoding="utf-8")
        lists = re.findall(r"^ +paths:\n((?: +- .+\n)+)", text, re.MULTILINE)
        self.assertEqual(len(lists), 2, "one list for push, one for pull_request")
        for watched in lists:
            self.assertIn('- "VERSION"\n', watched)


if __name__ == "__main__":
    unittest.main()
