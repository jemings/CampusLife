"""The program as the release workflow starts it, on a small real APK, with keys that live for one test."""

import base64
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path

import apk_check
import apk_sign

TOOLS = Path(__file__).resolve().parent
MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="campuslife.android">
<application android:label="CampusLife" android:icon="@drawable/icon" android:hasCode="false"/></manifest>"""
ICON = """<vector xmlns:android="http://schemas.android.com/apk/res/android" android:width="24dp" android:height="24dp"
android:viewportWidth="24" android:viewportHeight="24"><path android:fillColor="#6750A4" android:pathData="M0,0h24v24z"/></vector>"""
LICENCES = {
    "META-INF/androidx/a/LICENSE.txt": "Apache License, Version 2.0 ... END OF TERMS AND CONDITIONS",
    **{name: (TOOLS.parent / "apps/android/app/src/main/resources" / name).read_text(encoding="utf-8") for name in apk_check.LICENCES},
}
PASSWORD = "only-for-this-test"
CLIENT_SECRET = "a-client-secret-only-for-this-test"

SDK = os.environ.get("ANDROID_HOME")
if os.environ.get("CAMPUSLIFE_REQUIRE_ANDROID_SDK") == "1" and not SDK:
    raise RuntimeError("ANDROID_HOME is not set, and this run must not skip the tests with the real apksigner")


def run(*command, **more) -> subprocess.CompletedProcess:
    return subprocess.run([str(part) for part in command], capture_output=True, text=True, **more)


def ok(*command) -> str:
    finished = run(*command)
    if finished.returncode != 0:
        raise AssertionError(finished.stdout + finished.stderr)
    return finished.stdout


@unittest.skipUnless(SDK, "needs the Android SDK (ANDROID_HOME) and a JDK")
class SignedApkTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        folder = tempfile.TemporaryDirectory()
        cls.addClassCleanup(folder.cleanup)
        cls.made = Path(folder.name)
        cls.keys = {name: cls.key(name) for name in ("right", "other")}
        cls.apk = cls.small_apk("1.2.3")

    @classmethod
    def key(cls, name: str) -> tuple[Path, str]:
        """A keystore and the SHA-256 of its certificate."""
        store = cls.made / name
        ok("keytool", "-genkeypair", "-keystore", store, "-storetype", "PKCS12", "-storepass", PASSWORD, "-alias", apk_sign.KEY_ALIAS,
           "-keyalg", "RSA", "-keysize", "2048", "-validity", "2", "-dname", f"CN={name}")
        said = ok("keytool", "-J-Duser.language=en", "-list", "-v", "-keystore", store, "-storepass", PASSWORD)
        return store, re.search(r"SHA256: ([0-9A-F:]+)", said).group(1).replace(":", "").lower()

    @classmethod
    def small_apk(cls, version: str, *, licences: dict[str, str] = LICENCES) -> Path:
        folder = Path(tempfile.mkdtemp(dir=cls.made))
        (folder / "res/drawable").mkdir(parents=True)
        (folder / "res/drawable/icon.xml").write_text(ICON)
        (folder / "AndroidManifest.xml").write_text(MANIFEST)
        aapt2, apk = apk_check.newest_aapt2(), folder / "app-release-unsigned.apk"
        ok(aapt2, "compile", "--dir", folder / "res", "-o", folder / "res.zip")
        ok(aapt2, "link", "-o", apk, "-I", Path(SDK, "platforms/android-36/android.jar"), "--manifest", folder / "AndroidManifest.xml",
           "--min-sdk-version", "31", "--target-sdk-version", "36", "--version-name", version,
           "--version-code", str(apk_check.version_code(version)), folder / "res.zip")
        with zipfile.ZipFile(apk, "a") as opened:
            for name, text in licences.items():
                opened.writestr(name, text)
        return apk

    def setUp(self):
        self.folder = Path(tempfile.mkdtemp(dir=self.made))
        shutil.copytree(TOOLS, self.folder / "tools", ignore=shutil.ignore_patterns("fixtures", "__pycache__"))
        (self.folder / "packaging/android").mkdir(parents=True)
        self.records(self.keys["right"][1])
        real = apk_check.newest_aapt2().parent
        self.sdk, self.commands = self.folder / "sdk", self.folder / "commands"
        self.seen = self.folder / "seen"
        (self.sdk / "build-tools/1.0.0").mkdir(parents=True)
        (self.sdk / "build-tools/1.0.0/aapt2").symlink_to(real / "aapt2")
        (self.sdk / "build-tools/1.0.0/apksigner").write_text(f"""#!/bin/sh
