"""Suggestions (D10, E22): what a job proposes from an Artifact, and the user's decision on it.

Nothing a job proposes is user data. suggestion.accept writes the Item or Relation through
the same create and patch a client's Mutation goes through, and copies the evidence into
evidence Relations; that of a carry_ink has handwriting copy layers, which no client Mutation
does (#17 decision 17). suggestion.dismiss records the decision and nothing else. Each decision
moves an open Suggestion: a second decision, from another device say, finds it decided and
lost, as a conflict on state, except that dismissing again is already done.
"""

from __future__ import annotations

import hashlib
import json
import unicodedata
import uuid
from collections.abc import Callable, Iterable
from datetime import datetime
from typing import NamedTuple

from campuslife_contracts import SchemaViolation, canonical_json, validate

from . import handwriting, refs, store
from .artifacts import WEB_SNAPSHOT
from .db import Snapshot, Tx
from .devices import DeviceId
from .outcomes import Applied, Conflict, Outcome, Reason, Rejected
from .store import Entity, EntityRef
from .user_data import BOUND_KEYS, FIELDS_PREFIX, ITEM_DATA, ITEM_KINDS, MUTATION_DEFS, TEXT_COLUMNS, create_item, create_relation, live, patch, with_value

DECIDED = frozenset({"accepted", "dismissed"})
DISMISSED = frozenset({"dismissed"})

PAIRED_KINDS = frozenset({"assignment", "exam", "event", "opportunity"})
"""The kinds whose open create_items of one item on other dates are a pair (#8 decision 10): a date of each can
contradict another's. A conflict of instructions on the same date is no pair: that is one proposal (decision 5)."""

PARTNER_STATES = frozenset({"open", "accepted"})
"""The states of a pair's partner: one the user accepted stays named, so a device shows it (#8 PR7a Fix 1 rule C)."""

TIME_KEYS = BOUND_KEYS[0]
"""The time columns an Item holds together (user_data.BOUND_KEYS): a patch for another date moves them all (rule B)."""

LOCATOR_ANCHORS = (("blob", "blob:"), ("capture", "capture:"))
"""What a Locator rests on, in the order rule locator_anchor reads them."""

STATE_LOST = Conflict((), ("state",))

KIND_FIELDS = {kind: frozenset(closed["properties"]) for kind, closed in MUTATION_DEFS["closed_fields"].items()}

CHANGE_MEMBERS = tuple(MUTATION_DEFS["change"]["properties"])
"""from, from_hash and to: what a patch's set entry carries; a proposed one is open and may carry more."""

FINGERPRINT_TO_FILL = SchemaViolation("/fingerprint", "required")
"""A producer's proposal has no fingerprint: propose computes it (#9 decision 6)."""


class InvalidSuggestion(ValueError):
    """The proposal would break the contract, is of an action this Hub cannot accept, or names an Artifact or evidence
    the Hub does not hold."""


def _each_once(items: Iterable[dict]) -> list[dict]:
    kept: list[dict] = []
    for item in items:
        if item not in kept:
            kept.append(item)
    return kept


def _lf(value: object) -> object:
    return value.replace("\r\n", "\n").replace("\r", "\n") if isinstance(value, str) else value


def _with_lf_text(action: str, proposed: dict) -> dict:
    """An x-text value is kept with LF line ends (E7), and a model's text may carry CRs, so the Hub writes it with LF."""
    text = TEXT_COLUMNS[Entity.ITEM]
    if action == "create_item":
        return {name: _lf(value) if name in text else value for name, value in proposed.items()}
    if action == "patch_item":
        return {**proposed, "set": {key: {**change, "to": _lf(change["to"])} if key in text else change for key, change in proposed["set"].items()}}
    return proposed


def _title_key(title: str) -> str:
    """NFC, casefolded, without spaces, punctuation or invisible format characters: a model that words the title a
    little otherwise proposes the same."""
    return "".join(
        char for char in unicodedata.normalize("NFC", title).casefold()
        if not (char.isspace() or unicodedata.category(char)[0] in "PZ" or unicodedata.category(char) == "Cf")
    )


