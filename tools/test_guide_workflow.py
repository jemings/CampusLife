"""Who publishes the guide page, from where, and with what rights. How guide.yml runs shows only on GitHub; these are the lines nobody may lose."""

import unittest
from pathlib import Path

from test_release_workflow import WORKFLOWS, does, fields, jobs, steps

GUIDE = (WORKFLOWS / "guide.yml").read_text(encoding="utf-8")
JOBS = {name: fields(text, 4) for name, text in jobs(GUIDE).items()}
MAIN = "github.ref == 'refs/heads/main'"


class GuideWorkflowTest(unittest.TestCase):
    def test_what_starts_it(self):
        on = fields("  " + fields(GUIDE, 0)["on"], 2)
        paths = 'paths: ["apps/guide/**", "tools/test_guide.py", "tools/guide_ready.py", ".github/workflows/guide.yml"]'
        self.assertEqual(on, {"push": f"branches: [main]\n    {paths}", "pull_request": paths, "release": "types: [published]", "workflow_dispatch": ""})

    def test_it_publishes_only_from_main_and_only_after_the_page_passed(self):
        self.assertEqual({name: job.get("needs") for name, job in JOBS.items()}, {"release": None, "look": None, "ready": "look", "deploy": "ready"})
        self.assertEqual({name: job.get("if") for name, job in JOBS.items()}, {
            "release": "github.event_name == 'release'", "look": "github.event_name != 'release'",
            "ready": MAIN, "deploy": "needs.ready.outputs.ready == 'true'",
        })

    def test_the_page_is_looked_at_and_a_fault_stops_it(self):
        self.assertNotIn("continue-on-error", GUIDE)
        look = steps(jobs(GUIDE)["look"])
        self.assertEqual([does(step) for step in look[:3]], [
            ("actions/checkout", {"persist-credentials": "false"}), ("actions/setup-python", {"python-version": '"3.12"'}),
            ("python3 -m unittest tools/test_guide.py",),
        ])
        (browser,) = [step for step in look if step.get("name") == "Look at the page in Chrome"]
        self.assertEqual(browser.keys(), {"name", "shell", "run"})
        self.assertIn('\n          PAGE = Path("apps/guide/index.html").resolve().as_uri()\n', browser["run"])
        self.assertIn("\n              if not right:\n                  wrong.append(what)\n", browser["run"])
        self.assertTrue(browser["run"].endswith('if wrong:\n              raise SystemExit("\\n".join(wrong))'))

    def test_the_jobs_that_publish_do_exactly_this(self):
        token = {"GH_TOKEN": "${{ github.token }}"}
        done = {name: [does(step) for step in steps(text)] for name, text in jobs(GUIDE).items() if name != "look"}
        self.assertEqual(done, {
            # A release runs on its tag, from which the environment lets nothing out; main may also hold a newer page.
            "release": [('gh workflow run guide.yml --repo "$GITHUB_REPOSITORY" --ref main', token)],
            "ready": [
                ("actions/checkout", {"persist-credentials": "false"}),
                ("python3 tools/guide_ready.py apps/guide/index.html", token),
                ("if steps.ready.outputs.ready == 'true'", "actions/upload-pages-artifact", {"path": "apps/guide"}),
            ],
            "deploy": [("actions/deploy-pages",)],
        })
        self.assertEqual([step.get("id") for name in ("ready", "deploy") for step in steps(jobs(GUIDE)[name])], [None, "ready", None, "deploy"])
        around = {name: {key: value for key, value in job.items() if key not in ("needs", "if", "permissions", "steps")} for name, job in JOBS.items() if name != "look"}
        runner = {"runs-on": "ubuntu-latest"}
        self.assertEqual(around, {
            "release": runner, "ready": {**runner, "timeout-minutes": "15", "outputs": "ready: ${{ steps.ready.outputs.ready }}"},
            "deploy": {**runner, "environment": "name: github-pages\n      url: ${{ steps.deploy.outputs.page_url }}"},
        })

    def test_a_job_may_do_only_what_it_needs(self):
        self.assertEqual(fields(GUIDE, 0)["permissions"], "contents: read")
        self.assertEqual({name: fields("      " + job["permissions"], 6) for name, job in JOBS.items() if "permissions" in job}, {
            "release": {"actions": "write"}, "ready": {"contents": "read", "pages": "read"}, "deploy": {"pages": "write", "id-token": "write"},
        })
        self.assertNotIn("secrets", GUIDE)

    def test_runs_on_main_wait_for_each_other(self):
        """The group is one for a push and a run by hand. Of those that wait GitHub keeps the newest, so the newest page is the last to go out."""
        self.assertEqual(fields("  " + fields(GUIDE, 0)["concurrency"], 2), {
            "group": "${{ github.workflow }}-${{ github.event.pull_request.number || github.ref }}",
            "cancel-in-progress": "${{ github.event_name == 'pull_request' }}",
        })

    def test_nothing_else_is_published(self):
        published = [(file.name, path) for file in sorted(WORKFLOWS.glob("*.yml")) for name in ("upload-pages-artifact", "deploy-pages")
                     for path in [file.read_text(encoding="utf-8").count(f"actions/{name}@")] if path]
        self.assertEqual(published, [("guide.yml", 1), ("guide.yml", 1)])
        self.assertEqual([path.name for path in Path(WORKFLOWS.parents[1], "apps/guide").iterdir()], ["index.html"])


if __name__ == "__main__":
    unittest.main()
