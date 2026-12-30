"""The setup itself, on a Windows of its own: it makes a Windows user, installs, updates and removes as that user.

It runs only when CAMPUSLIFE_TRY_SETUP is 1, as it does in hub.yml, and needs an administrator who can make that user. The
tests are one story and run in their order. The user is a standard one with a Korean name with a space in it, so everything
the setup does is tried without administrator rights and in such a path.
"""

import ctypes
import hashlib
import json
import os
import re
import shutil
import socket
import sqlite3
import stat
import struct
import subprocess
import sys
import time
from collections import Counter
from contextlib import closing
from pathlib import Path

import build
import pytest

pytestmark = pytest.mark.skipif(os.environ.get("CAMPUSLIFE_TRY_SETUP") != "1", reason="installs CampusLife on this PC, as a Windows user it makes")

if sys.platform == "win32":
    from windows_user import ConsoleWindows, WindowsUser, powershell, programs_from, until

AGENT_TESTS = build.REPOSITORY / "services" / "agent" / "tests"
TASK = "CampusLife Hub"
UNINSTALL_KEY = r"HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\CampusLife_is1"


def higher(version):
    major, minor, patch = map(int, version.split("."))
    return f"{major}.{minor}.{patch + 1}"


@pytest.fixture(scope="module")
def setups(tmp_path_factory):
    """The setup of this commit, and one of the next version made from a copy of it; the folder each installs, too."""
    folder = tmp_path_factory.mktemp("setups")
    copied = folder / "next"
    for part in ("services/agent", "packages/api-contracts", "packaging/windows", "apps/android/app/src/main/res"):
        shutil.copytree(build.REPOSITORY / part, copied / part, ignore=shutil.ignore_patterns(".venv", "__pycache__", "build", "dist", ".pytest_cache"))
    (copied / "VERSION").write_text(f"{higher(build.version())}\n", encoding="utf-8")
    made = {}
    for name, repository, version in (("this", build.REPOSITORY, build.version()), ("next", copied, higher(build.version()))):
        work, dist = folder / f"work-{name}", folder / f"dist-{name}"
        began = time.monotonic()
        finished = subprocess.run(
            [sys.executable, str(repository / "packaging" / "windows" / "build.py"), "--work", str(work), "--dist", str(dist)],
            capture_output=True, text=True, encoding="utf-8", errors="replace",
        )
        assert finished.returncode == 0, finished.stdout + finished.stderr
        print(f"built {version} in {time.monotonic() - began:.0f} s: {finished.stdout.strip()}")
        made[name] = (dist / "CampusLife-Setup.exe", work / "program", version)
    if kept := os.environ.get("CAMPUSLIFE_KEEP_SETUP"):
        Path(kept).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(made["this"][0], kept)
    return made


class Pc:
    """A user's PC, as far as the setup has to do with it."""

    def __init__(self, user):
        self.user = user
        self.app = user.profile / "AppData" / "Local" / "Programs" / "CampusLife"
        self.root = user.profile / "AppData" / "Local" / "CampusLife"
        self.log = ""

    def install(self, setup, *options):
        """Runs the setup without a word on the screen; its exit code. What it logged is in log."""
        exe = self.user.shared / "CampusLife-Setup.exe"
        shutil.copyfile(setup[0], exe)
        return self._ran(exe, *options)

    def uninstall(self):
        """As "설치된 앱" does, with the command the setup left for it."""
        command = self.user.powershell(f"(Get-ItemProperty '{UNINSTALL_KEY}').UninstallString")
        exe, options = re.fullmatch(r'"([^"]+)" ?(.*)', command).groups()
        return self._ran(Path(exe), *options.split())

    def _ran(self, exe, *options):
        """The log is where Inno Setup puts it when nobody names a file, if it writes one."""
        kept = self.user.profile / "AppData" / "Local" / "Temp"
        before = set(kept.glob("*etup Log *.txt")) | set(kept.glob("*nstall Log *.txt"))
        began = time.monotonic()
        with ConsoleWindows() as consoles:
            code = self.user.run(exe, "/VERYSILENT", "/SUPPRESSMSGBOXES", "/NORESTART", *options).code
        logs = (set(kept.glob("*etup Log *.txt")) | set(kept.glob("*nstall Log *.txt"))) - before
        self.log = "".join(log.read_text(encoding="utf-8-sig", errors="replace") for log in logs)
        (self.user.shared / "setup.log").write_text(self.log, encoding="utf-8")
        print(f"{exe.name} exited {code} after {time.monotonic() - began:.0f} s")
        assert consoles == [], "a console window was on the screen"
        return code

    def hub(self, *arguments):
        return self.user.run(self.app / "python" / "python.exe", "-X", "utf8", "-I", "-m", "campuslife_hub.cli", *arguments)

    def hub_does(self, *arguments):
        finished = self.hub(*arguments)
        assert finished.code == 0, finished.said
        return finished.said

    def jobs(self):
        said = re.search(r"^jobs (.*)$", self.hub_does("status"), re.MULTILINE).group(1)
        return Counter({state: int(count) for state, count in (each.split("=") for each in said.split())})

    def hubs(self, folder=None):
        return [pid for pid, command in programs_from(folder or self.app).items() if command.rstrip().endswith("serve") or " serve " in command]

    def task(self, name=TASK):
        """What the task runs and whether it is on; None when there is none."""
        said = self.user.powershell(
            f"$task = Get-ScheduledTask | Where-Object TaskName -eq '{name}'\n"
            "if ($task) { \"$($task.Actions[0].Execute)`t$($task.Actions[0].Arguments)`t$($task.Settings.Enabled)\" }"
        )
        return said.split("\t") if said else None

    def last_page(self):
        """What the setup had to say at the end, beyond the usual."""
        _, _, said = self.log.partition("For the last page: ")
        return re.split(r"\n\d{4}-\d\d-\d\d ", said)[0]

    def sets_data_root(self, root):
        """CAMPUSLIFE_ROOT, from the next program on, as after another logon."""
        self.user.powershell(f"[Environment]::SetEnvironmentVariable('CAMPUSLIFE_ROOT', {f"'{root}'" if root else '$null'}, 'User')")

    def serves(self, root):
        """A Hub of this program on that data root, started as its task would start it."""
        self.user.start(self.app / "python" / "pythonw.exe", "-I", "-m", "campuslife_hub.cli", "--root", root, "serve", heard=False)
        until(lambda: self.hub("--root", root, "status").code == 0, 120)

    def is_registered(self):
        return self.user.powershell(f"Test-Path '{UNINSTALL_KEY}'") == "True"

    def times(self):
        return {name: held.st_mtime_ns for name, held in self.installed().items()}

    def installed(self):
        return {path.relative_to(self.app).as_posix(): path.stat() for path in self.app.rglob("*") if path.is_file() and not path.name.startswith("unins")}


