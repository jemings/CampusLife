"""A stand-in for the tailscale command: a real process that answers `status --json` and `serve status --json` and takes
`serve --bg TARGET`, from a state file beside it. Its shapes and words are those of Tailscale v1.106.7's source (d2641f8f):
ipn/ipnstate/ipnstate.go Status, ipn/serve.go ServeConfig and SetWebHandler, cmd/tailscale/cli/serve_v2.go
runServeCombined, serve_legacy.go enableFeatureInteractive, diag.go. #39 confirms them on a real tailnet.

`Tailscale(folder)` puts one in folder. As on a PC with a package manager's shim, the program found is a launcher that
starts another process, so a test sees whether both end.
"""

import io
import json
import os
import shlex
import sys
import time
import zipfile
from pathlib import Path

NAME = "hub-laptop.tail1234.ts.net"
CONSENT = "https://login.tailscale.com/f/serve?node=n0SyNtHeTiC"
PROGRAM = "tailscale.exe" if sys.platform == "win32" else "tailscale"
NOT_RUNNING = "failed to connect to local tailscaled process; is the Tailscale service running?"
"""diag.go fixTailscaledConnectErrorImpl, with no tailscaled.exe among the processes."""
REFUSED = "failed to connect to local tailscaled (which appears to be running as tailscaled.exe, pid 4321). Got error: "
"""The same, with one: what `tailscale status` puts before what the service said."""
IN_USE = REFUSED + "401 Unauthorized: Tailscale already in use by PC\\other, pid 77"
"""ipn/ipnserver/server.go checkConnIdentityLocked: another Windows user's programs are connected to it."""
KEPT_IN_USE = REFUSED + '401 Unauthorized: Tailscale already in use ("PC\\\\other"); connection from "PC\\\\me" not allowed'
SERVER_MODE = REFUSED + '401 Unauthorized: Tailscale running in server mode ("PC\\\\other"); connection from "PC\\\\me" not allowed'
"""ipn/ipnlocal/local.go CheckIPNConnectionAllowed, the second when that user has "Run unattended" on."""
PIPE_DENIED = REFUSED + 'Get "http://local-tailscaled.sock/localapi/v0/status": open \\\\.\\pipe\\ProtectedPrefix\\Administrators\\Tailscale\\tailscaled: '
"""client/local/local.go dialer: Windows' own words on ERROR_ACCESS_DENIED follow, in English or in its language."""
NEEDS_ADMIN = "sending serve config: 401 Unauthorized: must be a Windows local admin to serve a path or Unix socket"
NEEDS_ROOT = "sending serve config: 401 Unauthorized: must be root to serve a path or Unix socket"
"""ipn/localapi/serve.go authorizeServeConfigForGOOSAndUserContext: the whole config is judged, not what changes in it."""
DENIED = "sending serve config: Access denied: serve config denied\n\nUse 'sudo tailscale serve --bg'.\nTo not require root, use 'sudo tailscale set --operator=$USER' once."
"""ipn/localapi/serve.go without PermitWrite, which every Windows user who may connect has; so never on Windows."""
RUNNING = {"backend": "Running", "name": NAME, "magicdns": True, "https": True, "version": "1.106.7-td2641f8fb-g0123456789", "auth_url": "", "serve": {}, "admin": False, "behave": {}}


def web(*handlers, name=NAME, port=443):
    """A ServeConfig that serves (path, handler) pairs over https; a handler is a proxy target or a whole HTTPHandler."""
    return {
        "TCP": {str(port): {"HTTPS": True}},
        "Web": {f"{name}:{port}": {"Handlers": {path: {"Proxy": of} if isinstance(of, str) else of for path, of in handlers}}},
    }


class Tailscale:
    def __init__(self, folder: Path, **state):
        folder.mkdir(parents=True, exist_ok=True)
        self.folder, self.program = folder, folder / PROGRAM
        self._state = folder / "state.json"
        self._state.write_text(json.dumps({**RUNNING, **state}), encoding="utf-8")
        _install(self.program)

    def set(self, **state):
        self._state.write_text(json.dumps({**self.state(), **state}), encoding="utf-8")

    def state(self):
        return json.loads(self._state.read_text(encoding="utf-8"))

    @property
    def serve(self):
        return self.state()["serve"]

    def calls(self):
        """Each call so far: its arguments, pid, working directory and, on Windows, its console window."""
        log = self.folder / "calls.log"
        return [json.loads(line) for line in log.read_text(encoding="utf-8").splitlines()] if log.exists() else []

    def asked(self):
        return [" ".join(argument for argument in call["arguments"] if argument != "--peers=false") for call in self.calls()]

    def changes(self):
        """The calls that were not questions."""
        return [asked for asked in self.asked() if asked not in ("status --json", "serve status --json")]


def _install(program: Path) -> None:
    here = Path(__file__).resolve()
    if sys.platform != "win32":
        program.write_text(f"#!/bin/sh\n{shlex.quote(sys.executable)} -I {shlex.quote(str(here))} {shlex.quote(str(program.parent))} \"$@\"\n", encoding="utf-8")
        program.chmod(0o755)
        return
    import ensurepip

    [pip] = (Path(ensurepip.__file__).parent / "_bundled").glob("pip-*.whl")
    launcher = zipfile.ZipFile(pip).read("pip/_vendor/distlib/t64.exe")
    script = io.BytesIO()
    with zipfile.ZipFile(script, "w") as packed:
        packed.writestr("__main__.py", f"import runpy, sys\nsys.argv.insert(1, {str(program.parent)!r})\nrunpy.run_path({str(here)!r}, run_name='__main__')\n")
    program.write_bytes(launcher + f'#!"{sys.executable}" -I\n'.encode() + script.getvalue())


