"""The key that signs the Android app, made once by the owner on their own PC (#289).

Usage (WSL or Linux, from a checkout of the repository; needs a JDK and a gh that is logged in):
  python3 tools/signing_key.py make [FOLDER]    make the key in FOLDER (~/campuslife-signing-key), then upload
  python3 tools/signing_key.py upload FOLDER    guard the environment `release` and put the key into its secrets
  python3 tools/signing_key.py check FOLDER     does a copy of FOLDER still sign as the recorded certificate?
"""

from __future__ import annotations

import base64
import hashlib
import json
import os
import re
import secrets
import shlex
import shutil
import ssl
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

from apk_sign import CERTIFICATE, KEY_ALIAS, KEY_VARIABLES, Stop, recorded_certificate
from release import ENVIRONMENT, ROOT, Refused, ask, environment_problems

DEFAULT_FOLDER = Path.home() / "campuslife-signing-key"
KEYSTORE, PASSWORD, README = "campuslife.keystore", "campuslife-keystore.properties", "읽어 주세요.txt"
# https://developer.android.com/build/building-cmdline signs with an RSA key for 10000 days, and
# https://developer.android.com/studio/publish/app-signing wants 25 years or more. 4096 bits and not the 2048 of the
# example: the key of an app cannot be changed for a longer one later without a rotation that every phone must follow.
KEY = ("-keyalg", "RSA", "-keysize", "4096", "-validity", "10000")
SECRETS = tuple(f"ANDROID_{name}" for name in KEY_VARIABLES)
NEEDS = {"keytool": "openjdk-21-jdk-headless", "jarsigner": "openjdk-21-jdk-headless", "git": "git", "gh": "gh"}

ABOUT = f"""CampusLife Android 앱의 서명 키

이 폴더의 두 파일이 함께 있어야 앱에 서명할 수 있습니다.
- {KEYSTORE}: 키
- {PASSWORD}: 키의 암호

둘 중 하나라도 잃으면 이미 설치한 앱을 업데이트할 수 없습니다. 휴대폰에서 앱을 지우고(아직 Hub로 보내지 않은
자료가 함께 사라집니다) 새 키의 앱을 다시 설치해야 합니다. 다시 만들어 줄 수 있는 곳은 없습니다.
이 폴더를 얻은 사람은 이 앱인 척하는 업데이트를 만들 수 있습니다. 이메일, 채팅, 클라우드, git에 올리지 마세요.

사본이 온전한지 보기:       python3 tools/signing_key.py check 이_폴더
GitHub에 키를 다시 넣기:   python3 tools/signing_key.py upload 이_폴더
"""

BY_HAND = f"""직접 하려면 GitHub 저장소의 Settings → Environments에서
  1. New environment를 누르고 이름을 {ENVIRONMENT}로 합니다. 이미 있으면 엽니다.
  2. Required reviewers를 켜고 자신을 넣습니다. Prevent self-review는 끕니다.
  3. Deployment branches and tags를 Selected branches and tags로 하고 Branch main 하나만 넣습니다.
  4. Save protection rules를 누릅니다."""


def step(said: str) -> None:
    print(f"\n== {said}", flush=True)


def agrees(question: str) -> bool:
    try:
        return input(f"{question} [y/N] ").strip().lower() in ("y", "yes")
    except EOFError:
        return False


def run(*command: str | Path, password: str | None = None, told: str | None = None, failed: str) -> str:
    """What it printed. The password goes in KEY_PASSWORD and a secret on standard input: neither is in the command."""
    ran = subprocess.run(
        [str(part) for part in command], input=told or "", capture_output=True, text=True, cwd=ROOT,
        env=os.environ if password is None else {**os.environ, "KEY_PASSWORD": password},
    )
    if ran.returncode != 0:
        raise Stop(f"{failed}\n{(ran.stderr or ran.stdout).strip()}")
    return ran.stdout


def upload_command(folder: Path) -> str:
    return f"`python3 tools/signing_key.py upload {shlex.quote(str(folder))}`"


def upload_again(folder: Path) -> str:
    return f"키는 {folder}에 잘 있습니다. make를 다시 하지 말고 {upload_command(folder)}로 이어 하세요."


def how_to_go_on(command: str, folder: Path) -> str:
    """After Ctrl-C or a file that could not be read or written."""
    if command == "check":
        return "같은 명령을 다시 실행하세요."
    folder = folder.expanduser().resolve()
    return upload_again(folder) if command == "upload" or folder.exists() else "아직 키를 만들지 않았습니다. make를 다시 실행하세요."