def files_of(program):
    return {path.relative_to(program).as_posix(): path.stat().st_size for path in program.rglob("*") if path.is_file()}


def bytes_of(folder):
    return {
        path.relative_to(folder).as_posix(): hashlib.sha256(path.read_bytes()).hexdigest() if path.is_file() else None for path in folder.rglob("*")
    }


@pytest.fixture(scope="module")
def pc():
    return Pc(WindowsUser("캠퍼스 학생"))


def make(script, folder):
    """script with the Hub's own makers of synthetic files."""
    start = "import sys; sys.path.insert(0, sys.argv[1]); from pathlib import Path; import pdf_files, office_files; folder = Path(sys.argv[2]);"
    subprocess.run([sys.executable, "-c", start + script, str(AGENT_TESTS), str(folder)], check=True)


@pytest.fixture
def synthetic(pc):
    """Files with a word each to find, of kinds that the Hub reads in a child process."""
    made = pc.user.shared / "합성 자료"
    made.mkdir(exist_ok=True)
    make(
        "pdf_files.pdf(folder / '강의 1.pdf', ['합성 강의 첫째 쪽', '합성 강의 둘째 쪽']);"
        "office_files.docx(folder / '과제.docx', office_files.paragraph('합성 과제'));"
        "(folder / '메모.md').write_text('# 합성 메모\\n\\n본문입니다.\\n', encoding='utf-8')",
        made,
    )
    return sorted(made.iterdir())


def test_a_look_for_console_windows_that_breaks_is_not_taken_for_none(monkeypatch):
    def breaks(self):
        raise OSError("no windows")

    with pytest.raises(OSError, match="no windows"), ConsoleWindows():
        monkeypatch.setattr(ConsoleWindows, "_now", breaks)
        time.sleep(0.5)


def test_a_folder_of_the_users_choice_is_refused_and_what_is_in_it_stays(pc, setups):
    mine = pc.user.shared / "내 도구"
    (mine / "python").mkdir(parents=True)
    (mine / "python" / "python.exe").write_bytes(b"mine")

    assert pc.install(setups["this"], f"/DIR={mine}") == 7

    assert "정해진 폴더에만" in pc.log and str(pc.app) in pc.log
    assert (mine / "python" / "python.exe").read_bytes() == b"mine" and len(list(mine.rglob("*"))) == 2
    assert not pc.app.exists() and not pc.root.exists() and not pc.is_registered()


def test_an_installation_without_a_word_makes_a_hub_that_serves(pc, setups):
    assert pc.install(setups["this"]) == 0, pc.log

    assert {name: held.st_size for name, held in pc.installed().items()} == files_of(setups["this"][1])
    execute, arguments, on = pc.task()
    assert Path(execute) == pc.app / "python" / "pythonw.exe" and on == "True"
    assert arguments == f'-I -m campuslife_hub.cli --root "{pc.root}" serve'
    assert len(pc.hubs()) == 1 and str(pc.root) in pc.hub_does("status")
    assert "code=" not in pc.log and "다시 만들었습니다" not in pc.log


def test_the_user_who_installed_it_is_no_administrator(pc):
    assert pc.user.powershell("([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole('Administrators')") == "False"


def test_windows_shows_it_with_its_icon_and_version(pc, setups):
    setup, _, version = setups["this"]
    name, shown, icon, command = pc.user.powershell(
        f"$entry = Get-ItemProperty '{UNINSTALL_KEY}'; \"$($entry.DisplayName)|$($entry.DisplayVersion)|$($entry.DisplayIcon)|$($entry.QuietUninstallString)\""
    ).split("|")
    assert (name, shown, Path(icon)) == ("CampusLife", version, pc.app / "campuslife.ico") and "unins000.exe" in command
    assert powershell(f"(Get-Item '{setup}').VersionInfo.FileVersion").startswith(version)

    menu = pc.user.profile / "AppData" / "Roaming" / "Microsoft" / "Windows" / "Start Menu" / "Programs"
    target, arguments, directory, icon = pc.user.powershell(
        f"$link = (New-Object -ComObject Shell.Application).Namespace('{menu}').ParseName('CampusLife.lnk').GetLink; $icon = ''\n"
        "$null = $link.GetIconLocation([ref]$icon); \"$($link.Path)|$($link.Arguments)|$($link.WorkingDirectory)|$icon\""
    ).split("|")
    assert Path(target) == pc.app / "python" / "pythonw.exe" and arguments == "-I -m campuslife_hub.cli open"
    assert Path(directory) == pc.user.profile and Path(icon) == pc.app / "campuslife.ico"


