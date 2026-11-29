-- The seeded speeds were measured on a development machine. Each server now measures its own at startup.
DELETE FROM throughput WHERE samples = 0;

-- Identifies the machine and ffmpeg that the throughput table was measured on.
CREATE TABLE benchmark (
    id          INTEGER PRIMARY KEY CHECK (id = 1),
    fingerprint TEXT NOT NULL
);