def _create_item_key(proposed: dict, evidence: list[dict]) -> list:
    date = proposed.get("due_at", proposed.get("starts_at"))
    return [proposed["kind"], sorted(_anchors(evidence)), date, _title_key(proposed["title"])]


def identity(proposed: dict) -> list:
    """What makes a proposed Item the same one whatever its evidence (#8 decision 5): its kind, its course and its
    title key. A note written again from more inputs cites more, so its fingerprint differs while the item does not."""
    return [proposed["kind"], proposed.get("fields", {}).get("course_id"), _title_key(proposed["title"])]


def _date(proposed: dict) -> object:
    """The date that names an item's occurrence: due_at, or else starts_at; None for an undated one."""
    return proposed.get("due_at", proposed.get("starts_at"))


def _of_identity(tx: Tx, proposed: dict) -> list[dict]:
    """The create_item Suggestions of the same item (identity), on any date, open or not, oldest first."""
    rows = tx.execute(
        "SELECT data FROM suggestions WHERE json_extract(data, '$.action') = 'create_item' AND json_extract(data, '$.proposed.kind') = ? ORDER BY rowid",
        (proposed["kind"],),
    )
    return [row for row in (json.loads(data) for (data,) in rows) if identity(row["proposed"]) == identity(proposed)]


def _time_shape(data: dict) -> dict:
    """The time columns an Item or a proposal holds (TIME_KEYS), all_day false the same as none."""
    return {key: data[key] for key in TIME_KEYS if data.get(key) not in (None, False)}


def _moved_to(item: dict, proposed: dict) -> dict:
    """The set of a patch that gives the Item the proposal's whole time shape: each time column on which they differ,
    from the Item's value (D18) to the proposal's, none clearing it. Empty when the Item already has that shape."""
    have, want = _time_shape(item), _time_shape(proposed)
    return {key: {"from": item.get(key), "to": proposed.get(key)} for key in sorted(TIME_KEYS) if have.get(key) != want.get(key)}


class _Next(NamedTuple):
    """What a create_item proposal becomes: action None opens nothing; otherwise the action and what it proposes, and
    the open create_items of the item on the proposal's date the new Suggestion supersedes."""

    action: str | None
    proposed: dict | None = None
    supersedes: tuple[dict, ...] = ()


def _next(tx: Tx, proposed: dict, same: list[dict]) -> _Next:
    """The rule of one item (identity, #8 decision 5) for a new proposal of it, given the item's create_items in every
    state and the Suggestions of the proposal's own fingerprint (#8 decisions 5 and 10, PR7a Fix 1 and Fix 2):

    - undated (rule A): "another date" needs a date on both sides, so an undated proposal is never paired or a patch.
      Nothing opens when its fingerprint or the item undated was decided, when the user accepted the item, or when a
      dated one is open; otherwise it supersedes the open undated ones (decision 5);
    - a dated one of a paired kind whose Item the user accepted, the one proposed last (rule J): the Item's time now is
      what it is compared with, and the rows the user accepted are history. Nothing opens when the user dismissed
      this date, as a create_item of the item or as a patch_item of the Item, or when the Item has this time already;
      otherwise a patch_item of the Item that moves the proposal's whole time shape onto it (rule B);
    - any other dated one: nothing opens when its fingerprint or the item on this date was decided (decision 5);
      otherwise a create_item.
    A dated one supersedes the item's open ones of its date and its open undated ones (decision 5, rules D and I).
    """
    rows = _of_identity(tx, proposed)
    date = _date(proposed)
    on_date = [row for row in rows if _date(row["proposed"]) == date]
    decided = any(row["state"] in DECIDED for row in [*same, *on_date])
    open_on_date = tuple(row for row in on_date if row["state"] == "open")
    if date is None:
        if decided or any(row["state"] == "accepted" or (row["state"] == "open" and _date(row["proposed"]) is not None) for row in rows):
            return _Next(None)
        return _Next("create_item", proposed, open_on_date)
    supersedes = open_on_date + tuple(row for row in rows if row["state"] == "open" and _date(row["proposed"]) is None)
    item = _accepted_item(tx, rows) if proposed["kind"] in PAIRED_KINDS else None
    if item is None:
        return _Next(None) if decided else _Next("create_item", proposed, supersedes)
    if any(row["state"] == "dismissed" for row in [*same, *on_date, *_patches_of(tx, item["id"], date)]):
        return _Next(None)
    moved = _moved_to(item, proposed)
    if not moved:
        return _Next(None)
    return _Next("patch_item", {"entity": "item", "id": item["id"], "set": moved}, supersedes)


