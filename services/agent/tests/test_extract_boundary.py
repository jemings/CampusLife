"""The child's boundary (S3) and the gates (S8 and the extractor issues' common decision), read from the source."""

import ast
import json
import subprocess
import sys
from pathlib import Path

import pytest

import campuslife_hub
from campuslife_hub.extract import child, extractors, fakes
from campuslife_hub.extract.limits import Limits

PACKAGE = Path(campuslife_hub.__file__).parent
CHILD_ROOTS = (
    "campuslife_hub.extract.child", *sorted({extractor.entry.partition(":")[0] for extractor in extractors.ALL}),
    extractors.LIBREOFFICE_ENTRY.partition(":")[0], fakes.ENTRY, "campuslife_hub.extract.overlay", "campuslife_hub.extract.ink_picture", "campuslife_hub.extract.page_view",
)
"""The entry modules the child runs: the converter's is registered only when the Hub has a LibreOffice (#59), and those that
draw handwriting are no reader's (#17)."""
CHILD_ALLOWED = frozenset({
    "__future__", "codecs", "collections", "contextlib", "csv", "dataclasses", "datetime", "enum", "errno", "hashlib", "html", "importlib", "io", "json",
    "os", "re", "shutil", "stat", "struct", "sys", "tempfile", "time", "types", "unicodedata", "pathlib", "typing", "xml", "zipfile", "zlib",
    "ast", "itertools", "math", "wave", "olefile", "pypdfium2", "tinytag",
})
"""What the child may import besides its own modules: no sqlite3, socket, asyncio or HTTP client. olefile, pypdfium2
and tinytag are the libraries outside the standard one."""
GATES = {
    "zipfile": frozenset({"extract/safe_zip.py"}),
    "xml": frozenset({"extract/safe_xml.py"}),
    "olefile": frozenset({"extract/cfb.py"}),
    "pypdfium2": frozenset({"extract/pdf.py"}),
    "subprocess": frozenset({"extract/office.py"}),
    "ctypes": frozenset({"extract/child.py"}),
    "httpcore": frozenset({"webfetch/__init__.py", "providers/openai.py"}),
}
"""The modules that alone import a module in the extractor package. subprocess is the converter's (#59): in the child,
only extract/office.py starts a program, soffice. ctypes is the child's alone, for PR_SET_DUMPABLE on Linux (#188). The Hub side outside the package uses
xml and subprocess for its own ends (autostart, the CLI). httpcore has two gates (#8 decision 16): the address gate
(#63), through which the Hub opens a connection to a page, and the OpenAI adapter, which speaks to the provider with
no client library and so no retry it does not make itself."""
GATED_IN_THE_WHOLE_HUB = frozenset({"zipfile", "olefile", "pypdfium2", "httpcore"})
"""Archives, compound files and PDFs are untrusted input wherever they are opened, and a URL wherever it is fetched."""


def module_path(name: str) -> Path:
    relative = Path(*name.split(".")[1:])
    package = PACKAGE / relative / "__init__.py"
    return package if package.exists() else (PACKAGE / relative).with_suffix(".py")


def imports(name: str) -> set[str]:
    """The modules name imports, absolute; a from-import of a package names each of its names as a module too."""
    tree = ast.parse(module_path(name).read_text(encoding="utf-8"))
    package = name if module_path(name).name == "__init__.py" else name.rpartition(".")[0]
    found = set()
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            found |= {alias.name for alias in node.names}
        elif isinstance(node, ast.ImportFrom):
            base = node.module or ""
            if node.level:
                parts = package.split(".")
                base = ".".join(parts[: len(parts) - node.level + 1] + ([base] if base else []))
            found.add(base)
            found |= {f"{base}.{alias.name}" for alias in node.names if module_path(f"{base}.{alias.name}").exists()} if base.startswith("campuslife_hub") else set()
    return found


