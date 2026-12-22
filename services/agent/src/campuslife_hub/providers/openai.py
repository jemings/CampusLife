"""The OpenAI adapter (#8 decision 16): HTTPS to the OpenAI API through httpcore, with no client library.

One call is one request: httpcore retries nothing (retries=0), so every request that went out is one the gateway
logged, and a retry is the job runner's, a new logged call. A prompt and an image go to the Responses API, not to be
stored there (store: false); audio goes to the transcription endpoint as a form. The key is sent in the
Authorization header and nowhere else. What this raises names the status and the provider's error code, never its
message, which can repeat part of the key, nor the key. Only the gateway imports this module, and the address gate
(webfetch) and this are the only modules that import httpcore.
"""

from __future__ import annotations

import base64
import json
import secrets
import ssl
from dataclasses import dataclass

import httpcore

from .. import answers
from . import Audio, Capability, Cut, Image, Payload, Prompt, ProviderFailed, Reply

API = "https://api.openai.com/v1"
TLS = ssl.create_default_context()
MiB = 1 << 20


@dataclass(frozen=True)
class Timeouts:
    """Not measured: room for a long answer, to be checked with real calls (#138)."""

    connect_s: float = 10.0
    write_s: float = 60.0
    read_s: float = 300.0
    pool_s: float = 10.0


def _form(fields: list[tuple[str, str]], file_name: str, media_type: str, data: bytes) -> tuple[bytes, str]:
    boundary = secrets.token_hex(16)
    parts = [f'--{boundary}\r\nContent-Disposition: form-data; name="{name}"\r\n\r\n{value}\r\n'.encode("utf-8") for name, value in fields]
    parts.append(
        f'--{boundary}\r\nContent-Disposition: form-data; name="file"; filename="{file_name}"\r\nContent-Type: {media_type}\r\n\r\n'.encode("utf-8")
        + data + b"\r\n"
    )
    parts.append(f"--{boundary}--\r\n".encode("ascii"))
    return b"".join(parts), f"multipart/form-data; boundary={boundary}"


def _code(answer: bytes) -> str:
    """The provider's error type and code, which name what went wrong without echoing what was sent."""
    try:
        error = json.loads(answer)["error"]
        named = [answers.storable(error[member]) for member in ("type", "code") if isinstance(error.get(member), str)]
    except (ValueError, KeyError, TypeError, AttributeError):
        return ""
    return f" ({', '.join(named)})" if named else ""


def _json(answer: bytes) -> dict:
    try:
        parsed = json.loads(answer, strict=False)  # a raw control character in a text does not lose the answer
    except ValueError:
        raise ProviderFailed("openai answered with something that is not JSON") from None
    if not isinstance(parsed, dict):
        raise ProviderFailed("openai answered with JSON that is not an object")
    return parsed


def _counts(usage: object, *names: str) -> dict[str, int]:
    if not isinstance(usage, dict):
        return {}
    return {name: usage[name] for name in names if isinstance(usage.get(name), int) and usage[name] >= 0}


CUT_BY = {"max_output_tokens": Cut.OUTPUT_LIMIT, "content_filter": Cut.CONTENT_FILTER}
"""Why a response is incomplete, by its incomplete_details.reason."""


def _cut(answer: dict, messages: list[dict], parts: list[dict]) -> Cut | None:
    """Why the response is not a whole one: it holds a refusal, does not say it is completed, or holds a message that
    says it is not (#228 decision 11). A failed response is unfinished whatever it holds."""
    if answer.get("status") == "failed":
        return Cut.UNFINISHED
    if any(part.get("type") == "refusal" for part in parts):
        return Cut.REFUSED
    if answer.get("status") == "completed" and all(message.get("status", "completed") == "completed" for message in messages):
        return None
    details = answer.get("incomplete_details")
    reason = details.get("reason") if isinstance(details, dict) else None
    return CUT_BY.get(reason, Cut.UNFINISHED) if isinstance(reason, str) else Cut.UNFINISHED


def _responded(answer: dict) -> Reply:
    messages = [item for item in answer.get("output") or [] if isinstance(item, dict) and item.get("type") == "message"]
    parts = [part for message in messages for part in message.get("content") or [] if isinstance(part, dict)]
    texts = [part["text"] for part in parts if part.get("type") == "output_text" and isinstance(part.get("text"), str)]
    cut = _cut(answer, messages, parts)
    if (cut is None and not texts) or (cut is Cut.UNFINISHED and not "".join(texts).strip()):
        raise ProviderFailed("openai answered with no text")
    return Reply("".join(texts), _counts(answer.get("usage"), "input_tokens", "output_tokens"), cut)