def _patches_of(tx: Tx, item_id: str, date: object = None) -> list[dict]:
    """The patch_item Suggestions of the Item that move its time, oldest first; those to date when it is given."""
    rows = tx.execute(
        "SELECT data FROM suggestions WHERE json_extract(data, '$.action') = 'patch_item' AND json_extract(data, '$.proposed.id') = ? ORDER BY rowid",
        (item_id,),
    )
    moving = [row for row in (json.loads(data) for (data,) in rows) if _patch_shape(row) is not None]
    return moving if date is None else [row for row in moving if _date(_patch_shape(row)) == date]


def _patch_shape(row: dict) -> dict | None:
    """The time columns a patch_item sets, to their values; None for a patch that moves no time."""
    shape = {key: change["to"] for key, change in row["proposed"]["set"].items() if key in TIME_KEYS}
    return shape or None


def _accepted_item(tx: Tx, rows: list[dict]) -> dict | None:
    """The Item of the item's create_item proposed last among those the user accepted; None when the Hub holds none."""
    for row in reversed(rows):
        if row["state"] == "accepted" and "created_item_id" in row:
            item = store.get(tx, EntityRef(Entity.ITEM, row["created_item_id"]))
            if item is not None:
                return item
    return None


def _supersede(tx: Tx, rows: Iterable[dict], by: str) -> None:
    for row in rows:
        store.write(tx, EntityRef(Entity.SUGGESTION, row["id"]), {**row, "state": "superseded"})
        _repoint(tx, row["id"], by)


def _repoint(tx: Tx, superseded: str, by: str) -> None:
    """Every Suggestion that names superseded among its conflicts_with names by in its place (#8 decision 10)."""
    rows = tx.execute(
        "SELECT data FROM suggestions WHERE EXISTS (SELECT 1 FROM json_each(data, '$.conflicts_with') WHERE value = ?)", (superseded,),
    )
    for row in [json.loads(data) for (data,) in rows]:
        named = _each_once([by if each == superseded else each for each in row["conflicts_with"]])
        _write_pairs(tx, row, [each for each in named if each != row["id"]])


def _write_pairs(tx: Tx, row: dict, conflicts_with: list[str]) -> None:
    """Written only when it changes, so a row's rev moves, and the changes feed sends it, only then."""
    updated = {**row, "conflicts_with": conflicts_with} if conflicts_with else {key: value for key, value in row.items() if key != "conflicts_with"}
    if updated != row:
        store.write(tx, EntityRef(Entity.SUGGESTION, row["id"]), updated)


def _held(tx: Tx, suggestion_id: str) -> bool:
    return store.get(tx, EntityRef(Entity.SUGGESTION, suggestion_id)) is not None


def _partner(tx: Tx, suggestion_id: str) -> bool:
    """A Suggestion the Hub holds, open or accepted: rule C for any id conflicts_with keeps (rules E and L)."""
    row = store.get(tx, EntityRef(Entity.SUGGESTION, suggestion_id))
    return row is not None and row["state"] in PARTNER_STATES


def _pair(tx: Tx, proposed: dict) -> None:
    """Write the item's pairs (#8 decision 10, PR7a Fix 1 and Fix 2): its create_items by their date, and the
    patch_items of each Item the user accepted for it by the time they move it to (rule K)."""
    if proposed["kind"] not in PAIRED_KINDS:
        return
    rows = _of_identity(tx, proposed)
    _pair_rows(tx, rows, lambda row: _date(row["proposed"]))
    for item_id in _each_once(row["created_item_id"] for row in rows if row["state"] == "accepted" and "created_item_id" in row):
        _pair_rows(tx, _patches_of(tx, item_id), _patch_shape)


