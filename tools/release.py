"""What the release workflow decides (#286 decision 13). Each command exits 1 with what to do when the release must not go on.

Usage:
  python3 tools/release.py start
      Before anything is built: is this main, is there a key, is the
      environment `release` guarded, and is v<VERSION> still free?
      Writes the output `version`.
  python3 tools/release.py tested
      Did every job of the called workflows pass? RESULTS is toJSON(needs).
  python3 tools/release.py current
      Does main still have the workflow files of this run's commit? GitHub
      makes no release on a commit whose workflow files differ.
  python3 tools/release.py sums FOLDER
      Write SHA256SUMS.txt in FOLDER, which holds the two files with the
      sha256 in SETUP_SHA256 and APK_SHA256.
  python3 tools/release.py draft FOLDER VERSION
      Make the draft with the three files of FOLDER, and compare them with
      what GitHub gives back. Until that is done the draft says that it is
      not finished.
  python3 tools/release.py clean VERSION
      Remove the draft that this run left unfinished.
start, current, draft and clean ask GitHub with gh. start and draft need a GH_TOKEN
that may write contents: only to such a token does GitHub show drafts.
"""

from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path
from typing import Any

from apk_sign import SHA256, Stop, certificate_to_expect, output, sha256_of

ROOT = Path(__file__).resolve().parents[1]
NOTES = ROOT / "packaging" / "release-notes.md"
SETUP, APK, SUMS = "CampusLife-Setup.exe", "CampusLife.apk", "SHA256SUMS.txt"
ENVIRONMENT = "release"
JOBS = {"hub": ("changes", "ubuntu", "windows", "installer"), "android": ("android",)}
"""Every job of each called workflow, which hands on how it ended as an output of its name."""
SETTINGS = "docs/RELEASE.md의 '저장소 설정'"
START_ANEW = (
    "GitHub는 workflow 파일이 main과 다른 커밋에 릴리스를 만들게 해 주지 않습니다. 이 실행은 버리고 Actions → release → Run workflow에서 "
    "main으로 새로 시작하세요. Re-run failed jobs로는 풀리지 않습니다. 릴리스가 도는 동안에는 workflow를 바꾸는 PR을 병합하지 마세요."
)


def ask(*arguments: str | Path, body: Any = None, into: Path | None = None) -> Any:
    """The JSON that `gh api` answers, or None for an empty answer; into: the answer's bytes go to that file instead."""
    command = ["gh", "api", *map(str, arguments)]
    if body is not None:
        command += ["--input", "-"]
    asked = subprocess.run(command, input=None if body is None else json.dumps(body).encode(), capture_output=True)
    if asked.returncode != 0:
        said = asked.stderr.decode(errors="replace").strip()
        status = re.search(r"\(HTTP (\d+)\)", said)
        raise Refused(f"GitHub가 `{' '.join(command)}`에 답하지 않았습니다. 잠시 뒤 다시 실행하세요.\n{said}", status=int(status[1]) if status else None)
    if into:
        into.write_bytes(asked.stdout)
        return None
    try:
        return json.loads(asked.stdout) if asked.stdout.strip() else None
    except ValueError:
        raise Stop(f"GitHub가 `{' '.join(command)}`에 JSON이 아닌 답을 했습니다: {asked.stdout[:200]!r}") from None


class Refused(Stop):
    def __init__(self, said: str, *, status: int | None):
        super().__init__(said)
        self.status = status
        self.missing = status == 404


def pages(path: str) -> list[dict]:
    """All of a list that GitHub gives in pages."""
    answered = ask("--paginate", "--slurp", path)
    if not isinstance(answered, list) or not all(isinstance(page, list) for page in answered):
        raise Stop(f"GitHub가 {path}에 목록이 아닌 답을 했습니다: {str(answered)[:200]}")
    return [each for page in answered for each in page]


