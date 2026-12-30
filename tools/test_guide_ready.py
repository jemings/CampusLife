"""May the guide page go out? The program against a web server of its own, and the gh of fixtures/gh.py for what GitHub says of Pages."""

import contextlib
import io
import json
import os
import shutil
import socket
import tempfile
import threading
import time
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest import mock

import guide_ready

TOOLS = Path(__file__).resolve().parent
ON = {"build_type": "workflow", "html_url": "https://someone.github.io/CampusLife/"}
LARGE = 400_000_000


class Site(BaseHTTPRequestHandler):
    """Gives each path its answers in turn, and the last of them from then on: a status, or an address to go to, or "nothing", or "large"."""

    def do_GET(self):
        site = self.server
        site.asked.append(self.path)
        answers = site.answers[self.path]
        answer = answers.pop(0) if len(answers) > 1 else answers[0]
        if answer == "nothing":
            site.over.wait(30)
            return
        if isinstance(answer, str) and answer != "large":
            self.send_response(302)
            self.send_header("Location", answer)
        else:
            self.send_response(200 if answer == "large" else answer)
        self.send_header("Content-Length", str(LARGE if answer == "large" else 0))
        self.end_headers()
        if answer == "large":
            with contextlib.suppress(OSError):
                while site.sent < LARGE:
                    site.sent += self.wfile.write(b"\0" * 100_000)
            site.cut.set()

    def log_message(self, *_):
        pass