def _pair_rows(tx: Tx, rows: list[dict], when: Callable[[dict], object]) -> None:
    """Write each open row with a time (when) with its partners as its conflicts_with: the others of rows at another
    time, open or accepted (rules C and F). One accepted stays, so a device shows the user accepted its partner; one
    dismissed or superseded is a partner no more, and one with no time never is (rule A). The ids it names outside
    rows are kept while they are partners, open or accepted rows the Hub holds (rules E and L)."""
    of_rows = {row["id"] for row in rows}
    partners = [row for row in rows if row["state"] in PARTNER_STATES and when(row) is not None]
    for row in rows:
        if row["state"] != "open":
            continue
        mine = when(row)
        others = [] if mine is None else [other["id"] for other in partners if when(other) != mine]
        kept = [each for each in row.get("conflicts_with", []) if each not in of_rows and _partner(tx, each)]
        _write_pairs(tx, row, _each_once([*kept, *others]))


def _patch_item_key(proposed: dict, evidence: list[dict]) -> list:
    return [proposed["id"], sorted([key, change["to"]] for key, change in proposed["set"].items())]


def _add_relation_key(proposed: dict, evidence: list[dict]) -> list:
    return [proposed["id"]]


def _carry_ink_key(proposed: dict, evidence: list[dict]) -> list:
    return [proposed["from"], proposed["to"]]


def fingerprint(action: str, proposed: dict, evidence: list[dict]) -> str:
    """#9 decision 6: proposals with one fingerprint are the same one, so a decision on one holds for the other.
    Changing a key reopens every fingerprint the user decided."""
    return hashlib.sha256(canonical_json([action, *ACTIONS[action].key(proposed, evidence)])).hexdigest()


def _recorded_at(artifact: dict) -> datetime:
    return datetime.fromisoformat(artifact["created_at"])


def _recorded_no_earlier(tx: Tx, artifact_id: str, than: datetime) -> bool:
    artifact = store.get(tx, EntityRef(Entity.ARTIFACT, artifact_id))
    return artifact is not None and _recorded_at(artifact) >= than


def propose(
    tx: Tx, artifact_id: str, action: str, proposed: dict, evidence: Iterable[dict], *, conflicts_with: Iterable[str] = ()
) -> dict | None:
    """The open Suggestion of the proposal's fingerprint from the Artifact: a new one, or the one this Artifact proposed before.

    None when the user already accepted or dismissed that fingerprint, from any Artifact: it does not open again. None
    too when an Artifact recorded no earlier than this one has it open, so a job run again under an older pipeline does
    not push out a newer proposal. An open one from an older Artifact is superseded by the new one, so reprocessing
    leaves one open per fingerprint. A create_item of the same item (identity) on the same date is held to the same
    rule whatever evidence it rests on (#8 decision 5): one the user decided is not proposed again, a note written again
    from more inputs supersedes what the older note proposed rather than opening a second Suggestion beside it, and one
    Artifact proposing the item twice keeps the first. Repeated evidence is kept once, and x-text with LF line ends.

    What a create_item becomes beside the item's other Suggestions is _next's rule (#8 decision 10, PR7a Fix 1 and
    Fix 2): an undated one is never paired or a patch, another time for an item whose Item the user accepted is a
    patch_item of that Item, and the item's pairs are written again (_pair) whatever it becomes, nothing included. One
    superseded is named by the one that superseded it, and an id conflicts_with names must be a Suggestion the Hub
    holds.
    """
    return _propose(tx, artifact_id, action, proposed, evidence, conflicts_with, history=False)


