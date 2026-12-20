"""Explicit compatible endpoint/model selection; never implicit API-key fallback."""
import asyncio
import json
import time
import httpx
from fastapi import HTTPException
from app.config import settings
from app.services import llm_diag

_BODY_CAP = 256 * 1024


def _build_record(
    diag_context: dict | None,
    utc_time: str,
    payload_sent: dict,
    model_resident: bool | None,
    context_size: int | None,
    gpu: dict | None,
    transcript_chars: int,
) -> dict:
    ctx = diag_context or {}
    return {
        "request_id": ctx.get("request_id"),
        "route": ctx.get("route", "unknown"),
        "utc_time": utc_time,
        "outcome": "failure",
        "reason": "unexpected_error",
        "stage_elapsed_ms": {
            "claim_queue_ms": ctx.get("claim_queue_ms"),
            "stt_ms": ctx.get("stt_ms"),
            "llm_total_ms": None,
            "ollama_load_duration_ns": None,
            "ollama_prompt_eval_duration_ns": None,
            "ollama_eval_duration_ns": None,
            "ollama_total_duration_ns": None,
        },
        "upstream_status": None,
        "endpoint_style": llm_diag.classify_endpoint_style(settings.llm_url),
        "finish_reason": None,
        "tokens": {"prompt": None, "completion": None, "total": None, "reasoning": None},
        "request_params": {
            "max_tokens": payload_sent.get("max_tokens"),
            "reasoning_effort": payload_sent.get("reasoning_effort"),
            "context_size": context_size,
        },
        "model": settings.llm_model,
        "lengths_chars": {
            "transcript": transcript_chars,
            "pantry_context": ctx.get("pantry_context_chars"),
            "answer": 0,
            "reasoning": 0,
        },
        "answer_empty": True,
        "reasoning_present": False,
        "model_resident_at_start": model_resident,
        "gpu": gpu,
    }


def _apply_meta(record: dict, meta: dict) -> None:
    record["finish_reason"] = meta["finish_reason"]
    record["tokens"] = meta["tokens"]
    timings = meta["timings_ns"]
    record["stage_elapsed_ms"]["ollama_load_duration_ns"] = timings["load_duration"]
    record["stage_elapsed_ms"]["ollama_prompt_eval_duration_ns"] = timings["prompt_eval_duration"]
    record["stage_elapsed_ms"]["ollama_eval_duration_ns"] = timings["eval_duration"]
    record["stage_elapsed_ms"]["ollama_total_duration_ns"] = timings["total_duration"]
    record["lengths_chars"]["reasoning"] = meta["reasoning_chars"]
    record["reasoning_present"] = meta["reasoning_present"]
    answer_text = meta["answer_text"]
    if isinstance(answer_text, str):
        stripped = answer_text.strip()
        record["lengths_chars"]["answer"] = len(stripped)
        record["answer_empty"] = not bool(stripped)
    if meta["model_reported"]:
        record["model"] = meta["model_reported"]


