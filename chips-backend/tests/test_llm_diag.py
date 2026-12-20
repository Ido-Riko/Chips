"""Diagnostics tests for LLM failure/anomaly capture, privacy, raw retention, and CLI."""
import asyncio
import json
import logging
import stat
import subprocess
import sys
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
import pytest
from fastapi import HTTPException

from app.config import settings
from app.routers.voice import router as voice_router
from app.services import llm, llm_diag, stt
from test_activities import api, headers

SECRET_TRANSCRIPT = "PRIVATE_TRANSCRIPT_SHOULD_NEVER_BE_LOGGED_982341"
SECRET_ANSWER = "PRIVATE_ANSWER_SHOULD_NEVER_BE_LOGGED_774129"
SECRET_REASONING = "PRIVATE_REASONING_SHOULD_NEVER_BE_LOGGED_551903"
SECRET_PANTRY = "PRIVATE_PANTRY_ITEM_MANGO_663201"


@pytest.fixture
def diag_env(tmp_path, monkeypatch):
    diag_dir = tmp_path / "voice-diag"
    monkeypatch.setattr(llm_diag, "DIAG_DIR", diag_dir)
    monkeypatch.setattr(llm_diag, "probe_ollama_residency", AsyncMock(return_value=(True, 8192)))
    monkeypatch.setattr(
        llm_diag,
        "probe_gpu",
        lambda: {"memory_used_mb": 4096, "memory_total_mb": 16303, "processes": [{"name": "ollama", "used_mb": 3500}]},
    )
    monkeypatch.setattr(settings, "llm_url", "http://127.0.0.1:11434/v1/chat/completions")
    monkeypatch.setattr(settings, "llm_model", "qwen3.5:9b")
    monkeypatch.setattr(settings, "llm_max_tokens", 2400)
    monkeypatch.setattr(settings, "llm_reasoning_effort", "low")
    monkeypatch.setattr(settings, "llm_api_key", None)
    return diag_dir


def _mock_client(monkeypatch, handler):
    real_client = httpx.AsyncClient
    transport = httpx.MockTransport(handler)
    monkeypatch.setattr(httpx, "AsyncClient", lambda **kwargs: real_client(transport=transport, **kwargs))


def _read_events(diag_dir: Path) -> list[dict]:
    events_path = diag_dir / "events.jsonl"
    if not events_path.exists():
        return []
    return [json.loads(line) for line in events_path.read_text(encoding="utf-8").splitlines() if line.strip()]


def _assert_no_private_text(text: str):
    for secret in (SECRET_TRANSCRIPT, SECRET_ANSWER, SECRET_REASONING, SECRET_PANTRY):
        assert secret not in text, f"Private text leaked into logs/output: {secret}"


