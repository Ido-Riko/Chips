"""Brief 5A: reboot-check.py is read-only, always exits 0, prints FAILED
lines instead of tracebacks, keeps a fixed section order, and never prints
secret-looking values. All commands/HTTP are mocked; nothing touches the
live PC, services or database."""
import importlib.util
from pathlib import Path

SCRIPT = Path(__file__).resolve().parents[1] / "deploy" / "reboot-check.py"
_spec = importlib.util.spec_from_file_location("reboot_check", SCRIPT)
reboot_check = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(reboot_check)


def failing_run(argv, timeout=15):
    return False, "", f"FAILED: {argv[0]} not found"


def failing_http(url, timeout=5):
    return False, None, "", f"FAILED: GET {url}: refused"


def test_collect_survives_everything_failing(tmp_path):
    lines = reboot_check.collect(tmp_path, run=failing_run, http=failing_http)
    text = "\n".join(lines)
    assert "Traceback" not in text
    assert text.count("FAILED") >= 10


def test_main_always_exits_zero(tmp_path, monkeypatch, capsys):
    monkeypatch.setattr(reboot_check, "run_cmd", failing_run)
    monkeypatch.setattr(reboot_check, "http_get", failing_http)
    assert reboot_check.main(["--backend", str(tmp_path)]) == 0
    assert "Chips reboot check" in capsys.readouterr().out


def test_section_order_and_labels(tmp_path):
    text = "\n".join(
        reboot_check.collect(tmp_path, run=failing_run, http=failing_http))
    positions = [text.index(f"== {n}.") for n in range(1, 11)]
    assert positions == sorted(positions)


def test_no_secret_looking_values(tmp_path):
    def leaky_run(argv, timeout=15):
        if argv[0] == "journalctl":
            return True, ("2026-12-21T00:00:00 host chips-api[1]: "
                          "password=hunter2 token: abc123"), ""
        return failing_run(argv, timeout)

    text = "\n".join(
        reboot_check.collect(tmp_path, run=leaky_run, http=failing_http))
    assert "hunter2" not in text
    assert "abc123" not in text
    assert "<redacted>" in text


def test_unit_states_printed_even_when_inactive(tmp_path):
    def run(argv, timeout=15):
        if argv[:3] == ["systemctl", "--user", "is-active"]:
            return False, "inactive", "FAILED: exited 3"
        if argv[:3] == ["systemctl", "--user", "is-enabled"]:
            return True, "enabled", ""
        return failing_run(argv, timeout)

    text = "\n".join(reboot_check.collect(tmp_path, run=run, http=failing_http))
    assert "chips-api.service: is-active=inactive  is-enabled=enabled" in text


def test_db_counts_and_read_only_sql(tmp_path):
    seen = {}

    def run(argv, timeout=15):
        if argv[0] == "podman":
            seen["argv"] = argv
            return True, ("BEGIN\nactivities|12\nactivities_tombstones|2\n"
                          "drawings|3\nvoice_requests|4\n"
                          "pantry_transactions|5\nheart_rate_archives|6\n"
                          "schema_migrations_max|6\nROLLBACK"), ""
        return failing_run(argv, timeout)

    text = "\n".join(reboot_check.collect(tmp_path, run=run, http=failing_http))
    assert "activities: 12" in text
    assert "schema_migrations_max: 6" in text
    sql = seen["argv"][-1]
    assert "READ ONLY" in sql
    for verb in ("INSERT", "UPDATE", "DELETE", "DROP", "ALTER"):
        assert f" {verb} " not in f" {sql.upper()} "


def test_newest_backup_reported(tmp_path):
    backups = tmp_path / ".runtime" / "backups"
    backups.mkdir(parents=True)
    (backups / "chips-20261220T000000Z.dump").write_bytes(b"x" * 10)
    newest = backups / "chips-20261221T000000Z.dump"
    newest.write_bytes(b"y" * 42)
    text = "\n".join(
        reboot_check.collect(tmp_path, run=failing_run, http=failing_http))
    assert "chips-20261221T000000Z.dump: 42 bytes" in text
