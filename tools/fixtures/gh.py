#!/usr/bin/env python3
"""A gh that keeps one repository in github.json beside it: what tools/release.py and tools/signing_key.py ask, and no more.

The answers have the shape of api.github.com's own (2026-12-30); a path nobody expected is a 404.
"""

import json, re, sys
from pathlib import Path

state = Path(__file__).with_name("github.json")
github = json.loads(state.read_text())
words = sys.argv[1:]
if words[:2] == ["repo", "view"]:
    print(json.dumps({"nameWithOwner": "someone/CampusLife", "viewerPermission": github["permission"]}))
    sys.exit()
if words[:2] == ["secret", "set"]:
    assert words[3:] == ["--env", "release", "--repo", "someone/CampusLife"], words
    github["secrets"][words[2]] = {"value": sys.stdin.read(), "guarded": bool(github["environment"] and github["environment"]["protection_rules"])}
    state.write_text(json.dumps(github))
    sys.exit()
assert words.pop(0) == "api", "only gh api is known beyond"
method, headers, body, paged = None, [], None, False
while words[1:] or words[0].startswith("-"):
    word = words.pop(0)
    if word in ("--paginate", "--slurp"):
        paged = True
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
github["calls"].append(f"{method} {path}")

def end(answer=None, code=0, said=""):
    state.write_text(json.dumps(github))
    if isinstance(answer, bytes):
        sys.stdout.buffer.write(answer)
    elif answer is not None:
        print(json.dumps([answer] if paged else answer))
    if said:
        print(said, file=sys.stderr)
    sys.exit(code)

def missing():
    end({"message": "Not Found", "status": "404"}, 1, "gh: Not Found (HTTP 404)")

for pattern in github["fails"]:
    if re.search(pattern, f"{method} {path}"):
        end({"message": "oops"}, 1, "gh: Server Error (HTTP 502)")

def by_id(number):
    return next((each for each in github["releases"] if each["id"] == int(number)), None) or missing()

repo = "repos/someone/CampusLife"
if match := re.fullmatch(f"{repo}/git/matching-refs/tags/(.+)", path):
    end([{"ref": f"refs/tags/{tag}"} for tag in github["tags"] if tag.startswith(match[1])])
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
        held.update(json.loads(body))
        held.update(github["changes"])
    if method == "DELETE":
        github["releases"].remove(held)
        end()
    end(held)
missing()