def child_closure() -> tuple[set[str], dict[str, set[str]]]:
    """The Hub modules the child loads, and each other top-level module they import with the Hub modules importing it."""
    seen, outside, todo = set(), {}, list(CHILD_ROOTS)
    while todo:
        name = todo.pop()
        if name in seen:
            continue
        seen.add(name)
        parts = name.split(".")
        todo += [".".join(parts[:end]) for end in range(1, len(parts))]
        for imported in imports(name) if module_path(name).exists() else ():
            if imported.startswith("campuslife_hub"):
                todo.append(imported)
            else:
                outside.setdefault(imported.split(".")[0], set()).add(name)
    return seen, outside


def module_file(name: str) -> str:
    return module_path(name).relative_to(PACKAGE).as_posix()


def outside_the_rules(outside: dict[str, set[str]]) -> dict[str, set[str]]:
    """Each outside module the child may not import, or imports from a module other than its gate."""
    return {
        module: importers for module, importers in outside.items()
        if not (module in CHILD_ALLOWED or {module_file(importer) for importer in importers} <= GATES.get(module, frozenset()))
    }


def test_the_child_imports_only_extract_modules_and_the_allowed_modules():
    hub_modules, outside = child_closure()

    assert {name for name in hub_modules if not name.startswith("campuslife_hub.extract")} <= {"campuslife_hub"}
    assert outside_the_rules(outside) == {}
    assert {"campuslife_hub.extract.framework", "campuslife_hub.extract.running", "campuslife_hub.extract.bodies"}.isdisjoint(hub_modules)


def test_the_check_sees_a_forbidden_import(monkeypatch):
    monkeypatch.setattr(sys.modules[__name__], "imports", lambda name: {"sqlite3"} if name == "campuslife_hub.extract.child" else set())

    assert outside_the_rules(child_closure()[1]) == {"sqlite3": {"campuslife_hub.extract.child"}}


def test_the_child_may_parse_code_and_read_media_headers(monkeypatch):
    """#13: ast splits Python code, struct and wave read container headers, tinytag reads audio tags."""
    readers = {"ast", "struct", "wave", "tinytag"}
    monkeypatch.setattr(sys.modules[__name__], "imports", lambda name: readers if name == "campuslife_hub.extract.child" else set())

    assert outside_the_rules(child_closure()[1]) == {}


@pytest.mark.parametrize("module", ["ast", "struct", "wave", "tinytag", "tempfile"])
def test_a_module_the_child_may_parse_with_loads_with_the_blocked_modules_blocked(module):
    """tinytag too, outside the standard library: it imports nothing the child blocks (#13 decision 4). tempfile is
    safe_zip's, which writes an inner archive to the work directory (TMPDIR) rather than holding it."""
    program = f"import sys\nfor name in {child.BLOCKED!r}:\n    sys.modules[name] = None\nimport {module}\n"

    ran = subprocess.run([sys.executable, "-I", "-c", program], capture_output=True, text=True, timeout=60)

    assert ran.returncode == 0, ran.stderr


def test_the_check_lets_the_child_start_a_program_from_the_office_gate_only():
    office = {"subprocess": {"campuslife_hub.extract.office"}}
    elsewhere = {"subprocess": {"campuslife_hub.extract.office", "campuslife_hub.extract.text"}}

    assert outside_the_rules(office) == {}
    assert outside_the_rules(elsewhere) == elsewhere


def scope(module: str) -> Path:
    return PACKAGE if module in GATED_IN_THE_WHOLE_HUB else PACKAGE / "extract"


def importers_of(module: str) -> set[str]:
    found = set()
    for path in scope(module).rglob("*.py"):
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            names = [alias.name for alias in node.names] if isinstance(node, ast.Import) else [node.module] if isinstance(node, ast.ImportFrom) else []
            if any(name and name.split(".")[0] == module for name in names):
                found.add(path.relative_to(PACKAGE).as_posix())
    return found


@pytest.mark.parametrize(("module", "gates"), sorted(GATES.items()))
def test_only_the_gates_import_their_module(module, gates):
    assert importers_of(module) == gates


def test_httpcore_has_exactly_two_gates():
    assert GATES["httpcore"] == {"webfetch/__init__.py", "providers/openai.py"}
    assert importers_of("httpcore") == GATES["httpcore"]


