-- User-facing failure code for cloud jobs (see videoops_api.job.FailureCode).
-- render_jobs.error stays internal and is never returned by the workspace API.
-- NULL for jobs that have not failed and for jobs that failed before V17
-- (the API reports those as UNKNOWN).
ALTER TABLE render_jobs
    ADD COLUMN failure_code VARCHAR(32),
    ADD CONSTRAINT render_jobs_failure_code_known CHECK (
        failure_code IS NULL OR failure_code IN (
            'VIDEO_TOO_LONG', 'UNREADABLE_VIDEO', 'TIMED_OUT', 'PROCESSING_ERROR', 'UNKNOWN'
        )
    );