def test_the_setup_has_the_icon_and_installs_the_licences_of_all_it_brings(pc, setups):
    setup = setups["this"][0].read_bytes()
    ico = (pc.app / "campuslife.ico").read_bytes()
    pictures = [struct.unpack_from("<II", ico, 6 + 16 * number + 8) for number in range(struct.unpack_from("<H", ico, 4)[0])]
    assert pictures and all(ico[start : start + size] in setup for size, start in pictures)

    licences = {path.name: sum(text.stat().st_size for text in ([path] if path.is_file() else path.rglob("*")) if text.is_file()) for path in (pc.app / "licenses").iterdir()}
    brought = {re.sub(r"[-_.]+", "-", info.name.removesuffix(".dist-info").rpartition("-")[0]).lower() for info in (pc.app / "python/Lib/site-packages").glob("*.dist-info")}
    assert len(brought) > 20
    assert {name.rpartition("-")[0] for name in licences if name not in ("python", "inno-setup.txt")} == brought - set(build.OURS)
    assert {"python", "inno-setup.txt"} <= set(licences) and min(licences.values()) > 100


def test_an_import_is_read_by_the_hubs_child_processes_and_writes_nothing_into_the_program(pc, synthetic):
    before = pc.installed()

    pc.hub_does("import", *synthetic)
    until(lambda: (jobs := pc.jobs())["succeeded"] >= len(synthetic) and jobs["queued"] == jobs["running"] == 0, 180)

    assert pc.jobs()["failed"] == 0
    assert {name: (held.st_size, held.st_mtime_ns) for name, held in pc.installed().items()} == {
        name: (held.st_size, held.st_mtime_ns) for name, held in before.items()
    }


@pytest.mark.parametrize("flags", [["-I"], []], ids=["as the Hub runs it", "without -I"])
def test_python_looks_for_modules_only_in_the_installation(pc, flags):
    """Whatever another Python left in the registry or the environment; the runner has some."""
    pc.user.powershell(r"New-Item -Force 'HKCU:\Software\Python\PythonCore\3.12\PythonPath' -Value 'C:\elsewhere' | Out-Null")
    script = pc.user.shared / "paths.py"
    script.write_text("import sys, json; print(json.dumps([sys.path, sys.prefix]))", encoding="utf-8")

    said = pc.user.powershell(f"$env:PYTHONPATH = 'C:\\elsewhere'; $env:PYTHONHOME = 'C:\\elsewhere'; & '{pc.app}\\python\\python.exe' -X utf8 {' '.join(flags)} '{script}'")

    paths, prefix = json.loads(said)
    outside = [path for path in [*paths, prefix] if not Path(path).is_relative_to(pc.app)]
    assert outside in ([], [str(pc.user.shared)]) and paths


def test_an_update_over_a_working_hub_keeps_data_settings_and_the_switched_off_task(pc, setups):
    pc.hub_does("settings", "set", "--trash-days", "365")
    pc.user.powershell(f"Disable-ScheduledTask -TaskName '{TASK}' | Out-Null")
    settings, captures = (pc.root / "serve.json").read_bytes(), pc.hub_does("ls")
    many = [pc.user.shared / f"{number}.pdf" for number in range(30)]
    make("pdf_files.pdf(folder / '0.pdf', [f'합성 쪽 {number}' for number in range(1500)])", pc.user.shared)
    for number, path in enumerate(many[1:], 1):
        path.write_bytes(many[0].read_bytes() + b"\n" * number)
    pc.hub_does("import", *(path.name for path in many))
    jobs = pc.jobs()
    assert jobs["queued"] + jobs["running"] > 0, "the Hub was done before the update began"

    assert pc.install(setups["next"]) == 0, pc.log

    assert {name: held.st_size for name, held in pc.installed().items()} == files_of(setups["next"][1])
    assert [path.name for path in pc.app.iterdir() if path.is_dir()].count("python.old") == 0
    assert (pc.root / "serve.json").read_bytes() == settings and set(captures.splitlines()) <= set(pc.hub_does("ls").splitlines())
    assert len(pc.hubs()) == 1
    until(lambda: (jobs := pc.jobs())["queued"] == jobs["running"] == 0, 300)
    assert pc.jobs()["failed"] == 0
    assert pc.task()[2] == "False" and "전에 꺼 둔 자동 시작은 그대로 꺼 두었습니다" in pc.log
    assert "다시 만들었습니다" not in pc.log
    pc.user.powershell(f"Enable-ScheduledTask -TaskName '{TASK}' | Out-Null")


def test_an_update_that_finds_no_task_makes_it_again_and_says_so(pc, setups):
    pc.user.powershell(f"Unregister-ScheduledTask -TaskName '{TASK}' -Confirm:$false")

    assert pc.install(setups["next"]) == 0, pc.log

    assert "다시 만들었습니다" in pc.last_page() and "'사용 안 함'" in pc.last_page() and pc.task()[2] == "True"


def test_an_older_setup_is_refused(pc, setups):
    before = {name: held.st_mtime_ns for name, held in pc.installed().items()}

    assert pc.install(setups["this"]) == 1

    assert "더 새로운 CampusLife" in pc.log
    assert {name: held.st_mtime_ns for name, held in pc.installed().items()} == before and len(pc.hubs()) == 1