def hub_importers_of(name: str) -> set[str]:
    """The Hub modules that import the Hub module name, absolute or relative, or a name from it."""
    found = set()
    for path in PACKAGE.rglob("*.py"):
        relative = path.relative_to(PACKAGE)
        package = ["campuslife_hub", *relative.parent.parts]
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            if isinstance(node, ast.Import):
                named = {alias.name for alias in node.names}
            elif isinstance(node, ast.ImportFrom):
                base = node.module or ""
                if node.level:
                    base = ".".join(package[: len(package) - node.level + 1] + ([base] if base else []))
                named = {base} | {f"{base}.{alias.name}" for alias in node.names}
            else:
                continue
            if name in named:
                found.add(relative.as_posix())
    return found


def test_only_the_gateway_reaches_a_provider_adapter():
    """D8: every provider call goes through ProviderGateway, so no other module can hold an adapter."""
    assert hub_importers_of("campuslife_hub.providers.openai") == {"providers/gateway.py"}


def replies_read(member: str) -> set[tuple[str, str]]:
    """The functions of the Hub that read member of a call's reply (….reply.member), as (module, function)."""
    return {
        (path.relative_to(PACKAGE).as_posix(), function.name)
        for path in PACKAGE.rglob("*.py")
        for function in ast.walk(ast.parse(path.read_text(encoding="utf-8"))) if isinstance(function, ast.FunctionDef | ast.AsyncFunctionDef)
        for node in ast.walk(function)
        if isinstance(node, ast.Attribute) and node.attr == member and isinstance(node.value, ast.Attribute) and node.value.attr == "reply"
    }


def test_whoever_reads_a_replys_text_reads_why_it_was_cut():
    """A cut answer must not pass for a whole one (#228): no caller may take the text and leave the cut."""
    reading = replies_read("text")
    assert reading == {("qa.py", "answered"), ("ink_ocr.py", "_read_ink"), ("classify.py", "classify"), ("lectures.py", "_hear"), ("lectures.py", "see"), ("lectures.py", "_send_pages"), ("lectures.py", "note")}
    assert reading <= replies_read("cut")


def test_the_check_sees_an_adapter_imported_past_the_gateway(monkeypatch, tmp_path):
    monkeypatch.setattr(sys.modules[__name__], "PACKAGE", tmp_path)
    (tmp_path / "providers").mkdir()
    (tmp_path / "providers" / "gateway.py").write_text("from .openai import OpenAI\n", encoding="utf-8")
    (tmp_path / "rogue.py").write_text("from .providers import openai\n", encoding="utf-8")
    (tmp_path / "absolute.py").write_text("import campuslife_hub.providers.openai\n", encoding="utf-8")

    assert hub_importers_of("campuslife_hub.providers.openai") == {"providers/gateway.py", "rogue.py", "absolute.py"}


GATEWAY_INSIDES = frozenset({"_adapters", "_key_store"})
"""What ProviderGateway holds and keeps to itself: with either, a handler could send past the policy, the asking first,
the budget and the audit log."""


def hub_modules_naming(names: frozenset[str]) -> set[str]:
    """The Hub modules that reach an attribute of one of these names, as obj.name or by the name as a string."""
    found = set()
    for path in PACKAGE.rglob("*.py"):
        for node in ast.walk(ast.parse(path.read_text(encoding="utf-8"))):
            if (isinstance(node, ast.Attribute) and node.attr in names) or (isinstance(node, ast.Constant) and node.value in names):
                found.add(path.relative_to(PACKAGE).as_posix())
    return found


def test_only_the_gateway_reaches_the_adapters_and_the_keys_it_holds():
    """D8: a handler gets the gateway in its context and nothing in it to send with but call()."""
    assert hub_modules_naming(GATEWAY_INSIDES) == {"providers/gateway.py"}
    assert hub_importers_of("campuslife_hub.providers.gateway.adapters") == {"host.py"}
    assert hub_importers_of("campuslife_hub.providers.keys") == {"providers/gateway.py", "host.py", "cli.py"}


