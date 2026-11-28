-- Timestamps ending in _at are epoch milliseconds, except the two deadlines, which are epoch seconds
-- because they are embedded in signed URLs.
CREATE TABLE jobs (
    id                  TEXT PRIMARY KEY,
    status              TEXT    NOT NULL,
    created_at          INTEGER NOT NULL,
    size                INTEGER NOT NULL,
    sha256              TEXT    NOT NULL,
    container           TEXT    NOT NULL,
    video_codec         TEXT    NOT NULL,
    preset              TEXT,
    crf                 INTEGER,
    audio_codec         TEXT    NOT NULL,
    audio_bitrate_kbps  INTEGER NOT NULL,
    other_streams       TEXT    NOT NULL,
    retention_seconds   INTEGER NOT NULL,
    upload_expires_at   INTEGER NOT NULL,
    received_bytes      INTEGER NOT NULL DEFAULT 0,
    reserved_bytes      INTEGER NOT NULL,
    upload_completed_at INTEGER,
    download_expires_at INTEGER,
    error_code          TEXT,
    error_message       TEXT,
    error_log           TEXT,
    estimated_frames    INTEGER,
    estimated_duration  REAL,
    width               INTEGER,
    height              INTEGER,
    progress            REAL,
    plan                TEXT
);

CREATE INDEX jobs_status ON jobs (status, upload_completed_at);

CREATE TABLE segments (
    job_id     TEXT    NOT NULL REFERENCES jobs (id) ON DELETE CASCADE,
    idx        INTEGER NOT NULL,
    status     TEXT    NOT NULL,
    attempt    INTEGER NOT NULL DEFAULT 0,
    src_path   TEXT    NOT NULL,
    out_path   TEXT    NOT NULL,
    start_us   INTEGER NOT NULL,
    duration   REAL    NOT NULL,
    frames     INTEGER NOT NULL,
    skip_head  INTEGER NOT NULL DEFAULT 0,
    skip_tail  INTEGER NOT NULL DEFAULT 0,
    done_frames INTEGER NOT NULL DEFAULT 0,
    encode_fps REAL,
    PRIMARY KEY (job_id, idx)
);

-- Per-segment encoding speed in frames per second, used for ETA estimates.
CREATE TABLE throughput (
    codec      TEXT    NOT NULL,
    preset     TEXT    NOT NULL,
    resolution TEXT    NOT NULL,
    fps        REAL    NOT NULL,
    samples    INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (codec, preset, resolution)
);
