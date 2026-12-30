"""What the page for a first use, apps/guide/index.html, must hold (#288). How it looks is for guide.yml and a person.

In the page, class="ui" and the text of a picture are words a person sees on a screen. data-from says where they come from:
android:<name in strings.xml>, hub:<file>, setup:<file>, or outside:<id of a line in the list of sources>. data-example is
the part of such words that is different for everybody, class="file" the name of a file this page gives. data-unconfirmed is
on words that their source does not have, and on that source: it tells of the screen in other words.
"""

import ast
import re
import unittest
import xml.etree.ElementTree as ElementTree
from collections.abc import Callable, Iterator
from functools import cache
from html.parser import HTMLParser
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
GUIDE = "apps/guide/index.html"
STRINGS = "apps/android/app/src/main/res/values/strings.xml"
HUB = "services/agent/src/campuslife_hub/"
SETUP = "packaging/windows/"

PAGE = "https://jemings.github.io/CampusLife/"
LATEST = "https://github.com/jemings/CampusLife/releases/latest/download/"
DOWNLOADS = [LATEST + "CampusLife-Setup.exe", LATEST + "CampusLife.apk"]
READ_ON = {
    PAGE,
    "https://github.com/jemings/CampusLife",
    "https://github.com/jrsoftware/issrc/blob/main/Files/Languages/Korean.isl",
    "https://github.com/tailscale/tailscale-android/blob/main/android/src/main/res/values/strings.xml",
    "https://learn.microsoft.com/en-us/windows/apps/package-and-deploy/smartscreen-reputation",
    "https://play.google.com/store/apps/details?id=com.tailscale.ipn",
    "https://r1.community.samsung.com/t5/%EC%86%90%EC%89%AC%EC%9A%B4-%ED%95%B4%EA%B2%B0-%EB%B0%A9%EB%B2%95/x/ba-p/24297589",
    "https://support.google.com/android/answer/7680439?hl=ko",
    "https://support.google.com/googleplay/answer/2812853?hl=ko",
    "https://support.microsoft.com/ko-kr/topic/285ea03d-fa88-4d56-882e-6698afdb7003",
    "https://support.microsoft.com/ko-kr/windows/628bec99-476a-2c13-5296-9dd081cdd808",
    "https://support.microsoft.com/ko-kr/windows/8f68fb65-ebb4-3cfb-4bd7-ef0f376f3dc3",
    "https://tailscale.com/docs/install/android",
    "https://tailscale.com/docs/install/windows",
    "https://tailscale.com/docs/integrations/identity/google-sso",
    "https://tailscale.com/pricing",
    "https://www.samsungsvc.co.kr/solution/1711930",
}
"""Links a person may follow. The page itself asks for none of them."""

STEPS = {
    "pc": "sac-open sac-control sac-settings sac-off get-setup run-setup smartscreen-more smartscreen-run setup-install setup-finish "
          "ready-open ready-again ready-tray ready-login ready-name ready-https ready-on ready-done meet-add pc-open pc-view",
    "phone": "hop-open ts-install ts-start ts-vpn ts-login blocker-open blocker-menu blocker-off get-apk run-apk install-apk blocker-on "
             "meet-connect meet-scan meet-point photo-tab photo-open photo-shoot photo-close photo-sent",
}
ORDER = (
    "sac-open sac-control sac-settings sac-off get-setup run-setup smartscreen-more smartscreen-run setup-install setup-finish "
    "ready-open ready-again ready-tray ready-login ready-name ready-https ready-on ready-done "
    "hop-open ts-install ts-start ts-vpn ts-login blocker-open blocker-menu blocker-off get-apk run-apk install-apk blocker-on "
    "meet-connect meet-scan meet-add meet-point photo-tab photo-open photo-shoot photo-close photo-sent pc-open pc-view"
).split()
SCENES = "sac smartscreen setup tray name blocker qr photo".split()
LATER = ["later", "update", "stuck"]
EXAMPLES = {"2026-12-30 14.12.33.jpg", "12/30 14:12", "study-hub.tail1234.ts.net"}
FIRST_READ = "2026-12-30"
MOST_BYTES = 200_000