echo "$@" >> "{self.commands}"
[ "$1" != sign ] || {{ stat -c %a "{self.folder}/signing-key" "{self.folder}/signing-key/key"; env | grep -oE "^(KEYSTORE_BASE64|GH_APP_CLIENT_SECRET)"; }} >> "{self.seen}"
exec "{real}/apksigner" "$@"
""")
        (self.sdk / "build-tools/1.0.0/apksigner").chmod(0o755)
        self.signed, self.key_folder, self.outputs = self.folder / "CampusLife.apk", self.folder / "signing-key", self.folder / "outputs"

    def records(self, certificate: str) -> None:
        (self.folder / "packaging/android/signing-certificate.sha256").write_text(f"# a comment\n{certificate}\n")

    def program(self, *arguments, **environment) -> subprocess.CompletedProcess:
        return run(sys.executable, self.folder / "tools/apk_sign.py", *arguments, env={**os.environ, "GITHUB_OUTPUT": str(self.outputs), "ANDROID_HOME": str(self.sdk), **environment})

    def sign(self, key: str = "right", apk: Path | None = None, *, sha256: str | None = None, **environment) -> subprocess.CompletedProcess:
        secrets = {"KEYSTORE_BASE64": base64.b64encode(self.keys[key][0].read_bytes()).decode(), "KEYSTORE_PASSWORD": PASSWORD, "GH_APP_CLIENT_SECRET": CLIENT_SECRET}
        apk = apk or self.apk
        ran = self.program("sign", apk, sha256 or apk_sign.sha256_of(apk), self.signed, self.key_folder, **{**secrets, **environment})
        self.assertFalse(self.key_folder.exists(), "the key is still on the disk")
        commands = self.commands.read_text() if self.commands.exists() else ""
        for secret in secrets.values():
            self.assertNotIn(secret, ran.stdout + ran.stderr + commands)
        return ran

    def by_hand(self, *signers: str, apk: Path | None = None, options: tuple[str, ...] = ()) -> Path:
        """Signed by apksigner without the program, but with the client secret in it."""
        released = shutil.copyfile(apk or self.apk, self.folder / "released.apk")
        with zipfile.ZipFile(released, "a") as opened:
            opened.writestr(apk_sign.CLIENT_SECRET_ENTRY, CLIENT_SECRET)
        each = [part for name in signers for part in ("--next-signer", "--ks", self.keys[name][0], "--ks-pass", f"pass:{PASSWORD}", "--v1-signer-name", name)][1:]
        ok(apk_check.newest_aapt2().with_name("apksigner"), "sign", *each, *options, "--out", self.signed, released)
        return self.signed

    def assertStops(self, ran: subprocess.CompletedProcess, *said: str) -> None:
        self.assertEqual(ran.returncode, 1, ran.stdout + ran.stderr)
        for each in said:
            self.assertIn(each, ran.stderr)
        self.assertNotIn("Traceback", ran.stderr)

    def test_an_apk_signed_with_the_recorded_key_passes_the_check(self):
        signed = self.sign()
        self.assertEqual(signed.returncode, 0, signed.stderr)
        self.assertEqual(self.outputs.read_text(), f"sha256={apk_sign.sha256_of(self.signed)}\n")
        checked = self.program("check", self.signed, "1.2.3")
        self.assertEqual(checked.returncode, 0, checked.stderr)

    def test_only_the_one_who_signs_can_read_the_key_and_apksigner_gets_it_as_that_file_only(self):
        self.assertEqual(self.sign().returncode, 0)
        self.assertEqual(self.seen.read_text().split(), ["700", "600"])

    def test_another_key_stops_the_signing_and_leaves_no_apk(self):
        self.assertStops(self.sign("other"), "인증서", self.keys["other"][1], "signing_key.py upload")
        self.assertFalse(self.signed.exists())

    def test_a_wrong_password_an_empty_secret_and_a_broken_one_stop_the_signing(self):
        self.assertStops(self.sign(KEYSTORE_PASSWORD="another"), "암호", "signing_key.py upload")
        self.assertStops(self.sign(KEYSTORE_PASSWORD=""), "ANDROID_KEYSTORE_PASSWORD")
        self.assertStops(self.sign(KEYSTORE_BASE64=""), "ANDROID_KEYSTORE_BASE64")
        for broken in ("%%%", "키"):
            self.assertStops(self.sign(KEYSTORE_BASE64=broken), "ANDROID_KEYSTORE_BASE64", "signing_key.py upload")
        self.assertFalse(self.signed.exists())

    def test_the_client_secret_is_in_the_signed_apk_and_in_no_other(self):
        before = self.apk.read_bytes()
        ran = self.sign(GH_APP_CLIENT_SECRET=f"{CLIENT_SECRET}\n")
        self.assertEqual(ran.returncode, 0, ran.stderr)
        with zipfile.ZipFile(self.signed) as opened:
            self.assertEqual(opened.read("assets/github-app-secret").decode(), CLIENT_SECRET)
        self.assertEqual(self.apk.read_bytes(), before)
        self.assertEqual(self.outputs.read_text(), f"sha256={apk_sign.sha256_of(self.signed)}\n")

    def test_without_the_client_secret_or_with_one_in_the_open_nothing_is_signed(self):
        for broken in ("", " ", "a b", "비밀"):
            self.assertStops(self.sign(GH_APP_CLIENT_SECRET=broken), "GH_APP_CLIENT_SECRET", "docs/RELEASE.md")
        known = shutil.copyfile(self.apk, self.folder / "known.apk")
        with zipfile.ZipFile(known, "a") as opened:
            opened.writestr(apk_sign.CLIENT_SECRET_ENTRY, "x")
        self.assertStops(self.sign(apk=known), "새로 만드세요")
        self.assertFalse(self.signed.exists())

    def test_the_check_refuses_an_apk_that_cannot_connect_github(self):
        ok(apk_check.newest_aapt2().with_name("apksigner"), "sign", "--ks", self.keys["right"][0], "--ks-pass", f"pass:{PASSWORD}", "--out", self.signed, self.apk)
        self.assertStops(self.program("check", self.signed, "1.2.3"), "assets/github-app-secret")

    def test_an_apk_that_is_not_the_one_that_was_checked_is_not_signed(self):
        self.assertStops(self.sign(sha256="0" * 64), "android 검사를 통과한 파일")
        self.assertFalse(self.signed.exists())

    def test_an_apk_that_is_signed_already_is_not_signed_again(self):
        already = shutil.copyfile(self.by_hand("right"), self.folder / "already.apk")
        self.signed.unlink()
        self.assertStops(self.sign(apk=already), "이미 서명")
        self.assertFalse(self.signed.exists())

    def test_without_a_recorded_certificate_nothing_is_signed(self):
        self.records("none")
        self.assertStops(self.sign(), "#289")

    def test_the_check_refuses_an_apk_of_another_key_or_of_two(self):
        self.assertStops(self.program("check", self.by_hand("other"), "1.2.3"), self.keys["other"][1])
        both = ("--v3-signing-enabled", "false")  # scheme v3 has no two signers
        self.assertStops(self.program("check", self.by_hand("right", "other", options=both), "1.2.3"), "하나가 아닙니다")

    def test_the_check_refuses_an_apk_that_another_key_signed_for_newer_phones_only(self):
        """apksigner counts one signer, and names both certificates."""
        lineage, stores = self.folder / "lineage", [("--ks", self.keys[name][0], "--ks-pass", f"pass:{PASSWORD}") for name in ("right", "other")]
        ok(apk_check.newest_aapt2().with_name("apksigner"), "rotate", "--out", lineage, "--old-signer", *stores[0], "--new-signer", *stores[1])
        rotated = self.by_hand("right", "other", options=("--lineage", lineage, "--rotation-min-sdk-version", "33"))
        self.assertStops(self.program("check", rotated, "1.2.3"), self.keys["other"][1])

    def test_the_check_refuses_an_unsigned_a_changed_and_an_old_fashioned_signature(self):
        self.assertStops(self.program("check", self.apk, "1.2.3"), "서명이 맞지 않습니다")
        only_v1 = ("--v1-signing-enabled", "true", "--v2-signing-enabled", "false", "--v3-signing-enabled", "false")
        self.assertStops(self.program("check", self.by_hand("right", options=only_v1), "1.2.3"), "서명이 맞지 않습니다")
        changed = bytearray(self.by_hand("right").read_bytes())
        changed[60] ^= 1
        self.signed.write_bytes(changed)
        self.assertStops(self.program("check", self.signed, "1.2.3"), "서명이 맞지 않습니다")

    def test_the_check_refuses_another_version(self):
        self.assertStops(self.program("check", self.by_hand("right"), "1.2.4"), "versionName", "versionCode")

    def test_the_check_refuses_an_apk_without_the_licences_of_its_libraries(self):
        without = self.small_apk("1.2.3", licences={})
        self.assertStops(self.program("check", self.by_hand("right", apk=without), "1.2.3"), "Apache License", *apk_check.LICENCES)


class ClientSecretTest(unittest.TestCase):
    def test_the_app_reads_the_secret_where_it_is_put(self):
        ground = (TOOLS.parent / "apps/android/app/src/main/kotlin/campuslife/android/github/GitHubGround.kt").read_text(encoding="utf-8")
        self.assertIn(f'const val SECRET = "{apk_sign.CLIENT_SECRET_ENTRY.removeprefix("assets/")}"', ground)


class RecordedCertificateTest(unittest.TestCase):
    def read(self, text: str) -> str | None:
        with tempfile.TemporaryDirectory() as folder:
            file = Path(folder, "certificate")
            file.write_text(text, encoding="utf-8")
            return apk_sign.recorded_certificate(file)

    def test_one_certificate_or_the_word_none(self):
        self.assertIsNone(self.read("# why\nnone\n"))
        self.assertEqual(self.read(f"# why\n{'ab' * 32}\n"), "ab" * 32)

    def test_anything_else_stops(self):
        for text in ("", "# why\n", "ab\n", f"{'AB' * 32}\n", f"{'ab' * 32}\n{'cd' * 32}\n", f"none\n{'ab' * 32}\n"):
            with self.subTest(text=text), self.assertRaises(apk_sign.Stop):
                self.read(text)

    def test_the_file_of_this_repository_can_be_read(self):
        apk_sign.recorded_certificate()


if __name__ == "__main__":
    unittest.main()
