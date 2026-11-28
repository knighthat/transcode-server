-- Per-segment frames per second measured in the M0 benchmark (4 segments x 4 threads, CRF 23); see docs/spikes.md.
-- 1440p was not measured and therefore has no row.
INSERT INTO throughput (codec, preset, resolution, fps) VALUES
    ('libx265', 'fast',     '720p',  29.85),
    ('libx265', 'medium',   '720p',  28.02),
    ('libx265', 'slow',     '720p',  12.17),
    ('libx265', 'slower',   '720p',   2.90),
    ('libx265', 'veryslow', '720p',   1.76),
    ('libx265', 'fast',     '1080p', 15.68),
    ('libx265', 'medium',   '1080p', 12.83),
    ('libx265', 'slow',     '1080p',  6.08),
    ('libx265', 'slower',   '1080p',  1.37),
    ('libx265', 'veryslow', '1080p',  0.93),
    ('libx265', 'fast',     '2160p',  4.52),
    ('libx265', 'medium',   '2160p',  3.46),
    ('libx265', 'slow',     '2160p',  1.64),
    ('libx265', 'slower',   '2160p',  0.39),
    ('libx265', 'veryslow', '2160p',  0.27);