def test_200_length_empty_with_reasoning_is_llm_unavailable(diag_env, monkeypatch, caplog):
    def handle(_request):
        return httpx.Response(200, json={
            "model": "qwen3.5:9b",
            "choices": [{
                "finish_reason": "length",
                "message": {"role": "assistant", "content": "", "reasoning": SECRET_REASONING},
            }],
            "usage": {
                "prompt_tokens": 120,
                "completion_tokens": 2400,
                "total_tokens": 2520,
                "completion_tokens_details": {"reasoning_tokens": 2400},
            },
        })

    _mock_client(monkeypatch, handle)
    caplog.set_level(logging.WARNING, logger="chips.llm_diag")

    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response(
            SECRET_TRANSCRIPT,
            f"sys {SECRET_PANTRY}",
            diag_context={"request_id": "req-len-empty", "route": "voice", "claim_queue_ms": 12.5, "stt_ms": 420.0, "pantry_context_chars": 88},
        ))
    assert exc.value.status_code == 503
    assert exc.value.detail == {"code": "llm_unavailable"}

    events = _read_events(diag_env)
    assert len(events) == 1
    ev = events[0]
    assert ev["request_id"] == "req-len-empty"
    assert ev["route"] == "voice"
    assert ev["outcome"] == "failure"
    assert ev["reason"] == "blank_content_length"
    assert ev["upstream_status"] == 200
    assert ev["endpoint_style"] == "openai_compatible"
    assert ev["finish_reason"] == "length"
    assert ev["tokens"] == {"prompt": 120, "completion": 2400, "total": 2520, "reasoning": 2400}
    assert ev["request_params"] == {"max_tokens": 2400, "reasoning_effort": "low", "context_size": 8192}
    assert ev["model"] == "qwen3.5:9b"
    assert ev["lengths_chars"] == {
        "transcript": len(SECRET_TRANSCRIPT),
        "pantry_context": 88,
        "answer": 0,
        "reasoning": len(SECRET_REASONING),
    }
    assert ev["answer_empty"] is True
    assert ev["reasoning_present"] is True
    assert ev["model_resident_at_start"] is True
    assert ev["gpu"]["memory_used_mb"] == 4096
    assert ev["stage_elapsed_ms"]["claim_queue_ms"] == 12.5
    assert ev["stage_elapsed_ms"]["stt_ms"] == 420.0
    assert ev["stage_elapsed_ms"]["llm_total_ms"] is not None
    assert ev["raw_saved"] is True
    assert ev["raw_truncated"] is False

    # No private text in events.jsonl or journal logger output
    _assert_no_private_text((diag_env / "events.jsonl").read_text(encoding="utf-8"))
    _assert_no_private_text(caplog.text)

    # Permissions: dir 0700, raw file 0600
    raw_dir = diag_env / "raw"
    raw_path = raw_dir / ev["raw_file"]
    assert stat.S_IMODE(diag_env.stat().st_mode) == 0o700
    assert stat.S_IMODE(raw_dir.stat().st_mode) == 0o700
    assert stat.S_IMODE(raw_path.stat().st_mode) == 0o600
    assert SECRET_REASONING in raw_path.read_text(encoding="utf-8")


def test_200_length_partial_content_is_anomaly(diag_env, monkeypatch, caplog):
    def handle(_request):
        return httpx.Response(200, json={
            "model": "qwen3.5:9b",
            "choices": [{
                "finish_reason": "length",
                "message": {"role": "assistant", "content": SECRET_ANSWER},
            }],
            "usage": {"prompt_tokens": 50, "completion_tokens": 2400, "total_tokens": 2450},
        })

    _mock_client(monkeypatch, handle)
    caplog.set_level(logging.WARNING, logger="chips.llm_diag")

    result = asyncio.run(llm.get_response(SECRET_TRANSCRIPT, "sys", diag_context={"request_id": "req-partial", "route": "text-chat"}))
    assert result == SECRET_ANSWER

    ev = _read_events(diag_env)[0]
    assert ev["outcome"] == "anomaly"
    assert ev["reason"] == "ok_anomaly"
    assert ev["finish_reason"] == "length"
    assert ev["answer_empty"] is False
    assert ev["lengths_chars"]["answer"] == len(SECRET_ANSWER)
    assert ev["raw_saved"] is True
    _assert_no_private_text((diag_env / "events.jsonl").read_text(encoding="utf-8"))
    _assert_no_private_text(caplog.text)


def test_200_stop_empty(diag_env, monkeypatch):
    def handle(_request):
        return httpx.Response(200, json={
            "model": "qwen3.5:9b",
            "choices": [{"finish_reason": "stop", "message": {"role": "assistant", "content": "   "}}],
        })

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response(SECRET_TRANSCRIPT, "sys", diag_context={"request_id": "req-stop-empty", "route": "voice"}))
    assert exc.value.status_code == 503
    ev = _read_events(diag_env)[0]
    assert ev["outcome"] == "failure"
    assert ev["reason"] == "blank_content_stop"
    assert ev["finish_reason"] == "stop"
    assert ev["answer_empty"] is True
    assert ev["raw_saved"] is True


