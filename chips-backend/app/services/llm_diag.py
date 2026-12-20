"""Private structured diagnostics for LLM calls (no text/secrets in logs or journal)."""
from __future__ import annotations

import json
import logging
import os
import re
import stat
import subprocess
from contextvars import ContextVar, Token
from datetime import datetime, timezone
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import httpx

logger = logging.getLogger("chips.llm_diag")

_CURRENT_CONTEXT: ContextVar[dict[str, Any] | None] = ContextVar("llm_diag_context", default=None)


def set_context(ctx: dict[str, Any] | None) -> Token:
    return _CURRENT_CONTEXT.set(ctx)


def reset_context(token: Token) -> None:
    _CURRENT_CONTEXT.reset(token)


def get_context() -> dict[str, Any] | None:
    return _CURRENT_CONTEXT.get()

DIAG_DIR = Path(__file__).resolve().parents[2] / ".runtime" / "voice-diag"
EVENTS_FILE_NAME = "events.jsonl"
RAW_DIR_NAME = "raw"
MAX_RAW_BYTES = 256 * 1024
MAX_RAW_FILES = 50
TRUNCATION_MARKER = b"\n...[TRUNCATED]\n"

_SAFE_ID_RE = re.compile(r"[^A-Za-z0-9_.-]+")


def classify_endpoint_style(url: str | None) -> str:
    if not url:
        return "none"
    path = urlparse(url).path.rstrip("/")
    if path.endswith("/chat/completions") or path.endswith("/completions"):
        return "openai_compatible"
    if path.endswith("/api/chat") or path.endswith("/api/generate"):
        return "native_ollama"
    return "other"


def _ollama_ps_url(llm_url: str | None) -> str | None:
    if not llm_url:
        return None
    parsed = urlparse(llm_url)
    host = (parsed.hostname or "").lower()
    if host not in {"127.0.0.1", "localhost", "::1"}:
        return None
    if parsed.scheme not in {"http", "https"}:
        return None
    return f"{parsed.scheme}://{parsed.netloc}/api/ps"


async def probe_ollama_residency(llm_url: str | None, model: str | None) -> tuple[bool | None, int | None]:
    """Return (is_model_resident, reported_context_length) from loopback Ollama /api/ps."""
    ps_url = _ollama_ps_url(llm_url)
    if not ps_url or not model:
        return None, None
    try:
        async with httpx.AsyncClient(timeout=1.5, follow_redirects=False) as client:
            resp = await client.get(ps_url)
            if resp.status_code != 200:
                return None, None
            data = resp.json()
        models = data.get("models")
        if not isinstance(models, list):
            return None, None
        for entry in models:
            if not isinstance(entry, dict):
                continue
            name = entry.get("name") or entry.get("model")
            if name == model:
                ctx = entry.get("context_length")
                return True, int(ctx) if isinstance(ctx, (int, float)) else None
        return False, None
    except Exception:
        return None, None


