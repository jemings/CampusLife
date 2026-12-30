import contextlib
import io
import os
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

from apk_check import LICENCES, is_signed, licence_problems, main, problems, version_code

RESOURCES = Path(__file__).resolve().parents[1] / "apps/android/app/src/main/resources"
APACHE = "Apache License\nVersion 2.0\n...\nEND OF TERMS AND CONDITIONS\n"
TEXTS = {"META-INF/androidx/a/LICENSE.txt": APACHE, **{name: (RESOURCES / name).read_text(encoding="utf-8") for name in LICENCES}}

RELEASE = """\
package: name='campuslife.android' versionCode='1002003' versionName='1.2.3' platformBuildVersionName='16' platformBuildVersionCode='36' compileSdkVersion='36' compileSdkVersionCodename='16'
minSdkVersion:'31'
targetSdkVersion:'36'
application-label:'CampusLife'
application-icon-160:'res/BW.xml'
application: label='CampusLife' icon='res/BW.xml'
launchable-activity: name='campuslife.android.MainActivity'  label='' icon=''
"""


class ProblemsTest(unittest.TestCase):
    def found(self, badging: str, signed: bool = False) -> list[str]:
        return problems(badging, signed, "1.2.3")

    def test_the_release_apk_as_it_should_be_has_none(self):
        self.assertEqual(self.found(RELEASE), [])

    def test_each_thing_that_is_wrong_is_named(self):
        cases = {
            "applicationId": RELEASE.replace("name='campuslife.android'", "name='campuslife.android.debug'"),
            "versionName": RELEASE.replace("versionName='1.2.3'", "versionName='1.2.2'"),
            "versionCode": RELEASE.replace("versionCode='1002003'", "versionCode='1'"),
            "debuggable": RELEASE + "application-debuggable\n",
            "icon": RELEASE.replace("icon='res/BW.xml'", "icon=''"),
        }
        for what, badging in cases.items():
            with self.subTest(what=what):
                (problem,) = self.found(badging)
                self.assertIn(what, problem)

    def test_a_signature_is_a_problem(self):
        (problem,) = self.found(RELEASE, signed=True)
        self.assertIn("signed", problem)

    def test_an_answer_that_is_not_badging_is_no_pass(self):
        self.assertTrue(self.found(""))


class VersionCodeTest(unittest.TestCase):
    def test_it_orders_versions(self):
        self.assertEqual([version_code(v) for v in ("0.1.0", "0.1.1", "0.2.0", "1.0.0")], [1_000, 1_001, 2_000, 1_000_000])


class SignatureTest(unittest.TestCase):
    def apk(self, *names: str, block: bytes = b"") -> Path:
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        path = Path(folder.name) / "app.apk"
        with zipfile.ZipFile(path, "w") as out:
            for name in ("classes.dex", *names):
                out.writestr(name, b"x")
            # Android's signing block (v2 and later) stands right before the central directory.
            out.fp.seek(out.start_dir)
            out.fp.write(block)
            out.start_dir = out.fp.tell()
        return path

    def test_an_apk_without_a_signature(self):
        self.assertFalse(is_signed(self.apk("META-INF/services/x.Y", "META-INF/androidx.core_core.version")))

    def test_a_jar_signature_of_scheme_v1(self):
        for name in ("META-INF/CERT.RSA", "META-INF/A.EC", "META-INF/A.DSA", "META-INF/CERT.SF"):
            with self.subTest(name=name):
                self.assertTrue(is_signed(self.apk(name)))

    def test_a_signing_block_of_scheme_v2_or_later(self):
        self.assertTrue(is_signed(self.apk(block=b"\x18" + b"\0" * 15 + b"APK Sig Block 42")))


class LicenceTest(unittest.TestCase):
    def found(self, texts: dict[str, str]) -> list[str]:
        with tempfile.TemporaryDirectory() as folder:
            apk = Path(folder, "app.apk")
            with zipfile.ZipFile(apk, "w") as out:
                for name, text in texts.items():
                    out.writestr(name, text)
            return licence_problems(apk)

    def test_the_texts_of_this_repository_are_all_there(self):
        self.assertEqual(self.found(TEXTS), [])
        self.assertEqual({f"META-INF/licenses/{file.name}" for file in (RESOURCES / "META-INF/licenses").iterdir()}, set(LICENCES))

    def test_each_text_that_is_missing_or_cut_off_is_named(self):
        for name, text in TEXTS.items():
            said = "Apache License 2.0" if text == APACHE else name
            half = len(text) // 2
            for how, texts in {"missing": {}, "without its end": {name: text[:half]}, "without its start": {name: text[half:]}}.items():
                with self.subTest(name=name, how=how):
                    (problem,) = self.found({**{other: held for other, held in TEXTS.items() if other != name}, **texts})
                    self.assertIn(said, problem)


class MainTest(unittest.TestCase):
    """The whole script, with an aapt2 that prints a file: its exit code is what CI's step goes by."""

    def exit_code(self, badging: str = RELEASE, version: str = "1.2.3", signed: bool = False, texts: dict[str, str] = TEXTS) -> int:
        with tempfile.TemporaryDirectory() as folder:
            apk = Path(folder, "app.apk")
            with zipfile.ZipFile(apk, "w") as out:
                out.writestr("META-INF/CERT.RSA" if signed else "classes.dex", b"x")
                for name, text in texts.items():
                    out.writestr(name, text)
            Path(folder, "badging").write_text(badging, encoding="utf-8")
            for name, does in {"9.0.0": "exit 3", "36.0.0": f"cat '{folder}/badging'"}.items():
                aapt2 = Path(folder, "build-tools", name, "aapt2")
                aapt2.parent.mkdir(parents=True)
                aapt2.write_text(f"#!/bin/sh\n{does}\n")
                aapt2.chmod(0o755)
            quiet = io.StringIO()
            with mock.patch.dict(os.environ, ANDROID_HOME=folder), contextlib.redirect_stdout(quiet), contextlib.redirect_stderr(quiet):
                return main([str(apk), version])

    def test_the_release_apk_as_it_should_be_passes(self):
        self.assertEqual(self.exit_code(), 0)

    def test_what_is_wrong_fails(self):
        self.assertEqual(self.exit_code(version="1.2.4"), 1)
        self.assertEqual(self.exit_code(RELEASE + "application-debuggable\n"), 1)
        self.assertEqual(self.exit_code(texts={}), 1)

    def test_a_signed_apk_fails(self):
        self.assertEqual(self.exit_code(signed=True), 1)


if __name__ == "__main__":
    unittest.main()