def _propose(
    tx: Tx, artifact_id: str, action: str, proposed: dict, evidence: Iterable[dict], conflicts_with: Iterable[str], *, history: bool
) -> dict | None:
    """propose. history: the patch_item _next makes of an accepted Item, for which an accepted Suggestion of its
    fingerprint is history and only a dismissed one is the user's no (rule J).
    """
    draft = {"id": str(uuid.uuid4()), "source_artifact_id": artifact_id, "action": action, "proposed": proposed,
             "evidence": _each_once(evidence), "state": "open"}
    conflicts_with = list(conflicts_with)
    if conflicts_with:
        draft["conflicts_with"] = conflicts_with
    violations = [violation for violation in validate("suggestion/suggestion", draft) if violation != FINGERPRINT_TO_FILL]
    if violations:
        raise InvalidSuggestion(f"the proposal breaks the contract: {violations}")
    unknown = [each for each in conflicts_with if not _held(tx, each)]
    if unknown:
        raise InvalidSuggestion(f"conflicts_with names no Suggestion the Hub holds: {unknown}")
    proposed = _with_lf_text(action, proposed)
    if accepted_write(tx, action, proposed, {}, draft["id"]) is None:
        raise InvalidSuggestion(f"the proposal cannot be accepted as proposed, as a {action}")
    suggestion = {**draft, "proposed": proposed, "fingerprint": fingerprint(action, proposed, draft["evidence"])}
    artifact = store.get(tx, EntityRef(Entity.ARTIFACT, artifact_id))
    if artifact is None:
        raise InvalidSuggestion(f"no Artifact {artifact_id} is recorded")
    missing = [anchor for anchor in _anchors(suggestion["evidence"]) if not refs.exists(tx, anchor)]
    if missing:
        raise InvalidSuggestion(f"the evidence rests on what the Hub does not hold: {missing}")
    gone = [target for target in _targets(action, proposed) if refs.ever_existed(tx, target) and not refs.exists(tx, target)]
    if gone:
        raise InvalidSuggestion(f"the proposal is on what is gone for good: {gone}")
    same = [
        json.loads(data)
        for (data,) in tx.execute("SELECT data FROM suggestions WHERE fingerprint = ? ORDER BY rowid", (suggestion["fingerprint"],))
    ]
    if action == "create_item":
        made = _item_proposal(tx, artifact, suggestion, same)
        _pair(tx, proposed)
        return made
    blocking = DISMISSED if history else DECIDED
    if any(row["state"] in blocking for row in same):
        return None
    still_open = [row for row in same if row["state"] == "open"]
    for row in still_open:
        if row["source_artifact_id"] == artifact_id:
            return row
    return _opened(tx, suggestion, artifact, still_open)


def _item_proposal(tx: Tx, artifact: dict, suggestion: dict, same: list[dict]) -> dict | None:
    """What _next makes of a create_item: the patch_item of the accepted Item, superseding the open ones of its date,
    the create_item, or None."""
    becomes = _next(tx, suggestion["proposed"], same)
    if becomes.action == "patch_item":
        made = _propose(tx, artifact["id"], "patch_item", becomes.proposed, suggestion["evidence"], (), history=True)
        if made is not None:
            _supersede(tx, becomes.supersedes, made["id"])
        return made
    if becomes.action is None:
        return None
    still_open = [row for row in same if row["state"] == "open"]
    for row in still_open:
        if row["source_artifact_id"] == artifact["id"]:
            return row
    return _opened(tx, suggestion, artifact, _each_once([*still_open, *becomes.supersedes]))


def _opened(tx: Tx, suggestion: dict, artifact: dict, still_open: list[dict]) -> dict | None:
    """The new Suggestion, superseding still_open; None when one of them comes from an Artifact recorded no earlier."""
    if any(_recorded_no_earlier(tx, row["source_artifact_id"], _recorded_at(artifact)) for row in still_open):
        return None
    for row in still_open:
        store.write(tx, EntityRef(Entity.SUGGESTION, row["id"]), {**row, "state": "superseded"})
    store.write(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]), suggestion)
    for row in still_open:
        _repoint(tx, row["id"], suggestion["id"])
    return store.get(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]))


