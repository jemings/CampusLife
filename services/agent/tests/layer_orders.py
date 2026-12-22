"""Random orders of what three tablets, a restore and a purge do to the handwriting on one page (#17, HARNESS "무작위 순서로 지킬 조건").

Each Tablet is a SimDevice: it sends over the sync app with real uploads, base epochs and tokens, keeps what it sent and
sends that again to a restored Hub. Beside the Hub a RulesHub gets every op the Hub answered, in the same order. After each
batch the Hub's answers and rows must be what the rules say, and after each op the numbered conditions of HARNESS must hold.
run_order raises an AssertionError that names the seed; the same seed runs the same order."""

from __future__ import annotations

import hashlib
import random
from collections import Counter
from pathlib import Path

from handwriting_bench import drawn, ink_of, save
from layer_rules import Adopt, Ink, Op, Resolve, Row, RulesHub, Save
from sim_device import SimDevice, SimHub, outcome_of, sim_hub

from campuslife_hub import mutations, purge
from campuslife_hub.blobs import has_blob
from campuslife_hub.devices import UnknownDevice
from campuslife_hub.purge import PurgeHooks

PDF = b"%PDF-1.7 synthetic slides"
LAYER = "annotation_layer"


def ink_on(rows: dict[str, Row]) -> set[int]:
    return set().union(*(row.strokes for row in rows.values()))


class Tablet(SimDevice):
    """An app that writes on the page, as HARNESS asks of one."""

    def __init__(self, orders: Orders, name: str, *, follows: bool):
        super().__init__(orders.hub, name, "ipados")
        self.orders, self.follows = orders, follows
        """follows: whether it goes on in the sibling its save became; an app that has not heard goes on in its layer."""
        self.layer: str | None = None
        self.ink: Ink | None = None
        self.shown: dict[str, dict] = {}
        """The last row the feed gave of every layer, kept over a restore."""

    def blobs_of(self, ink: Ink) -> tuple[str, str]:
        strokes = self.orders.keep(self, drawn(*ink))
        return strokes, self.orders.keep(self, b"synthetic drawing " + repr(sorted(ink)).encode())

    def page(self) -> dict[str, dict]:
        """The layers it draws."""
        return {name: row for (entity, name), row in sorted(self.cache.items()) if entity == LAYER and "adopted_by" not in row}

    def queue_save(self, layer: str, base: Ink | None, ink: Ink, *, first: bool = False, mutation_id: str | None = None) -> None:
        strokes, drawing = self.blobs_of(ink)
        over = None if base is None else self.blobs_of(base)[0]
        queued = self._queue(save(layer, self.orders.pdf, strokes, drawing, over, mutation_id=mutation_id or self.hub.new_id()))
        if first:
            self.outbox.insert(0, self.outbox.pop())
        assert queued in self.outbox

    def write(self, rng: random.Random) -> None:
        if self.layer is None:
            self.layer, self.ink = self.hub.new_id(), None
        have = self.ink or frozenset()
        if have and rng.random() < 0.15:
            new = frozenset()
        elif have and rng.random() < 0.25:
            new = have - {rng.choice(sorted(have))}
        else:
            new = have | {self.orders.fresh_ink()}
        named_wrongly = rng.random() < 0.01 and self.layer not in self.orders.used_ids
        self.queue_save(self.layer, self.ink, new, mutation_id=self.layer if named_wrongly else None)
        self.orders.used_ids |= {self.layer} if named_wrongly else set()
        self.ink = new

    def take_over(self, rng: random.Random) -> None:
        others = [name for name, row in self.page().items() if row["author_device_id"] != self.device_id]
        if not others:
            return
        source = rng.choice(others)
        self.layer, self.ink = self.hub.new_id(), self.orders.ink_in(self.page()[source])
        self.shown.setdefault(self.layer, self.page()[source])
        self._queue({"mutation_id": self.hub.new_id(), "op": "layer.adopt", "source_id": source, "id": self.layer})

    async def answer(self, rng: random.Random) -> None:
        """Answer a conflict, now and then one from long ago."""
        if rng.random() < 0.7:
            await self.look()
        page = self.page()
        pairs = [(name, row["conflict_of"]) for name, row in page.items() if row.get("conflict_of") in page]
        if not pairs:
            return
        sibling, original = rng.choice(pairs)
        self._queue({
            "mutation_id": self.hub.new_id(), "op": "layer.resolve", "sibling_id": sibling, "sibling_strokes": page[sibling]["strokes_blob"],
            "original_id": original, "original_strokes": page[original]["strokes_blob"], "keep": rng.choice(["both", "sibling", "original"]),
        })

    async def send_some(self, count: int, *, answer_lost: bool = False) -> None:
        """Send the first count Mutations of the Outbox, uploading what the Hub asks for. With answer_lost the Hub's first
        answer does not arrive, so they go again."""
        waiting = {mutation["mutation_id"] for mutation in self.outbox[:count]}
        for _ in range(4 * count):
            batch = [mutation for mutation in self.outbox if mutation["mutation_id"] in waiting][:count]
            if not batch or batch != self.outbox[:len(batch)]:
                return
            response = await self._synced("POST", "/v1/mutations", json={"mutations": batch})
            if response is None:
                return
            results = response.json()["results"]
            await self.orders.heard(self, batch, results)
            if answer_lost:
                answer_lost = False
                continue
            await self._take(batch, results)
            self._save_copies_the_hub_never_made(batch, results)

    def _save_copies_the_hub_never_made(self, batch: list[dict], results: list[dict]) -> None:
        """An adopt of a layer the Hub does not hold made no copy: the app sends the copy as a save, before what waits, unless
        another save of it does that."""
        for mutation, result in reversed(list(zip(batch, results, strict=True))):
            if mutation["op"] != "layer.adopt" or result["result"] == "not_attempted" or outcome_of(result).get("reason") != "link_target_missing":
                continue
            copy = mutation["id"]
            if not any(each["op"] == "layer.save" and each["layer"]["id"] == copy for each in batch + self.outbox):
                self.queue_save(copy, None, self.orders.ink_in(self.shown[copy]), first=True)
                self.orders.counts["copy sent as a save"] += 1

    async def look(self) -> None:
        """Pull, and go on in the layer that has what was last written, when nothing waits."""
        if not await self.pull():
            return
        page = self.page()
        self.shown |= page
        if self.outbox or self.layer is None:
            return
        own = {name: self.orders.ink_in(row) for name, row in page.items() if row["author_device_id"] == self.device_id}
        if own.get(self.layer) == self.ink:
            return
        same = [name for name, ink in own.items() if ink == self.ink]
        if same:
            self.layer = same[0] if self.follows else self.layer
        elif self.layer in own:
            self.ink = own[self.layer]
        else:
            self.layer = self.ink = None


