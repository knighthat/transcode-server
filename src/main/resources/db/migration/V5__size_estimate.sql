-- Sizes for estimating the output while a job is transcoding: the size of each encoded segment, and of what
-- the split stage prepared to go into the output beside the video.
ALTER TABLE segments ADD COLUMN output_bytes INTEGER;
ALTER TABLE jobs ADD COLUMN side_bytes INTEGER;
