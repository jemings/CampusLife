"""Task Scheduler as the CLI meets it, off Windows."""

from campuslife_hub import autostart

OLD_LAUNCHER = r"C:\src\CampusLife\services\agent\.venv\Scripts\campuslife-hubw.exe"
LAUNCHER = r"C:\CampusLife\python\pythonw.exe"


class Scheduler:
    """By name, the arguments of each task, and what runs with them when it is not the launcher of an older version."""

    def __init__(self, monkeypatch):
        self.tasks, self.commands, self.off, self.reads, self.refuses = {}, {}, set(), 0, None
        monkeypatch.setattr(autostart, "require_windows", lambda: None)
        monkeypatch.setattr(autostart, "require_launcher", lambda task: None)
        monkeypatch.setattr(autostart, "registered_tasks", self._read)
        monkeypatch.setattr(autostart, "register", self._register)
        monkeypatch.setattr(autostart, "unregister", self._unregister)

    def _register(self, task, name=autostart.TASK_NAME):
        self.tasks[name], self.commands[name] = list(task.arguments), LAUNCHER
        (self.off.discard if task.switched_on else self.off.add)(name)

    def _unregister(self, name):
        del self.tasks[name]

    def _read(self):
        self.reads += 1
        if self.refuses is not None:
            raise self.refuses
        return [
            autostart.RegisteredTask(name, self.commands.get(name, OLD_LAUNCHER), tuple(arguments), r"C:\Windows\System32", name not in self.off)
            for name, arguments in self.tasks.items()
        ]