async def get_response(
    user_message: str,
    system_prompt: str,
    history: list | None = None,
    *,
    diag_context: dict | None = None,
) -> str:
    utc_time = llm_diag.utc_now_iso()
    if diag_context is None:
        diag_context = llm_diag.get_context()
    payload = {
        "model": settings.llm_model,
        "stream": False,
        "max_tokens": settings.llm_max_tokens,
        **({"reasoning_effort": settings.llm_reasoning_effort} if settings.llm_reasoning_effort else {}),
        "messages": [
            {"role": "system", "content": system_prompt},
            *(history or []),
            {"role": "user", "content": user_message},
        ],
    }
    if not settings.llm_url or not settings.llm_model:
        record = _build_record(diag_context, utc_time, payload, None, None, None, len(user_message))
        record["reason"] = "not_configured"
        llm_diag.emit_event(record)
        raise HTTPException(503, detail={"code": "llm_unavailable"})

    headers = {"Authorization": f"Bearer {settings.llm_api_key}"} if settings.llm_api_key else {}
    residency_task = llm_diag.probe_ollama_residency(settings.llm_url, settings.llm_model)
    gpu_task = asyncio.to_thread(llm_diag.probe_gpu)
    (model_resident, context_size), gpu = await asyncio.gather(residency_task, gpu_task)
    record = _build_record(diag_context, utc_time, payload, model_resident, context_size, gpu, len(user_message))

    started = time.monotonic()
    raw_body: bytes | None = None
    try:
        async with httpx.AsyncClient(timeout=70, follow_redirects=False) as client:
            async with client.stream("POST", settings.llm_url, headers=headers, json=payload) as response:
                record["upstream_status"] = response.status_code
                body = bytearray()
                overflow = False
                async for chunk in response.aiter_bytes():
                    body.extend(chunk)
                    if len(body) > _BODY_CAP:
                        overflow = True
                        break
                raw_body = bytes(body)
                if response.status_code >= 400:
                    record["reason"] = "http_non_200"
                    record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
                    llm_diag.emit_event(record, raw_body=raw_body)
                    raise HTTPException(503, detail={"code": "llm_unavailable"})
                if overflow:
                    record["reason"] = "body_too_large"
                    record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
                    llm_diag.emit_event(record, raw_body=raw_body)
                    raise HTTPException(503, detail={"code": "llm_unavailable"})

        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        try:
            data = json.loads(raw_body)
        except ValueError:
            record["reason"] = "malformed_json"
            llm_diag.emit_event(record, raw_body=raw_body)
            raise HTTPException(503, detail={"code": "llm_unavailable"})

        meta = llm_diag.extract_response_metadata(data)
        _apply_meta(record, meta)

        try:
            result = data["choices"][0]["message"]["content"]
        except (KeyError, TypeError, IndexError):
            record["reason"] = "missing_field"
            llm_diag.emit_event(record, raw_body=raw_body)
            raise HTTPException(503, detail={"code": "llm_unavailable"})

        if not isinstance(result, str) or not result.strip():
            finish_reason = record["finish_reason"]
            if finish_reason == "length":
                record["reason"] = "blank_content_length"
            elif finish_reason == "stop":
                record["reason"] = "blank_content_stop"
            else:
                record["reason"] = "blank_content"
            record["answer_empty"] = True
            llm_diag.emit_event(record, raw_body=raw_body)
            raise HTTPException(503, detail={"code": "llm_unavailable"})

        if len(result) > 64000 or len(result.encode("utf-8")) > 200 * 1024:
            record["reason"] = "answer_too_large"
            llm_diag.emit_event(record, raw_body=raw_body)
            raise HTTPException(503, detail={"code": "llm_unavailable"})

        stripped = result.strip()
        record["lengths_chars"]["answer"] = len(stripped)
        record["answer_empty"] = False
        finish_reason = record["finish_reason"]
        if (finish_reason is not None and finish_reason != "stop") or len(stripped) < 2:
            record["outcome"] = "anomaly"
            record["reason"] = "ok_anomaly"
            llm_diag.emit_event(record, raw_body=raw_body)
        else:
            record["outcome"] = "ok"
            record["reason"] = "ok"
            llm_diag.emit_event(record)
        return stripped
    except HTTPException:
        raise
    except asyncio.CancelledError:
        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        record["reason"] = "cancelled"
        llm_diag.emit_event(record, raw_body=raw_body)
        raise
    except httpx.ConnectError:
        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        record["reason"] = "connect_error"
        llm_diag.emit_event(record, raw_body=raw_body)
        raise HTTPException(503, detail={"code": "llm_unavailable"})
    except httpx.ReadTimeout:
        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        record["reason"] = "read_timeout"
        llm_diag.emit_event(record, raw_body=raw_body)
        raise HTTPException(503, detail={"code": "llm_unavailable"})
    except httpx.TimeoutException:
        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        record["reason"] = "timeout_other"
        llm_diag.emit_event(record, raw_body=raw_body)
        raise HTTPException(503, detail={"code": "llm_unavailable"})
    except httpx.HTTPError:
        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        record["reason"] = "http_error"
        llm_diag.emit_event(record, raw_body=raw_body)
        raise HTTPException(503, detail={"code": "llm_unavailable"})
    except (ValueError, KeyError, TypeError, IndexError):
        record["stage_elapsed_ms"]["llm_total_ms"] = round((time.monotonic() - started) * 1000, 2)
        record["reason"] = "unexpected_error"
        llm_diag.emit_event(record, raw_body=raw_body)
        raise HTTPException(503, detail={"code": "llm_unavailable"})
