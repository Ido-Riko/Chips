import os
import pytest

os.environ.setdefault("DATABASE_URL", "sqlite+aiosqlite://")
os.environ.setdefault("REDIS_URL", "redis://localhost:6379/0")


@pytest.fixture(autouse=True)
def isolate_llm_diag_dir(tmp_path, monkeypatch):
    from app.services import llm_diag
    monkeypatch.setattr(llm_diag, "DIAG_DIR", tmp_path / "voice-diag")