def repository() -> str:
    name = os.environ.get("GITHUB_REPOSITORY", "")
    if not re.fullmatch(r"[\w.-]+/[\w.-]+", name):
        raise Stop(f"GITHUB_REPOSITORY가 저장소 이름이 아닙니다: {name!r}")
    return f"repos/{name}"


def version_to_release() -> str:
    """The two builds judge VERSION in full; this stops early what they would refuse after their tests."""
    text = (ROOT / "VERSION").read_text(encoding="utf-8")
    if not re.fullmatch(r"(0|[1-9]\d*)\.(0|[1-9]\d{0,2})\.(0|[1-9]\d{0,2})\n?", text, re.ASCII):
        raise Stop(f"VERSION에 {text[:40]!r}이 있습니다. M.m.p 한 줄로 고치세요(README의 '버전').")
    return text.strip()


def releases_of(tag: str) -> list[dict]:
    return [release for release in pages(f"{repository()}/releases?per_page=100") if release["tag_name"] == tag]


def is_unfinished(release: dict) -> bool:
    return release["draft"] and "<!-- unfinished:" in (release["body"] or "")


def unfinished_notes() -> str:
    return (
        "이 draft는 만드는 중이거나 만들다 끊겼습니다. 게시하지 마세요. 실행이 끝났는데도 이 글이 보이면 지우고 다시 실행하세요.\n\n"
        f"<!-- unfinished: run {os.environ.get('GITHUB_RUN_ID', '')} -->\n"
    )


def stop_unless_free(tag: str) -> None:
    raise_it = "새 버전을 내려면 루트의 VERSION을 올려 main에 넣고 다시 실행하세요"
    for release in releases_of(tag):
        where = release["html_url"]
        if is_unfinished(release):
            raise Stop(f"앞선 실행이 끊기면서 미완성 draft {tag}을 남겼습니다({where}). 그 draft를 지우고 다시 실행하세요.")
        if release["draft"]:
            raise Stop(f"draft {tag}이 이미 있습니다({where}). 그것을 쓸 것이면 게시하고, 버릴 것이면 지우고 다시 실행하세요. {raise_it}.")
        raise Stop(f"{tag}은 이미 게시했습니다({where}). 게시한 버전은 바꾸지 않습니다. {raise_it}.")
    if any(ref["ref"] == f"refs/tags/{tag}" for ref in pages(f"{repository()}/git/matching-refs/tags/{tag}")):
        raise Stop(f"tag {tag}이 이미 있습니다. {raise_it}. 잘못 만든 tag라면 지우고 다시 실행하세요.")


def environment_problems(repository: str) -> list[str]:
    """What keeps the environment from guarding the key. A job that names a missing one makes it, without any guard."""
    try:
        environment = ask(f"{repository}/environments/{ENVIRONMENT}")
    except Refused as refused:
        if refused.missing:
            return [f"environment `{ENVIRONMENT}`가 없습니다"]
        raise
    wrong = []
    if not any(rule["type"] == "required_reviewers" and rule["reviewers"] for rule in environment["protection_rules"]):
        wrong.append("승인자(Required reviewers)가 없습니다")
    policy = environment["deployment_branch_policy"]
    branches = ask(f"{repository}/environments/{ENVIRONMENT}/deployment-branch-policies")["branch_policies"] if policy and policy["custom_branch_policies"] else []
    if [(branch["name"], branch["type"]) for branch in branches] != [("main", "branch")]:
        wrong.append("쓸 수 있는 브랜치가 main 하나로 제한되어 있지 않습니다")
    return wrong


def start() -> None:
    if (ref := os.environ.get("GITHUB_REF", "")) != "refs/heads/main":
        raise Stop(f"릴리스는 main에서만 만듭니다(이 실행은 {ref}). Actions → release → Run workflow에서 Branch: main을 고르세요.")
    version = version_to_release()
    certificate_to_expect()
    if wrong := environment_problems(repository()):
        raise Stop(f"environment `{ENVIRONMENT}`가 서명 키를 지키지 못합니다: {', '.join(wrong)}. {SETTINGS}대로 고친 뒤 다시 실행하세요.")
    stop_unless_free(f"v{version}")
    output("version", version)


