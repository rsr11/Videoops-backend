-- Which part of the frame a job keeps (see videoops_api.video.CropPosition):
-- 0 = left/top, 50 = centre, 100 = right/bottom.
-- Existing jobs, and jobs from clients that do not send a position, use the centre as before.
ALTER TABLE render_jobs
    ADD COLUMN crop_position SMALLINT NOT NULL DEFAULT 50,
    ADD CONSTRAINT render_jobs_crop_position_range CHECK (crop_position BETWEEN 0 AND 100);