def test_a_hub_that_does_not_stop_is_left_as_it_is(pc, setups):
    """Held still by Windows, it neither ends nor answers."""
    before = {name: held.st_mtime_ns for name, held in pc.installed().items()}
    with frozen(pc.hubs()[0]):
        assert pc.install(setups["next"]) == 7

    assert "1분 안에 끝나지 않았습니다" in pc.log and "지금 있는 프로그램은 그대로" in pc.log
    assert {name: held.st_mtime_ns for name, held in pc.installed().items()} == before
    assert pc.hub("open", "--no-browser").code == 0 and len(pc.hubs()) == 1


class frozen:
    def __init__(self, pid):
        self._handle = ctypes.windll.kernel32.OpenProcess(0x0800, False, pid)

    def __enter__(self):
        assert ctypes.windll.ntdll.NtSuspendProcess(self._handle) == 0

    def __exit__(self, *exc_info):
        assert ctypes.windll.ntdll.NtResumeProcess(self._handle) == 0


def test_a_file_that_is_held_stops_the_update_before_anything_is_deleted(pc, setups):
    before = {name: held.st_mtime_ns for name, held in pc.installed().items()}
    with (pc.app / "python" / "LICENSE.txt").open("rb"):
        assert pc.install(setups["next"]) == 7

    assert "아무것도 지우지 않았습니다" in pc.log
    assert {name: held.st_mtime_ns for name, held in pc.installed().items()} == before
    assert pc.hub("open", "--no-browser").code == 0


def test_a_program_of_the_users_own_is_named_and_not_ended(pc, setups):
    script = pc.user.shared / "내 일.py"
    script.write_text("import time; time.sleep(600)", encoding="utf-8")
    pc.user.start(pc.app / "python" / "python.exe", script)
    [mine] = until(lambda: [pid for pid, command in programs_from(pc.app).items() if "내 일.py" in command])

    assert pc.install(setups["next"]) == 7

    assert f"(PID {mine})" in pc.log and "내 일.py" in pc.log and mine in programs_from(pc.app)
    subprocess.run(["taskkill", "/F", "/PID", str(mine)], check=True, capture_output=True)


def test_a_program_that_windows_does_not_tell_the_user_about_stops_the_update_too(pc, setups):
    """It is another user's, here the runner's: its path is hidden from the user who installs."""
    before = {name: held.st_mtime_ns for name, held in pc.installed().items()}
    other = subprocess.Popen([str(pc.app / "python" / "python.exe"), "-I", "-c", "import time; time.sleep(600)"])
    try:
        assert pc.install(setups["next"]) == 7
    finally:
        other.kill()
        other.wait()

    assert "프로그램이 아직 돌고 있습니다" in pc.log
    assert {name: held.st_mtime_ns for name, held in pc.installed().items()} == before
    assert pc.hub("open", "--no-browser").code == 0


def a_window_of_a_failed_open(pc):
    """The window of the Start menu's CampusLife whose Hub could not start, as another program has its port."""
    pc.hub_does("stop", "--wait")
    with socket.socket() as taken:
        taken.bind(("127.0.0.1", 8731))
        taken.listen()
        pc.user.start(pc.app / "python" / "pythonw.exe", "-I", "-m", "campuslife_hub.cli", "open", heard=False)
        [pid] = until(lambda: [pid for pid, command in programs_from(pc.app).items() if command.endswith(" open")])
        until(lambda: has_a_window(pid), 120)
    return pid


def has_a_window(pid):
    found = []
    each = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)

    def look(window, _):
        owner = ctypes.c_ulong()
        ctypes.windll.user32.GetWindowThreadProcessId(ctypes.c_void_p(window), ctypes.byref(owner))
        if owner.value == pid and ctypes.windll.user32.IsWindowVisible(ctypes.c_void_p(window)):
            found.append(window)
        return True

    ctypes.windll.user32.EnumWindows(each(look), None)
    return bool(found)


def test_an_update_closes_the_window_that_told_the_user_to_install_again(pc, setups):
    pid = a_window_of_a_failed_open(pc)

    assert pc.install(setups["next"]) == 0, pc.log

    assert pid not in programs_from(pc.app) and len(pc.hubs()) == 1


def test_a_failing_init_is_said_and_the_setup_goes_on_when_it_is_run_again(pc, setups):
    pc.hub_does("stop", "--wait")
    database = pc.root / "database" / "campuslife.sqlite3"
    with closing(sqlite3.connect(database)) as conn:
        [version] = conn.execute("PRAGMA user_version").fetchone()
        conn.execute("PRAGMA user_version = 999")

    assert pc.install(setups["next"]) == 103
    assert "자료 폴더를 준비하지 못해" in pc.log and "더 새로운 버전" in pc.log and "schema version 999" in pc.log

    with closing(sqlite3.connect(database)) as conn:
        conn.execute(f"PRAGMA user_version = {version}")
    assert pc.install(setups["next"]) == 0, pc.log
    assert len(pc.hubs()) == 1


def test_a_setup_that_was_cut_off_is_finished_by_the_next(pc, setups):
    """As far as the old program was moved away and half of the new one copied."""
    pc.hub_does("stop", "--wait")
    shutil.copytree(pc.app / "python" / "DLLs", pc.app / "python.old" / "DLLs")
    shutil.rmtree(pc.app / "python" / "Lib")

    assert pc.install(setups["next"]) == 0, pc.log

    assert {name: held.st_size for name, held in pc.installed().items()} == files_of(setups["next"][1]) and len(pc.hubs()) == 1


@pytest.fixture(scope="module")
def other_root(pc):
    made = pc.user.profile / "복원한 자료"
    pc.hub_does("--root", made, "init")
    return made


