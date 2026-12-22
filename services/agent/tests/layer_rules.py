"""The rules of the layer ops (HARNESS "레이어 op의 적용 규칙") on their own: what a Hub answers and holds for one page of one PDF, in
memory. It was written with the contract, before the Hub's applier, to find orders that lose handwriting; the tests hold the
applier against it. It is no copy of the applier and takes nothing from it.

A Save, an Adopt or a Resolve names strokes by their ink, a frozenset, so equal ink is equal strokes as an sha256 is."""

from __future__ import annotations

import copy
from dataclasses import dataclass, field

type Ink = frozenset[int]


@dataclass(frozen=True)
class Save:
    mutation_id: str
    layer: str
    base: Ink | None
    strokes: Ink


@dataclass(frozen=True)
class Adopt:
    mutation_id: str
    source: str
    id: str


@dataclass(frozen=True)
class Resolve:
    mutation_id: str
    sibling: str
    sibling_strokes: Ink
    original: str
    original_strokes: Ink
    keep: str


type Op = Save | Adopt | Resolve


@dataclass
class Row:
    author: str
    strokes: Ink
    conflict_of: str | None = None
    adopted_by: str | None = None


@dataclass
class RulesHub:
    pdf_here: bool = True
    pdf_purged: bool = False
    """Whether the PDF was ever purged."""
    rows: dict[str, Row] = field(default_factory=dict)
    lost: dict[str, tuple[str, Ink]] = field(default_factory=dict)
    """What each layer a resolve removed lost to, and its last strokes."""
    purged: set[str] = field(default_factory=set)
    answers: dict[str, str] = field(default_factory=dict)
    rule: str = ""
    """Which of rules 1 to 4 the last applied save fell under."""
    went_to: str = ""
    """The layer the last applied save is in."""

    def copy(self) -> RulesHub:
        return copy.deepcopy(self)

    def drawn(self) -> dict[str, Row]:
        return {name: row for name, row in self.rows.items() if row.adopted_by is None}

    def held(self, name: str) -> bool:
        return name in self.rows or name in self.lost or name in self.purged

    def root(self, name: str) -> str:
        for _ in range(len(self.rows) + len(self.lost) + 1):
            if name in self.lost:
                name = self.lost[name][0]
            elif (row := self.rows[name]).adopted_by or row.conflict_of:
                name = row.adopted_by or row.conflict_of
            else:
                return name
        raise AssertionError(f"the layers {name} leads through are a circle")

    def apply(self, op: Op, device: str) -> str:
        """"applied", "retry" for a PDF the Hub lacks, or the reason it is rejected for."""
        if op.mutation_id in self.answers:
            return self.answers[op.mutation_id]
        match op:
            case Save():
                answer = self._save(op, device)
            case Adopt():
                answer = self._adopt(op, device)
            case Resolve():
                answer = self._resolve(op)
        if answer != "retry":
            self.answers[op.mutation_id] = answer
        return answer

    def _save(self, op: Save, device: str) -> str:
        if op.layer in self.purged:
            return "deleted"
        if not self.pdf_here:
            return "link_target_missing" if self.pdf_purged else "retry"
        if not self.held(op.layer):
            self.rows[op.layer] = Row(device, op.strokes)
            self.rule, self.went_to = "1", op.layer
            return "applied"
        root, drawn = self.root(op.layer), self.drawn()
        named = drawn.get(op.layer)
        if named is not None and (named.author, named.strokes) == (device, op.base):
            named.strokes = op.strokes
            self.rule, self.went_to = "2", op.layer
            return "applied"
        for name, row in sorted(drawn.items()):
            if (name == root or row.conflict_of == root) and (row.author, row.strokes) == (device, op.base):
                row.strokes = op.strokes
                self.rule, self.went_to = "3", name
                return "applied"
        if self.held(op.mutation_id):
            return "id_reuse"
        self.rows[op.mutation_id] = Row(device, op.strokes, conflict_of=root)
        self.rule, self.went_to = "4", op.mutation_id
        return "applied"

    def _adopt(self, op: Adopt, device: str) -> str:
        if self.held(op.id):
            return "id_reuse"
        if op.source in self.purged:
            self.purged.add(op.id)
            return "deleted"
        if not self.held(op.source):
            return "link_target_missing"
        if op.source in self.lost:
            self.rows[op.id] = Row(device, self.lost[op.source][1], conflict_of=self.root(op.source))
            return "applied"
        source = self.rows[op.source]
        if source.adopted_by is not None:
            self.rows[op.id] = Row(device, source.strokes, conflict_of=self.root(op.source))
            return "applied"
        self.rows[op.id] = Row(device, source.strokes, conflict_of=source.conflict_of)
        source.adopted_by, source.conflict_of = op.id, None
        self._point(op.source, op.id)
        return "applied"

    def _resolve(self, op: Resolve) -> str:
        sibling, original = self.rows.get(op.sibling), self.rows.get(op.original)
        if sibling is None or original is None or sibling.conflict_of != op.original:
            return "applied"
        if (sibling.strokes, original.strokes) != (op.sibling_strokes, op.original_strokes):
            return "applied"
        if op.keep in ("both", "sibling"):
            sibling.conflict_of = None
        if op.keep != "both":
            stays, goes = (op.sibling, op.original) if op.keep == "sibling" else (op.original, op.sibling)
            self.lost[goes] = (stays, self.rows.pop(goes).strokes)
            self._point(goes, stays)
        return "applied"

    def _point(self, old: str, new: str) -> None:
        for row in self.rows.values():
            if row.conflict_of == old:
                row.conflict_of = new

    def purge(self) -> None:
        self.purged |= self.rows.keys() | self.lost.keys()
        self.rows, self.lost, self.pdf_here, self.pdf_purged = {}, {}, False, True