VOID = {"area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta", "source", "track", "wbr"}
ASKS = {"src", "srcset", "poster", "data", "action", "formaction", "ping", "background", "manifest", "cite", "longdesc", "profile"}
"""Attributes a browser may fetch or send to by itself."""
NO_REQUEST = "default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; img-src data:; base-uri 'none'; form-action 'none'"
FAMILY = r"딸|아들|아빠|엄마|아버지|어머니|부모|자녀|가족|조카|동생|언니|누나|오빠|선배|후배"


class Node:
    def __init__(self, tag: str, attrs: dict[str, str], parent: "Node | None"):
        self.tag, self.attrs, self.parent, self.children = tag, attrs, parent, []

    def walk(self) -> "Iterator[Node]":
        for child in self.children:
            if isinstance(child, Node):
                yield child
                yield from child.walk()

    def above(self) -> "Iterator[Node]":
        if self.parent is not None:
            yield self.parent
            yield from self.parent.above()

    def text(self, leave: Callable[["Node"], bool] = lambda node: False) -> str:
        said = "".join(child if isinstance(child, str) else child.text(leave) for child in self.children if isinstance(child, str) or not leave(child))
        return said if self.parent is not None and self.tag in ("b", "code", "a", "span", "tspan", "i", "small", "strong") else f" {said} "

    def words(self, leave: Callable[["Node"], bool] = lambda node: False) -> str:
        return " ".join(self.text(leave).split())

    def has(self, name: str) -> bool:
        return name in self.attrs.get("class", "").split()

    def all(self, tag: str = "", name: str = "") -> "list[Node]":
        return [node for node in self.walk() if (not tag or node.tag == tag) and (not name or node.has(name))]


class Tree(HTMLParser):
    def __init__(self):
        super().__init__()
        self.root = self.here = Node("", {}, None)
        self.wrong: list[str] = []

    def handle_starttag(self, tag, attrs):
        node = Node(tag, {name: value or "" for name, value in attrs}, self.here)
        self.here.children.append(node)
        if tag not in VOID:
            self.here = node

    def handle_startendtag(self, tag, attrs):
        self.here.children.append(Node(tag, {name: value or "" for name, value in attrs}, self.here))

    def handle_endtag(self, tag):
        if tag != self.here.tag:
            self.wrong.append(f"</{tag}> closes <{self.here.tag}>")
        elif self.here.parent is not None:
            self.here = self.here.parent

    def handle_data(self, data):
        self.here.children.append(data)


def _parts(text: str) -> set[str]:
    """What stands between the tags of a text, whole and by sentence."""
    between = {" ".join(part.split()) for part in re.split(r"<[^>]*>", text)}
    return between | {sentence for part in between for sentence in re.split(r"(?<=[.!?])\s+", part)}


@cache
def _hub_texts(source: str) -> set[str]:
    """The texts of a module's literals. A docstring may say what no page says any more."""
    tree, found = ast.parse(source), set()
    notes = {id(node.value) for node in ast.walk(tree) if isinstance(node, ast.Expr)}
    inside = {id(part) for node in ast.walk(tree) if isinstance(node, ast.JoinedStr) for part in node.values}
    for node in ast.walk(tree):
        if id(node) in notes or id(node) in inside:
            continue
        if isinstance(node, ast.Constant) and isinstance(node.value, str):
            found |= _parts(node.value)
        elif isinstance(node, ast.JoinedStr):
            found |= _parts("".join(part.value if isinstance(part, ast.Constant) else "\0" for part in node.values))
    return found


@cache
def _setup_texts(source: str) -> set[str]:
    lines = [line for line in source.splitlines() if not line.lstrip().startswith((";", "{", "//"))]
    said = [line.partition("=")[2] for line in lines] + [text for line in lines for pair in re.findall(r"\"([^\"]*)\"|'([^']*)'", line) for text in pair]
    return set().union(*map(_parts, said))


def _android_text(source: str, name: str) -> str | None:
    found = ElementTree.fromstring(source).find(f"string[@name='{name}']")
    return None if found is None else re.sub(r"\\(.)", r"\1", "".join(found.itertext()))


