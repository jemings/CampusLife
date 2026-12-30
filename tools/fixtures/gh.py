#!/usr/bin/env python3
"""A gh that keeps one repository in github.json beside it: what the programs of tools/ ask, and no more.

The answers have the shape of api.github.com's own (2026-12-30); a path nobody expected is a 404.
"""

import json, re, sys
from pathlib import Path

state = Path(__file__).with_name("github.json")
github = json.loads(state.read_text())
words = sys.argv[1:]
github["calls"].append(" ".join(words))
if words[:2] == ["repo", "view"]:
    print(json.dumps({"nameWithOwner": "someone/CampusLife", "viewerPermission": github["permission"]}))
    sys.exit()
if words[:2] == ["secret", "set"]:
    assert words[3:] == ["--env", "release", "--repo", "someone/CampusLife"], words
    if words[2] not in github.get("drops", []):
        github["secrets"][words[2]] = {"value": sys.stdin.read(), "guarded": bool(github["environment"] and github["environment"]["protection_rules"])}
    state.write_text(json.dumps(github))
    sys.exit()
assert words.pop(0) == "api", "only gh api is known beyond"
method, headers, body, flags = None, [], None, set()
while words[1:] or words[0].startswith("-"):
    word = words.pop(0)
    if word in ("--paginate", "--slurp"):
        flags.add(word)
    elif word == "--method":
        method = words.pop(0)
    elif word == "-H":
        headers.append(words.pop(0))
    elif word == "--input":
        file = words.pop(0)
        body = sys.stdin.buffer.read() if file == "-" else Path(file).read_bytes()
    elif words:
        words.append(word)
    else:
        words = [word]
        break
path = words[0]
method = method or ("POST" if body is not None else "GET")
if flags == {"--slurp"}:
    sys.exit("the `--slurp` option requires `--paginate`")

def end(answer=None, code=0, said=""):
    state.write_text(json.dumps(github))
    if isinstance(answer, bytes):
        sys.stdout.buffer.write(answer)
    elif answer is not None:
        if isinstance(answer, list) and "per_page" in path:
            size = github.get("page", 100)
            pages = [answer[at:at + size] for at in range(0, len(answer), size)] or [[]]
            answer = pages if flags else pages[0]
        elif flags:
            answer = [answer]
        print(json.dumps(answer))
    if said:
        print(said, file=sys.stderr)
    sys.exit(code)

def missing():
    end({"message": "Not Found", "status": "404"}, 1, "gh: Not Found (HTTP 404)")

for pattern in github["fails"]:
    if re.search(pattern, f"{method} {path}"):
        end({"message": "oops"}, 1, f"gh: {github.get('says', 'Server Error (HTTP 502)')}")

for each in github.get("meanwhile", []):
    if re.search(each["when"], f"{method} {path}"):
        github["workflows"] = each.get("workflows", github.get("workflows"))
        github["fails"] = each.get("fails", github["fails"])
        if "release" in each:
            github["releases"][-1].update(each["release"])

def stop_unless_workflows_are_mains():
    """As "Create a release" and "Update a release" of the REST documentation say of a token that may not write workflows."""
    if github.get("workflows"):
        status = github.get("refuses", 404)
        end({"message": "refused"}, 1, "gh: Not Found (HTTP 404)" if status == 404 else f"gh: Resource not accessible by integration (HTTP {status})")

def by_id(number):
    return next((each for each in github["releases"] if each["id"] == int(number)), None) or missing()

repo = "repos/someone/CampusLife"
if match := re.fullmatch(f"{repo}/git/matching-refs/tags/(.+)", path):
    end([{"ref": f"refs/tags/{tag}"} for tag in github["tags"] if tag.startswith(match[1])])
if match := re.fullmatch(f"{repo}/contents/.github/workflows(?:.ref=([0-9a-f]{{40}}))?", path):
    files = {"release.yml": "a" * 40, "hub.yml": "b" * 40, **({} if match[1] else github.get("workflows") or {})}
    end([{"path": f".github/workflows/{name}", "sha": sha, "type": "file"} for name, sha in files.items() if sha])
if path == f"{repo}/pages":
    end(github["pages"]) if github["pages"] else missing()
if path == "user":
    end({"login": "someone", "id": 5})
if path == f"{repo}/environments/release/secrets?per_page=100":
    end({"total_count": len(github["secrets"]), "secrets": [{"name": name} for name in github["secrets"]]}) if github["environment"] else missing()
if path == f"{repo}/environments/release" and method == "PUT":
    asked = json.loads(body)
    reviewers = [{"type": each["type"], "reviewer": {"id": each["id"], "type": each["type"]}} for each in asked["reviewers"]]
    github["environment"] = {
        "name": "release", "deployment_branch_policy": asked["deployment_branch_policy"],
        "protection_rules": [{"id": 1, "type": "required_reviewers", "prevent_self_review": asked["prevent_self_review"], "reviewers": reviewers}],
    }
    if asked["wait_timer"]:
        github["environment"]["protection_rules"].append({"id": 2, "type": "wait_timer", "wait_timer": asked["wait_timer"]})
    end(github["environment"])
if path == f"{repo}/environments/release/deployment-branch-policies" and method == "POST":
    asked = json.loads(body)
    github["branches"].append([asked["name"], asked["type"]])
    end({"id": 1, **asked})
if path == f"{repo}/environments/release":
    end(github["environment"]) if github["environment"] else missing()
if path == f"{repo}/environments/release/deployment-branch-policies":
    end({"total_count": len(github["branches"]), "branch_policies": [{"id": 1, "name": name, "type": kind} for name, kind in github["branches"]]})
if path == f"{repo}/releases?per_page=100":
    end(github["releases"])
if path == f"{repo}/releases" and method == "POST":
    stop_unless_workflows_are_mains()
    made = {**json.loads(body), "id": 7, "assets": [], "html_url": "https://github.com/someone/CampusLife/releases/tag/untagged-1"}
    github["releases"].append(made)
    end(made)
if match := re.fullmatch(f"https://uploads.github.com/{repo}/releases/([0-9]+)/assets.name=([^&]+)", path):
    assert method == "POST" and "Content-Type: application/octet-stream" in headers
    held = by_id(match[1])["assets"]
    number = len(held) + 1
    held.append({"name": match[2], "url": f"https://api.github.com/{repo}/releases/assets/{number}"})
    lost = github["loses"].get(match[2])
    state.with_name(f"asset-{number}").write_bytes(body if lost is None else lost.encode())
    end(held[-1])
if match := re.fullmatch(f"https://api.github.com/{repo}/releases/assets/([0-9]+)", path):
    assert "Accept: application/octet-stream" in headers
    end(state.with_name(f"asset-{match[1]}").read_bytes())
if match := re.fullmatch(f"{repo}/releases/([0-9]+)", path):
    held = by_id(match[1])
    if method == "PATCH":
        stop_unless_workflows_are_mains()
        held.update(json.loads(body))
        held.update(github["changes"])
    if method == "DELETE":
        github["releases"].remove(held)
        end()
    end(held)
missing()