class GuideReadyTest(unittest.TestCase):
    def setUp(self):
        self.site = ThreadingHTTPServer(("127.0.0.1", 0), Site)
        self.site.answers, self.site.asked, self.site.sent = {"/setup": [200], "/apk": [200]}, [], 0
        self.site.over, self.site.cut = threading.Event(), threading.Event()
        threading.Thread(target=self.site.serve_forever, args=(0.01,), daemon=True).start()
        self.addCleanup(self.site.server_close)
        self.addCleanup(self.site.shutdown)
        self.addCleanup(self.site.over.set)
        self.address = f"http://127.0.0.1:{self.site.server_port}"
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        shutil.copy(TOOLS / "fixtures/gh.py", self.folder / "gh")
        (self.folder / "gh").chmod(0o755)
        self.page(f"{self.address}/setup", f"{self.address}/apk")

    def page(self, *links: str) -> None:
        gets = "".join(f'<p><a class="get" href="{link}">받기</a></p>' for link in links)
        (self.folder / "index.html").write_text(f'<a href="{self.address}/elsewhere">다른 곳</a>{gets}', encoding="utf-8")

    def program(self, pages: dict | None = ON, fails: tuple[str, ...] = ()) -> tuple[int, str, str]:
        """How it ended, what the jobs that follow are told, and what a person reads in the summary of the run."""
        (self.folder / "github.json").write_text(json.dumps({"calls": [], "fails": fails, "pages": pages}))
        for name in ("output", "summary"):
            (self.folder / name).write_text("")
        environment = {
            "PATH": f"{self.folder}:{os.environ['PATH']}", "GITHUB_REPOSITORY": "someone/CampusLife", "no_proxy": "*",
            "GITHUB_OUTPUT": str(self.folder / "output"), "GITHUB_STEP_SUMMARY": str(self.folder / "summary"),
        }
        with (mock.patch.dict(os.environ, environment), mock.patch.multiple(guide_ready, WAITS=(0, 0), TIMEOUT=0.3),
              contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(io.StringIO())):
            code = guide_ready.main([str(self.folder / "index.html")])
        return code, (self.folder / "output").read_text(), (self.folder / "summary").read_text(encoding="utf-8")

    def test_no_release_yet_is_no_failure_and_the_page_stays_in(self):
        self.site.answers["/apk"] = [404]
        code, told, said = self.program()
        self.assertEqual((code, told), (0, "ready=false\n"))
        self.assertIn(f"- 200: {self.address}/setup\n- 404: {self.address}/apk\n", said)
        for what in ("#290", "docs/RELEASE.md", "이미 나가 있는 페이지는 그대로"):
            self.assertIn(what, said)

    def test_both_there_after_redirects_and_pages_on_is_ready(self):
        self.site.answers |= {"/setup": ["/1.2.3/setup"], "/1.2.3/setup": [200]}
        code, told, said = self.program()
        self.assertEqual((code, told), (0, "ready=true\n"))
        self.assertIn(ON["html_url"], said)
        self.assertEqual(self.site.asked, ["/setup", "/1.2.3/setup", "/apk"], "each is asked for once, and no other link of the page")

    def test_a_link_that_leads_to_nothing_is_not_there(self):
        self.site.answers |= {"/setup": ["/1.2.3/setup"], "/1.2.3/setup": [404]}
        code, told, said = self.program()
        self.assertEqual((code, told), (0, "ready=false\n"))
        self.assertIn(f"- 404: {self.address}/setup", said)

    def test_only_200_is_there(self):
        for status in (204, 206, 403, 410):
            with self.subTest(status=status):
                self.site.answers["/apk"] = [status]
                code, told, said = self.program()
                self.assertEqual((code, told), (0, "ready=false\n"))
                self.assertIn(f"- {status}: {self.address}/apk", said)

    def test_an_answer_that_does_not_mean_a_missing_file_says_so(self):
        for setup, apk, meant in ((404, 404, "404는 "), (200, 403, "답(403)은 "), (404, 403, "404는 |답(403)은 ")):
            with self.subTest(setup=setup, apk=apk):
                self.site.answers = {"/setup": [setup], "/apk": [apk]}
                said = self.program()[2]
                self.assertEqual([what for what in ("404는 ", "답(403)은 ") if what in said], meant.split("|"))
                self.assertEqual("Run workflow" in said, "403" in meant)

    def test_a_link_nobody_can_ask_for_stops_with_its_reason(self):
        self.site.answers["/broken"] = ["http://[broken"]
        for link in ("", "CampusLife.apk", f"{self.address}/broken"):
            with self.subTest(link=link):
                self.page(f"{self.address}/setup", link)
                code, told, said = self.program()
                self.assertEqual((code, told), (1, ""))
                self.assertTrue(said.startswith("멈춤: "), said)
                self.assertIn(f"- 200: {self.address}/setup\n", said)

    def test_it_waits_longer_before_each_further_try_and_gives_up(self):
        with mock.patch.object(guide_ready, "urlopen", side_effect=TimeoutError("timed out")) as asked, mock.patch.object(guide_ready.time, "sleep") as slept:
            self.assertIsInstance(guide_ready.answer("http://127.0.0.1/apk"), str)
        self.assertEqual([call.args[0] for call in slept.call_args_list], [0, 5, 20, 60])
        self.assertTrue(all(0 < call.kwargs["timeout"] <= 60 for call in asked.call_args_list))

    def test_a_server_that_recovers_is_asked_again(self):
        for first in ([500, 503], [429, 408], ["nothing", 502]):
            with self.subTest(first=first):
                self.site.answers["/apk"] = [*first, 200]
                self.assertEqual(self.program()[:2], (0, "ready=true\n"))

    def test_a_server_that_stays_out_of_order_is_a_failure_not_a_missing_release(self):
        for answer, trouble in ((503, "HTTP 503"), (429, "HTTP 429"), ("nothing", "답이 없음")):
            for setup in (200, 404):
                with self.subTest(answer=answer, setup=setup):
                    self.site.answers = {"/setup": [setup], "/apk": [answer]}
                    self.site.asked.clear()
                    began = time.monotonic()
                    code, told, said = self.program()
                    self.assertLess(time.monotonic() - began, 15, "the server gave up first, after 30 seconds")
                    self.assertEqual((code, told), (1, ""))
                    self.assertIn(f"- {trouble}", said)
                    self.assertIn(f"- {setup}: {self.address}/setup", said)
                    self.assertIn("Run workflow", said)
                    self.assertEqual(self.site.asked.count("/apk"), 3)

    def test_nobody_at_the_address_is_a_failure(self):
        with socket.create_server(("127.0.0.1", 0)) as held:
            port = held.getsockname()[1]
        self.page(f"{self.address}/setup", f"http://127.0.0.1:{port}/apk")
        code, told, said = self.program()
        self.assertEqual((code, told), (1, ""))
        self.assertIn(f": http://127.0.0.1:{port}/apk", said)

    def test_the_file_is_not_downloaded(self):
        self.site.answers["/setup"] = ["large"]
        self.assertEqual(self.program()[:2], (0, "ready=true\n"))
        self.assertTrue(self.site.cut.wait(20), "the connection was not closed")
        self.assertLess(self.site.sent, LARGE / 4)

    def test_pages_not_switched_on_says_what_the_owner_sets(self):
        for pages, state in ((None, "꺼져 있습니다"), ({**ON, "build_type": "legacy"}, "GitHub Actions가 아닙니다"), ({**ON, "build_type": None}, "GitHub Actions가 아닙니다")):
            with self.subTest(pages=pages):
                code, told, said = self.program(pages)
                self.assertEqual((code, told), (1, ""))
                for what in (state, "Settings → Pages → Source", "#289", "Run workflow"):
                    self.assertIn(what, said)

    def test_before_the_first_release_pages_need_not_be_on(self):
        self.site.answers = {"/setup": [404], "/apk": [404]}
        self.assertEqual(self.program(None)[:2], (0, "ready=false\n"))

    def test_a_github_that_does_not_answer_is_not_pages_switched_off(self):
        code, told, said = self.program(fails=("/pages$",))
        self.assertEqual((code, told), (1, ""))
        self.assertIn("HTTP 502", said)
        self.assertNotIn("#289", said)

    def test_a_page_without_its_two_downloads_never_goes_out(self):
        for links in ((), (f"{self.address}/setup",)):
            with self.subTest(links=links):
                self.page(*links)
                code, told, said = self.program()
                self.assertEqual((code, told), (1, ""))
                self.assertIn(f"{len(links)}개", said)

    def test_the_links_are_those_of_the_real_page(self):
        latest = "https://github.com/jemings/CampusLife/releases/latest/download/"
        page = (TOOLS.parent / "apps/guide/index.html").read_text(encoding="utf-8")
        self.assertEqual(guide_ready.Downloads(page).links, [f"{latest}CampusLife-Setup.exe", f"{latest}CampusLife.apk"])


if __name__ == "__main__":
    unittest.main()
