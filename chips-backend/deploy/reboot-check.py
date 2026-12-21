#!/usr/bin/env python3
"""Read-only before/after check for the Chips PC reboot test (Brief 5A).

Run it once before rebooting and once after, and compare/paste both outputs:

    python3 reboot-check.py

It works from anywhere: the backend directory is taken from --backend, else
inferred from this file's location (deploy/ inside chips-backend/), else
~/Documents/ChatGPT/Chips/chips-backend.

Strictly read-only: it never starts, stops, restarts or enables anything,
never writes config, and prints no secrets (no .env contents, tokens or
connection strings). Database row counts go through the same route as
deploy/backup-pc.py -- `podman exec chips-db psql` inside the container --
inside a READ ONLY transaction, so no credential is read or printed.

Standard library only (Bazzite/Fedora Atomic: nothing to layer or install).
Always exits 0; failures print as FAILED lines, never as stack traces.
"""
import argparse
import getpass
import json
import os
import re
import socket
import subprocess
import sys
import urllib.request
from datetime import datetime, timezone
from pathlib import Path

UNITS = ["chips-db.service", "ollama.service", "chips-api.service",
         "chips-backup.timer"]
JOURNAL_UNITS = ["chips-api.service", "chips-db.service", "ollama.service"]
LOCAL_HEALTH = "http://127.0.0.1:8000/health"
OLLAMA_PS = "http://127.0.0.1:11434/api/ps"
DEFAULT_TAILNET_HOST = "bazzite.tail830ec2.ts.net"
CHIPS_HTTPS_PORT = 8443
COMFYUI_HTTPS_PORT = 443

_SECRET_RE = re.compile(
    r"(?i)\b(password|passwd|token|secret|authorization|api[_-]?key)\b"
    r"(\s*[:=]\s*|\s+)\S+")


def redact(text):
    return _SECRET_RE.sub(r"\1\2<redacted>", text)


def run_cmd(argv, timeout=15):
    """Run a read-only command. Returns (ok, stdout, error_line)."""
    try:
        proc = subprocess.run(argv, capture_output=True, text=True,
                              timeout=timeout)
    except FileNotFoundError:
        return False, "", f"FAILED: {argv[0]} not found"
    except subprocess.TimeoutExpired:
        return False, "", f"FAILED: {' '.join(argv)} timed out after {timeout}s"
    except OSError as exc:
        return False, "", f"FAILED: {' '.join(argv)}: {exc.strerror or exc}"
    out = proc.stdout.strip()
    if proc.returncode != 0:
        detail = redact((proc.stderr or out).strip().splitlines()[0]
                        if (proc.stderr or out).strip() else "")
        return False, out, (f"FAILED: {' '.join(argv)} exited "
                            f"{proc.returncode}" + (f": {detail}" if detail else ""))
    return True, out, ""


def http_get(url, timeout=5):
    """GET a URL. Returns (ok, status, body_text, error_line)."""
    try:
        with urllib.request.urlopen(url, timeout=timeout) as resp:
            body = resp.read(4096).decode("utf-8", "replace").strip()
            return True, resp.status, body, ""
    except Exception as exc:  # HTTPError, URLError, timeout, TLS, ...
        status = getattr(exc, "code", None)
        reason = getattr(exc, "reason", None) or exc
        return False, status, "", f"FAILED: GET {url}: {reason}"


def boot_time():
    try:
        for line in Path("/proc/stat").read_text().splitlines():
            if line.startswith("btime "):
                ts = int(line.split()[1])
                return datetime.fromtimestamp(ts, timezone.utc).isoformat()
    except (OSError, ValueError, IndexError):
        pass
    return "unknown"


def find_backend(explicit=None):
    candidates = []
    if explicit:
        candidates.append(Path(explicit).expanduser())
    candidates.append(Path(__file__).resolve().parents[1])
    candidates.append(Path.home() / "Documents/ChatGPT/Chips/chips-backend")
    candidates.append(Path.cwd())
    for cand in candidates:
        if (cand / ".runtime").is_dir() or (cand / "deploy").is_dir():
            return cand
    return candidates[0]


def section(lines, number, title):
    lines.append("")
    lines.append(f"== {number}. {title} ==")


def check_units(run, lines):
    section(lines, 1, "User units (is-active / is-enabled)")
    for unit in UNITS:
        parts = []
        for verb in ("is-active", "is-enabled"):
            ok, out, err = run(["systemctl", "--user", verb, unit])
            # is-active/is-enabled exit non-zero for inactive/disabled but
            # still print the state word; that word is the answer.
            state = out.splitlines()[0] if out else ""
            parts.append(f"{verb}={state}" if state else err)
        lines.append(f"{unit}: " + "  ".join(parts))