def _screen_texts(page: Node, read: Callable[[str], str]) -> Iterator[str]:
    lines = {node.attrs["id"].removeprefix("source-"): node for node in page.walk() if node.attrs.get("id", "").startswith("source-")}
    used = set()
    for node in page.walk():
        drawn = node.tag == "text"
        if drawn and node.has("file"):
            continue
        if not drawn and not node.has("ui"):
            if "data-from" in node.attrs and not any(up.tag == "text" or up.has("ui") for up in node.above()):
                yield f"data-from on what is no screen text: {node.words()}"
            continue
        # One <text> may set words of two sources side by side.
        for piece in [part for part in node.walk() if "data-from" in part.attrs] or [node]:
            said = piece.words(lambda part: "data-example" in part.attrs)
            kind, _, name = piece.attrs.get("data-from", "").partition(":")
            if "data-example" in piece.attrs:
                continue
            if kind == "android":
                known = _android_text(read(STRINGS), name) == said
            elif kind in ("hub", "setup"):
                texts = _hub_texts if kind == "hub" else _setup_texts
                known = bool(said) and said in texts(read((HUB if kind == "hub" else SETUP) + name))
            elif kind == "outside":
                known = name in lines
                used.add(name)
                if known and ("data-unconfirmed" in piece.attrs) != ("data-unconfirmed" in lines[name].attrs):
                    yield f"confirmed by {name} or not: {said}"
            else:
                yield f"a screen text without a source: {node.words()}"
                continue
            if not known:
                yield f"not at its source {piece.attrs['data-from']}: {said}"
            if "data-unconfirmed" in piece.attrs and kind != "outside":
                yield f"only a text from outside can be unconfirmed: {said}"
        loose = node.words(lambda part: "data-example" in part.attrs or "data-from" in part.attrs)
        if "data-from" not in node.attrs and loose and loose not in EXAMPLES:
            yield f"a screen text without a source: {loose}"
        if not drawn and not re.search("[가-힣]", node.words()) and node.attrs.get("lang") != "en":
            yield f'an English screen text without lang="en": {node.words()}'
    for node in page.walk():
        if "data-example" in node.attrs and node.words() not in EXAMPLES:
            yield f"an example nobody listed: {node.words()}"
    for name, line in lines.items():
        address, day = line.all("a"), line.all("time")
        if len(address) != 1 or not address[0].attrs.get("href", "").startswith("https://") or len(day) != 1 or not day[0].attrs.get("datetime", "") >= FIRST_READ:
            yield f"a source without an address and the day it was read: {name}"
        if name not in used:
            yield f"a source of nothing: {name}"
    for section in page.all("section"):
        if any("data-unconfirmed" in node.attrs for node in section.all(name="ui")) and not section.all(name="unsure"):
            yield f"does not say that a text was not confirmed: {section.attrs.get('id')}"
    quoted = re.search("[\"'“”‘’「」『』].{0,18}", page.all("body")[0].words(lambda node: node.tag in ("script", "style") or node.has("ui")))
    if quoted:
        yield f"words in quotation marks have no source: {quoted[0]}"


def _requests(page: Node) -> Iterator[str]:
    for node in page.walk():
        for name, value in node.attrs.items():
            if name in ASKS or name.startswith("on") or name == "style" and re.search(r"url\(|image-set", value):
                yield f"<{node.tag} {name}> may ask for something"
            if name in ("href", "xlink:href") and not value.startswith("#") and node.tag != "a" and not (node.tag == "link" and node.attrs.get("rel") == "icon" and value.startswith("data:")):
                yield f"<{node.tag} href> asks for {value}"
        if node.tag in ("iframe", "object", "embed", "form", "base", "img", "video", "audio", "image", "feimage"):
            yield f"<{node.tag}> may ask for something"
        if node.tag == "meta" and "http-equiv" in node.attrs and node.attrs != {"http-equiv": "Content-Security-Policy", "content": NO_REQUEST}:
            yield "a <meta http-equiv> that is not the ban on requests"
        if node.tag == "style" and (found := re.search(r"url\((?!#)|@import|image-set|@font-face|://", node.words())):
            yield f"the style asks for something: {found[0]}"
        if node.tag == "script" and (found := re.search(r"fetch|XMLHttp|sendBeacon|WebSocket|EventSource|import|Worker|Image|location|open\(|innerHTML|createElement|\.src|://", node.words())):
            yield f"the script asks for something: {found[0]}"
    if not any(node.attrs.get("http-equiv") for node in page.all("meta")):
        yield "no ban on requests"
    links = [node.attrs["href"] for node in page.all("a") if not node.attrs.get("href", "#").startswith("#")]
    for link in sorted(set(links) - READ_ON - set(DOWNLOADS)):
        yield f"a link nobody listed: {link}"
    for link in sorted(READ_ON - set(links)):
        yield f"a listed link that is gone: {link}"
    gets = [node.attrs["href"] for node in page.all("a", "get")]
    if gets != DOWNLOADS or [link for link in links if link in DOWNLOADS] != DOWNLOADS:
        yield f"the downloads are {gets}"