class Orders:
    def __init__(self, hub: SimHub, seed: int):
        self.hub, self.rng, self.rules = hub, random.Random(seed), RulesHub(pdf_here=False)
        self.bytes: dict[str, bytes] = {}
        self.used_ids: set[str] = set()
        self.counts: Counter[str] = Counter()
        self.pdf = ""
        self.tablets = [Tablet(self, f"tablet-{n}", follows=self.rng.random() < 0.5) for n in range(3)]
        self._ink = 0
        self.accepted: set[int] = set()
        self.excused: set[int] = set()
        """Ink whose absence has a cause: erased, not chosen, purged, or in a save that was refused or given up."""
        self.purged_ink: set[int] = set()
        self.purged_ids: set[str] = set()
        self.saves: dict[tuple[str, str], tuple[Ink, str]] = {}
        """By Device id and layer.id, the strokes of the last save and the layer it went to."""

    def keep(self, tablet: Tablet, data: bytes) -> str:
        sha256 = hashlib.sha256(data).hexdigest()
        self.bytes[sha256] = tablet.originals[sha256] = data
        return sha256

    def fresh_ink(self) -> int:
        self._ink += 1
        return self._ink

    def ink_in(self, row: dict) -> Ink:
        return ink_of(self.bytes[row["strokes_blob"]])

    # The Hub beside the rules.

    def _op(self, mutation: dict) -> Op:
        def ink(sha256: str | None) -> Ink | None:
            return None if sha256 is None else ink_of(self.bytes[sha256])

        match mutation["op"]:
            case "layer.save":
                return Save(mutation["mutation_id"], mutation["layer"]["id"], ink(mutation["base_strokes"]), ink(mutation["layer"]["strokes_blob"]))
            case "layer.adopt":
                return Adopt(mutation["mutation_id"], mutation["source_id"], mutation["id"])
            case "layer.resolve":
                return Resolve(mutation["mutation_id"], mutation["sibling_id"], ink(mutation["sibling_strokes"]),
                               mutation["original_id"], ink(mutation["original_strokes"]), mutation["keep"])

    async def heard(self, tablet: Tablet, batch: list[dict], results: list[dict]) -> None:
        self.rules.pdf_here = await self.held(self.pdf)
        for mutation, result in zip(batch, results, strict=True):
            if result["result"] == "not_attempted":
                break
            op, answered = self._op(mutation), outcome_of(result)
            assert (result["result"] == "duplicate") == (op.mutation_id in self.rules.answers), (op, result)
            if answered["result"] == "retry":
                await self._waits(op, answered["missing_blobs"], tablet)
                continue
            expected = self._judged(op, tablet.device_id, fresh=result["result"] != "duplicate")
            assert answered.get("reason", answered["result"]) == expected, f"{op}: the Hub answered {answered}, the rules {expected}"
        await self.compare()

    async def _waits(self, op: Op, missing: list[str], tablet: Tablet) -> None:
        """A retry: for the PDF the rules say so too; for the two Blobs, once a restore took them, only the Hub knows."""
        assert isinstance(op, Save) and missing == sorted(missing)
        assert not any([await self.held(sha256) for sha256 in missing])
        assert op.layer not in self.rules.purged and (self.rules.pdf_here or not self.rules.pdf_purged), op
        assert (self.pdf in missing) == (not self.rules.pdf_here)
        self.counts["save waits"] += 1
        if any(sha256 not in tablet.originals for sha256 in missing):
            self.excused |= op.strokes
            self.counts["save given up"] += 1

    async def held(self, sha256: str) -> bool:
        return await self.hub.core.db.read(lambda snap: has_blob(snap, sha256))

    async def compare(self) -> None:
        rows = {name: data for (entity, name), data in (await self.hub.feed()).items() if entity == LAYER}
        hub = {name: Row(row["author_device_id"], self.ink_in(row), row.get("conflict_of"), row.get("adopted_by")) for name, row in rows.items()}
        assert hub == self.rules.rows
        assert all(row["has_ink"] == bool(self.ink_in(row)) for row in rows.values())

    # The conditions, op by op.

    def _judged(self, op: Op, device: str, *, fresh: bool) -> str:
        rules, before = self.rules, self.rules.copy()
        was_drawn = ink_on(before.drawn())
        went_on = isinstance(op, Save) and self._as_the_last_save_left_it(op, device)
        answer = rules.apply(op, device)
        if not fresh:
            assert rules == before, "6: a Mutation sent again changed something"
            return answer
        drawn_now = ink_on(rules.drawn())
        self.counts[f"{type(op).__name__.lower()} {answer}{self._how(op, answer, before)}"] += 1

        may_go: set[int] = set()
        if isinstance(op, Save):
            may_go = set(op.base or ()) - op.strokes
        if isinstance(op, Resolve) and rules != before:
            may_go = {"both": set(), "sibling": set(op.original_strokes), "original": set(op.sibling_strokes)}[op.keep]
        assert was_drawn - drawn_now <= may_go, f"1: {op} took ink nobody erased or gave up"
        self.excused |= may_go
        if isinstance(op, Save):
            self._judge_save(op, device, answer, drawn_now, went_on=went_on)
        self._judge_links()
        self._judge_purged(op, drawn_now - was_drawn)
        return answer

    def _how(self, op: Op, answer: str, before: RulesHub) -> str:
        """What an applied op was, for the counts that say what the orders reach."""
        match op:
            case _ if answer != "applied":
                return ""
            case Save():
                return f" by rule {self.rules.rule}"
            case Adopt():
                return " of a lost layer" if op.source in before.lost else " of a drawn layer" if op.source in before.drawn() else " of an adopted layer"
            case Resolve():
                return f" {op.keep}" if self.rules.rows != before.rows else ", nothing changed"

    def _as_the_last_save_left_it(self, op: Save, device: str) -> bool:
        strokes, layer = self.saves.get((device, op.layer), (None, ""))
        row = self.rules.drawn().get(layer)
        return (
            strokes is not None and strokes == op.base and row is not None and (row.author, row.strokes) == (device, strokes)
            and self.rules.held(op.layer) and self.rules.root(layer) == self.rules.root(op.layer)
        )

    def _judge_save(self, op: Save, device: str, answer: str, drawn_now: set[int], *, went_on: bool) -> None:
        if answer == "applied":
            assert op.strokes <= drawn_now, "2: an applied save is not on the page"
            assert not (went_on and self.rules.rule == "4"), "5: a save made another sibling though the last one's layer is as it was"
            self.accepted |= op.strokes
            self.saves[device, op.layer] = (op.strokes, self.rules.went_to)
            return
        self.saves.pop((device, op.layer), None)
        self.excused |= op.strokes
        misnamed = answer == "id_reuse" and self.rules.held(op.mutation_id)
        assert answer == "deleted" or misnamed or (answer == "link_target_missing" and not self.rules.pdf_here and self.rules.pdf_purged), f"3: {op} was refused: {answer}"

    def _judge_links(self) -> None:
        drawn_rows = self.rules.drawn()
        for name, row in self.rules.rows.items():
            assert not (row.adopted_by and row.conflict_of), f"4: {name} is adopted and in a conflict"
        for name in (*self.rules.rows, *self.rules.lost):
            root = drawn_rows.get(self.rules.root(name))
            assert root is not None and root.conflict_of is None, f"4: {name} leads to no root"
        assert all(row.conflict_of is None or drawn_rows[row.conflict_of].conflict_of is None for row in drawn_rows.values()), "4: a sibling of a sibling"

    def _judge_purged(self, op: Op, came: set[int]) -> None:
        """8: only a layer the Hub had lost by a restore when it purged, or a copy of one, brings purged ink back."""
        if came & self.purged_ink:
            layer = op.layer if isinstance(op, Save) else op.id
            assert layer not in self.purged_ids and self.hub.restores, f"8: purged ink came back in {layer}"
            self.counts["purged ink a restore had lost came back"] += 1
            self.purged_ink -= came

    # What happens to the Hub.

    async def back_up(self) -> None:
        await self.hub.back_up()
        self.backed_up = (self.rules.copy(), set(self.purged_ink), set(self.purged_ids))

    async def restore(self) -> None:
        await self.hub.restore()
        rules, ink, ids = self.backed_up
        self.rules, self.purged_ink, self.purged_ids, self.saves = rules.copy(), set(ink), set(ids), {}
        for tablet in self.tablets:
            try:
                await self.hub.approve(tablet)
            except UnknownDevice:
                await tablet.pair()
            for kept in tablet.sent:
                if kept.mutation["op"] == "layer.save" and self.rng.random() < 0.05:
                    tablet.originals.pop(kept.mutation["layer"]["strokes_blob"], None)
        self.counts["restores"] += 1

    async def purge(self) -> None:
        if not await self.held(self.pdf):
            return
        ink = ink_on(self.rules.rows) | set().union(*(strokes for _, strokes in self.rules.lost.values()))
        done = await purge.purge_blob(self.hub.core.db, self.hub.core.blobs, self.pdf, hooks=PurgeHooks())
        assert set(done.target.layers) == self.rules.rows.keys() | self.rules.lost.keys()
        self.rules.purge()
        self.excused |= ink
        self.purged_ink |= ink
        self.purged_ids |= self.rules.purged
        self.saves = {}
        self.counts["purges"] += 1
        await self.compare()

    async def add_pdf(self) -> None:
        """The user adds the PDF on the Hub itself."""
        core = self.hub.core
        sha256 = (await core.blobs.put_bytes(PDF)).sha256
        assert self.pdf in ("", sha256)
        capture = {"id": self.hub.new_id(), "created_at": "2026-03-02T00:30:00.000Z", "origin": {"type": "import"}, "links": [],
                   "attachments": [{"id": self.hub.new_id(), "blob_sha256": sha256, "role": "file", "cloud_policy": "local_only"}]}
        [result] = await mutations.apply(core.db, [{"mutation_id": self.hub.new_id(), "op": "capture.commit", "capture": capture}], core.hub_device)
        assert result["result"] == "applied"

    async def pair_again(self, tablet: Tablet) -> None:
        await tablet.pair()
        self.counts["paired again"] += 1

    async def run(self, steps: int) -> Counter[str]:
        for tablet in self.tablets:
            await tablet.pair()
            self.pdf = self.keep(tablet, PDF)
        await self.back_up()
        if self.rng.random() < 0.7:
            await self.add_pdf()
        for _ in range(steps):
            await self._step(self.rng.choice(self.tablets), self.rng.random())
        for _ in range(3):
            for tablet in self.tablets:
                await tablet.look()
                await tablet.send_some(len(tablet.outbox) or 1)
        await self._judge_the_end()
        return self.counts

    async def _step(self, tablet: Tablet, drawn_number: float) -> None:
        for bound, act in (
            (0.32, lambda: tablet.write(self.rng)), (0.57, lambda: tablet.send_some(self.rng.randint(1, 6), answer_lost=self.rng.random() < 0.1)),
            (0.73, tablet.look), (0.80, lambda: tablet.take_over(self.rng)), (0.92, lambda: tablet.answer(self.rng)), (0.945, self.back_up),
            (0.96, self.restore), (0.97, lambda: self.pair_again(tablet)), (0.98, self.purge),
        ):
            if drawn_number < bound:
                doing = act()
                if doing is not None:
                    await doing
                return
        if not await self.held(self.pdf):
            await self.add_pdf()

    async def _judge_the_end(self) -> None:
        """7: once every device is back and has sent again what it kept."""
        assert not any(tablet.outbox for tablet in self.tablets), "a device still has something to send"
        missing = self.accepted - self.excused - ink_on(self.rules.drawn())
        assert not missing, f"7: ink {sorted(missing)} is nowhere"
        await self.compare()


async def run_order(tmp_path: Path, seed: int, steps: int) -> Counter[str]:
    async with sim_hub(tmp_path, seed=seed) as hub:
        try:
            return await Orders(hub, seed).run(steps)
        except AssertionError as failed:
            raise AssertionError(f"seed {seed}, {steps} steps: {failed}") from failed
