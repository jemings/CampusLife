"""The owner's script as they run it, in a copy of what it needs of the repository, with keys that live for one test."""

import base64
import json
import os
import re
import shutil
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

    def script(self, *arguments, answers: str = "", **environment) -> subprocess.CompletedProcess:
        outside = {name: value for name, value in os.environ.items() if name not in ("GITHUB_ACTIONS", "PYTHONPATH")}
        ran = subprocess.run(
            [sys.executable, self.checkout / "tools/signing_key.py", *map(str, arguments)], input=answers, capture_output=True, text=True,
            env={**outside, "HOME": str(self.home), "PATH": f"{self.home / 'bin'}:{outside['PATH']}", **environment},
        )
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