def look_for(*tools: str) -> None:
    if os.environ.get("GITHUB_ACTIONS"):
        raise Stop("진짜 키는 GitHub Actions에서 만들지 않습니다. 소유자의 PC에서 실행하세요.")
    if missing := [tool for tool in tools if not shutil.which(tool)]:
        raise Stop(f"{', '.join(missing)}이 없습니다. 먼저 설치하세요: sudo apt install {' '.join(sorted({NEEDS[tool] for tool in missing}))}")


def github() -> str:
    """The repository of this checkout, whose settings the person who runs this may change."""
    said = run("gh", "repo", "view", "--json", "nameWithOwner,viewerPermission", failed="gh로 저장소를 볼 수 없습니다. `gh auth login`을 한 뒤 다시 실행하세요.")
    about = json.loads(said)
    if about["viewerPermission"] != "ADMIN":
        raise Stop(f"{about['nameWithOwner']}의 설정은 소유자만 바꿀 수 있습니다. 소유자의 계정으로 `gh auth login`을 하세요.")
    return about["nameWithOwner"]


def secrets_there(repository: str) -> set[str]:
    try:
        held = ask(f"repos/{repository}/environments/{ENVIRONMENT}/secrets?per_page=100")
    except Refused as refused:
        if refused.missing:
            return set()
        raise
    return {secret["name"] for secret in held["secrets"]} & set(SECRETS)


def certificate_of(folder: Path) -> str:
    """Sign something with the key and the password as they are in the folder, read it back, and say whose signature it is."""
    try:
        password = re.fullmatch(r"storePassword=(\S+)\n", (folder / PASSWORD).read_text(encoding="ascii")).group(1)
        (folder / KEYSTORE).open("rb").close()
    except (OSError, UnicodeDecodeError, AttributeError) as error:
        raise Stop(f"{folder}에 온전한 {KEYSTORE}와 {PASSWORD}가 없습니다: {error}") from None
    with tempfile.TemporaryDirectory() as temporary:
        signed = Path(temporary, "signed.jar")
        with zipfile.ZipFile(signed, "w") as opened:
            opened.writestr("something", "to sign")
        run("jarsigner", "-keystore", folder / KEYSTORE, "-storepass:env", "KEY_PASSWORD", signed, KEY_ALIAS, password=password,
            failed=f"{folder}의 키로 서명하지 못했습니다. 이 폴더는 쓸 수 없습니다. 다른 사본으로 해 보세요.")
        run("jarsigner", "-verify", signed, failed="방금 한 서명이 맞지 않습니다.")
        said = run("keytool", "-printcert", "-rfc", "-jarfile", signed, failed="방금 한 서명을 읽지 못했습니다.")
    certificates = re.findall(r"-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----", said, re.DOTALL)
    if len(certificates) != 1:
        raise Stop(f"방금 한 서명에 인증서가 하나가 아니라 {len(certificates)}개입니다.")
    return hashlib.sha256(ssl.PEM_cert_to_DER_cert(certificates[0])).hexdigest()


def in_a_repository(folder: Path) -> bool:
    return any((parent / ".git").exists() for parent in (folder, *folder.parents))