def test_an_update_leaves_a_hub_and_its_task_on_other_data_as_they_are(pc, setups, other_root):
    """As after README's "복원": the task was registered again, with the data root that was restored."""
    pc.hub_does("stop", "--wait")
    pc.hub_does("--root", other_root, "autostart", "register")
    pc.serves(other_root)
    [hub], task, before = pc.hubs(), pc.task(), pc.times()

    assert pc.install(setups["next"]) == 7

    assert "다른 자료 폴더로 CampusLife를 시작합니다" in pc.log and "CAMPUSLIFE_ROOT" in pc.log and str(other_root) in pc.log
    assert "하던 일을 마치는 중" not in pc.log
    assert pc.hubs() == [hub] and pc.hub("--root", other_root, "status").code == 0
    assert pc.task() == task and str(other_root) in task[1] and pc.times() == before


def test_a_removal_ends_the_hub_on_other_data_and_says_where_that_data_is(pc, other_root):
    assert pc.uninstall() == 0, pc.log

    until(lambda: not pc.app.exists())
    assert pc.task() is None and not pc.is_registered()
    said = pc.log[pc.log.index("자료는 지우지 않았습니다"):]
    assert {str(other_root), str(pc.root)} <= {line.strip() for line in said.splitlines()} and "Ending program" not in pc.log
    for root in (other_root, pc.root):
        with closing(sqlite3.connect(root / "database" / "campuslife.sqlite3")) as conn:
            assert conn.execute("PRAGMA integrity_check").fetchone() == ("ok",)


def test_an_update_ends_a_hub_that_was_started_by_hand_on_other_data(pc, setups, other_root):
    assert pc.install(setups["next"]) == 0, pc.log
    pc.hub_does("stop", "--wait")
    pc.serves(other_root)

    assert pc.install(setups["next"]) == 0, pc.log

    assert "다음 자료 폴더로 돌던 CampusLife는 끝냈습니다" in pc.last_page() and str(other_root) in pc.last_page() and "Ending program" not in pc.log
    assert len(pc.hubs()) == 1 and str(pc.root) in pc.hub_does("status")


def test_a_removal_that_is_refused_leaves_the_program_its_task_and_its_entry(pc):
    before, task = pc.times(), pc.task()
    with (pc.app / "python" / "LICENSE.txt").open("rb"):
        assert pc.uninstall() == 1

    assert "아무것도 지우지 않았습니다" in pc.log and "설치 프로그램을 다시 실행" not in pc.log
    assert pc.times() == before and pc.task() == task is not None and pc.is_registered()
    assert pc.hub("open", "--no-browser").code == 0 and len(pc.hubs()) == 1


def delete(folder):
    """The Hub's stored files are read-only, which stops Python and not the setup."""
    def once_more(function, path, error):
        if not isinstance(error, FileNotFoundError):
            os.chmod(path, stat.S_IWRITE)
            function(path)

    if folder.is_dir():
        shutil.rmtree(folder, onexc=once_more)
    else:
        folder.unlink(missing_ok=True)


@pytest.fixture
def data_in_the_program(pc):
    """A data root in the folder that an update and a removal delete, with a file in it. Nothing points to it."""
    inside = pc.app / "python" / "자료"
    pc.hub_does("--root", inside, "init")
    lecture = pc.user.shared / "강의.md"
    lecture.write_text("# 합성 강의\n", encoding="utf-8")
    pc.hub_does("--root", inside, "import", lecture)
    yield inside
    for folder in (inside, pc.app / "python.old"):
        delete(folder)


def named_in(log):
    """The lines of it, as a window names a folder in one of its own."""
    return {line.strip() for line in log.splitlines()}


def assert_refused_for(pc, inside, code):
    assert code != 0, "the data went with the program"
    assert "프로그램 폴더 안에 저장한 자료가 있습니다" in pc.log and str(inside) in named_in(pc.log)
    assert "필요 없는 작업이면" not in pc.log and "끝냈습니다" not in pc.log


def follow(pc, to):
    """Does what the window of the last refusal says, moving into to, and knows nothing else. The folder it says to write
    into CAMPUSLIFE_ROOT; None where no folder is as it describes."""
    text = pc.log[pc.log.index("프로그램 폴더 안에 저장한 자료가 있습니다"):].partition("아무것도 지우지 않았습니다")[0]
    lines, moved = [line.strip() for line in text.splitlines()], {}
    to.mkdir(exist_ok=True)
    for at, line in enumerate(lines):
        if lines[at + 1:] and lines[at + 1].startswith("이 폴더를 통째로"):
            moved[line] = to / Path(line).name
            Path(line).rename(moved[line])
        elif line.endswith(" 안의"):
            place = line.removesuffix(" 안의")
            moved[place] = to / "새 폴더"
            if moved[place].exists() and "일부를 이미 옮겼으면 새 폴더를 만들지 말고" not in text:
                moved[place] = to / "또 새 폴더"
            moved[place].mkdir(exist_ok=True)
            for name in lines[at + 1].split(", "):
                Path(place, name).rename(moved[place] / name)
    if used := re.search(r"지금 CampusLife가 쓰는 자료는 (.+)에 있습니다", text):
        return moved[used[1]] / (re.search(r"그 자료를 옮긴 폴더(?: 안의 '([^']+)' 폴더)?의 위치를 적기", text)[1] or "")
    if "바로 안에 database 폴더가 있고 그 안에 campuslife.sqlite3 파일이 있는 폴더를 찾아" in text:
        return next((path.parents[1] for path in to.rglob("campuslife.sqlite3") if path.parent.name == "database"), None)