def withdraw(tx: Tx, suggestion: dict) -> None:
    """The Hub takes back an open Suggestion its producer no longer stands by: superseded, with nothing in its place
    (#8 PR7a Fix 2 rule O). It is no decision of the user's, and one the user decided stays as it is."""
    row = store.get(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]))
    if row is not None and row["state"] == "open":
        store.write(tx, EntityRef(Entity.SUGGESTION, row["id"]), {**row, "state": "superseded"})


def _targets(action: str, proposed: dict) -> list[str]:
    """What the write would change or link to. One purged away cannot come back, unlike one the Hub does not hold
    yet or an Item in the trash; a purge writes its tombstones in the transaction that journals it."""
    if action == "patch_item":
        return [f"item:{proposed['id']}"]
    if action == "add_relation":
        return [proposed["from"], proposed["to"]]
    if action == "carry_ink":
        return [f"blob:{proposed['from']}", f"blob:{proposed['to']}"]
    return []


def _anchors(evidence: list[dict]) -> dict[str, list[dict]]:
    """Each blob:<sha256> or capture:<id> the evidence rests on, with its Locators in evidence order."""
    anchors: dict[str, list[dict]] = {}
    for locator in evidence:
        anchor = next((f"{prefix}{locator[name]}" for name, prefix in LOCATOR_ANCHORS if isinstance(locator.get(name), str)), None)
        if anchor is not None:
            anchors.setdefault(anchor, []).append(locator)
    return anchors


def _join_locators(tx: Tx, relation: dict, locators: list[dict]) -> None:
    """Write the Relation with locators joined to those it has (D10): each kept once, those it had first."""
    ref = EntityRef(Entity.RELATION, relation["id"])
    stored = store.get(tx, ref)
    current = relation if stored is None else stored
    joined = _each_once([*current.get("locators", []), *locators])
    updated = {**current, "locators": joined} if joined else current
    if updated != stored:
        store.write(tx, ref, updated)


def _snapshotted(tx: Tx, anchor: str) -> list[str]:
    """The link Captures whose web snapshot's content is the Blob anchor names, held by the Hub."""
    if not anchor.startswith("blob:"):
        return []
    rows = tx.execute(
        "SELECT DISTINCT json_extract(data, '$.subject_ref') FROM artifacts WHERE content_blob = ? AND artifact_type = ? ORDER BY 1",
        (anchor.removeprefix("blob:"), WEB_SNAPSHOT),
    ).fetchall()
    return [subject for (subject,) in rows if refs.exists(tx, subject)]


def _copy_evidence(tx: Tx, item_ref: str, anchors: dict[str, list[dict]]) -> None:
    """Each anchor's Locators joined into the Item's evidence Relation to it; an anchor that is a link's snapshot
    content also gets the Item an evidence Relation, without Locators, to that link Capture, which files it (#8
    decision 11): a Relation to a snapshot's Blob reaches no anchor of its Capture (inbox.unclassified)."""
    for anchor, locators in anchors.items():
        relation_id = f"{item_ref}|evidence|{anchor}"
        _join_locators(tx, {"id": relation_id, "from": item_ref, "type": "evidence", "to": anchor}, locators)
        for capture in _snapshotted(tx, anchor):
            _join_locators(tx, {"id": f"{item_ref}|evidence|{capture}", "from": item_ref, "type": "evidence", "to": capture}, [])


def _create_item_write(tx: Tx, proposed: dict, edits: dict, mutation_id: str) -> dict | None:
    """The create a client would send with the proposed columns and the edits over them, the Item named by the accept.
    An edit may add a column or a field the proposal left out (#9 decision 3): the create judges the result."""
    data = {name: proposed[name] for name in ITEM_DATA if name in proposed}
    for key, value in edits.items():
        data = with_value(data, key, value)
    if data["kind"] not in ITEM_KINDS:
        return None
    return {"mutation_id": mutation_id, "op": "create", "entity": "item", "id": _item_made_by(mutation_id), "data": data}


