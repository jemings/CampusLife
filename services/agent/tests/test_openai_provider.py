"""The OpenAI adapter (#8 decision 16) over a recording network backend: nothing leaves the machine and no real key is
used. It speaks HTTP through httpcore itself, one request per call (no hidden retries), and what it raises never holds
the key or the text the provider sent back."""

import json

import httpcore
import pytest
from fake_provider import KEY, PROMPT
from web_server import response

from campuslife_hub.providers import Audio, Capability, Cut, Image, Prompt, ProviderFailed, Reply
from campuslife_hub.providers.openai import OpenAI

JSON = (("Content-Type", "application/json"),)


class RecordedStream(httpcore.AsyncMockStream):
    def __init__(self, answer: bytes, sent: list[bytes]) -> None:
        super().__init__([answer])
        self.sent = sent

    async def write(self, buffer: bytes, timeout: float | None = None) -> None:
        self.sent.append(buffer)


class RecordingBackend(httpcore.AsyncNetworkBackend):
    """Hands each connection the next answer and keeps every byte written to it."""

    def __init__(self, *answers: bytes) -> None:
        self.answers = list(answers)
        self.sent: list[bytes] = []
        self.connections: list[tuple[str, int]] = []

    async def connect_tcp(self, host, port, timeout=None, local_address=None, socket_options=None):
        self.connections.append((host, port))
        if not self.answers:
            raise httpcore.ConnectError("refused")
        return RecordedStream(self.answers.pop(0), self.sent)

    async def sleep(self, seconds: float) -> None:
        pass


def answer(body: object, status: int = 200) -> bytes:
    return response(status, json.dumps(body).encode(), JSON)


def request_of(backend: RecordingBackend) -> tuple[str, dict[str, str], bytes]:
    head, _, body = b"".join(backend.sent).partition(b"\r\n\r\n")
    line, *fields = head.decode("latin-1").split("\r\n")
    return line, {name.lower(): value.strip() for name, _, value in (each.partition(":") for each in fields)}, body


TEXT_ANSWER = {
    "status": "completed",
    "output": [
        {"type": "reasoning", "summary": []},
        {"type": "message", "content": [{"type": "output_text", "text": "노트"}, {"type": "output_text", "text": " 끝"}]},
    ],
    "usage": {"input_tokens": 12, "output_tokens": 3, "total_tokens": 15},
}


async def test_a_prompt_goes_to_the_responses_endpoint_with_the_key_in_the_header_only():
    backend = RecordingBackend(answer(TEXT_ANSWER))

    reply = await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)

    line, headers, body = request_of(backend)
    sent = json.loads(body)
    assert reply == Reply("노트 끝", {"input_tokens": 12, "output_tokens": 3}, None)
    assert backend.connections == [("api.openai.com", 443)]
    assert line == "POST /v1/responses HTTP/1.1"
    assert headers["authorization"] == f"Bearer {KEY}"
    assert headers["content-type"] == "application/json"
    assert sent == {"model": "gpt-test", "instructions": "요약", "input": "강의 내용", "max_output_tokens": 100, "store": False}
    assert KEY not in body.decode()


@pytest.mark.parametrize(("ending", "cut"), [
    ({"status": "incomplete", "incomplete_details": {"reason": "max_output_tokens"}}, Cut.OUTPUT_LIMIT),
    ({"status": "incomplete", "incomplete_details": {"reason": "content_filter"}}, Cut.CONTENT_FILTER),
    ({"status": "incomplete", "incomplete_details": {"reason": "something_new"}}, Cut.UNFINISHED),
    ({"status": "incomplete", "incomplete_details": None}, Cut.UNFINISHED),
    ({"status": "incomplete", "incomplete_details": {"reason": ["max_output_tokens"]}}, Cut.UNFINISHED),
    ({"status": "failed"}, Cut.UNFINISHED),
    ({"status": None}, Cut.UNFINISHED),
])
async def test_an_answer_the_provider_did_not_complete_says_why_it_was_cut(ending, cut):
    backend = RecordingBackend(answer({**TEXT_ANSWER, **ending}))

    reply = await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)

    assert (reply.text, reply.cut) == ("노트 끝", cut)


async def test_a_prompt_with_a_schema_asks_for_output_in_that_schema():
    schema = {"type": "object", "properties": {"blocks": {"type": "array"}}, "required": ["blocks"], "additionalProperties": False}
    backend = RecordingBackend(answer(TEXT_ANSWER))

    await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", Prompt("요약", "강의", max_output_tokens=9, schema=schema), KEY)

    sent = json.loads(request_of(backend)[2])
    assert sent["text"] == {"format": {"type": "json_schema", "name": "output", "schema": schema, "strict": True}}


async def test_an_image_goes_with_its_prompt_as_a_data_url():
    backend = RecordingBackend(answer(TEXT_ANSWER))

    await OpenAI(network_backend=backend).call(Capability.SEE, "gpt-vision", Image(b"\xff\xd8\xff", "image/jpeg", "칠판", max_output_tokens=50), KEY)

    sent = json.loads(request_of(backend)[2])
    assert sent["input"] == [
        {"role": "user", "content": [{"type": "input_text", "text": "칠판"}, {"type": "input_image", "image_url": "data:image/jpeg;base64,/9j/"}]}
    ]
    assert sent["max_output_tokens"] == 50