def make(folder: Path) -> None:
    folder = folder.expanduser().resolve()
    step("1/5 필요한 것과 이미 있는 키를 봅니다")
    unfinished = f".{folder.name}-"
    for left in sorted(folder.parent.iterdir()) if folder.parent.is_dir() else []:
        if left.name.startswith(unfinished):
            print(f"{left}는 앞서 make가 끝나기 전에 끊기면서 남긴 폴더입니다. 그 안의 키는 쓰인 적이 없으니 지워도 됩니다. 이 스크립트는 지우지 않습니다.")
    if folder.exists():
        raise Stop(f"{folder}가 이미 있습니다. 있는 키를 덮어쓰지 않습니다. 그 키를 GitHub에 넣으려면 {upload_command(folder)}를 실행하세요.")
    if recorded_certificate():
        raise Stop(f"{CERTIFICATE.name}에 인증서가 적혀 있으니 키가 이미 있습니다. 새 키로는 설치한 앱을 업데이트할 수 없습니다. 보관한 사본으로 upload를 실행하세요.")
    if in_a_repository(folder):
        raise Stop(f"{folder}는 git 저장소 안입니다. 키를 실수로 커밋할 수 있으니 다른 곳을 정하세요.")
    repository = github()
    if there := secrets_there(repository):
        raise Stop(f"{repository}의 environment `{ENVIRONMENT}`에 {', '.join(sorted(there))}가 이미 있습니다. 앞서 만든 키를 찾아 upload를 실행하세요.")
    print(f"저장소 {repository}, 키를 둘 곳 {folder}")

    step("2/5 키와 암호를 만듭니다. 암호는 보이지 않고 파일에만 남습니다")
    folder.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=folder.parent, prefix=unfinished) as temporary:
        made = Path(temporary, folder.name)
        made.mkdir(mode=0o700)
        if made.stat().st_mode & 0o077:
            raise Stop(f"{folder.parent}에서는 다른 사용자가 파일을 읽지 못하게 할 수 없습니다(/mnt/c 같은 Windows 폴더). 홈 폴더 안을 정하세요.")
        password = secrets.token_urlsafe(24)
        (made / PASSWORD).touch(mode=0o600)
        (made / PASSWORD).write_text(f"storePassword={password}\n", encoding="ascii")
        run("keytool", "-genkeypair", "-keystore", made / KEYSTORE, "-storetype", "PKCS12", "-alias", KEY_ALIAS, *KEY, "-dname", "CN=CampusLife",
            "-storepass:env", "KEY_PASSWORD", password=password, failed="keytool이 키를 만들지 못했습니다.")
        (made / KEYSTORE).chmod(0o600)
        (made / README).write_text(ABOUT, encoding="utf-8")

        step("3/5 만든 키로 서명해 보고 다시 읽습니다")
        certificate = certificate_of(made)
        made.rename(folder)
    print(f"맞습니다. 인증서의 SHA-256: {certificate}")

    step("4/5 인증서의 지문을 저장소에 적습니다. 지문은 비밀이 아닙니다")
    record(certificate)

    step("5/5 GitHub의 environment에 키를 넣습니다")
    try:
        put_into(repository, folder)
    except Stop as stop:
        raise Stop(f"{stop}\n{upload_again(folder)}") from None
    say_what_to_keep(folder)


def record(certificate: str) -> None:
    text = CERTIFICATE.read_text(encoding="utf-8")
    CERTIFICATE.write_text(re.sub(r"^none$", certificate, text, flags=re.MULTILINE), encoding="utf-8")
    print(f"{CERTIFICATE.relative_to(ROOT)}을 바꿨습니다. 이 파일 하나를 커밋해 PR로 main에 넣으세요.")


def say_what_to_keep(folder: Path) -> None:
    step("이제 할 일")
    print(f"""1. {folder} 폴더를 통째로 USB 메모리 두 개에 복사합니다. 이미 두 사본이 있으면 3으로 갑니다. (WSL에서는 explorer.exe로 폴더를 열 수 있습니다)
2. 사본마다 `python3 tools/signing_key.py check 사본_폴더`를 실행해 온전한지 봅니다.
3. USB 둘을 서로 다른 곳에 둡니다. 하나를 잃어도 남도록 하는 것입니다.
4. 두 사본이 온전하면 이 PC에 남은 키 폴더를 지웁니다. USB의 사본은 지우지 않습니다.

키를 잃으면 설치한 앱을 업데이트할 수 없습니다. 휴대폰에서 앱을 지우고(아직 Hub로 보내지 않은 자료가 사라집니다)
다시 설치해야 합니다. GitHub에 넣은 secret은 다시 꺼내 볼 수 없어 사본을 대신하지 못합니다.""")


def stop_unless_recorded(folder: Path, certificate: str) -> None:
    if certificate != (recorded := recorded_certificate()):
        raise Stop(f"{folder}의 키는 이 앱의 키가 아닙니다. 그 인증서는 {certificate}이고, {CERTIFICATE.name}에는 {recorded or 'none'}이 적혀 있습니다.")


def check(folder: Path) -> None:
    certificate = certificate_of(folder)
    stop_unless_recorded(folder, certificate)
    print(f"온전합니다. {folder}의 키로 서명해 보았고, 저장소에 적힌 인증서와 같습니다: {certificate}")


def upload(folder: Path) -> None:
    folder = folder.expanduser().resolve()
    certificate = certificate_of(folder)
    first = recorded_certificate() is None
    if not first:
        stop_unless_recorded(folder, certificate)
    repository = github()
    if (there := secrets_there(repository)) and not agrees(f"{', '.join(sorted(there))}가 이미 있습니다. 이 폴더의 키로 바꿀까요?"):
        raise Stop("바꾸지 않았습니다.")
    put_into(repository, folder)
    if first:
        record(certificate)
    say_what_to_keep(folder)


