"""What a provider's answer becomes when it is not a whole one (#228 decisions 8 to 12): the characters the Hub cannot
store, why an answer ended early in words, and the mark an Artifact carries when what a model read was cut.

A photo's description or a page's text that was cut is kept, since it was paid for, and marked: the Artifact's body
warns of OUTPUT_CUT with the ids of the blocks whose text ends too early, and of PAGES_UNREAD with the pages whose
answer ended before any text. What shows such a block, or puts it in a prompt, says so by cut_blocks. An Artifact from
before the marks holds neither, and reads as it did.
"""

from __future__ import annotations

import re
from collections.abc import Collection, Mapping, Sequence
from types import MappingProxyType
from typing import Literal

from .providers import Cut

OUTPUT_CUT = "output_cut"
"""A warning of a photo description's or a page reading's body, payload {count, blocks}: the blocks whose text was cut.
Not inputs_truncated, which counts the blocks a prompt had no room for."""
PAGES_UNREAD = "pages_unread"
"""A warning of a page reading's body, payload {count, pages, reasons}: the pages whose answer ended without any text, and
for each of them why (a Cut, TRIES_RAN_OUT or NOT_SENT). A page whose whole answer is empty is blank, and read."""
TRIES_RAN_OUT = "tries_ran_out"
"""Why a page is unread that was sent and got no answer by the end of its job's last try."""
NOT_SENT = "not_sent"
"""Why a page is unread that its job never sent: its last try stopped before it (#233 decision 9)."""
type WhyUnread = Cut | Literal["tries_ran_out", "not_sent"]
INPUTS_CUT = "inputs_cut"
"""A warning of what was written from marked Artifacts, payload {count}: the cut blocks its prompt listed, and the
pages those Artifacts could not read."""
CUT_IN_PROMPT = " (cut here: what followed is missing)"
"""What a prompt writes after a block whose text was cut."""
CUT_SOURCE = "잘린 글입니다: 모델이 끝까지 쓰지 않아 뒤가 빠졌습니다."
"""What a page says beside a block whose text was cut."""
RESTS_ON_CUT = "잘린 입력으로 쓴 노트입니다: 모델이 끝까지 읽지 못한 사진이나 쪽이 있습니다."
"""What a page says beside a block of a note that was written from marked Artifacts (INPUTS_CUT)."""

_UNSTORABLE = re.compile("[\0\ud800-\udfff]")


def storable(text: str) -> str:
    """A model's text with each NUL and each surrogate without its pair, which SQLite or UTF-8 cannot hold, written as
    U+FFFD: an answer paid for is not lost to one character. Called on what was read out of the answer's JSON too, as
    an escape there writes either."""
    return _UNSTORABLE.sub("\N{REPLACEMENT CHARACTER}", text)


def why_cut(cut: WhyUnread, limit: int | None = None) -> str:
    """Why an answer is not whole, or a page has none, for a job's error; limit is the most output tokens its payload
    allowed."""
    match cut:
        case "tries_ran_out":
            return "no answer came before the job's tries ran out"
        case "not_sent":
            return "not sent, since the provider failed on the pages before it"
        case Cut.OUTPUT_LIMIT:
            return "the provider's answer reached its output limit" + (f" ({limit} tokens)" if limit is not None else "")
        case Cut.CONTENT_FILTER:
            return "the provider's content filter stopped its answer"
        case Cut.REFUSED:
            return "the provider refused to answer"
        case Cut.UNFINISHED:
            return "the provider did not finish its answer"


def cut_warnings(blocks: Sequence[str], unread: Mapping[int, WhyUnread] = MappingProxyType({})) -> list[dict]:
    """The warnings of a body whose blocks of these ids were cut and whose unread pages ended for these reasons; none for
    a whole one."""
    warnings = [{"code": OUTPUT_CUT, "payload": {"count": len(blocks), "blocks": list(blocks)}}] if blocks else []
    payload = {"count": len(unread), "pages": list(unread), "reasons": [str(why) for why in unread.values()]}
    return warnings + ([{"code": PAGES_UNREAD, "payload": payload}] if unread else [])


def _payload(body: Mapping, code: str) -> Mapping:
    for warning in body.get("warnings") or ():
        if isinstance(warning, Mapping) and warning.get("code") == code and isinstance(warning.get("payload"), Mapping):
            return warning["payload"]
    return {}


def cut_blocks(body: Mapping) -> Collection[str]:
    """The ids of the body's blocks whose text was cut."""
    blocks = _payload(body, OUTPUT_CUT).get("blocks")
    return frozenset(each for each in blocks if isinstance(each, str)) if isinstance(blocks, list) else frozenset()


def unread_pages(body: Mapping) -> dict[int, WhyUnread]:
    """The pages the body says were not read, in its order, each with why."""
    payload = _payload(body, PAGES_UNREAD)
    pages, reasons = payload.get("pages"), payload.get("reasons")
    if not isinstance(pages, list) or not isinstance(reasons, list):
        return {}
    return {page: Cut(reason) if reason in Cut else reason for page, reason in zip(pages, reasons, strict=False)
            if isinstance(page, int) and (reason in Cut or reason in (TRIES_RAN_OUT, NOT_SENT))}


def said_of(body: Mapping, block_id: str) -> str | None:
    """What a page says beside the block of body when what a model read for it was cut: the block itself, or something
    the note it is in was written from; None for one that rests on whole answers."""
    if block_id in cut_blocks(body):
        return CUT_SOURCE
    return RESTS_ON_CUT if warned(body, INPUTS_CUT) else None


def warned(body: Mapping, code: str) -> int:
    """The count the body's warning of code gives; 0 without one."""
    count = _payload(body, code).get("count")
    return count if isinstance(count, int) and not isinstance(count, bool) else 0
