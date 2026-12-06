-- Workers may wait before retrying a transient processing failure.
ALTER TABLE render_jobs
    ADD COLUMN worker_next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE INDEX idx_render_jobs_worker_lease_recovery
    ON render_jobs(worker_lease_until)
    WHERE status = 'PROCESSING' AND source_s3_key IS NOT NULL;