def _item_made_by(accept_mutation_id: str) -> str:
    """The UUIDv4 of the Item an accept makes, derived from its mutation_id, so the same accept resent to a Hub restored
    from before it makes the same Item, and the client's later patches of it apply (D24 decision 5a)."""
    digest = hashlib.sha256(f"suggestion.accept item {accept_mutation_id}".encode()).digest()
    return str(uuid.UUID(bytes=digest[:16], version=4))


def _patch_item_write(tx: Tx, proposed: dict, edits: dict, mutation_id: str) -> dict | None:
    """The proposed patch, an edit in place of its key's to. Only the members a patch's change has are kept.

    A field the Item's kind does not define can only be left out, never given a value: an Item keeps its kind
    (decision 4). An Item the Hub does not hold is left to the patch to answer."""
    if not edits.keys() <= proposed["set"].keys():
        return None
    changes = {
        key: {**{member: change[member] for member in CHANGE_MEMBERS if member in change}, **({"to": edits[key]} if key in edits else {})}
        for key, change in proposed["set"].items()
    }
    item = store.get(tx, EntityRef(Entity.ITEM, proposed["id"]))
    fields = {key.removeprefix(FIELDS_PREFIX) for key, change in changes.items() if key.startswith(FIELDS_PREFIX) and change["to"] is not None}
    if item is not None and not fields <= KIND_FIELDS.get(item["kind"], frozenset()):
        return None
    return {"mutation_id": mutation_id, "op": "patch", "entity": "item", "id": proposed["id"], "set": changes}


def _add_relation_write(tx: Tx, proposed: dict, edits: dict, mutation_id: str) -> dict | None:
    if edits:
        return None
    data = {name: proposed[name] for name in ("from", "type", "to")}
    return {"mutation_id": mutation_id, "op": "create", "entity": "relation", "id": proposed["id"], "data": data}


def _carry_ink_write(tx: Tx, proposed: dict, edits: dict, mutation_id: str) -> handwriting.Carry | None:
    """A layer copied onto its own PDF would show twice, so the two differ."""
    if edits or proposed["from"] == proposed["to"]:
        return None
    return handwriting.Carry(proposed["from"], proposed["to"])


type Write = dict | handwriting.Carry
"""What accepting writes: a client Mutation, or the one thing no client can send (D28)."""


def accepted_write(tx: Tx | Snapshot, action: str, proposed: dict, edits: dict, mutation_id: str) -> Write | None:
    """What accepting with edits writes, or None when it cannot be accepted so: the one "can be accepted" test propose
    (with no edits) and accept share (#9 decision 12). It is of an action this Hub accepts, and a Mutation must be one a
    client could send, closed fields included. What is judged against rows that can still change (compare-and-set, link
    targets, a deleted Item) is left to the write."""
    write = ACTIONS[action].write(tx, proposed, edits, mutation_id) if action in ACTIONS else None
    if isinstance(write, dict) and validate("mutation/mutation", write):
        return None
    return write


class Accepted(NamedTuple):
    """What accepting wrote, and the members the accepted Suggestion records beside its state."""

    outcome: Outcome
    recorded: dict


def _accept_create_item(tx: Tx, suggestion: dict, write: dict, device: DeviceId) -> Accepted:
    """The Suggestion records the Item it became (#9 decision 5)."""
    anchors = _anchors(suggestion["evidence"])
    if not all(refs.exists(tx, anchor) for anchor in anchors):
        return Accepted(Rejected(Reason.LINK_TARGET_MISSING), {})
    created = create_item(tx, EntityRef(Entity.ITEM, write["id"]), write["data"])
    if not isinstance(created, Applied):
        return Accepted(created, {})
    _copy_evidence(tx, f"item:{write['id']}", anchors)
    return Accepted(created, {"created_item_id": write["id"]})