def _transcribed(answer: dict, audio: Audio) -> Reply:
    if not isinstance(answer.get("text"), str):
        raise ProviderFailed("openai answered with no transcript")
    usage = answer.get("usage")
    if isinstance(usage, dict) and usage.get("type") == "duration" and isinstance(usage.get("seconds"), int | float):
        used = {"audio_seconds": int(-(-usage["seconds"] // 1))}
    elif isinstance(usage, dict) and usage.get("type") == "tokens":
        used = _counts(usage, "input_tokens", "output_tokens")
    else:
        used = audio.units()
    return Reply(answer["text"], used, None)


class OpenAI:
    name = "openai"
    local = False

    def __init__(
        self, *, base_url: str = API, network_backend: httpcore.AsyncNetworkBackend | None = None, max_answer_bytes: int = 8 * MiB,
        timeouts: Timeouts = Timeouts(),
    ) -> None:
        self._base = base_url.rstrip("/")
        self._backend = network_backend
        self._max_answer_bytes = max_answer_bytes
        self._timeouts = timeouts

    async def call(self, capability: Capability, model: str, payload: Payload, key: str | None) -> Reply:
        if key is None:
            raise ProviderFailed("openai needs a key")
        match payload:
            case Prompt():
                body = {"model": model, "instructions": payload.instructions, "input": payload.text, "max_output_tokens": payload.max_output_tokens, "store": False}
                if payload.schema is not None:
                    body["text"] = {"format": {"type": "json_schema", "name": "output", "schema": dict(payload.schema), "strict": True}}
                return _responded(_json(await self._post("/responses", json.dumps(body, ensure_ascii=False).encode("utf-8"), "application/json", key)))
            case Image():
                picture = f"data:{payload.media_type};base64,{base64.b64encode(payload.data).decode('ascii')}"
                content = [{"type": "input_text", "text": payload.prompt}, {"type": "input_image", "image_url": picture}]
                body = {"model": model, "input": [{"role": "user", "content": content}], "max_output_tokens": payload.max_output_tokens, "store": False}
                return _responded(_json(await self._post("/responses", json.dumps(body, ensure_ascii=False).encode("utf-8"), "application/json", key)))
            case Audio():
                fields = [("model", model), ("response_format", "json"), *([("language", payload.language)] if payload.language else [])]
                extension = payload.media_type.rpartition("/")[2] or "audio"
                form, content_type = _form(fields, f"audio.{extension}", payload.media_type, payload.data)
                return _transcribed(_json(await self._post("/audio/transcriptions", form, content_type, key)), payload)
        raise TypeError(f"openai takes no {type(payload).__name__}")

    async def _post(self, path: str, body: bytes, content_type: str, key: str) -> bytes:
        timeouts = self._timeouts
        extensions = {"timeout": {"connect": timeouts.connect_s, "write": timeouts.write_s, "read": timeouts.read_s, "pool": timeouts.pool_s}}
        headers = [(b"Authorization", f"Bearer {key}".encode("ascii")), (b"Content-Type", content_type.encode("ascii")), (b"Accept", b"application/json")]
        try:
            async with httpcore.AsyncConnectionPool(ssl_context=TLS, network_backend=self._backend, max_connections=1, retries=0) as pool:
                async with pool.stream("POST", f"{self._base}{path}", headers=headers, content=body, extensions=extensions) as response:
                    answer = await self._read(response)
                    status = response.status
        except (httpcore.TimeoutException, httpcore.NetworkError, httpcore.ProtocolError, httpcore.UnsupportedProtocol, OSError) as error:
            raise ProviderFailed(f"openai could not be reached: {type(error).__name__}") from None
        if status != 200:
            raise ProviderFailed(f"openai answered {status}{_code(answer)}")
        return answer

    async def _read(self, response: httpcore.Response) -> bytes:
        chunks, size = [], 0
        async for chunk in response.aiter_stream():
            size += len(chunk)
            if size > self._max_answer_bytes:
                raise ProviderFailed(f"openai's answer is over {self._max_answer_bytes} bytes")
            chunks.append(chunk)
        return b"".join(chunks)