def test_200_normal_saves_no_raw_and_no_journal_warning(diag_env, monkeypatch, caplog):
    def handle(_request):
        return httpx.Response(200, json={
            "model": "qwen3.5:9b",
            "choices": [{"finish_reason": "stop", "message": {"role": "assistant", "content": SECRET_ANSWER}}],
            "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
        })

    _mock_client(monkeypatch, handle)
    caplog.set_level(logging.WARNING, logger="chips.llm_diag")

    result = asyncio.run(llm.get_response(SECRET_TRANSCRIPT, "sys", diag_context={"request_id": "req-ok", "route": "voice"}))
    assert result == SECRET_ANSWER

    ev = _read_events(diag_env)[0]
    assert ev["outcome"] == "ok"
    assert ev["reason"] == "ok"
    assert ev["finish_reason"] == "stop"
    assert ev["raw_saved"] is False
    assert ev["raw_file"] is None
    assert not (diag_env / "raw").exists()
    assert caplog.text == ""
    _assert_no_private_text((diag_env / "events.jsonl").read_text(encoding="utf-8"))


def test_upstream_500(diag_env, monkeypatch):
    def handle(_request):
        return httpx.Response(500, json={"error": {"message": "internal boom"}})

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response("hi", "sys", diag_context={"request_id": "req-500", "route": "voice"}))
    assert exc.value.status_code == 503
    ev = _read_events(diag_env)[0]
    assert ev["outcome"] == "failure"
    assert ev["reason"] == "http_non_200"
    assert ev["upstream_status"] == 500
    assert ev["raw_saved"] is True
    assert "internal boom" in (diag_env / "raw" / ev["raw_file"]).read_text(encoding="utf-8")


def test_connection_error(diag_env, monkeypatch):
    def handle(_request):
        raise httpx.ConnectError("refused")

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response("hi", "sys", diag_context={"request_id": "req-conn", "route": "voice"}))
    assert exc.value.status_code == 503
    ev = _read_events(diag_env)[0]
    assert ev["reason"] == "connect_error"
    assert ev["upstream_status"] is None
    assert ev["raw_saved"] is False


def test_read_timeout(diag_env, monkeypatch):
    def handle(_request):
        raise httpx.ReadTimeout("timed out")

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response("hi", "sys", diag_context={"request_id": "req-timeout", "route": "voice"}))
    assert exc.value.status_code == 503
    ev = _read_events(diag_env)[0]
    assert ev["reason"] == "read_timeout"
    assert ev["upstream_status"] is None
    assert ev["raw_saved"] is False


def test_malformed_json(diag_env, monkeypatch):
    def handle(_request):
        return httpx.Response(200, content=b"{not valid json")

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response("hi", "sys", diag_context={"request_id": "req-badjson", "route": "voice"}))
    assert exc.value.status_code == 503
    ev = _read_events(diag_env)[0]
    assert ev["reason"] == "malformed_json"
    assert ev["upstream_status"] == 200
    assert ev["raw_saved"] is True
    assert (diag_env / "raw" / ev["raw_file"]).read_bytes() == b"{not valid json"


def test_missing_field(diag_env, monkeypatch):
    def handle(_request):
        return httpx.Response(200, json={"choices": [{"finish_reason": "stop"}]})

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException) as exc:
        asyncio.run(llm.get_response("hi", "sys", diag_context={"request_id": "req-missing", "route": "text-chat"}))
    assert exc.value.status_code == 503
    ev = _read_events(diag_env)[0]
    assert ev["reason"] == "missing_field"
    assert ev["raw_saved"] is True


