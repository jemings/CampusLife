"""AI providers (D8, #8 decisions 8 and 16): what a call asks for, and what a provider answers.

A provider is reached only through gateway.ProviderGateway, which alone imports an adapter. The adapters live beside it
(openai); the tests send to a fake one. Each payload estimates, in the units a price is set in, what its call uses,
so the gateway can price a call before it is made. The estimate is not a bound the provider keeps to, and a reply's
usage may come in other units: an image's tokens are input_tokens where the estimate counts images, and a
transcription may report tokens where it counts audio_seconds. Real calls are to settle the units and prices (#138);
until then a job whose usage passed its estimate asks to be approved again for the larger total.
"""

from __future__ import annotations

import enum
import math
from collections.abc import Mapping
from dataclasses import dataclass
from typing import Protocol

from campuslife_contracts import canonical_json


class Capability(enum.StrEnum):
    TRANSCRIBE = "transcribe"
    SEE = "see"
    GENERATE = "generate"


UNITS = frozenset({"input_tokens", "output_tokens", "audio_seconds", "images"})
"""What a price is set per (provider_prices.unit)."""


@dataclass(frozen=True)
class Route:
    """The provider and model a call goes to."""

    provider: str
    model: str


@dataclass(frozen=True)
class Audio:
    """Speech to write down: the bytes of one piece of a recording and how long it plays."""

    data: bytes
    media_type: str
    duration_ms: int
    language: str | None = None

    @property
    def size(self) -> int:
        return len(self.data)

    def units(self) -> dict[str, int]:
        return {"audio_seconds": math.ceil(self.duration_ms / 1000)}


@dataclass(frozen=True)
class Image:
    """A picture to describe as prompt asks."""

    data: bytes
    media_type: str
    prompt: str
    max_output_tokens: int

    @property
    def size(self) -> int:
        return len(self.data) + len(self.prompt.encode("utf-8"))

    def units(self) -> dict[str, int]:
        """A token is at least one byte of UTF-8, so the prompt's bytes bound its tokens."""
        return {"images": 1, "input_tokens": len(self.prompt.encode("utf-8")), "output_tokens": self.max_output_tokens}


@dataclass(frozen=True)
class Prompt:
    """Text to answer under instructions, in the JSON schema given when there is one."""

    instructions: str
    text: str
    max_output_tokens: int
    schema: Mapping[str, object] | None = None

    @property
    def size(self) -> int:
        return len(self.instructions.encode("utf-8")) + len(self.text.encode("utf-8"))

    def units(self) -> dict[str, int]:
        """The bytes of what is sent bound its input tokens; output_tokens is the most the answer may use."""
        schema = len(canonical_json(dict(self.schema))) if self.schema is not None else 0
        return {"input_tokens": self.size + schema, "output_tokens": self.max_output_tokens}


type Payload = Audio | Image | Prompt
PAYLOADS: Mapping[Capability, type] = {Capability.TRANSCRIBE: Audio, Capability.SEE: Image, Capability.GENERATE: Prompt}


class Cut(enum.StrEnum):
    """Why an answer ends before the model was done with it."""

    OUTPUT_LIMIT = "output_limit"
    """It reached the most output its payload allows (max_output_tokens)."""
    CONTENT_FILTER = "content_filter"
    REFUSED = "refused"
    """The model declined to answer, or to go on."""
    UNFINISHED = "unfinished"
    """The provider does not say it finished the answer, nor one of the reasons above."""


@dataclass(frozen=True)
class Reply:
    """What a provider answered, and what it says it used, by unit. An answer that ended early is one, not a failure:
    it was paid for, and asking the same again ends the same way (#228 decision 10), so whoever reads text reads cut
    too (tests/test_extract_boundary.py)."""

    text: str
    """May be empty: a whole answer of nothing, or one cut before its first word."""
    usage: Mapping[str, int]
    cut: Cut | None
    """None: the answer is whole."""


class ProviderFailed(Exception):
    """The provider gave no usable answer. The message never holds the key, nor text the provider sent back."""


class Provider(Protocol):
    name: str
    local: bool
    """Runs inside the Hub: takes local_only inputs, needs no key, costs nothing and is on no allow-list (D8)."""

    async def call(self, capability: Capability, model: str, payload: Payload, key: str | None) -> Reply:
        """The answer; ProviderFailed for one without text that does not say it ended at the output limit, by a filter
        or by a refusal, so that it is tried again."""
        ...