def probe_gpu() -> dict[str, Any] | None:
    """Query GPU memory and sanitized process basenames via nvidia-smi without privileges."""
    try:
        mem_proc = subprocess.run(
            ["nvidia-smi", "--query-gpu=memory.used,memory.total", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=2.0, check=False,
        )
        if mem_proc.returncode != 0:
            return None
        first_line = mem_proc.stdout.strip().splitlines()
        used_mb: int | None = None
        total_mb: int | None = None
        if first_line:
            parts = [p.strip() for p in first_line[0].split(",")]
            if len(parts) >= 2:
                used_mb = int(parts[0]) if parts[0].isdigit() else None
                total_mb = int(parts[1]) if parts[1].isdigit() else None

        apps_proc = subprocess.run(
            ["nvidia-smi", "--query-compute-apps=pid,process_name,used_memory", "--format=csv,noheader,nounits"],
            capture_output=True, text=True, timeout=2.0, check=False,
        )
        processes: list[dict[str, Any]] = []
        if apps_proc.returncode == 0:
            for line in apps_proc.stdout.strip().splitlines():
                parts = [p.strip() for p in line.split(",")]
                if len(parts) < 3:
                    continue
                raw_name = parts[1]
                # Keep executable basename only; never record full command-line flags.
                exe_token = raw_name.split()[0] if raw_name.split() else raw_name
                exe_name = Path(exe_token).name
                mem_val = int(parts[2]) if parts[2].isdigit() else None
                processes.append({"name": exe_name, "used_mb": mem_val})
        return {"memory_used_mb": used_mb, "memory_total_mb": total_mb, "processes": processes}
    except Exception:
        return None


def _ensure_private_dir(path: Path) -> None:
    path.mkdir(parents=True, exist_ok=True, mode=0o700)
    try:
        os.chmod(path, 0o700)
    except OSError:
        pass
    info = path.lstat()
    if not stat.S_ISDIR(info.st_mode):
        raise RuntimeError(f"Diagnostic path is not a directory: {path}")


def _write_private_file(path: Path, data: bytes) -> None:
    fd = os.open(str(path), os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    try:
        os.fchmod(fd, 0o600)
        os.write(fd, data)
    finally:
        os.close(fd)


def _rotate_raw_dir(raw_dir: Path, keep: int) -> None:
    if keep <= 0:
        return
    files = [p for p in raw_dir.iterdir() if p.is_file()]
    if len(files) <= keep:
        return
    files.sort(key=lambda p: (p.stat().st_mtime_ns, p.name))
    for stale in files[: len(files) - keep]:
        try:
            stale.unlink()
        except OSError:
            pass


def save_raw_body(request_id: str | None, utc_time: str, body: bytes) -> tuple[str | None, bool]:
    """Write capped raw upstream body to private raw/ dir. Returns (filename, truncated)."""
    try:
        _ensure_private_dir(DIAG_DIR)
        raw_dir = DIAG_DIR / RAW_DIR_NAME
        _ensure_private_dir(raw_dir)
        truncated = len(body) > MAX_RAW_BYTES
        payload = body[:MAX_RAW_BYTES] + TRUNCATION_MARKER if truncated else body
        safe_ts = _SAFE_ID_RE.sub("", utc_time.replace(":", "").replace("-", ""))[:20]
        safe_id = _SAFE_ID_RE.sub("_", request_id or "noid")[:64]
        filename = f"{safe_ts}-{safe_id}.raw"
        _write_private_file(raw_dir / filename, payload)
        _rotate_raw_dir(raw_dir, MAX_RAW_FILES)
        return filename, truncated
    except Exception:
        return None, False


def append_event(record: dict[str, Any]) -> None:
    """Append one structured JSONL metadata line to private events.jsonl."""
    try:
        _ensure_private_dir(DIAG_DIR)
        events_path = DIAG_DIR / EVENTS_FILE_NAME
        line = (json.dumps(record, ensure_ascii=True, separators=(",", ":")) + "\n").encode("utf-8")
        fd = os.open(str(events_path), os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
        try:
            os.fchmod(fd, 0o600)
            os.write(fd, line)
        finally:
            os.close(fd)
    except Exception:
        pass


def emit_event(record: dict[str, Any], raw_body: bytes | None = None) -> dict[str, Any]:
    """Persist structured metadata, save raw body on failure/anomaly, and log non-normal events."""
    outcome = record.get("outcome")
    raw_file: str | None = None
    raw_truncated = False
    if outcome in ("failure", "anomaly") and raw_body is not None:
        raw_file, raw_truncated = save_raw_body(record.get("request_id"), record.get("utc_time", ""), raw_body)
    record["raw_saved"] = raw_file is not None
    record["raw_file"] = raw_file
    record["raw_truncated"] = raw_truncated
    append_event(record)
    if outcome in ("failure", "anomaly"):
        logger.warning("llm_diag %s", json.dumps(record, ensure_ascii=True, separators=(",", ":")))
    return record


def extract_response_metadata(data: Any) -> dict[str, Any]:
    """Extract verbatim metadata/timings/lengths (never text) from OpenAI or native Ollama JSON."""
    meta: dict[str, Any] = {
        "finish_reason": None,
        "tokens": {"prompt": None, "completion": None, "total": None, "reasoning": None},
        "timings_ns": {
            "load_duration": None,
            "prompt_eval_duration": None,
            "eval_duration": None,
            "total_duration": None,
        },
        "answer_text": None,
        "reasoning_chars": 0,
        "reasoning_present": False,
        "model_reported": None,
    }
    if not isinstance(data, dict):
        return meta

    if isinstance(data.get("model"), str):
        meta["model_reported"] = data["model"]

    # Native Ollama timings (verbatim, integers/floats if present)
    for key in ("load_duration", "prompt_eval_duration", "eval_duration", "total_duration"):
        val = data.get(key)
        if isinstance(val, (int, float)) and not isinstance(val, bool):
            meta["timings_ns"][key] = val

    # OpenAI-compatible choices[0]
    choices = data.get("choices")
    msg: dict[str, Any] | None = None
    if isinstance(choices, list) and choices and isinstance(choices[0], dict):
        choice0 = choices[0]
        if choice0.get("finish_reason") is not None:
            meta["finish_reason"] = str(choice0["finish_reason"])
        if isinstance(choice0.get("message"), dict):
            msg = choice0["message"]
            content = msg.get("content")
            if isinstance(content, str):
                meta["answer_text"] = content
    else:
        # Native Ollama fallback
        if data.get("done_reason") is not None:
            meta["finish_reason"] = str(data["done_reason"])
        if isinstance(data.get("message"), dict):
            msg = data["message"]
            content = msg.get("content")
            if isinstance(content, str):
                meta["answer_text"] = content
        elif isinstance(data.get("response"), str):
            meta["answer_text"] = data["response"]

    if msg is not None:
        reasoning_val = msg.get("reasoning") or msg.get("reasoning_content") or msg.get("thinking")
        if isinstance(reasoning_val, str) and reasoning_val:
            meta["reasoning_chars"] = len(reasoning_val)
            meta["reasoning_present"] = True

    usage = data.get("usage")
    if isinstance(usage, dict):
        if isinstance(usage.get("prompt_tokens"), int) and not isinstance(usage.get("prompt_tokens"), bool):
            meta["tokens"]["prompt"] = usage["prompt_tokens"]
        if isinstance(usage.get("completion_tokens"), int) and not isinstance(usage.get("completion_tokens"), bool):
            meta["tokens"]["completion"] = usage["completion_tokens"]
        if isinstance(usage.get("total_tokens"), int) and not isinstance(usage.get("total_tokens"), bool):
            meta["tokens"]["total"] = usage["total_tokens"]
        details = usage.get("completion_tokens_details")
        if isinstance(details, dict):
            rt = details.get("reasoning_tokens")
            if isinstance(rt, int) and not isinstance(rt, bool):
                meta["tokens"]["reasoning"] = rt
    else:
        if isinstance(data.get("prompt_eval_count"), int) and not isinstance(data.get("prompt_eval_count"), bool):
            meta["tokens"]["prompt"] = data["prompt_eval_count"]
        if isinstance(data.get("eval_count"), int) and not isinstance(data.get("eval_count"), bool):
            meta["tokens"]["completion"] = data["eval_count"]

    return meta


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()
