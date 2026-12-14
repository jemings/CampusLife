"""Citations (D13, #8 decision 6): a model cites only the blocks a prompt gave it, by the short alias the prompt
named each with, and the Hub turns what it cites into those blocks' Locators.

A prompt holds blocks of Artifact bodies. allowed() names each by an alias, B:1, B:2, ... in the order they go into
the prompt, written there as its mark [B:n]; a block id is unique within one body only, so a block is known by its
Artifact and its id. The model cites aliases, in its text as marks or as a list in structured output, and resolve()
maps them back, refusing any alias this prompt did not hold: what a model writes is not trusted. The aliases are
short so the model copies them whole; a 64-character id costs tokens and is miscopied.

marks() reads whatever looks like a mark, a bracket opening on B and a colon, as it is, so a misshapen one ([B:0],
[B:01], [B: 1], or a list [B:2, B:3]) reaches resolve() and is refused rather than left in the text unchecked. A list
is not read as its aliases: the prompt names one alias a mark, and output of another shape is refused (decision 6).
"""

from __future__ import annotations

import copy
import re
from collections.abc import Iterable, Mapping
from dataclasses import dataclass

ALIAS = re.compile("B:[1-9][0-9]{0,5}")
MARK = re.compile(r"\[(\s*B\s*:[^\]]*)\]")
ALIAS_LIKE = re.compile(r"\[(?=\s*B\s*:)")
"""The opening of what marks() would read as a mark."""
FULLWIDTH_BRACKET = "\uff3b"
FOOTNOTE = re.compile(r"\[\^[^\]\[]*\]")
"""A Note's footnote mark, [^key] (#8 decision 5)."""


class CitationRefused(ValueError):
    """A citation of something the prompt did not hold."""


@dataclass(frozen=True)
class Held:
    artifact_id: str
    block_id: str
    refs: tuple[Mapping, ...]


@dataclass(frozen=True)
class Allowed:
    """The blocks one prompt holds, by alias."""

    by_alias: Mapping[str, Held]
    _aliases: Mapping[tuple[str, str], str]

    def alias(self, artifact_id: str, block_id: str) -> str:
        return self._aliases[(artifact_id, block_id)]

    def mark(self, artifact_id: str, block_id: str) -> str:
        """How the prompt writes the block's alias before its text."""
        return f"[{self.alias(artifact_id, block_id)}]"


def allowed(blocks: Iterable[tuple[str, Mapping]]) -> Allowed:
    """Aliases for (artifact_id, block) pairs in prompt order; a block given again keeps its first alias."""
    by_alias: dict[str, Held] = {}
    aliases: dict[tuple[str, str], str] = {}
    for artifact_id, block in blocks:
        known = (artifact_id, block["id"])
        if known not in aliases:
            aliases[known] = f"B:{len(aliases) + 1}"
            by_alias[aliases[known]] = Held(artifact_id, block["id"], tuple(block.get("refs", ())))
    return Allowed(by_alias, aliases)


def unmarked(text: str) -> str:
    """text with nothing a model would read as an alias mark: what a prompt holds of an input's own text, so that
    text cannot pass for a mark the prompt wrote."""
    return ALIAS_LIKE.sub(FULLWIDTH_BRACKET, text)


def unfootnoted(text: str) -> tuple[str, int]:
    """A model's text with each footnote mark it wrote taken out, and how many; a "[^" left over is spaced apart, so
    no Note the text goes into reads it as a mark of its own."""
    text, dropped = FOOTNOTE.subn("", text)
    return text.replace("[^", "[ ^"), dropped


def marks(text: str) -> list[str]:
    """What the marks in text cite, in order, repeats kept: an alias, or a misshapen mark's text for resolve() to refuse."""
    return MARK.findall(text)


def resolve(cited: Iterable[str], held: Allowed) -> list[dict]:
    """The Locators of the cited blocks, each once, in the order first cited; CitationRefused for anything that is not
    the alias of a block this prompt held."""
    locators: list[dict] = []
    for alias in cited:
        if not isinstance(alias, str) or not ALIAS.fullmatch(alias) or alias not in held.by_alias:
            raise CitationRefused(f"{alias!r} is not a block this prompt held")
        for locator in held.by_alias[alias].refs:
            if locator not in locators:
                locators.append(copy.deepcopy(dict(locator)))
    return locators