def tested() -> None:
    results = json.loads(os.environ["RESULTS"])
    wrong = []
    for workflow, jobs in JOBS.items():
        ended = results.get(workflow, {})
        by_job = {"(전체)": ended.get("result"), **{job: ended.get("outputs", {}).get(job) for job in jobs}}
        wrong += [f"- {workflow} / {job}: {how or '결과 없음'}" for job, how in by_job.items() if how != "success"]
    if wrong:
        raise Stop(
            "모든 시험이 통과해야 서명합니다. 건너뛴 job도 통과가 아닙니다.\n" + "\n".join(wrong)
            + "\n실패한 job의 로그를 보고, 코드 문제면 고쳐 main에 넣은 뒤 새로 실행하세요. runner의 문제면 Re-run failed jobs를 누르세요."
        )
    print("hub와 android의 모든 job이 통과했습니다")


def changed_workflows() -> list[str]:
    """The workflow files in which main differs from the commit of this run."""
    def files(of: str = "") -> set[tuple[str, str]]:
        return {(file["path"], file["sha"]) for file in ask(f"{repository()}/contents/.github/workflows{of}")}

    # Without a ref GitHub answers for the default branch as it is now.
    return sorted({path for path, _ in files(f"?ref={os.environ['GITHUB_SHA']}") ^ files()})


def stop_unless_workflows_are_mains(refusal: str = "") -> None:
    if changed := changed_workflows():
        raise Stop(f"이 실행을 시작한 뒤 main의 {', '.join(changed)}이 바뀌었습니다. {START_ANEW}{refusal}")


def write_release(*arguments: str, body: dict) -> dict:
    """Main can still move between the look at it and this. GitHub refuses with a 403 for a rate limit as well."""
    try:
        return ask(*arguments, body=body)
    except Refused as refused:
        if refused.status not in (403, 404):
            raise
        said = str(refused).partition("\n")[2]
    try:
        stop_unless_workflows_are_mains(f"\n{said}")
    except Refused:
        pass  # the first answer is the one to give
    raise Stop(f"GitHub가 draft를 쓰지 못하게 했습니다. 잠시 뒤 Re-run failed jobs를 누르세요. 그래도 같으면 main에서 새로 실행하세요.\n{said}")


def sums(folder: Path) -> None:
    lines = []
    for name, variable in ((SETUP, "SETUP_SHA256"), (APK, "APK_SHA256")):
        told = os.environ.get(variable, "")
        if not SHA256.fullmatch(told) or not (folder / name).is_file() or sha256_of(folder / name) != told:
            raise Stop(f"{name}이 앞 job이 시험하거나 서명한 파일(sha256 {told or '없음'})이 아닙니다. 올리지 않았습니다. 처음부터 다시 실행하세요.")
        lines.append(f"{told}  {name}\n")
    (folder / SUMS).write_text("".join(lines), encoding="ascii", newline="\n")
    print("".join(lines), end="")


def files_to_release(folder: Path) -> dict[str, str]:
    """The three files with their sha256, when they are those of SHA256SUMS.txt."""
    names = {SETUP, APK, SUMS}
    if (held := {path.name for path in folder.iterdir()}) != names:
        raise Stop(f"올릴 파일이 {', '.join(sorted(names))}이 아니라 {', '.join(sorted(held))}입니다. 처음부터 다시 실행하세요.")
    found = {name: sha256_of(folder / name) for name in sorted(names)}
    if (folder / SUMS).read_text(encoding="ascii") != "".join(f"{found[name]}  {name}\n" for name in (SETUP, APK)):
        raise Stop(f"올릴 파일이 {SUMS}와 다릅니다. 처음부터 다시 실행하세요.")
    return found