async def test_an_image_is_sent_not_to_be_stored():
    backend = RecordingBackend(answer(TEXT_ANSWER))

    await OpenAI(network_backend=backend).call(Capability.SEE, "gpt-vision", Image(b"\xff\xd8\xff", "image/jpeg", "칠판", max_output_tokens=50), KEY)

    assert json.loads(request_of(backend)[2])["store"] is False


@pytest.mark.parametrize(
    ("usage", "expected"),
    [
        ({"type": "duration", "seconds": 31}, {"audio_seconds": 31}),
        ({"type": "tokens", "input_tokens": 40, "output_tokens": 8, "total_tokens": 48}, {"input_tokens": 40, "output_tokens": 8}),
        (None, {"audio_seconds": 31}),
    ],
)
async def test_audio_goes_as_a_form_and_its_usage_is_read_in_the_units_priced(usage, expected):
    body = {"text": "안녕하세요", **({"usage": usage} if usage else {})}
    backend = RecordingBackend(answer(body))

    reply = await OpenAI(network_backend=backend).call(
        Capability.TRANSCRIBE, "stt-test", Audio(b"RIFF-synthetic-audio", "audio/wav", duration_ms=30_500, language="ko"), KEY
    )

    line, headers, sent = request_of(backend)
    assert reply == Reply("안녕하세요", expected, None)
    assert line == "POST /v1/audio/transcriptions HTTP/1.1"
    assert headers["content-type"].startswith("multipart/form-data; boundary=")
    assert b'name="model"\r\n\r\nstt-test\r\n' in sent and b'name="language"\r\n\r\nko\r\n' in sent
    assert b'name="response_format"\r\n\r\njson\r\n' in sent
    assert b"Content-Type: audio/wav\r\n\r\nRIFF-synthetic-audio\r\n" in sent


async def test_a_refusal_is_one_request_and_names_the_status_and_code_but_not_the_key_or_the_providers_text():
    said = {"error": {"message": f"Incorrect API key provided: {KEY[:6]}***{KEY[-4:]}", "type": "invalid_request_error", "code": "invalid_api_key"}}
    backend = RecordingBackend(answer(said, 401), answer(TEXT_ANSWER))

    with pytest.raises(ProviderFailed) as failed:
        await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)

    assert len(backend.connections) == 1
    message = str(failed.value)
    assert "401" in message and "invalid_api_key" in message
    assert KEY not in message and "Incorrect API key" not in message and KEY[-4:] not in message


async def test_a_server_error_is_not_tried_again_by_the_adapter():
    """Retries belong to the job runner, where each one is a new, audited call."""
    backend = RecordingBackend(response(500, b"busy", ()), answer(TEXT_ANSWER))

    with pytest.raises(ProviderFailed):
        await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)

    assert len(backend.connections) == 1


async def test_a_connection_that_fails_is_tried_once_and_names_no_key():
    backend = RecordingBackend()

    with pytest.raises(ProviderFailed) as failed:
        await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)

    assert len(backend.connections) == 1
    assert KEY not in str(failed.value) and failed.value.__cause__ is None


async def test_an_answer_without_text_is_a_failure():
    backend = RecordingBackend(answer({"output": [], "usage": {"input_tokens": 1, "output_tokens": 0}}))

    with pytest.raises(ProviderFailed):
        await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)


REFUSAL = {"type": "refusal", "refusal": "I can't help with that."}


@pytest.mark.parametrize("body", [
    {"status": "failed", "output": [{"type": "message", "status": "completed", "content": [REFUSAL]}]},
    {"status": "incomplete", "incomplete_details": {"reason": "something_new"}, "output": [{"type": "message", "content": [{"type": "output_text", "text": " \n"}]}]},
    {"status": "completed", "output": [{"type": "message", "status": "incomplete", "content": []}]},
])
async def test_an_answer_without_text_that_names_no_known_end_is_a_failure(body):
    backend = RecordingBackend(answer(body))

    with pytest.raises(ProviderFailed):
        await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)


@pytest.mark.parametrize(("second", "cut"), [
    ({"type": "message", "status": "incomplete", "content": []}, Cut.UNFINISHED), ({"type": "message", "status": "completed", "content": [REFUSAL]}, Cut.REFUSED),
    ({"type": "message", "status": "completed", "content": []}, None), ({"type": "message", "content": []}, None),
])
@pytest.mark.parametrize("place", ["last", "first"])
async def test_one_message_that_is_refused_or_incomplete_keeps_the_answer_from_being_whole(second, cut, place):
    """#228 decision 11: any one message, wherever it stands."""
    whole = TEXT_ANSWER["output"]
    backend = RecordingBackend(answer({**TEXT_ANSWER, "output": [*whole, second] if place == "last" else [second, *whole]}))

    reply = await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)

    assert (reply.text, reply.cut) == ("노트 끝", cut)


@pytest.mark.parametrize("where", ["type", "code"])
async def test_a_provider_errors_name_holds_no_character_the_hub_cannot_store(where):
    backend = RecordingBackend(answer({"error": {"message": "no", "type": "bad", "code": "bad", where: "a\0b\ud800c"}}, 400))

    with pytest.raises(ProviderFailed, match="a\ufffdb\ufffdc"):
        await OpenAI(network_backend=backend).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)


async def test_an_answer_past_the_bound_is_a_failure():
    backend = RecordingBackend(answer({"output": [{"type": "message", "content": [{"type": "output_text", "text": "x" * 4096}]}]}))

    with pytest.raises(ProviderFailed):
        await OpenAI(network_backend=backend, max_answer_bytes=1024).call(Capability.GENERATE, "gpt-test", PROMPT, KEY)