def _path(page: Node) -> Iterator[str]:
    steps = page.all("li", "step")
    order = [step.attrs.get("id", "") for step in steps]
    if order != ORDER:
        yield f"the steps are {' '.join(order)}"
    for step in steps:
        does, held = step.all("p", "do"), [up.attrs["data-device"] for up in (step, *step.above()) if "data-device" in up.attrs]
        if len(does) != 1 or len(does[0].all(name="press")) > 1:
            yield f"not one thing to do: {step.attrs.get('id')}"
        if not held or step.attrs.get("id") not in STEPS.get(held[0], "").split():
            yield f"on the wrong device: {step.attrs.get('id')}"
    at = 1
    for listed in page.all("ol", "steps"):
        if int(listed.attrs.get("start", "1")) != at:
            yield f"the steps count on from {listed.attrs.get('start', '1')}, not from {at}"
        at += len(listed.all("li", "step"))
    everything = list(page.walk())
    ids = [node.attrs.get("id") for node in everything]
    places = [ids.index(name) if name in ids else -1 for name in ("sac", "what-goes-off", "get-setup", "run-setup", "smartscreen-run", *LATER)]
    if -1 in places or places != sorted(places):
        yield "Smart App Control does not come before the setup, or what is for later does not come after it"
    goes_off = everything[places[1]].words() if places[1] >= 0 else ""
    if not re.search("PC 전체에서.*보호가 꺼집니다", goes_off):
        yield "does not say what protection goes off"
    for node in page.all("section") + page.all("header"):
        if "AI" in node.words() and node.attrs.get("id") != "later":
            yield "AI is promised outside what is for later"


def _scenes(page: Node) -> Iterator[str]:
    scenes = page.all("figure", "scene")
    if [scene.attrs.get("id") for scene in scenes] != [f"scene-{name}" for name in SCENES]:
        yield f"the scenes are {[scene.attrs.get('id') for scene in scenes]}"
    style, script = page.all("style")[0].words(), " ".join(node.words() for node in page.all("script"))
    if ".scene [data-until] { display: none; }" not in style or "@media print" not in style:
        yield "a scene as it stands is not its last picture"
    if "prefers-reduced-motion" not in script:
        yield "a scene plays though less motion is asked for"
    if re.search("infinite|alternate", style) or re.search("setInterval|requestAnimationFrame", script) or [node for node in page.walk() if node.tag.startswith("animate") or node.tag in ("marquee", "blink")]:
        yield "something may play for ever"
    for scene in scenes:
        name, says = scene.attrs.get("id"), scene.attrs.get("data-says", "").split()
        leg = next(up for up in scene.above() if up.tag == "section")
        steps = [step for step in leg.all("li", "step") if step.attrs.get("id") in says]
        if not says or {step.attrs["id"] for step in steps} != set(says):
            yield f"{name} shows a step that is not beside it"
        to_press = {press.words() for step in steps for press in step.all(name="press")} | {text.words() for step in steps for text in step.all(name="ui")}
        for text in scene.all("text", "press"):
            if text.words() not in to_press:
                yield f"{name} presses what its steps do not say: {text.words()}"
        last = len(says) + 1
        for part in scene.walk():
            at, until = int(part.attrs.get("data-at", "1")), int(part.attrs.get("data-until", str(last)))
            if not 1 <= at <= until <= last or part.attrs.get("data-until") == str(last):
                yield f"{name} has no picture {at} to {until}"
            places = part.attrs.get("data-to", "").split()
            if places and (len(places) != last or part.attrs.get("transform") != f"translate({places[-1]})"):
                yield f"{name} does not end where it stands without the script"
        if [button.words().partition(":")[0] for button in scene.all("button")] != ["다시 보기", "한 단계씩"] or any(not button.words().partition(":")[2].strip() for button in scene.all("button")):
            yield f"{name} has not its two buttons, each saying of what"


