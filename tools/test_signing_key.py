"""The owner's script as they run it, in a copy of what it needs of the repository, with keys that live for one test."""

import base64
import json
import os
import re
import shlex
import shutil
import signal
import stat
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

import apk_sign
import signing_key

TOOLS = Path(__file__).resolve().parent
HAS_JDK = shutil.which("keytool") and shutil.which("jarsigner")
if os.environ.get("CAMPUSLIFE_REQUIRE_ANDROID_SDK") == "1" and not HAS_JDK:
    raise RuntimeError("there is no JDK on the PATH, and this run must not skip the tests with a real key")


@unittest.skipUnless(HAS_JDK, "needs the keytool and the jarsigner of a JDK")
class SigningKeyTest(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.home = Path(folder.name)
        self.checkout = self.home / "CampusLife"
        shutil.copytree(TOOLS, self.checkout / "tools", ignore=shutil.ignore_patterns("fixtures", "__pycache__"))
        (self.checkout / "packaging/android").mkdir(parents=True)
        (self.checkout / ".git").mkdir()
        self.recorded = self.checkout / "packaging/android/signing-certificate.sha256"
        self.recorded.write_text("# a comment about none\nnone\n")
        (self.home / "bin").mkdir()
        shutil.copy(TOOLS / "fixtures/gh.py", self.home / "bin/gh")
        (self.home / "bin/gh").chmod(0o755)
        for tool in ("keytool", "jarsigner"):
            (self.home / "bin" / tool).write_text(f'#!/bin/sh\necho "$@" >> "{self.home}/commands"\nexec "{shutil.which(tool)}" "$@"\n')
            (self.home / "bin" / tool).chmod(0o755)
        self.state = self.home / "bin/github.json"
        self.github()
        self.folder = self.home / "campuslife-signing-key"
        self.said = ""

    def github(self, **more) -> None:
        self.state.write_text(json.dumps({
            "environment": None, "branches": [], "secrets": {}, "permission": "ADMIN", "fails": [], "calls": [], "releases": [], "tags": [], **more,
        }))

    def now(self) -> dict:
        return json.loads(self.state.read_text())

    def script(self, *arguments, answers: str | None = "", **environment) -> subprocess.CompletedProcess:
        """answers: what is typed at the questions; None presses Ctrl-C at the first."""
        outside = {name: value for name, value in os.environ.items() if name not in ("GITHUB_ACTIONS", "PYTHONPATH")}
        with subprocess.Popen(
            [sys.executable, self.checkout / "tools/signing_key.py", *map(str, arguments)], stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, env={**outside, "HOME": str(self.home), "PATH": f"{self.home / 'bin'}:{outside['PATH']}", **environment},
        ) as running:
            shown = ""
            if answers is None:
                while not shown.endswith("[y/N] ") and (read := running.stdout.read(1)):
                    shown += read
                running.send_signal(signal.SIGINT)
            out, err = running.communicate(answers)
        ran = subprocess.CompletedProcess(running.args, running.returncode, shown + out, err)
        self.said += ran.stdout + ran.stderr
        self.assertNotIn("Traceback", ran.stderr)
        return ran

    def made(self) -> str:
        """The certificate of a key that was made and put into GitHub."""
        ran = self.script("make", answers="y\n")
        self.assertEqual(ran.returncode, 0, ran.stderr)
        return apk_sign.recorded_certificate(self.recorded)

    def password(self) -> str:
        return (self.folder / signing_key.PASSWORD).read_text().strip().removeprefix("storePassword=")

    def assertStops(self, ran: subprocess.CompletedProcess, *said: str) -> None:
        self.assertEqual(ran.returncode, 1, ran.stdout + ran.stderr)
        for each in said:
            self.assertIn(each, ran.stderr)

    def test_it_makes_a_key_records_its_certificate_and_puts_it_into_the_guarded_environment(self):
        certificate = self.made()

        held = subprocess.run(
            ["keytool", "-J-Duser.language=en", "-list", "-v", "-keystore", self.folder / signing_key.KEYSTORE, "-storepass:env", "P"],
            env={**os.environ, "P": self.password()}, capture_output=True, text=True, check=True,
        ).stdout
        self.assertEqual(re.search(r"SHA256: ([0-9A-F:]+)", held).group(1).replace(":", "").lower(), certificate)
        self.assertIn("4096-bit RSA", held)
        self.assertIn("Owner: CN=CampusLife\n", held)
        self.assertEqual(held.count("Alias name: "), 1)
        self.assertEqual({path.name for path in self.folder.iterdir()}, {signing_key.KEYSTORE, signing_key.PASSWORD, signing_key.README})
        for path in (self.folder, self.folder / signing_key.KEYSTORE, self.folder / signing_key.PASSWORD):
            self.assertEqual(stat.S_IMODE(path.stat().st_mode) & 0o077, 0, path)

        github = self.now()
        self.assertEqual(github["branches"], [["main", "branch"]])
        self.assertEqual(github["environment"]["protection_rules"][0]["reviewers"], [{"type": "User", "reviewer": {"id": 5, "type": "User"}}])
        self.assertFalse(github["environment"]["protection_rules"][0]["prevent_self_review"], "one owner could then approve nothing")
        keystore = base64.b64encode((self.folder / signing_key.KEYSTORE).read_bytes()).decode()
        self.assertEqual(github["secrets"], {
            "ANDROID_KEYSTORE_BASE64": {"value": keystore, "guarded": True}, "ANDROID_KEYSTORE_PASSWORD": {"value": self.password(), "guarded": True},
        })
        commands = (self.home / "commands").read_text() + "\n".join(github["calls"])
        self.assertIn("-genkeypair", commands)
        for secret in (keystore, self.password()):
            self.assertNotIn(secret, self.said + commands)
        self.assertIn("업데이트할 수 없습니다", self.said)
        self.assertIn("USB", self.said)
        self.assertEqual([path.name for path in self.home.iterdir() if "signing-key" in path.name], [self.folder.name])

    def test_a_key_that_is_there_is_never_replaced(self):
        certificate = self.made()
        before = (self.folder / signing_key.KEYSTORE).read_bytes()
        self.assertStops(self.script("make", answers="y\n"), "덮어쓰지 않습니다", "upload")
        self.assertStops(self.script("make", self.home / "another", answers="y\n"), "키가 이미 있습니다")
        self.recorded.write_text("none\n")
        self.assertStops(self.script("make", self.home / "another", answers="y\n"), "ANDROID_KEYSTORE_BASE64", "이미 있습니다")
        self.assertFalse((self.home / "another").exists())
        self.assertEqual((self.folder / signing_key.KEYSTORE).read_bytes(), before)
        self.assertEqual(self.script("upload", self.folder, answers="y\n").returncode, 0)
        self.assertEqual(apk_sign.recorded_certificate(self.recorded), certificate)

    def test_a_no_changes_nothing_at_github_and_says_how_to_do_it_by_hand_and_go_on(self):
        self.assertStops(self.script("make", answers="n\n"), "Required reviewers", "make를 다시 하지 말고", f"upload {self.folder}")
        self.assertEqual((self.now()["environment"], self.now()["secrets"]), (None, {}))
        ran = self.script("upload", self.folder, answers="y\n")
        self.assertEqual(ran.returncode, 0, ran.stderr)
        self.assertEqual(set(self.now()["secrets"]), set(signing_key.SECRETS))

    def test_a_no_leaves_the_certificate_file_as_it_was(self):
        """The folder may be the wrong one, and nobody looks at the file again after a no."""
        self.assertStops(self.script("make", answers="n\n"))
        self.recorded.write_text("none\n")
        self.assertStops(self.script("upload", self.folder, answers="n\n"), "바꾸지 않았고")
        self.assertEqual(self.recorded.read_text(), "none\n")
        self.github(environment={"protection_rules": [], "deployment_branch_policy": None}, secrets={"ANDROID_KEYSTORE_BASE64": {}})
        self.assertStops(self.script("upload", self.folder, answers="n\n"), "바꾸지 않았습니다")
        self.assertEqual(self.recorded.read_text(), "none\n")

    def assertGoesOnWith(self, ran: subprocess.CompletedProcess, folder: Path) -> None:
        """The command on the screen, typed as it stands, finishes the work and says what the owner still has to do."""
        self.assertStops(ran, "make를 다시 하지 말고")
        command = shlex.split(re.search(r"`python3 tools/signing_key.py (.+?)`", ran.stderr)[1])
        finished = self.script(*command, answers="y\ny\n")
        self.assertEqual(finished.returncode, 0, finished.stderr)
        self.assertRegex(apk_sign.recorded_certificate(self.recorded), "^[0-9a-f]{64}$")
        self.assertEqual(set(self.now()["secrets"]), set(signing_key.SECRETS))
        self.assertIn(f"{folder} 폴더를 통째로 USB 메모리 두 개에", finished.stdout)

    def test_a_folder_with_a_space_in_its_name_goes_on_with_the_command_on_the_screen(self):
        self.assertGoesOnWith(self.script("make", self.home / "my key", answers="n\n"), self.home / "my key")
        self.github()
        self.recorded.write_text("none\n")
        self.assertStops(self.script("make", self.home / "my key"), f"upload '{self.home / 'my key'}'")

    def test_ctrl_c_at_a_question_says_how_to_go_on(self):
        self.assertGoesOnWith(self.script("make", answers=None), self.folder)

    def test_a_certificate_file_that_cannot_be_written_says_how_to_go_on(self):
        self.recorded.chmod(0o444)
        ran = self.script("make", answers="y\n")
        self.assertStops(ran, str(self.recorded))
        self.recorded.chmod(0o644)
        self.assertGoesOnWith(ran, self.folder)

    def test_a_place_that_cannot_be_written_or_entered_says_so_and_claims_nothing_of_a_key(self):
        for mode in (0o500, 0o000):
            with self.subTest(mode=oct(mode)):
                closed = self.home / f"closed-{mode}"
                closed.mkdir(mode=mode)
                self.assertStops(self.script("make", closed / "key", answers="y\n"), str(closed), "같은 명령을 다시 실행하세요")

    def test_a_place_where_other_users_can_read_everything_gets_no_key(self):
        """As /mnt/c in WSL, where the mode of a new folder is not heard."""
        (self.home / "deaf").mkdir()
        (self.home / "deaf/sitecustomize.py").write_text(
            "import pathlib\nmkdir = pathlib.Path.mkdir\npathlib.Path.mkdir = lambda self, mode=0o777, **more: (mkdir(self, **more), self.chmod(0o755))[0]\n")
        self.assertStops(self.script("make", answers="y\n", PYTHONPATH=str(self.home / "deaf")), "/mnt/c")
        self.assertFalse(self.folder.exists() or (self.home / "commands").exists())

    def test_a_folder_beside_it_that_may_hold_the_only_key_is_not_spoken_of(self):
        """The name is that of a folder a cut off make leaves, and a copy the owner made can have it too."""
        self.made()
        copy = self.folder.rename(self.home / f".{self.folder.name}-backup")
        before = {path.name: path.read_bytes() for path in copy.iterdir()}
        self.assertEqual(self.script("check", copy).returncode, 0)
        self.recorded.write_text("none\n")
        self.github()
        self.said = ""
        self.made()
        self.assertNotIn(copy.name, self.said)
        self.assertEqual({path.name: path.read_bytes() for path in copy.iterdir()}, before)

    def test_the_folder_on_the_pc_goes_only_after_both_copies_were_checked(self):
        self.made()
        steps = re.findall(r"^\d\. .+$", self.said.partition("이제 할 일")[2], re.MULTILINE)
        self.assertEqual([number for number, step in enumerate(steps, 1) if "지웁니다" in step], [4])
        self.assertIn("두 사본이 온전하면", steps[3])
        self.assertIn("signing_key.py check", steps[1])
        self.assertIn("이미 두 사본이 있으면 2로", steps[0])

    def test_ctrl_c_while_a_folder_is_looked_at_says_nothing_of_its_key(self):
        """It may hold another key than that of this app: nobody has seen it yet."""
        self.made()
        (self.home / "bin/jarsigner").write_text("#!/bin/sh\nkill -INT $PPID\nsleep 5\n")
        for command in ("check", "upload"):
            with self.subTest(command=command):
                ran = self.script(command, self.folder)
                self.assertStops(ran, "Ctrl-C", "같은 명령을 다시 실행하세요")
                self.assertNotIn("잘 있습니다", ran.stderr)

    def test_a_refusal_is_not_taken_for_an_environment_without_a_key(self):
        self.github(fails=["environments/release/secrets"], says="Resource not accessible (HTTP 403)")
        self.assertStops(self.script("make", answers="y\n"), "HTTP 403")
        self.assertFalse(self.folder.exists())

    def test_a_secret_that_did_not_arrive_is_said(self):
        self.github(drops=["ANDROID_KEYSTORE_PASSWORD"])
        self.assertStops(self.script("make", answers="y\n"), "ANDROID_KEYSTORE_PASSWORD이 보이지 않습니다", "make를 다시 하지 말고")

    def test_what_the_environment_has_already_is_kept_or_named_before_it_is_replaced(self):
        self.github(environment={
            "protection_rules": [
                {"id": 1, "type": "required_reviewers", "prevent_self_review": True, "reviewers": []}, {"id": 2, "type": "wait_timer", "wait_timer": 30},
            ], "deployment_branch_policy": {"protected_branches": True, "custom_branch_policies": False},
        })
        self.made()
        self.assertIn("대기 시간 30분은 그대로", self.said)
        self.assertIn("Protected branches", self.said)
        rules = {rule["type"]: rule for rule in self.now()["environment"]["protection_rules"]}
        self.assertEqual(rules["wait_timer"]["wait_timer"], 30)

        for name in signing_key.SECRETS:
            self.assertIn(name, self.now()["secrets"])
        someone_else = {"type": "User", "reviewer": {"login": "someone", "id": 5}}, {"type": "User", "reviewer": {"login": "another", "id": 9}}, {"type": "Team", "reviewer": {"slug": "some-team", "id": 8}}
        self.github(environment={"protection_rules": [{"id": 1, "type": "required_reviewers", "reviewers": someone_else}], "deployment_branch_policy": None})
        self.assertStops(self.script("upload", self.folder, answers="n\n"))
        self.assertIn("승인자 another, some-team를 뺍니다", self.said)

    def test_a_key_whose_certificate_another_one_signed_is_not_this_apps(self):
        self.script("make", answers="n\n")
        environment = {**os.environ, "P": self.password()}
        tool = ["keytool", "-keystore", self.folder / signing_key.KEYSTORE, "-storepass:env", "P"]
        run = lambda *more, given=None: subprocess.run([*tool, *more], env=environment, input=given, capture_output=True, check=True).stdout
        run("-genkeypair", "-alias", "authority", "-keyalg", "RSA", "-dname", "CN=authority", "-ext", "bc:c")
        request = run("-certreq", "-alias", apk_sign.KEY_ALIAS)
        run("-importcert", "-noprompt", "-alias", apk_sign.KEY_ALIAS, given=run("-gencert", "-rfc", "-alias", "authority", given=request))
        self.assertStops(self.script("check", self.folder), "하나가 아니라 2개")

    def test_an_environment_that_stays_open_gets_no_key(self):
        self.github(branches=[["main", "branch"], ["fix", "branch"]])
        self.assertStops(self.script("make", answers="y\n"), "main 하나", "키를 넣지 않았습니다")
        self.assertEqual(self.now()["secrets"], {})

    def test_the_secrets_that_are_there_are_replaced_only_after_a_yes(self):
        self.made()
        state = self.now()
        state["secrets"]["ANDROID_KEYSTORE_PASSWORD"]["value"] = "old"
        self.state.write_text(json.dumps(state))
        self.assertStops(self.script("upload", self.folder), "바꾸지 않았습니다")
        self.assertEqual(self.now()["secrets"]["ANDROID_KEYSTORE_PASSWORD"]["value"], "old")

    def test_a_copy_is_checked_against_the_recorded_certificate(self):
        self.made()
        copy = Path(shutil.copytree(self.folder, self.home / "usb"))
        ran = self.script("check", copy)
        self.assertEqual(ran.returncode, 0, ran.stderr)
        self.assertIn("온전합니다", ran.stdout)

        (copy / signing_key.PASSWORD).write_text("storePassword=another\n")
        self.assertStops(self.script("check", copy), "다른 사본")
        (copy / signing_key.PASSWORD).unlink()
        self.assertStops(self.script("check", copy), signing_key.PASSWORD)
        self.recorded.write_text("ab" * 32 + "\n")
        self.assertStops(self.script("check", self.folder), "이 앱의 키가 아닙니다")
        self.assertStops(self.script("upload", self.folder, answers="y\ny\n"), "이 앱의 키가 아닙니다")

    def test_what_is_not_there_is_said_before_anything_is_made(self):
        only = self.home / "only"
        only.mkdir()
        for tool in ("git", "gh"):
            (only / tool).symlink_to(shutil.which(tool) or "/bin/true")
        self.assertStops(self.script("make", PATH=str(only)), "keytool, jarsigner", "sudo apt install openjdk-21-jdk-headless")
        self.assertStops(self.script("make", self.checkout / "key"), "git 저장소 안")
        self.assertStops(self.script("make", GITHUB_ACTIONS="true"), "GitHub Actions에서 만들지 않습니다")
        self.github(permission="WRITE")
        self.assertStops(self.script("make"), "소유자")
        self.assertFalse(self.folder.exists() or (self.checkout / "key").exists())


if __name__ == "__main__":
    unittest.main()
