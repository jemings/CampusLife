"""May the guide page go out? Only when both of its downloads are there (#288).

Usage:
  python3 tools/guide_ready.py PAGE
      Asks for the downloads of PAGE, its links with class="get". Writes the
      output `ready`, and why in the summary of the run. Exits 1 when it could
      not find out, or when Pages is not switched on for files that are there.
Asks GitHub about Pages with gh, which needs a GH_TOKEN that may read Pages.
"""

from __future__ import annotations

import os
import sys
import time
from html.parser import HTMLParser
from http.client import HTTPException
from pathlib import Path
from urllib.error import HTTPError
from urllib.request import urlopen

from apk_sign import Stop, output
from release import Refused, ask, repository

WAITS = (5, 20, 60)
"""Seconds before each further try."""
TIMEOUT = 20
ANEW = "Actions → guide → Run workflow에서 main으로 다시 실행하세요"


class Downloads(HTMLParser):
    def __init__(self, page: str):
        super().__init__()
        self.links: list[str] = []
        self.feed(page)

    def handle_starttag(self, tag, attrs):
        given = dict(attrs)
        if tag == "a" and "get" in (given.get("class") or "").split():
            self.links.append(given.get("href") or "")


def answer(link: str) -> int | str:
    """The status after redirects, or in words what kept the server from giving one. Only the head is read: the installer is large."""
    for wait in (0, *WAITS):
        time.sleep(wait)
        try:
            with urlopen(link, timeout=TIMEOUT) as answered:
                return answered.status
        except HTTPError as error:
            error.close()
            if error.code < 500 and error.code not in (408, 429):
                return error.code
            trouble = f"HTTP {error.code}"
        except (OSError, HTTPException, ValueError) as error:
            trouble = f"답이 없음({error or type(error).__name__})"
    return trouble


def pages_address() -> str:
    try:
        pages = ask(f"{repository()}/pages")
    except Refused as refused:
        if not refused.missing:
            raise
        pages = {}
    if pages.get("build_type") != "workflow":
        state = "출처(Source)가 GitHub Actions가 아닙니다" if pages else "꺼져 있습니다"
        raise Stop(f"두 파일은 받을 수 있지만 이 저장소의 GitHub Pages가 {state}. 소유자가 Settings → Pages → Source를 GitHub Actions로 바꾼 뒤(#289) {ANEW}.")
    return pages["html_url"]


def ready(page: Path) -> tuple[bool, str]:
    links = Downloads(page.read_text(encoding="utf-8")).links
    if len(links) != 2:
        raise Stop(f'{page}에 받기 링크(class="get")가 둘이 아니라 {len(links)}개입니다. 페이지를 고쳐 main에 넣으세요.')
    answers = {link: answer(link) for link in links}
    listed = "\n".join(f"- {said}: {link}" for link, said in answers.items())
    if any(isinstance(said, str) for said in answers.values()):
        raise Stop(f"받기 링크가 살아 있는지 알아내지 못했습니다. 잠시 뒤 {ANEW}.\n\n{listed}")
    if missing := set(answers.values()) - {200}:
        meant = []
        if 404 in missing:
            meant.append(
                "404는 게시한 릴리스가 없거나, latest인 릴리스에 그 파일이 없다는 뜻입니다. 첫 릴리스(#290)를 게시하기 전이면 할 일이 없습니다. "
                "게시하면 다시 확인하고 내보냅니다. 이미 게시했으면 docs/RELEASE.md의 '안내 페이지'를 보세요."
            )
        if others := ", ".join(map(str, sorted(missing - {404}))):
            meant.append(f"404가 아닌 답({others})은 파일이 없다는 뜻이 아닙니다. 잠시 뒤 {ANEW}.")
        return False, (
            f"안내 페이지를 내보내지 않았습니다. 받기 링크가 둘 다 200으로 답할 때만 내보냅니다.\n\n{listed}\n\n"
            f"{' '.join(meant)} 이미 나가 있는 페이지는 그대로입니다."
        )
    return True, f"받기 링크가 둘 다 200으로 답했습니다. deploy job이 안내 페이지를 내보냅니다: {pages_address()}\n\n{listed}"


def tell(said: str) -> None:
    if file := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(file, "a", encoding="utf-8") as opened:
            opened.write(f"{said}\n")


def main(argv: list[str]) -> int:
    if len(argv) != 1:
        print(__doc__, file=sys.stderr)
        return 2
    try:
        may, said = ready(Path(argv[0]))
    except Stop as stop:
        print(f"멈춤: {stop}", file=sys.stderr)
        tell(f"멈춤: {stop}")
        return 1
    print(said)
    tell(said)
    output("ready", "true" if may else "false")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