def test_data_that_only_the_programs_folder_knows_of_is_not_deleted(pc, setups, data_in_the_program):
    before, kept, hubs = pc.times(), bytes_of(data_in_the_program), pc.hubs()

    for _ in range(2):
        assert_refused_for(pc, data_in_the_program, pc.install(setups["next"]))
        assert_refused_for(pc, data_in_the_program, pc.uninstall())

    assert bytes_of(data_in_the_program) == kept and len(kept) > 5
    assert pc.times() == before and pc.hubs() == hubs != [] and pc.task() is not None and pc.is_registered()


def test_a_hub_started_with_a_relative_root_in_the_folder_keeps_its_data_when_it_was_ended_and_the_setup_is_run_again(
    pc, setups, data_in_the_program
):
    pc.hub_does("stop", "--wait")
    python = pc.app / "python" / "pythonw.exe"
    pc.user.start(python, "-I", "-m", "campuslife_hub.cli", "--root", data_in_the_program.name, "serve", heard=False, cwd=python.parent)
    until(lambda: pc.hub("--root", data_in_the_program, "status").code == 0, 120)
    [hub] = pc.hubs()

    code, first, hubs = pc.install(setups["next"]), pc.log, pc.hubs()
    pc.hub_does("--root", data_in_the_program, "stop", "--wait")
    kept = bytes_of(data_in_the_program)
    again = pc.install(setups["next"])

    assert bytes_of(data_in_the_program) == kept
    assert_refused_for(pc, data_in_the_program, again)
    assert code == 7 and str(data_in_the_program) in first and "끝냈습니다" not in first and hubs == [hub]
    pc.hub_does("open", "--no-browser")


def test_data_in_the_folder_is_not_deleted_when_the_task_that_pointed_to_it_is(pc, setups, data_in_the_program):
    pc.hub_does("--root", data_in_the_program, "autostart", "register")
    kept = bytes_of(data_in_the_program)

    code, first = pc.install(setups["next"]), pc.log
    pc.user.powershell(f"Unregister-ScheduledTask -TaskName '{TASK}' -Confirm:$false")
    again = pc.install(setups["next"])

    assert bytes_of(data_in_the_program) == kept
    assert_refused_for(pc, data_in_the_program, again)
    assert code == 7 and str(data_in_the_program) in first and "필요 없는 작업이면" not in first
    assert_refused_for(pc, data_in_the_program, pc.uninstall())
    assert bytes_of(data_in_the_program) == kept
    pc.hub_does("autostart", "register")


def with_a_lecture(pc, root):
    """A data root made there, with a file in it, that each command, the task and the Start menu are for."""
    lecture = pc.user.shared / "강의.md"
    lecture.write_text("# 합성 강의\n", encoding="utf-8")
    pc.hub_does("stop", "--wait")
    pc.hub_does("--root", root, "init")
    pc.hub_does("--root", root, "import", lecture)
    pc.sets_data_root(root)
    pc.hub_does("autostart", "register")


def as_before(pc):
    pc.hub("stop", "--wait")
    pc.sets_data_root(None)
    pc.hub_does("autostart", "register")
    pc.hub_does("open", "--no-browser")


def what_is_in(pc):
    """The Hub of the data root and what it holds, sound."""
    pc.hub_does("fsck")
    return re.search(r"^hub_id .*$", pc.hub_does("init"), re.MULTILINE)[0], pc.hub_does("ls")


@pytest.mark.parametrize(
    "name",
    ["내 것/database", "blobs", "백업/자료", ".", ". in two parts"],
    ids=["named database", "named blobs", "in a backup", "beside the program", "moved in two parts"],
)
def test_data_in_use_is_opened_again_whatever_its_folder_is_called(pc, setups, name):
    python, moved = pc.app / "python", pc.user.profile / f"옮긴 {name.replace('/', ' ').replace('.', '프로그램 옆')}"
    program = set(python.iterdir())
    root = python if name.startswith(".") else python / name
    root.mkdir(parents=True, exist_ok=True)
    if name.startswith("백업"):
        (root.parent / "generations").mkdir()
    try:
        with_a_lecture(pc, root)
        held = what_is_in(pc)
        assert pc.install(setups["next"]) == 7
        if name == ". in two parts":  # as when a Hub that runs keeps the rest
            (moved / "새 폴더").mkdir(parents=True)
            (python / "blobs").rename(moved / "새 폴더" / "blobs")
            assert pc.install(setups["next"]) == 7
        said, value = pc.log, follow(pc, moved)
        assert {path.name for path in set(python.iterdir()) - program} <= {"serve.json.lock"}
        pc.sets_data_root(value)

        assert pc.install(setups["next"]) == 0, pc.log

        assert pc.hub_does("ls") == held[1] and "강의.md" in held[1]
        pc.hub_does("stop", "--wait")
        assert what_is_in(pc) == held
        assert "지금 CampusLife가 쓰는 자료" in said and f"지금: {value}" in pc.last_page() and str(value) in pc.task()[1]
    finally:
        pc.hub("stop", "--wait")
        for path in set(python.iterdir()) - program:
            delete(path)
        as_before(pc)


