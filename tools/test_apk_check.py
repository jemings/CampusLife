import tempfile
import unittest
import zipfile
from pathlib import Path

from apk_check import is_signed, problems, version_code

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


if __name__ == "__main__":
    unittest.main()