def what_is_replaced(path: str, me: str) -> tuple[list[str], int]:
    """What the new guard does to the one that is there, and the minutes a deployment waits, which stay."""
    try:
        environment = ask(f"{path}/environments/{ENVIRONMENT}")
    except Refused as refused:
        if refused.missing:
            return [], 0
        raise
    rules = {rule["type"]: rule for rule in environment["protection_rules"]}
    said, wait = [], rules.get("wait_timer", {}).get("wait_timer", 0)
    reviewers = [each["reviewer"].get("login") or each["reviewer"]["slug"] for each in rules.get("required_reviewers", {}).get("reviewers", [])]
    if others := [name for name in reviewers if name != me]:
        said.append(f"지금의 승인자 {', '.join(others)}를 뺍니다")
    if (environment["deployment_branch_policy"] or {}).get("protected_branches"):
        said.append("지금의 브랜치 규칙(Protected branches only)을 없앱니다")
    if wait:
        said.append(f"대기 시간 {wait}분은 그대로 둡니다")
    return said, wait


def guard_the_environment(repository: str) -> None:
    path = f"repos/{repository}"
    if not (wrong := environment_problems(path)):
        print(f"environment `{ENVIRONMENT}`는 main만 쓸 수 있고 승인자가 있습니다.")
        return
    me = ask("user")
    replaced, wait = what_is_replaced(path, me['login'])
    print(
        f"{', '.join(wrong)}. {repository}의 설정을 이렇게 바꾸려고 합니다.\n"
        f"  - environment `{ENVIRONMENT}`: 없으면 만들고, 승인자를 {me['login']} 한 사람으로 합니다(스스로 승인할 수 있음)\n"
        f"  - 이 environment를 쓸 수 있는 브랜치를 main으로 제한합니다"
        + "".join(f"\n  - {each}" for each in replaced)
    )
    if not agrees("바꿀까요?"):
        raise Stop(f"설정을 바꾸지 않았고 키도 넣지 않았습니다.\n{BY_HAND}")
    ask("--method", "PUT", f"{path}/environments/{ENVIRONMENT}", body={
        "wait_timer": wait, "prevent_self_review": False, "reviewers": [{"type": "User", "id": me["id"]}],
        "deployment_branch_policy": {"protected_branches": False, "custom_branch_policies": True},
    })
    policies = f"{path}/environments/{ENVIRONMENT}/deployment-branch-policies"
    if not ask(policies)["branch_policies"]:
        ask("--method", "POST", policies, body={"name": "main", "type": "branch"})
    if wrong := environment_problems(path):
        raise Stop(f"environment `{ENVIRONMENT}`가 아직 맞지 않습니다: {', '.join(wrong)}. 키를 넣지 않았습니다.\n{BY_HAND}")


def put_into(repository: str, folder: Path) -> None:
    """The guard first: what is put into an environment without one, a workflow of any branch can read."""
    guard_the_environment(repository)
    password = (folder / PASSWORD).read_text(encoding="ascii").removeprefix("storePassword=").rstrip("\n")
    for name, value in zip(SECRETS, (base64.b64encode((folder / KEYSTORE).read_bytes()).decode(), password), strict=True):
        run("gh", "secret", "set", name, "--env", ENVIRONMENT, "--repo", repository, told=value, failed=f"secret {name}을 넣지 못했습니다.")
    if (there := secrets_there(repository)) != set(SECRETS):
        raise Stop(f"environment `{ENVIRONMENT}`에 {', '.join(sorted(set(SECRETS) - there))}이 보이지 않습니다.")
    print(f"{repository}의 environment `{ENVIRONMENT}`에 secret 둘을 넣었습니다: {', '.join(SECRETS)}")


def main(argv: list[str]) -> int:
    try:
        match argv:
            case ["make", *folder] if len(folder) < 2:
                look_for(*NEEDS)
                make(Path(*folder) if folder else DEFAULT_FOLDER)
            case ["upload", folder]:
                look_for(*NEEDS)
                upload(Path(folder))
            case ["check", folder]:
                look_for("keytool", "jarsigner")
                check(Path(folder))
            case _:
                print(__doc__, file=sys.stderr)
                return 2
    except Stop as stop:
        print(f"\n멈춤: {stop}", file=sys.stderr)
        return 1
    except (KeyboardInterrupt, OSError) as stopped:
        why = "Ctrl-C를 눌렀습니다" if isinstance(stopped, KeyboardInterrupt) else f"파일을 읽거나 쓰지 못했습니다: {stopped}"
        print(f"\n멈춤: {why}\n{how_to_go_on(argv[0], Path(argv[1]) if argv[1:] else DEFAULT_FOLDER)}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