def check_linger(run, lines):
    section(lines, 2, "Linger")
    user = getpass.getuser()
    ok, out, err = run(["loginctl", "show-user", user, "-p", "Linger"])
    lines.append(f"{user}: {out}" if ok and out else
                 err or f"FAILED: no Linger value for {user}")


def show_props(run, unit, props):
    ok, out, err = run(["systemctl", "--user", "show", unit] +
                       [f"-p{p}" for p in props])
    values = {}
    for line in out.splitlines():
        if "=" in line:
            key, _, value = line.partition("=")
            values[key] = value
    return ok, values, err


def check_timer(run, lines):
    section(lines, 3, "chips-backup.timer")
    ok, values, err = show_props(
        run, "chips-backup.timer",
        ["NextElapseUSecRealtime", "LastTriggerUSec", "Persistent"])
    if not values:
        lines.append(err or "FAILED: no timer properties returned")
        return
    lines.append(f"next elapse: {values.get('NextElapseUSecRealtime') or '(none)'}")
    lines.append(f"last trigger: {values.get('LastTriggerUSec') or '(never)'}")
    lines.append(f"Persistent: {values.get('Persistent') or '(unknown)'}")


def check_api(run, lines):
    section(lines, 4, "chips-api.service")
    ok, values, err = show_props(
        run, "chips-api.service", ["ActiveEnterTimestamp", "NRestarts"])
    if not values:
        lines.append(err or "FAILED: no chips-api properties returned")
        return
    lines.append("ActiveEnterTimestamp: "
                 f"{values.get('ActiveEnterTimestamp') or '(not active)'}")
    lines.append(f"NRestarts: {values.get('NRestarts') or '(unknown)'}")


def check_tailscale(run, lines):
    """Returns the tailnet DNS name (no trailing dot) or None."""
    section(lines, 5, "Tailscale")
    dns_name = None
    ok, out, err = run(["tailscale", "status", "--json"])
    if ok:
        try:
            status = json.loads(out)
            dns_name = (status.get("Self", {}).get("DNSName") or "").rstrip(".") or None
            peers = status.get("Peer") or {}
            online = sum(1 for p in peers.values() if p.get("Online"))
            lines.append(f"BackendState: {status.get('BackendState', 'unknown')}")
            lines.append(f"Self: {dns_name or 'unknown'}")
            lines.append(f"peers online: {online}/{len(peers)}")
        except (ValueError, AttributeError):
            lines.append("FAILED: could not parse tailscale status --json")
    else:
        lines.append(err)
    ok, out, err = run(["tailscale", "serve", "status", "--json"])
    if ok:
        for label, port in (("Chips", CHIPS_HTTPS_PORT),
                            ("ComfyUI", COMFYUI_HTTPS_PORT)):
            present = re.search(rf'[:"]{port}\b', out) is not None
            lines.append(f"serve route {label} :{port}: "
                         f"{'present' if present else 'MISSING'}")
    else:
        lines.append(err)
    return dns_name


def check_health(http, lines, dns_name):
    section(lines, 6, "Health")
    ok, status, body, err = http(LOCAL_HEALTH)
    lines.append(f"local {LOCAL_HEALTH}: HTTP {status} {body[:200]}"
                 if ok else err)
    host = dns_name or DEFAULT_TAILNET_HOST
    url = f"https://{host}:{CHIPS_HTTPS_PORT}/health"
    ok, status, body, err = http(url)
    lines.append(f"tailnet {url}: HTTP {status} {body[:200]}" if ok else err)


def check_gpu(run, http, lines):
    section(lines, 7, "GPU and Ollama models")
    ok, out, err = run(["nvidia-smi",
                        "--query-gpu=name,driver_version,memory.used,"
                        "memory.total,utilization.gpu,temperature.gpu",
                        "--format=csv,noheader"])
    if ok and out:
        for line in out.splitlines():
            lines.append(f"nvidia-smi: {line.strip()}")
    else:
        lines.append(err or "FAILED: nvidia-smi returned nothing")
    ok, status, body, err = http(OLLAMA_PS)
    if ok:
        try:
            models = json.loads(body).get("models") or []
            if models:
                for model in models:
                    vram = model.get("size_vram") or 0
                    lines.append(f"ollama loaded: {model.get('name', '?')} "
                                 f"(VRAM {vram / 1e9:.1f} GB, expires "
                                 f"{model.get('expires_at', '?')})")
            else:
                lines.append("ollama loaded: (no models loaded)")
        except ValueError:
            lines.append("FAILED: could not parse Ollama /api/ps response")
    else:
        lines.append(err)