def test_the_check_sees_the_gateways_insides_reached_past_it(monkeypatch, tmp_path):
    monkeypatch.setattr(sys.modules[__name__], "PACKAGE", tmp_path)
    (tmp_path / "providers").mkdir()
    (tmp_path / "providers" / "gateway.py").write_text("class G:\n    def __init__(self):\n        self._adapters = {}\n", encoding="utf-8")
    (tmp_path / "rogue.py").write_text("def send(context):\n    return context.gateway._adapters\n", encoding="utf-8")
    (tmp_path / "by_name.py").write_text("def key(gateway):\n    return getattr(gateway, '_key_store')\n", encoding="utf-8")

    assert hub_modules_naming(GATEWAY_INSIDES) == {"providers/gateway.py", "rogue.py", "by_name.py"}


@pytest.mark.parametrize("module", sorted(GATES))
def test_no_module_reaches_a_gated_module_by_name(module):
    """__import__ and importlib take the name as a string."""
    hits = [
        path for path in scope(module).rglob("*.py")
        if f"'{module}'" in path.read_text(encoding="utf-8") or f'"{module}"' in path.read_text(encoding="utf-8")
    ]

    assert hits == []


CHILD_WITHOUT_UNAME = (
    "import os, runpy\n"
    "if hasattr(os, 'uname'):\n"
    "    del os.uname\n"
    "runpy.run_module('campuslife_hub.extract.child', run_name='__main__', alter_sys=True)\n"
)
"""The child as -m starts it, its os without uname whatever the system, as on Windows: there platform.uname(), which
pypdfium2's loader calls through platform.system(), imports socket for the node name."""
NOT_IN_THE_CHILD = frozenset(child.BLOCKED)
"""No database, network or contract validator in the child: none loaded, and each blocked, so an import of it fails."""


def test_a_library_that_reaches_for_socket_loads_no_network_module_in_the_child(tmp_path):
    """The fake modules reader imports every extractor module, pdf and so pypdfium2 among them, and office, which
starts soffice through subprocess (#59)."""
    (tmp_path / "input").write_bytes(b"synthetic")
    request = {"op": "extract", "path": str(tmp_path / "input"), "limits": Limits().to_json(), "entry": f"{fakes.ENTRY}:modules", "params": {}}

    ran = subprocess.run([sys.executable, "-I", "-c", CHILD_WITHOUT_UNAME], input=json.dumps(request), capture_output=True, text=True, timeout=60)

    assert ran.returncode == 0, ran.stderr
    loaded = set(json.loads(ran.stdout)["blocks"][0]["text"].split("\n"))
    assert {"pypdfium2", "platform", "campuslife_hub.extract.office", "subprocess", "shutil"} <= loaded
    assert {"ast", "html", "campuslife_hub.extract.code", "campuslife_hub.extract.notebook", "campuslife_hub.extract.subtitles"} <= loaded
    assert NOT_IN_THE_CHILD & loaded == set()


@pytest.mark.parametrize("module", ["socket", "_socket", "_ssl", "_sqlite3"])
def test_a_child_that_loaded_a_blocked_module_before_main_refuses_to_run(tmp_path, module):
    """Blocking cannot unload a module: the child's own imports run before main, so one of them loading a blocked
    module (olefile, imported through sniff, is one such import) must stop the child rather than be hidden."""
    (tmp_path / "input").write_bytes(b"synthetic")
    request = {"op": "extract", "path": str(tmp_path / "input"), "limits": Limits().to_json(), "entry": f"{fakes.ENTRY}:modules", "params": {}}
    program = f"import {module}, runpy\nrunpy.run_module('campuslife_hub.extract.child', run_name='__main__', alter_sys=True)\n"

    ran = subprocess.run([sys.executable, "-I", "-c", program], input=json.dumps(request), capture_output=True, text=True, timeout=60)

    assert (ran.returncode, ran.stdout) == (1, "")
    assert "before it could block them" in ran.stderr
    assert module in ran.stderr.rpartition("the child loaded ")[2].partition(" before")[0].split(", ")