def _reading(page: Node) -> Iterator[str]:
    if [node.attrs.get("lang") for node in page.all("html")] != ["ko"]:
        yield 'no lang="ko"'
    if not page.all("title") or not page.all("title")[0].words():
        yield "no title"
    ids = [node.attrs["id"] for node in page.walk() if "id" in node.attrs]
    for name in sorted({name for name in ids if ids.count(name) > 1}):
        yield f"two of one id: {name}"
    for node in page.walk():
        meant = [node.attrs["href"][1:]] if node.attrs.get("href", "").startswith("#") else []
        meant += [name for by in ("aria-labelledby", "aria-describedby", "data-says") for name in node.attrs.get(by, "").split()]
        for name in meant:
            if name not in ids:
                yield f"points at nothing: {name}"
    levels = [int(node.tag[1]) for node in page.walk() if re.fullmatch("h[1-6]", node.tag)]
    if levels[:1] != [1] or levels.count(1) != 1 or any(after > before + 1 for before, after in zip(levels, levels[1:])):
        yield f"the headings go {levels}"
    for section in page.all("section"):
        if section.attrs.get("aria-labelledby") not in [node.attrs.get("id") for node in section.walk() if re.fullmatch("h[2-6]", node.tag)]:
            yield f"a section without a heading: {section.attrs.get('id')}"
    for picture in page.all("svg"):
        near = [*picture.all("title"), *(said for up in picture.above() if up.tag == "figure" for said in up.all("p", "said"))]
        named = picture.attrs.get("role") == "img" and any(name.words() and name.attrs.get("id") == picture.attrs.get("aria-labelledby") for name in near)
        if not named and picture.attrs.get("aria-hidden") != "true":
            yield f"a picture without a name: {picture.attrs}"
    for code in page.all("code") + page.all("text", "file"):
        if code.words() not in {"CampusLife-Setup.exe", "CampusLife.apk", "study-hub", PAGE}:
            yield f"a name nobody listed: {code.words()}"
    said = page.words(lambda node: node.tag in ("script", "style", "text") or node.has("ui"))
    if found := re.search(rf"{FAMILY}|jemings(?!\.github\.io/CampusLife/)|\S+@\S+", said):
        yield f"names a person: {found[0]}"
    for time in re.findall(r"\d+\s*(?:분|초|시간)", said):
        if time != "5분":
            yield f"a time nobody measured: {time}"


def problems(html: str, read: Callable[[str], str]) -> list[str]:
    """All that is wrong with the page; read gives a file of the repository by its path."""
    tree = Tree()
    tree.feed(html)
    tree.close()
    page = tree.root
    found = [*tree.wrong, *([] if tree.here is page else [f"<{tree.here.tag}> is not closed"])]
    if len(html.encode()) > MOST_BYTES:
        found.append(f"{len(html.encode())} bytes")
    return [*found, *_screen_texts(page, read), *_requests(page), *_path(page), *_scenes(page), *_reading(page)]


def in_the_repository(path: str) -> str:
    return (REPO / path).read_text(encoding="utf-8")


