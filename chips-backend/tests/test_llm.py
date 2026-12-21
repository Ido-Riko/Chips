"""Chunked LLM generation: continuation, blank-reasoning retry, bounds."""
import asyncio
import json

import httpx
import pytest
from fastapi import HTTPException

from app.config import settings
from app.services import llm


def run_llm(monkeypatch, responses, reasoning_effort="low", max_tokens=2400):
    """Queue mocked provider responses; return (answer_or_error, requests)."""
    real_client = httpx.AsyncClient
    requests = []
    queue = list(responses)

    def handle(request):
        requests.append(json.loads(request.content))
        content, finish_reason = queue.pop(0)
        return httpx.Response(200, json={
            "choices": [{
                "message": {"content": content},
                "finish_reason": finish_reason,
            }]
        })

    transport = httpx.MockTransport(handle)
    monkeypatch.setattr(
        httpx, "AsyncClient",
        lambda **kwargs: real_client(transport=transport, **kwargs),
    )
    monkeypatch.setattr(settings, "llm_url", "https://example.invalid/chat/completions")
    monkeypatch.setattr(settings, "llm_model", "selected-llm")
    monkeypatch.setattr(settings, "llm_api_key", None)
    monkeypatch.setattr(settings, "llm_max_tokens", max_tokens)
    monkeypatch.setattr(settings, "llm_reasoning_effort", reasoning_effort)
    try:
        return asyncio.run(llm.get_response("hello", "system")), requests
    except HTTPException as error:
        return error, requests


def test_normal_stop_single_call_with_lower_cap(monkeypatch):
    answer, requests = run_llm(monkeypatch, [("Four.", "stop")])
    assert answer == "Four."
    assert len(requests) == 1
    # Per-chunk cap is lower than the configured 2400 single-shot budget.
    assert requests[0]["max_tokens"] == llm.CHUNK_MAX_TOKENS
    assert requests[0]["reasoning_effort"] == "low"


def test_length_with_partial_content_continues_and_joins(monkeypatch):
    answer, requests = run_llm(monkeypatch, [
        ("The answer starts here and", "length"),
        (" finishes here.", "stop"),
    ])
    assert answer == "The answer starts here and finishes here."
    assert len(requests) == 2
    continuation = requests[1]["messages"]
    assert continuation[-2] == {
        "role": "assistant", "content": "The answer starts here and",
    }
    assert "Continue" in continuation[-1]["content"]
    # Continuations cannot be eaten by reasoning.
    assert requests[1]["reasoning_effort"] == "none"


def test_blank_content_length_retries_without_reasoning(monkeypatch):
    # The live 2026-12-21 failure: reasoning ate the whole budget.
    answer, requests = run_llm(monkeypatch, [
        ("", "length"),
        ("Direct answer.", "stop"),
    ])
    assert answer == "Direct answer."
    assert len(requests) == 2
    assert requests[1]["reasoning_effort"] == "none"
    # Same prompt retried, not a continuation of blank content.
    assert requests[1]["messages"] == requests[0]["messages"]


def test_blank_content_without_reasoning_config_fails_cleanly(monkeypatch):
    result, requests = run_llm(
        monkeypatch, [("", "length")], reasoning_effort=None,
    )
    assert isinstance(result, HTTPException)
    assert result.status_code == 503
    assert result.detail == {"code": "llm_unavailable"}
    # Providers without reasoning_effort support never see the field.
    assert len(requests) == 1
    assert "reasoning_effort" not in requests[0]


def test_blank_content_stop_fails_cleanly(monkeypatch):
    result, requests = run_llm(monkeypatch, [("   ", "stop")])
    assert isinstance(result, HTTPException)
    assert result.detail == {"code": "llm_unavailable"}
    assert len(requests) == 1


def test_chunk_cap_exhausted_returns_partial_answer(monkeypatch):
    answer, requests = run_llm(monkeypatch, [
        (f"chunk{i} ", "length") for i in range(llm.MAX_CHUNKS)
    ])
    assert answer == "".join(f"chunk{i} " for i in range(llm.MAX_CHUNKS)).strip()
    assert len(requests) == llm.MAX_CHUNKS


def test_deadline_stops_further_chunks(monkeypatch):
    monkeypatch.setattr(llm, "DEADLINE_SECONDS", 0)
    result, requests = run_llm(monkeypatch, [("never sent", "stop")])
    assert isinstance(result, HTTPException)
    assert result.detail == {"code": "llm_unavailable"}
    assert requests == []
