"""Sign the release APK, and say whether a signed one is what may be released (#286 decision 11).

Usage:
  python3 tools/apk_sign.py sign UNSIGNED SHA256 SIGNED KEY_FOLDER
      Sign the APK with that sha256 as SIGNED, with the key in KEYSTORE_BASE64
      and KEYSTORE_PASSWORD. The key is a file only in KEY_FOLDER, which must
      not exist and is removed at the end. Runs nothing but apksigner.
  python3 tools/apk_sign.py check SIGNED VERSION
      Exit 1 unless the recorded certificate, and only that one, signed the
      APK, and it is the release build of VERSION with its icon and licence.
Both need ANDROID_HOME, and a certificate in packaging/android/signing-certificate.sha256.
"""

from __future__ import annotations

import base64
import binascii
import hashlib
import os
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

import apk_check

CERTIFICATE = Path(__file__).resolve().parents[1] / "packaging" / "android" / "signing-certificate.sha256"
KEY_ALIAS = "campuslife"
SHA256 = re.compile(r"[0-9a-f]{64}")
KEY_VARIABLES = ("KEYSTORE_BASE64", "KEYSTORE_PASSWORD")
PUT_THE_KEY_AGAIN = (
    "키를 보관한 폴더로 `python3 tools/signing_key.py upload 폴더`를 실행한 뒤, 이 실행 화면에서 Re-run failed jobs를 누르세요."
)


class Stop(Exception):
    """Why the release does not go on, and what to do."""


def sha256_of(path: Path) -> str:
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def output(name: str, value: str) -> None:
    """For the jobs that follow, when this is a step of a workflow."""
    print(f"{name}={value}")
    if file := os.environ.get("GITHUB_OUTPUT"):
        with open(file, "a", encoding="utf-8") as opened:
            opened.write(f"{name}={value}\n")


def recorded_certificate(file: Path = CERTIFICATE) -> str | None:
    """The one certificate that signs the app; None while there is no key."""
    try:
        lines = file.read_text(encoding="utf-8").splitlines()
    except (OSError, UnicodeDecodeError) as error:
        raise Stop(f"{file}을 읽지 못했습니다: {error}") from None
    held = [line.strip() for line in lines if line.strip() and not line.startswith("#")]
    if held == ["none"]:
        return None
    if len(held) != 1 or not SHA256.fullmatch(held[0]):
        raise Stop(f"{file}에는 인증서의 SHA-256(소문자 16진수 64자) 하나나 none이 있어야 합니다. git 이력에서 옛 내용을 되살리세요.")
    return held[0]


def certificate_to_expect() -> str:
    certificate = recorded_certificate()
    if certificate is None:
        raise Stop(
            f"Android 서명 키가 아직 없습니다({CERTIFICATE.name}이 none입니다). 소유자가 #289의 순서대로 "
            "`python3 tools/signing_key.py make`를 실행하고, 바뀐 이 파일을 main에 넣은 뒤 다시 실행하세요."
        )
    return certificate


def apksigner(*arguments: str | Path, environment: dict[str, str] | None = None) -> subprocess.CompletedProcess[str]:
    tool = apk_check.newest_aapt2().with_name("apksigner")
    return subprocess.run(
        [tool, *arguments], stdin=subprocess.DEVNULL, capture_output=True, text=True, encoding="utf-8", errors="replace", env=environment
    )


def signature_problems(apk: Path, certificate: str) -> list[str]:
    """Judged for every Android version from the APK's own minSdk on, as apksigner does unless told otherwise."""
    verified = apksigner("verify", "--verbose", "--print-certs", apk)
    if verified.returncode != 0:
        return [f"서명이 맞지 않습니다: {(verified.stdout + verified.stderr).strip()}"]
    signers = re.findall(r"^Number of signers: (\d+)$", verified.stdout, re.MULTILINE)
    found = set(re.findall(r"certificate SHA-256 digest: ([0-9a-f]{64})$", verified.stdout, re.MULTILINE))
    wrong = []
    if signers != ["1"]:
        wrong.append(f"서명한 키가 하나가 아닙니다(apksigner가 말한 수: {', '.join(signers) or '없음'})")
    if found != {certificate}:
        wrong.append(f"서명한 인증서가 {', '.join(sorted(found)) or '없음'}인데, {CERTIFICATE.name}에는 {certificate}라고 적혀 있습니다")
    return wrong


