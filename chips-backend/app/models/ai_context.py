from sqlalchemy import BigInteger, Boolean, Column, Float, Integer, String, Text
from app.database import Base


class AiOwnerSettings(Base):
    """Per-owner AI context settings + cloud-visibility policy (Brief 3)."""
    __tablename__ = "ai_owner_settings"
    owner_id = Column(String(36), primary_key=True)
    timezone = Column(String(128), nullable=False, default="Asia/Jerusalem")
    # 0=Sunday .. 6=Saturday
    week_start = Column(Integer, nullable=False, default=0)
    targets = Column(Text, nullable=False, default="{}")   # JSON
    policy = Column(Text, nullable=False, default="{}")    # JSON
    policy_version = Column(Integer, nullable=False, default=1)
    updated_at = Column(BigInteger, nullable=False, default=0)


class BeatSaberScore(Base):
    """Raw BeatLeader score pushed from the phone; stays on this PC."""
    __tablename__ = "beat_saber_scores"
    owner_id = Column(String(36), primary_key=True)
    score_id = Column(String(64), primary_key=True)
    played_at = Column(BigInteger, nullable=False)  # epoch ms
    accuracy = Column(Float, nullable=False)
    pp = Column(Float, nullable=False)
    song_name = Column(String(500), nullable=False)
    difficulty = Column(String(64), nullable=False)
    stars = Column(Float, nullable=False)
    map_hash = Column(String(64), nullable=False)
    deleted = Column(Boolean, nullable=False, default=False)
    synced_at = Column(BigInteger, nullable=False, default=0)


class SleepSession(Base):
    """Raw Health Connect sleep session pushed from the phone; stays on this PC.
    No stages, no HR samples."""
    __tablename__ = "sleep_sessions"
    owner_id = Column(String(36), primary_key=True)
    record_id = Column(String(128), primary_key=True)
    origin = Column(String(200), nullable=False)
    start_at = Column(BigInteger, nullable=False)  # epoch ms
    end_at = Column(BigInteger, nullable=False)    # epoch ms
    deleted = Column(Boolean, nullable=False, default=False)
    synced_at = Column(BigInteger, nullable=False, default=0)
