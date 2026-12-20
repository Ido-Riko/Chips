"""Read-only CLI for inspecting structured LLM voice/text-chat diagnostics."""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

DEFAULT_DIAG_DIR = Path(__file__).resolve().parents[1] / ".runtime" / "voice-diag"


def load_events(diag_dir: Path) -> list[dict]:
    events_path = diag_dir / "events.jsonl"
    if not events_path.is_file():
        return []
    events: list[dict] = []
    with events_path.open("r", encoding="utf-8") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            try:
                events.append(json.loads(line))
            except ValueError:
                continue
    return events


def find_event(events: list[dict], target_id: str) -> dict | None:
    exact = [e for e in events if e.get("request_id") == target_id]
    if exact:
        return exact[-1]
    prefix = [e for e in events if isinstance(e.get("request_id"), str) and e["request_id"].startswith(target_id)]
    if len(prefix) == 1:
        return prefix[0]
    return None


def cmd_recent(diag_dir: Path, limit: int) -> int:
    events = load_events(diag_dir)
    if not events:
        print("No diagnostic events found.")
        return 0
    for ev in events[-max(1, limit):]:
        timings = ev.get("stage_elapsed_ms") or {}
        tokens = ev.get("tokens") or {}
        lengths = ev.get("lengths_chars") or {}
        rid = ev.get("request_id") or "-"
        print(
            f"{ev.get('utc_time', '-')} "
            f"id={rid} "
            f"route={ev.get('route', '-')} "
            f"outcome={ev.get('outcome', '-')} "
            f"reason={ev.get('reason', '-')} "
            f"status={ev.get('upstream_status')} "
            f"finish={ev.get('finish_reason')} "
            f"llm_ms={timings.get('llm_total_ms')} "
            f"stt_ms={timings.get('stt_ms')} "
            f"tok={tokens.get('prompt')}/{tokens.get('completion')}(r={tokens.get('reasoning')}) "
            f"len_a={lengths.get('answer')} len_r={lengths.get('reasoning')} "
            f"res={ev.get('model_resident_at_start')} "
            f"raw={'yes' if ev.get('raw_saved') else 'no'}"
        )
    return 0


def cmd_show(diag_dir: Path, target_id: str) -> int:
    ev = find_event(load_events(diag_dir), target_id)
    if ev is None:
        print(f"No event found for id: {target_id}", file=sys.stderr)
        return 1
    print(json.dumps(ev, indent=2, ensure_ascii=True))
    return 0


def cmd_raw(diag_dir: Path, target_id: str) -> int:
    ev = find_event(load_events(diag_dir), target_id)
    if ev is None:
        print(f"No event found for id: {target_id}", file=sys.stderr)
        return 1
    raw_name = ev.get("raw_file")
    if not raw_name:
        print(f"No raw body retained for id: {target_id}", file=sys.stderr)
        return 1
    raw_dir = (diag_dir / "raw").resolve()
    raw_path = (raw_dir / raw_name).resolve()
    if raw_path.parent != raw_dir or not raw_path.is_file():
        print(f"Raw file missing for id: {target_id}", file=sys.stderr)
        return 1
    print("=== CONTAINS PRIVATE CONTENT ===")
    sys.stdout.buffer.write(raw_path.read_bytes())
    sys.stdout.buffer.write(b"\n")
    sys.stdout.buffer.flush()
    print("=== END PRIVATE CONTENT ===")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Read-only voice/text-chat LLM diagnostics viewer")
    parser.add_argument("--dir", type=Path, default=DEFAULT_DIAG_DIR, help="Diagnostic directory path")
    sub = parser.add_subparsers(dest="command", required=True)

    p_recent = sub.add_parser("recent", help="Show recent LLM request metadata lines")
    p_recent.add_argument("n", nargs="?", type=int, default=20, help="Number of recent events")

    p_show = sub.add_parser("show", help="Show full structured JSON record for a request id")
    p_show.add_argument("id", help="Request ID (or unique prefix)")

    p_raw = sub.add_parser("raw", help="Show retained raw upstream response body")
    p_raw.add_argument("id", help="Request ID (or unique prefix)")

    args = parser.parse_args(argv)
    if args.command == "recent":
        return cmd_recent(args.dir, args.n)
    if args.command == "show":
        return cmd_show(args.dir, args.id)
    if args.command == "raw":
        return cmd_raw(args.dir, args.id)
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
