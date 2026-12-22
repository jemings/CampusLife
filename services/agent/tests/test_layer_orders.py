"""The Hub's layer ops against the contract's rules: state by state, and in random orders (HARNESS "전수 표", "무작위 순서로 지킬 조건")."""

from dataclasses import dataclass

import pytest
from handwriting_bench import Bench, add_device, adopt, new_id, resolve
from layer_orders import run_order
from test_capture_commit import blob_store

from campuslife_hub import purge
from campuslife_hub.purge import PurgeHooks

__all__ = ["blob_store"]

SEEDS = range(12)
"""Fixed; a seed gives the same order again. What longer runs reached is in the PR (#17 2/7)."""


@pytest.mark.parametrize("seed", SEEDS)
async def test_no_order_of_saves_adopts_answers_restores_and_purges_leaves_the_rules_or_loses_ink(tmp_path, seed):
    await run_order(tmp_path, seed, 60)


@dataclass
class Page:
    """One page with a layer in every state a named id can be in; the ink of each layer is its own number."""

    bench: Bench
    pdf: str
    author: str
    other: str
    ids: dict[str, str]
    ink: dict[str, int]


async def page_with(db, blob_store, *, pdf_state="here"):
    bench = Bench(db, blob_store)
    author, other = await add_device(db), await add_device(db)
    ids = {state: new_id() for state in ("never held", "root", "sibling", "adopted", "lost", "purged")}
    ink = {"adopted": 1, "root": 1, "sibling": 3, "lost": 4, "purged": 5, "never held": 6}
    pdf = await bench.pdf()
    if pdf_state != "never here":
        await bench.write(author, ids["purged"], pdf, 5)
        assert (await purge.purge_blob(db, blob_store, pdf, hooks=PurgeHooks())).finished
        if pdf_state == "purged":
            return Page(bench, pdf, author, other, ids, ink)
        await bench.pdf()
        await bench.write(author, ids["adopted"], pdf, 1)
        await bench.write(author, ids["adopted"], pdf, 4, mutation_id=ids["lost"])
        rows = await bench.layers()
        done = await bench.send(author, resolve(rows[ids["lost"]], rows[ids["adopted"]], "original"), adopt(ids["adopted"], ids["root"]))
        done.append(await bench.write(author, ids["root"], pdf, 3, mutation_id=ids["sibling"]))
        assert done == [{"result": "applied"}] * 3
    else:
        await db.write(lambda tx: tx.execute("DELETE FROM blobs WHERE sha256 = ?", (pdf,)))
    return Page(bench, pdf, author, other, ids, ink)


CREATED, CHANGED, SIBLING = "1", "2", "4"
SAVES = {
    # The state of layer.id: the answer to a save that fits it, and to one that does not.
    "never held": (CREATED, CREATED),
    "root": (CHANGED, SIBLING),
    "sibling": (CHANGED, SIBLING),
    "adopted": (SIBLING, SIBLING),
    "lost": (SIBLING, SIBLING),
    "purged": ("deleted", "deleted"),
}


@pytest.mark.parametrize("fits", ["fits", "another author", "other strokes"])
@pytest.mark.parametrize("state", SAVES)
async def test_a_save_in_every_state_of_the_layer_it_names(db, blob_store, state, fits):
    page = await page_with(db, blob_store)
    layer, sent = page.ids[state], new_id()
    if state == "adopted":
        # The root holds the same strokes and is the author's, which would be rule 3 (HARNESS, under the table).
        await page.bench.write(page.author, page.ids["root"], page.pdf, 1, 2, base=(1,))
    before = await page.bench.layers()
    writer = page.other if fits == "another author" else page.author
    base = (99,) if fits == "other strokes" else (page.ink[state],)

    result = await page.bench.write(writer, layer, page.pdf, 50, base=base, mutation_id=sent)

    after, expected = await page.bench.layers(), SAVES[state][0 if fits == "fits" else 1]
    if expected == "deleted":
        assert result == {"result": "rejected", "reason": "deleted"} and after == before
        return
    assert result == {"result": "applied"}
    [changed] = [name for name in after if after[name] != before.get(name)]
    assert (changed, after[changed]["ink"], after[changed]["author_device_id"]) == (sent if expected == SIBLING else layer, {50}, writer)
    assert after[changed].get("conflict_of") == {
        CREATED: None, CHANGED: before.get(layer, {}).get("conflict_of"), SIBLING: page.ids["root"]}[expected]


@pytest.mark.parametrize(("pdf_state", "state", "expected"), [
    ("never here", "never held", "retry"), ("purged", "never held", "link_target_missing"), ("purged", "purged", "deleted"),
])
async def test_a_save_on_a_pdf_the_hub_lacks(db, blob_store, pdf_state, state, expected):
    page = await page_with(db, blob_store, pdf_state=pdf_state)
    result = await page.bench.write(page.author, page.ids[state], page.pdf, 50)
    assert result.get("reason", result["result"]) == expected
    assert result.get("missing_blobs", [page.pdf]) == [page.pdf]
    assert await page.bench.layers() == {}


NOTHING, OF_THE_ROOT = "no conflict", "a sibling of the root"


@pytest.mark.parametrize(("state", "expected"), {
    "never held": "link_target_missing", "root": NOTHING, "sibling": OF_THE_ROOT, "adopted": OF_THE_ROOT, "lost": OF_THE_ROOT, "purged": "deleted",
}.items())
async def test_an_adopt_in_every_state_of_its_source(db, blob_store, state, expected):
    page = await page_with(db, blob_store)
    copy = new_id()
    [result] = await page.bench.send(page.other, adopt(page.ids[state], copy))
    row = (await page.bench.layers()).get(copy)
    if expected in (NOTHING, OF_THE_ROOT):
        assert result == {"result": "applied"}
        assert (row["ink"], row.get("conflict_of")) == ({page.ink[state]}, page.ids["root"] if expected == OF_THE_ROOT else None)
    else:
        assert (result, row) == ({"result": "rejected", "reason": expected}, None)
    again = {"result": "rejected", "reason": "deleted"} if state == "purged" else {"result": "applied"}
    assert await page.bench.write(page.other, copy, page.pdf, 51, base=(page.ink[state],)) == again


@pytest.mark.parametrize("state", SAVES)
async def test_a_resolve_in_every_state_of_its_sibling(db, blob_store, state):
    page = await page_with(db, blob_store)
    before = await page.bench.layers()
    root = before[page.ids["root"]]
    strokes, _ = await page.bench.ink(page.ink[state])
    named = {"id": page.ids[state], "strokes_blob": strokes}

    assert await page.bench.send(page.author, resolve(named, root, "original")) == [{"result": "applied"}]

    after = await page.bench.layers()
    assert after == ({name: row for name, row in before.items() if name != page.ids["sibling"]} if state == "sibling" else before)