def test_who_does_all_that_the_window_says_keeps_the_options_and_the_switched_off_task(pc, setups, data_in_the_program):
    """Only a task of an older version knows of the data."""
    pc.hub_does("stop", "--wait")
    captures = pc.hub_does("--root", data_in_the_program, "ls")
    pc.user.powershell(
        f"$action = New-ScheduledTaskAction -Execute '{pc.app}\\python\\pythonw.exe' -Argument '-I -m campuslife_hub.cli --root \"{data_in_the_program}\" serve --trash-days 365'\n"
        f"Set-ScheduledTask -TaskName '{TASK}' -Action $action | Out-Null\nDisable-ScheduledTask -TaskName '{TASK}' | Out-Null"
    )

    assert_refused_for(pc, data_in_the_program, pc.install(setups["next"]))
    value = follow(pc, pc.user.profile / "옮긴 내 자료")
    kept = bytes_of(value / "blobs")  # to which the Hub adds what it reads out of them
    try:
        assert pc.install(setups["next"]) == 7
        assert "옮긴 곳" in pc.log and "드라이브를 연결" in pc.log and "함께 사라집니다: --trash-days 365" in pc.log
        pc.sets_data_root(value)
        assert pc.install(setups["next"]) == 0, pc.log

        assert f"지금: {value}" in pc.last_page() and "꺼 둔 자동 시작" in pc.last_page()
        assert str(value) in pc.task()[1] and pc.task()[2] == "False" and "--trash-days" not in pc.task()[1]
        assert json.loads((value / "serve.json").read_text(encoding="utf-8")) == {"trash-days": 365}
        assert pc.hub_does("ls") == captures and "강의.md" in captures and kept.items() <= bytes_of(value / "blobs").items()
    finally:
        as_before(pc)


def test_a_backup_in_the_programs_folder_is_named_whole_and_can_be_restored_where_it_was_moved(pc, setups, data_in_the_program):
    backup = pc.app / "python" / "백업"
    pc.hub_does("--root", data_in_the_program, "backup", "--to", backup)
    captures = pc.hub_does("--root", data_in_the_program, "ls")
    delete(data_in_the_program)
    kept, to = bytes_of(backup), pc.user.profile / "옮긴 백업"
    try:
        code, first = pc.install(setups["next"]), pc.log
        [generation] = (backup / "generations").iterdir()
        generation.rename(pc.user.shared / generation.name)
        again = pc.install(setups["next"])

        assert bytes_of(backup / "blobs") and {name: kept[name] for name in bytes_of(backup)} == bytes_of(backup)
        assert_refused_for(pc, backup, again)
        assert code == 7 and str(backup) in named_in(first) and str(generation) not in first
        assert "백업이나 쓰지 않는 옛 자료이면 옮기기만 하면 됩니다" in first and "지금 CampusLife가 쓰는" not in first and "한 폴더에 두세요" in first
        (pc.user.shared / generation.name).rename(generation)
        assert follow(pc, to) is None
    finally:
        delete(backup)
    assert pc.install(setups["next"]) == 0, pc.log
    assert bytes_of(to / "백업") == kept
    restored = pc.user.profile / "되살린 자료"
    pc.hub_does("--root", restored, "restore", "--from", to / "백업")
    assert pc.hub_does("--root", restored, "ls") == captures


@pytest.mark.parametrize("left", ["database/", "blobs/", "generations/", "campuslife-backup.json", "campuslife-schema-20.sqlite3"])
def test_what_is_left_of_data_after_a_part_was_moved_is_not_deleted(pc, left):
    folder = pc.app / "python" / "남은 것"
    folder.mkdir()
    path = folder / left
    path.mkdir() if left.endswith("/") else path.write_bytes(b"synthetic")
    try:
        assert_refused_for(pc, folder, pc.uninstall())
        assert path.exists() and pc.is_registered()
    finally:
        delete(folder)


def test_data_in_what_a_cut_off_update_left_is_not_deleted(pc, setups, data_in_the_program):
    left = pc.app / "python.old" / data_in_the_program.name
    left.parent.mkdir()
    data_in_the_program.rename(left)
    kept = bytes_of(left)

    assert_refused_for(pc, left, pc.install(setups["next"]))
    assert_refused_for(pc, left, pc.uninstall())

    assert bytes_of(left) == kept


def test_a_folder_that_cannot_be_looked_into_stops_the_update_and_the_removal(pc, setups):
    before, closed = pc.times(), pc.app / "python" / "닫힌 폴더"
    closed.mkdir()
    subprocess.run(["icacls", str(closed), "/deny", f"{pc.user.name}:(RD)"], check=True, capture_output=True)
    try:
        assert (pc.install(setups["next"]), "확인하지 못해" in pc.log, str(closed) in pc.log) == (7, True, True)
        assert (pc.uninstall(), "확인하지 못해" in pc.log, str(closed) in pc.log) == (1, True, True)
    finally:
        subprocess.run(["icacls", str(closed), "/remove:d", pc.user.name], check=True, capture_output=True)
        closed.rmdir()
    assert pc.times() == before


def test_what_a_link_in_the_folder_leads_to_is_not_deleted_and_not_gone_round(pc, setups, other_root):
    kept = bytes_of(other_root)
    for name, target in (("바깥", other_root), ("돌아옴", pc.app)):
        assert pc.user.run("cmd", "/c", "mklink", "/J", pc.app / "python" / name, target).code == 0

    assert pc.install(setups["next"]) == 0, pc.log

    assert not (pc.app / "python" / "바깥").exists() and bytes_of(other_root) == kept and len(pc.hubs()) == 1


def test_a_hub_that_windows_does_not_tell_the_user_about_is_ended(pc, setups):
    """As one that runs with more rights than who updates, after a setup that was run as an administrator."""
    pc.hub_does("open", "--no-browser")
    [hub] = pc.hubs()
    pc.user.may_only_wait_for(hub)
    seen = pc.user.powershell(f"$hub = Get-CimInstance Win32_Process -Filter 'ProcessId = {hub}'; \"$($hub.Name)|$($hub.ExecutablePath)|$($hub.CommandLine)\"")
    assert seen == "pythonw.exe||"

    assert pc.install(setups["next"]) == 0, pc.log

    assert len(pc.hubs()) == 1 and hub not in pc.hubs() and "Ending program" not in pc.log