def compare(release: str, commit: str, files: dict[str, str]) -> None:
    """What GitHub gives back for the draft, against the files that were sent."""
    held = ask(release)
    if not held["draft"] or held["prerelease"]:
        raise Stop(f"올리는 동안 {held['html_url']}이 draft가 아니게 되었거나 pre-release가 되었습니다. 화면에서 확인하세요.")
    if held["target_commitish"] != commit:
        raise Stop(f"draft가 {commit}이 아니라 {held['target_commitish']}에 만들어졌습니다. 처음부터 다시 실행하세요.")
    if (names := sorted(asset["name"] for asset in held["assets"])) != sorted(files):
        raise Stop(f"draft에 든 파일이 {', '.join(names) or '없음'}입니다. 다시 실행하세요.")
    with tempfile.TemporaryDirectory() as folder:
        for asset in held["assets"]:
            back = Path(folder, asset["name"])
            ask(asset["url"], "-H", "Accept: application/octet-stream", into=back)
            if sha256_of(back) != files[asset["name"]]:
                raise Stop(f"GitHub에 올라간 {asset['name']}이 보낸 파일과 다릅니다. 다시 실행하세요.")


def draft(folder: Path, version: str) -> None:
    tag, commit = f"v{version}", os.environ["GITHUB_SHA"]
    files = files_to_release(folder)
    notes = NOTES.read_text(encoding="utf-8").replace("{version}", version)
    stop_unless_workflows_are_mains()
    stop_unless_free(tag)
    made = write_release(f"{repository()}/releases", body={
        "tag_name": tag, "target_commitish": commit, "draft": True, "prerelease": False,
        "name": f"{tag} 미완성: 게시하지 마세요", "body": unfinished_notes(),
    })
    release = f"{repository()}/releases/{int(made['id'])}"
    for name in files:
        ask("--method", "POST", "-H", "Content-Type: application/octet-stream", "--input", folder / name,
            f"https://uploads.github.com/{release}/assets?name={name}")
    compare(release, commit, files)
    done = write_release("--method", "PATCH", release, body={"name": tag, "body": notes, "draft": True, "prerelease": False})
    if not done["draft"] or done["prerelease"] or done["target_commitish"] != commit:
        raise Stop(f"draft {done['html_url']}이 {commit}의 draft가 아닙니다. 지우고 다시 실행하세요.")
    print(f"draft를 만들었습니다: {done['html_url']}\n노트를 채우고 게시하는 것은 사람이 합니다(#290, docs/RELEASE.md).")


def clean(version: str) -> None:
    mine = f"<!-- unfinished: run {os.environ['GITHUB_RUN_ID']} -->"
    left = [release for release in releases_of(f"v{version}") if is_unfinished(release) and mine in release["body"]]
    for release in left:
        ask("--method", "DELETE", f"{repository()}/releases/{int(release['id'])}")
        print(f"이 실행이 끝내지 못한 draft를 지웠습니다: {release['html_url']}")
    if not left:
        print("이 실행이 남긴 미완성 draft가 없습니다")


def main(argv: list[str]) -> int:
    try:
        match argv:
            case ["start"]:
                start()
            case ["tested"]:
                tested()
            case ["current"]:
                stop_unless_workflows_are_mains()
                print("main의 workflow 파일이 이 커밋의 것과 같습니다")
            case ["sums", folder]:
                sums(Path(folder))
            case ["draft", folder, version]:
                draft(Path(folder), version)
            case ["clean", version]:
                clean(version)
            case _:
                print(__doc__, file=sys.stderr)
                return 2
    except Stop as stop:
        print(f"멈춤: {stop}", file=sys.stderr)
        return 1
    except (KeyError, TypeError) as error:
        print(f"멈춤: GitHub나 앞 job의 답에 있어야 할 것이 없습니다({error!r}). 다시 실행해도 같으면 tools/release.py를 고쳐야 합니다.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