def _accept_patch_item(tx: Tx, suggestion: dict, write: dict, device: DeviceId) -> Accepted:
    """Compare-and-set like a client's patch (D18); the evidence is added when at least one key was written. Its keys
    that lose are kept in a ConflictRecord as a client's are; refused because the Item is not live, it keeps none, as
    the open Suggestion still holds what it proposes (D24 decision 1, E3)."""
    anchors = _anchors(suggestion["evidence"])
    if not all(refs.exists(tx, anchor) for anchor in anchors):
        return Accepted(Rejected(Reason.LINK_TARGET_MISSING), {})
    if live(tx, EntityRef(Entity.ITEM, write["id"])) is None:
        return Accepted(Rejected(Reason.DELETED), {})
    patched = patch(tx, write, device)
    if isinstance(patched, Applied) or (isinstance(patched, Conflict) and patched.applied_fields):
        _copy_evidence(tx, f"item:{write['id']}", anchors)
    return Accepted(patched, {})


def _accept_add_relation(tx: Tx, suggestion: dict, write: dict, device: DeviceId) -> Accepted:
    """Only an evidence Relation carries Locators, those resting on its to (rule locator_anchor), so the evidence of
    another type stays on the Suggestion."""
    data = write["data"]
    created = create_relation(tx, EntityRef(Entity.RELATION, write["id"]), data)
    if isinstance(created, Applied) and data["type"] == "evidence":
        _join_locators(tx, {"id": write["id"], **data}, _anchors(suggestion["evidence"]).get(data["to"], []))
    return Accepted(created, {})


def _accept_carry_ink(tx: Tx, suggestion: dict, write: handwriting.Carry, device: DeviceId) -> Accepted:
    if not all(refs.exists(tx, f"blob:{pdf}") for pdf in (write.source, write.target)):
        return Accepted(Rejected(Reason.LINK_TARGET_MISSING), {})
    handwriting.carry(tx, write)
    return Accepted(Applied(), {})


class Action(NamedTuple):
    key: Callable[[dict, list[dict]], list]
    """What fingerprint hashes."""
    write: Callable[[Tx, dict, dict, str], Write | None]
    """What accepting with edits writes, or None when it is not one this action takes."""
    accept: Callable[[Tx, dict, Write, DeviceId], Accepted]
    """Writes that, a Mutation with the Suggestion's evidence."""


ACTIONS: dict[str, Action] = {
    "create_item": Action(_create_item_key, _create_item_write, _accept_create_item),
    "patch_item": Action(_patch_item_key, _patch_item_write, _accept_patch_item),
    "add_relation": Action(_add_relation_key, _add_relation_write, _accept_add_relation),
    "carry_ink": Action(_carry_ink_key, _carry_ink_write, _accept_carry_ink),
}
"""The actions this Hub proposes and accepts: the contract's known ones. A Suggestion of another is shown and dismissed only."""


def accept(tx: Tx, mutation: dict, device: DeviceId) -> Outcome:
    """Write what the Suggestion proposes and record it accepted; refused, it stays open and no synced row changes.

    A patch that lost compare-and-set still records the decision: the conflict says which keys lost.
    """
    suggestion = store.get(tx, EntityRef(Entity.SUGGESTION, mutation["suggestion_id"]))
    if suggestion is None:
        return Rejected(Reason.DELETED)
    if suggestion["state"] != "open":
        return STATE_LOST
    write = accepted_write(tx, suggestion["action"], suggestion["proposed"], mutation.get("edits", {}), mutation["mutation_id"])
    if write is None:
        return Rejected(Reason.SCHEMA)
    outcome, recorded = ACTIONS[suggestion["action"]].accept(tx, suggestion, write, device)
    if not isinstance(outcome, Rejected):
        store.write(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]), {**suggestion, "state": "accepted", **recorded})
    return outcome


def dismiss(tx: Tx, mutation: dict, device: DeviceId) -> Outcome:
    suggestion = store.get(tx, EntityRef(Entity.SUGGESTION, mutation["suggestion_id"]))
    if suggestion is None:
        return Rejected(Reason.DELETED)
    if suggestion["state"] == "dismissed":
        return Applied()
    if suggestion["state"] != "open":
        return STATE_LOST
    store.write(tx, EntityRef(Entity.SUGGESTION, suggestion["id"]), {**suggestion, "state": "dismissed"})
    return Applied()
