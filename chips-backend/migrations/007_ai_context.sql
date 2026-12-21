-- Brief 3: AI context layer. Additive only; run once through the migrate
-- command, never on startup. No existing table or data is changed.
CREATE TABLE IF NOT EXISTS ai_owner_settings (
    owner_id VARCHAR(36) PRIMARY KEY,
    timezone VARCHAR(128) NOT NULL DEFAULT 'Asia/Jerusalem',
    week_start INTEGER NOT NULL DEFAULT 0 CHECK (week_start BETWEEN 0 AND 6),
    targets TEXT NOT NULL DEFAULT '{}',
    policy TEXT NOT NULL DEFAULT '{}',
    policy_version INTEGER NOT NULL DEFAULT 1,
    updated_at BIGINT NOT NULL DEFAULT 0
);
CREATE TABLE IF NOT EXISTS beat_saber_scores (
    owner_id VARCHAR(36) NOT NULL,
    score_id VARCHAR(64) NOT NULL,
    played_at BIGINT NOT NULL,
    accuracy DOUBLE PRECISION NOT NULL,
    pp DOUBLE PRECISION NOT NULL,
    song_name VARCHAR(500) NOT NULL,
    difficulty VARCHAR(64) NOT NULL,
    stars DOUBLE PRECISION NOT NULL,
    map_hash VARCHAR(64) NOT NULL,
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    synced_at BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_id, score_id)
);
CREATE TABLE IF NOT EXISTS sleep_sessions (
    owner_id VARCHAR(36) NOT NULL,
    record_id VARCHAR(128) NOT NULL,
    origin VARCHAR(200) NOT NULL,
    start_at BIGINT NOT NULL,
    end_at BIGINT NOT NULL CHECK (end_at > start_at),
    deleted BOOLEAN NOT NULL DEFAULT FALSE,
    synced_at BIGINT NOT NULL DEFAULT 0,
    PRIMARY KEY (owner_id, record_id)
);
INSERT INTO schema_migrations(version) VALUES (7) ON CONFLICT DO NOTHING;
