"""Explicit compatible endpoint/model selection; never implicit API-key fallback.

Answers are generated in bounded chunks. Each provider call gets a lower
token cap than the old single-shot budget; when a chunk ends with
finish_reason="length" and partial content, a continuation call carries the
partial answer and the chunks are joined server-side. This is the interim
step before true end-to-end streaming: the Android wire contract is unchanged.

The live failure this fixes (2026-12-21): the model spent the whole
2400-token budget on reasoning and returned blank content with
finish_reason="length", which surfaced as llm_unavailable. Blank content
cannot be continued, so that case retries once with reasoning disabled
(reasoning_effort="none", only when the operator configured the field, so
providers without reasoning_effort support never see it). Continuation
calls also disable reasoning so a chunk cannot be eaten by thinking.
"""
import json
import time

import httpx
from fastapi import HTTPException

from app.config import settings

CHUNK_MAX_TOKENS = 800
MAX_CHUNKS = 4
DEADLINE_SECONDS = 65
_BODY_CAP = 256 * 1024
_ANSWER_CAP = 64000
_CONTINUE_PROMPT = (
    "Continue your previous answer exactly where it stopped. "
    "Do not repeat any of it, do not restart, and do not add a preamble."
)


def _unavailable() -> HTTPException:
    return HTTPException(503, detail={"code": "llm_unavailable"})


async def _call(client, headers, messages, reasoning_effort, timeout):
    """One provider call. Returns (content, finish_reason)."""
    payload = {
        "model": settings.llm_model,
        "stream": False,
        "max_tokens": min(settings.llm_max_tokens, CHUNK_MAX_TOKENS),
        "messages": messages,
    }
    if reasoning_effort:
        payload["reasoning_effort"] = reasoning_effort
    async with client.stream(
        "POST", settings.llm_url, headers=headers, json=payload,
        timeout=httpx.Timeout(timeout),
    ) as response:
        response.raise_for_status()
        body = bytearray()
        async for chunk in response.aiter_bytes():
            body.extend(chunk)
            if len(body) > _BODY_CAP:
                raise ValueError()
    choice = json.loads(body)["choices"][0]
    content = choice["message"]["content"]
    if not isinstance(content, str):
        raise ValueError()
    return content, choice.get("finish_reason")


async def get_response(user_message: str, system_prompt: str, history: list | None = None) -> str:
    if not settings.llm_url or not settings.llm_model:
        raise _unavailable()
    headers = {"Authorization": f"Bearer {settings.llm_api_key}"} if settings.llm_api_key else {}
    base_messages = [
        {"role": "system", "content": system_prompt},
        *(history or []),
        {"role": "user", "content": user_message},
    ]
    # Only providers the operator opted into reasoning_effort for ever see
    # "none"; others keep the exact payload shape they had before.
    no_reasoning = "none" if settings.llm_reasoning_effort else None
    effort = settings.llm_reasoning_effort
    messages = base_messages
    parts: list[str] = []
    retried_blank = False
    deadline = time.monotonic() + DEADLINE_SECONDS
    try:
        async with httpx.AsyncClient(timeout=70, follow_redirects=False) as client:
            # +1 iteration: the one blank-content no-reasoning retry.
            for _ in range(MAX_CHUNKS + 1):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                content, finish_reason = await _call(
                    client, headers, messages, effort, min(70, remaining)
                )
                if content.strip():
                    parts.append(content)
                    if finish_reason != "length" or len(parts) >= MAX_CHUNKS:
                        break
                    joined = "".join(parts)
                    if len(joined) > _ANSWER_CAP:
                        raise ValueError()
                    messages = [
                        *base_messages,
                        {"role": "assistant", "content": joined},
                        {"role": "user", "content": _CONTINUE_PROMPT},
                    ]
                    effort = no_reasoning
                    continue
                # Blank content. Reasoning ate the budget (the live case):
                # retry the same prompt once with reasoning disabled.
                if (
                    finish_reason == "length"
                    and not retried_blank
                    and no_reasoning is not None
                    and effort != no_reasoning
                ):
                    retried_blank = True
                    effort = no_reasoning
                    continue
                break
    except (httpx.HTTPError, ValueError, KeyError, TypeError, IndexError):
        raise _unavailable()
    answer = "".join(parts).strip()
    if not answer or len(answer) > _ANSWER_CAP or len(answer.encode("utf-8")) > 200 * 1024:
        raise _unavailable()
    return answer