# Exact table names from app/models/*.py and migrations/*.sql on master.
COUNT_SQL = (
    "BEGIN TRANSACTION READ ONLY; "
    "SELECT 'activities', count(*) FROM activities "
    "UNION ALL SELECT 'activities_tombstones', count(*) FROM activities "
    "WHERE deleted "
    "UNION ALL SELECT 'drawings', count(*) FROM drawings "
    "UNION ALL SELECT 'voice_requests', count(*) FROM voice_requests "
    "UNION ALL SELECT 'pantry_transactions', count(*) FROM pantry_transactions "
    "UNION ALL SELECT 'heart_rate_archives', count(*) FROM heart_rate_archives "
    "UNION ALL SELECT 'schema_migrations_max', "
    "coalesce(max(version), 0) FROM schema_migrations; "
    "ROLLBACK;"
)


def check_db(run, lines):
    section(lines, 8, "Database row counts (read-only)")
    ok, out, err = run(["podman", "exec", "chips-db", "psql", "-U", "chips",
                        "-d", "chips", "-At", "-F", "|",
                        "-v", "ON_ERROR_STOP=1", "-c", COUNT_SQL],
                       timeout=30)
    if not ok:
        lines.append(err)
        return
    seen = False
    for line in out.splitlines():
        if "|" in line:
            name, _, count = line.partition("|")
            lines.append(f"{name.strip()}: {count.strip()}")
            seen = True
    if not seen:
        lines.append("FAILED: database query returned no counts")


def check_backup(lines, backend):
    section(lines, 9, "Newest backup")
    backups = backend / ".runtime" / "backups"
    try:
        dumps = [p for p in backups.glob("*.dump") if p.is_file()]
    except OSError as exc:
        lines.append(f"FAILED: cannot list {backups}: {exc.strerror or exc}")
        return
    if not dumps:
        lines.append(f"FAILED: no .dump files in {backups}")
        return
    newest = max(dumps, key=lambda p: p.stat().st_mtime)
    stat = newest.stat()
    modified = datetime.fromtimestamp(stat.st_mtime, timezone.utc).isoformat()
    lines.append(f"{newest.name}: {stat.st_size} bytes, modified {modified}")


def check_journal(run, lines):
    section(lines, 10, "Journal warnings/errors this boot")
    for unit in JOURNAL_UNITS:
        ok, out, err = run(["journalctl", "--user", "-b", "-u", unit,
                            "-p", "warning", "--no-pager",
                            "-o", "short-iso"], timeout=30)
        entries = [ln for ln in out.splitlines()
                   if ln.strip() and not ln.startswith("-- ")]
        if not ok and not entries:
            lines.append(f"{unit}: {err}")
            continue
        lines.append(f"{unit}: {len(entries)} warning/error lines")
        for entry in entries[-10:]:
            lines.append(f"  {redact(entry)[:300]}")


def collect(backend, run=run_cmd, http=http_get):
    lines = [
        "Chips reboot check (read-only)",
        f"time (UTC): {datetime.now(timezone.utc).isoformat()}",
        f"hostname: {socket.gethostname()}",
        f"boot time (UTC): {boot_time()}",
        f"backend dir: {backend}",
    ]
    checks = [
        lambda: check_units(run, lines),
        lambda: check_linger(run, lines),
        lambda: check_timer(run, lines),
        lambda: check_api(run, lines),
    ]
    for check in checks:
        try:
            check()
        except Exception as exc:  # never a stack trace
            lines.append(f"FAILED: {type(exc).__name__}: {exc}")
    dns_name = None
    try:
        dns_name = check_tailscale(run, lines)
    except Exception as exc:
        lines.append(f"FAILED: {type(exc).__name__}: {exc}")
    for check in (lambda: check_health(http, lines, dns_name),
                  lambda: check_gpu(run, http, lines),
                  lambda: check_db(run, lines),
                  lambda: check_backup(lines, backend),
                  lambda: check_journal(run, lines)):
        try:
            check()
        except Exception as exc:
            lines.append(f"FAILED: {type(exc).__name__}: {exc}")
    return lines


def main(argv=None):
    parser = argparse.ArgumentParser(
        description="Read-only Chips before/after reboot check.")
    parser.add_argument("--backend", default=None,
                        help="path to chips-backend (default: inferred)")
    args = parser.parse_args(argv)
    backend = find_backend(args.backend)
    print("\n".join(collect(backend)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