def sign(unsigned: Path, sha256: str, signed: Path, key_folder: Path) -> None:
    certificate = certificate_to_expect()
    if missing := [name for name in KEY_VARIABLES if not os.environ.get(name)]:
        raise Stop(f"environment `release`의 secret(ANDROID_{', ANDROID_'.join(missing)})이 비어 있습니다. {PUT_THE_KEY_AGAIN}")
    if not unsigned.is_file() or sha256_of(unsigned) != sha256:
        raise Stop(f"{unsigned.name}이 android 검사를 통과한 파일(sha256 {sha256 or '없음'})이 아닙니다. 서명하지 않았습니다. 처음부터 다시 실행하세요.")
    if apk_check.is_signed(unsigned):
        raise Stop(f"{unsigned.name}에 이미 서명이 있습니다. Gradle은 키 없이 빌드해야 하므로 apps/android의 빌드 설정에서 서명을 빼세요.")
    try:
        keystore = base64.b64decode(os.environ["KEYSTORE_BASE64"], validate=True)
    except binascii.Error:
        raise Stop(f"secret ANDROID_KEYSTORE_BASE64를 읽지 못했습니다. {PUT_THE_KEY_AGAIN}") from None
    key_folder.mkdir(mode=0o700)
    try:
        key = key_folder / "key"
        key.touch(mode=0o600)
        key.write_bytes(keystore)
        environment = {name: value for name, value in os.environ.items() if name != "KEYSTORE_BASE64"}
        ran = apksigner(
            "sign", "--ks", key, "--ks-key-alias", KEY_ALIAS, "--ks-pass", "env:KEYSTORE_PASSWORD",
            "--v4-signing-enabled", "false", "--out", signed, unsigned, environment=environment,
        )
    finally:
        shutil.rmtree(key_folder)
    if ran.returncode != 0:
        signed.unlink(missing_ok=True)
        raise Stop(f"apksigner가 서명하지 못했습니다. 키나 암호가 틀렸을 수 있습니다. {PUT_THE_KEY_AGAIN}\n{ran.stderr.strip()}")
    if wrong := signature_problems(signed, certificate):
        signed.unlink()
        raise Stop(f"서명한 파일을 버렸습니다. {'. '.join(wrong)}. {PUT_THE_KEY_AGAIN}")
    output("sha256", sha256_of(signed))


def holds_the_apache_licence(apk: Path) -> bool:
    """The licence of the libraries in the app; whoever gets the APK must get its text."""
    with zipfile.ZipFile(apk) as opened:
        texts = (opened.read(name) for name in opened.namelist() if re.fullmatch(r"META-INF/(.+/)?LICENSE(\.txt)?", name))
        return any(b"Apache License" in text and b"END OF TERMS AND CONDITIONS" in text for text in texts)


def check(apk: Path, version: str) -> None:
    wrong = signature_problems(apk, certificate_to_expect())
    badging = subprocess.run([apk_check.newest_aapt2(), "dump", "badging", apk], capture_output=True, text=True, encoding="utf-8", errors="replace")
    # The signature is judged above: apk_check wants none.
    wrong += apk_check.problems(badging.stdout, signed=False, version=version)
    if not zipfile.is_zipfile(apk) or not holds_the_apache_licence(apk):
        wrong.append("Apache License 2.0의 글이 없습니다")
    if wrong:
        raise Stop(f"{apk.name}은 {version}으로 낼 수 있는 파일이 아닙니다. 올리지 않았습니다.\n" + "\n".join(f"- {each}" for each in wrong))
    print(f"{apk.name}: {version}, 적어 둔 인증서 하나로 서명됨")


def main(argv: list[str]) -> int:
    try:
        match argv:
            case ["sign", unsigned, sha256, signed, key_folder]:
                sign(Path(unsigned), sha256, Path(signed), Path(key_folder))
            case ["check", signed, version]:
                check(Path(signed), version)
            case _:
                print(__doc__, file=sys.stderr)
                return 2
    except Stop as stop:
        print(f"멈춤: {stop}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