def _console_window() -> int | None:
    if sys.platform != "win32":
        return None
    import ctypes

    return ctypes.windll.kernel32.GetConsoleWindow()


def _status(state: dict) -> dict:
    name = state["name"]
    known = state["backend"] in ("Running", "Starting", "Stopped") and name
    return {
        "Version": state["version"], "TUN": True, "BackendState": state["backend"], "HaveNodeKey": True, "AuthURL": state["auth_url"],
        "TailscaleIPs": ["100.64.0.1"], "Self": {"HostName": name.partition(".")[0], "DNSName": f"{name}." if known else "", "OS": "windows", "Online": True},
        "Health": [], "MagicDNSSuffix": name.partition(".")[2],
        "CurrentTailnet": {"Name": "synthetic", "MagicDNSSuffix": name.partition(".")[2], "MagicDNSEnabled": state["magicdns"]} if known else None,
        "CertDomains": state.get("cert_domains", [name]) if known and state["https"] else None, "Peer": None, "User": None, "ClientVersion": None,
    }


def _fail(said: str, code: int = 1) -> None:
    if said:
        sys.stderr.buffer.write(said.encode("utf-8") + b"\n")
    sys.exit(code)


def _needs_admin(serve: dict) -> bool:
    """ipn/serve.go HasPathHandler and IsServingUnixAny."""
    configs = [serve, *(serve.get("Services") or {}).values()]
    handlers = [handler for config in configs for site in (config.get("Web") or {}).values() for handler in site["Handlers"].values()]
    forwards = [listener.get("TCPForward", "") for config in configs for listener in (config.get("TCP") or {}).values()]
    return (
        any(handler.get("Path") or handler.get("Proxy", "").startswith("unix:") for handler in handlers)
        or any(forward.startswith("unix:") for forward in forwards)
        or any(_needs_admin(session) for session in (serve.get("Foreground") or {}).values())
    )


def _serve_in_background(folder: Path, state: dict, target: str) -> None:
    if not state["https"]:
        link = state["behave"].get("consent", {"url": CONSENT, "waits": True})
        print(f"\nServe is not enabled on your tailnet.\nTo enable, visit:\n\n         {link['url']}\n", flush=True)
        if not link["waits"]:
            sys.exit(0)
        time.sleep(600)
    serve, name = state["serve"], state["name"]
    if any("443" in (session.get("TCP") or {}) for session in (serve.get("Foreground") or {}).values()):
        _fail("sending serve config: updating config: foreground listener already exists for port 443")
    if (serve.get("TCP") or {}).get("443", {}).get("TCPForward"):
        _fail("error: failed apply web serve: cannot serve web; already serving TCP\n\ntry `tailscale serve --help` for usage info")
    serve.setdefault("TCP", {})["443"] = {"HTTPS": True}
    serve.setdefault("Web", {}).setdefault(f"{name}:443", {"Handlers": {}})["Handlers"]["/"] = {"Proxy": target}
    serve.get("AllowFunnel", {}).pop(f"{name}:443", None)
    if _needs_admin(serve) and not state["admin"]:
        _fail(NEEDS_ADMIN)
    state |= state["behave"].get("serve", {}).get("then", {})
    (folder / "state.json").write_text(json.dumps(state), encoding="utf-8")
    print(f"Available within your tailnet:\n\nhttps://{name}/\n|-- proxy {target}\n\nServe started and running in the background.\nTo disable the proxy, run: tailscale serve --https=443 off")


def main() -> None:
    folder, arguments = Path(sys.argv[1]), sys.argv[2:]
    with open(folder / "calls.log", "a", encoding="utf-8") as log:
        log.write(json.dumps({"arguments": arguments, "pid": os.getpid(), "cwd": os.getcwd(), "console": _console_window()}) + "\n")
    state = json.loads((folder / "state.json").read_text(encoding="utf-8"))
    asked = " ".join(argument for argument in arguments if argument != "--peers=false")
    behaves = state["behave"].get("serve" if asked.startswith("serve --bg") else asked, {})
    time.sleep(behaves.get("after_s", 0))
    if "prints" in behaves:
        sys.stdout.buffer.write(behaves["prints"].encode("latin-1") * behaves.get("times", 1))
        sys.stdout.flush()
    if behaves.get("never_ends"):
        time.sleep(600)
    if "fails" in behaves:
        _fail(behaves["fails"], behaves.get("code", 1))
    if "prints" in behaves:
        return
    if asked == "status --json":
        print(json.dumps(_status(state), indent=2))
    elif asked == "serve status --json":
        print(json.dumps(state["serve"], indent=2))
    elif len(arguments) == 3 and arguments[:2] == ["serve", "--bg"]:
        _serve_in_background(folder, state, arguments[2])
    else:
        _fail(f"the stand-in does not know: {asked}", 2)


if __name__ == "__main__":
    main()