class GuideTest(unittest.TestCase):
    maxDiff = None

    def test_the_page_holds(self):
        self.assertEqual(problems(in_the_repository(GUIDE), in_the_repository), [])

    def test_a_text_changed_at_its_source_is_found(self):
        for path, old, new, expected in (
            (STRINGS, ">QR 스캔<", ">QR 읽기<", "not at its source android:pairing_scan: QR 스캔"),
            (STRINGS, 'name="capture_kept"', 'name="capture_is_kept"', "not at its source android:capture_kept: 담았습니다."),
            # Both are still in the module's docstring.
            (HUB + "phone_admin.py", "<button>다시 확인</button>", "<button>한 번 더</button>", "not at its source hub:phone_admin.py: 다시 확인"),
            (HUB + "admin.py", ">보기<", ">그림 열기<", "not at its source hub:admin.py: 보기"),
            (SETUP + "campuslife.iss", "FinishedHeadingLabel=CampusLife를 설치했습니다", "; CampusLife를 설치했습니다\nFinishedHeadingLabel=설치 끝", "not at its source setup:campuslife.iss: CampusLife를 설치했습니다"),
        ):
            with self.subTest(expected):
                self.assertIn(old, in_the_repository(path))
                found = problems(in_the_repository(GUIDE), lambda asked: in_the_repository(asked).replace(old, new) if asked == path else in_the_repository(asked))
                self.assertIn(expected, found)

    def test_a_page_that_does_not_hold_is_found(self):
        page = in_the_repository(GUIDE)
        first, second = (re.search(rf'<li class="step" id="{name}".*?</li>\n', page, re.DOTALL)[0] for name in ("sac-control", "sac-settings"))
        sac, get = (re.search(rf'<section class="leg rails" id="{name}".*?</section>\n\n', page, re.DOTALL)[0] for name in ("sac", "get"))
        for old, new, expected in (
            ('<b class="ui press" data-from="android:pairing_scan">', '<b class="ui press">', "a screen text without a source: QR 스캔"),
            ('data-from="outside:play"', 'data-from="outside:shop"', "not at its source outside:shop: Tailscale Inc."),
            (' <time datetime="2026-12-31">2026-12-31</time> 영어', " 영어", "a source without an address and the day it was read: smartscreen"),
            ('data-unconfirmed>실행<', '>실행<', "confirmed by smartscreen or not: 실행"),
            ("이제 휴대폰에서 담은 것은", "‘내 사진’은", "words in quotation marks have no source: ‘내 사진’은 PC로 옵니다. PC"),
            ("</main>", '<img alt="" src="https://example.com/a.gif"></main>', "<img src> may ask for something"),
            ("</main>", "<p>https://example.com</p><style>@import 'a.css';</style></main>", "the style asks for something: @import"),
            ("</main>", "<script>fetch('/a')</script></main>", "the script asks for something: fetch"),
            ("</main>", '<p style="background:url(a.gif)">가</p></main>', "<p style> may ask for something"),
            ("</main>", '<p><a href="https://example.com/">가</a></p></main>', "a link nobody listed: https://example.com/"),
            ("latest/download/CampusLife.apk", "download/v0.1.0/CampusLife.apk", "a link nobody listed: https://github.com/jemings/CampusLife/releases/download/v0.1.0/CampusLife.apk"),
            (first + second, second + first, None),
            (sac + get, get + sac, "Smart App Control does not come before the setup, or what is for later does not come after it"),
            ("이 보호가 꺼집니다", "이 기능이 바뀝니다", "does not say what protection goes off"),
            ('id="stuck-vpn"', 'id="stuck-arm"', "two of one id: stuck-arm"),
            ('id="stuck-vpn"', 'id="stuck-other"', "points at nothing: stuck-vpn"),
            ("첫 사진 보내기</h2>", "엄마의 첫 사진 보내기</h2>", "names a person: 엄마"),
            ("한 번 실패할 수 있습니다", "1분쯤 늦을 수 있습니다", "a time nobody measured: 1분"),
            (".scene [data-until] { display: none; }", "", "a scene as it stands is not its last picture"),
            ("(prefers-reduced-motion: reduce)", "(any-hover)", "a scene plays though less motion is asked for"),
            (".6s .9s ease-out both", ".6s .9s ease-out infinite", "something may play for ever"),
            ('data-says="meet-scan ', 'data-says="photo-open ', "scene-qr shows a step that is not beside it"),
            ('"meet-scan meet-add meet-point"', '"meet-scan meet-add"', None),
            ('transform="translate(124,134)"', 'transform="translate(96,134)"', "scene-blocker does not end where it stands without the script"),
            ("한 단계씩<", "멈춤<", "scene-sac has not its two buttons, each saying of what"),
            ('<html lang="ko">', "<html>", 'no lang="ko"'),
        ):
            with self.subTest(new[:60]):
                self.assertIn(old, page)
                found = problems(page.replace(old, new, 1), in_the_repository)
                self.assertNotEqual(found, [])
                if expected:
                    self.assertIn(expected, found)


if __name__ == "__main__":
    unittest.main()