def test_raw_cap_truncation_and_rotation(diag_env, monkeypatch):
    monkeypatch.setattr(llm_diag, "MAX_RAW_BYTES", 32)
    monkeypatch.setattr(llm_diag, "MAX_RAW_FILES", 3)

    names = []
    for i in range(5):
        name, truncated = llm_diag.save_raw_body(f"req-{i}", f"2026-12-20T21:00:0{i}Z", b"A" * 100)
        assert name is not None
        assert truncated is True
        names.append(name)

    raw_dir = diag_env / "raw"
    remaining = sorted(p.name for p in raw_dir.iterdir())
    assert len(remaining) == 3
    assert remaining == sorted(names[-3:])
    latest = (raw_dir / remaining[-1]).read_bytes()
    assert latest.startswith(b"A" * 32)
    assert llm_diag.TRUNCATION_MARKER in latest
    assert stat.S_IMODE((raw_dir / remaining[-1]).stat().st_mode) == 0o600


def test_voice_route_golden_wire_response_for_blank_length(api, diag_env, monkeypatch, tmp_path):
    monkeypatch.setattr("app.routers.voice.audio_directory", lambda: tmp_path)
    api.app.include_router(voice_router)
    monkeypatch.setattr(stt, "validate_audio", AsyncMock())
    monkeypatch.setattr(stt, "transcribe_audio", AsyncMock(return_value=SECRET_TRANSCRIPT))

    def handle(_request):
        return httpx.Response(200, json={
            "model": "qwen3.5:9b",
            "choices": [{
                "finish_reason": "length",
                "message": {"role": "assistant", "content": "", "reasoning": SECRET_REASONING},
            }],
            "usage": {"prompt_tokens": 90, "completion_tokens": 2400, "total_tokens": 2490},
        })

    _mock_client(monkeypatch, handle)

    key = str(uuid4())
    resp = api.post(
        "/api/v1/voice-log",
        headers=headers("owner-token") | {"Idempotency-Key": key, "X-Chips-Voice-Protocol": "1"},
        data={"request_id": key, "protocol_version": "1"},
        files={"audio": ("clip.m4a", b"audio", "audio/mp4")},
    )
    # Golden unchanged wire response
    assert resp.status_code == 409
    assert resp.json() == {"error": {"code": "llm_unavailable"}}

    ev = _read_events(diag_env)[0]
    assert ev["request_id"] == key
    assert ev["route"] == "voice"
    assert ev["reason"] == "blank_content_length"
    assert ev["reasoning_present"] is True


def test_voice_diag_cli_recent_show_raw(diag_env, monkeypatch):
    def handle(_request):
        return httpx.Response(200, json={
            "model": "qwen3.5:9b",
            "choices": [{"finish_reason": "length", "message": {"role": "assistant", "content": "", "reasoning": SECRET_REASONING}}],
        })

    _mock_client(monkeypatch, handle)
    with pytest.raises(HTTPException):
        asyncio.run(llm.get_response(SECRET_TRANSCRIPT, "sys", diag_context={"request_id": "req-cli-1", "route": "text-chat"}))

    cli = Path(__file__).resolve().parents[1] / "deploy" / "voice-diag.py"

    recent = subprocess.run([sys.executable, str(cli), "--dir", str(diag_env), "recent", "5"], capture_output=True, text=True, check=True)
    assert "req-cli-1" in recent.stdout
    assert "blank_content_length" in recent.stdout
    _assert_no_private_text(recent.stdout)

    show = subprocess.run([sys.executable, str(cli), "--dir", str(diag_env), "show", "req-cli-1"], capture_output=True, text=True, check=True)
    parsed = json.loads(show.stdout)
    assert parsed["request_id"] == "req-cli-1"
    _assert_no_private_text(show.stdout)

    raw = subprocess.run([sys.executable, str(cli), "--dir", str(diag_env), "raw", "req-cli-1"], capture_output=True, text=True, check=True)
    assert "=== CONTAINS PRIVATE CONTENT ===" in raw.stdout
    assert SECRET_REASONING in raw.stdout