def test_a_removal_leaves_the_data_as_it_is_and_nothing_else(pc):
    a_window_of_a_failed_open(pc)
    before = bytes_of(pc.root)

    assert pc.uninstall() == 0, pc.log

    until(lambda: not pc.app.exists())
    assert bytes_of(pc.root) == before and before
    assert pc.task() is None
    assert not pc.is_registered()
    assert not list((pc.user.profile / "AppData" / "Roaming" / "Microsoft" / "Windows" / "Start Menu").rglob("CampusLife*"))
    assert str(pc.root) in pc.log and "tailscale serve --https=443 off" in pc.log


def test_a_git_checkout_gives_way_with_its_data_and_its_tasks_options(pc, setups):
    """The Hub of a checkout runs, and its task holds the options, as before serve.json. The removal is without a log, as when
    unins000.exe is started by hand."""
    checkout = Path(os.environ["CAMPUSLIFE_CHECKOUT_VENV"])
    launcher = checkout / "Scripts" / "campuslife-hubw.exe"
    options = '--trash-days 365 --no-web-snapshots'
    pc.user.powershell(
        f"$action = New-ScheduledTaskAction -Execute '{launcher}' -Argument '--root \"{pc.root}\" serve {options}' -WorkingDirectory '{pc.root}'\n"
        "$trigger = New-ScheduledTaskTrigger -AtLogOn -User \"$env:USERDOMAIN\\$env:USERNAME\"\n"
        f"Register-ScheduledTask -TaskName '{TASK}' -Action $action -Trigger $trigger | Out-Null\n"
        f"Register-ScheduledTask -TaskName '내 Hub' -Action $action -Trigger $trigger | Out-Null"
    )
    (pc.root / "serve.json").unlink()
    pc.user.start(launcher, "--root", pc.root, "serve", *options.split())
    python = checkout / "Scripts" / "python.exe"
    ask = (python, "-X", "utf8", "-I", "-m", "campuslife_hub.cli")
    until(lambda: pc.user.run(*ask, "status").code == 0, 120)
    captures = pc.user.run(*ask, "ls").said

    assert pc.install(setups["next"]) == 0, pc.log

    assert json.loads((pc.root / "serve.json").read_text(encoding="utf-8")) == {"trash-days": 365, "web-snapshots": False}
    assert Path(pc.task()[0]) == pc.app / "python" / "pythonw.exe" and pc.task()[1].endswith(" serve")
    assert len(pc.hubs()) == 1 and not pc.hubs(checkout) and pc.hub_does("ls") == captures
    assert "'내 Hub' 작업은 그대로 두었습니다" in pc.log and pc.task("내 Hub") is not None

    assert pc._ran(pc.app / "unins000.exe") == 0 and pc.log == ""
    assert pc.task() is None and pc.task("내 Hub") is not None


def test_a_program_whose_python_does_not_run_is_removed_and_the_window_says_the_same(pc, setups, other_root):
    """Its Hub still runs, with pythonw.exe, and a second task has other data."""
    assert pc.install(setups["next"]) == 0, pc.log
    pc.user.powershell(
        # Not as the Hub registers one, but as a person may write it.
        f"$action = New-ScheduledTaskAction -Execute '%LOCALAPPDATA%\\Programs\\CampusLife\\python\\python.exe' -Argument '-I -m campuslife_hub.cli \"--root={other_root}\" serve'\n"
        "$trigger = New-ScheduledTaskTrigger -AtLogOn -User \"$env:USERDOMAIN\\$env:USERNAME\"\n"
        "Register-ScheduledTask -TaskName '둘째 Hub' -Action $action -Trigger $trigger | Out-Null"
    )
    (pc.app / "python" / "python.exe").write_bytes(b"not a program")
    assert len(pc.hubs()) == 1

    assert pc.uninstall() == 0, pc.log

    until(lambda: not pc.app.exists())
    assert pc.task() is None and pc.task("둘째 Hub") is None and pc.task("내 Hub") is not None and not pc.is_registered()
    said = pc.log[pc.log.index("자료는 지우지 않았습니다"):]
    assert str(pc.root) in said and str(other_root) in said and "tailscale serve --https=443 off" in said
    assert "다시 실행해 주세요" not in pc.log and (pc.root / "database" / "campuslife.sqlite3").is_file()


def test_a_program_that_is_only_half_there_does_not_take_the_data_with_it(pc, setups):
    """Python does not run, and nothing points to the data."""
    assert pc.install(setups["next"]) == 0, pc.log
    pc.hub_does("stop", "--wait")
    inside = pc.app / "python" / "자료"
    pc.hub_does("--root", inside, "init")
    kept = bytes_of(inside)
    (pc.app / "python" / "python.exe").write_bytes(b"not a program")
    shutil.rmtree(pc.app / "python" / "Lib")
    pc.sets_data_root(inside)

    for _ in range(2):
        assert_refused_for(pc, inside, pc.uninstall())
    assert bytes_of(inside) == kept and pc.is_registered() and pc.task() is not None

    inside.rename(pc.user.profile / "옮긴 자료")
    assert pc.uninstall() == 0, pc.log
    pc.sets_data_root(None)
    assert "자료 폴더를 찾지 못했습니다" in pc.log and str(inside) not in pc.log[pc.log.index("찾지 못했습니다"):]
    assert pc.task() is None and "tailscale serve --https=443 off" in pc.log and not pc.app.exists()
    assert bytes_of(pc.user.profile / "옮긴 자료") == kept
