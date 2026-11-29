-- Streams that are already in the requested codec are copied, unless the client forces an encode.
ALTER TABLE jobs ADD COLUMN force_encode INTEGER NOT NULL DEFAULT 0;
ALTER TABLE jobs ADD COLUMN video_matches INTEGER NOT NULL DEFAULT 0;
-- Jobs reserved before this keep what they asked for: everything encoded as requested.
UPDATE jobs SET force_encode = 1;
