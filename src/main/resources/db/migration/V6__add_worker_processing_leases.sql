
ALTER TABLE render_jobs
ADD COLUMN worker_claim_token UUID,
ADD COLUMN worker_lease_until TIMESTAMPTZ,
ADD COLUMN worker_attempt_count INTEGER
    NOT NULL DEFAULT 0;

ALTER TABLE render_jobs
ADD CONSTRAINT chk_worker_attempt_count
CHECK (worker_attempt_count >= 0);

ALTER TABLE render_jobs
ADD CONSTRAINT chk_worker_lease_pair
CHECK (
    (
        worker_claim_token IS NULL
        AND worker_lease_until IS NULL
    )
    OR
    (
        worker_claim_token IS NOT NULL
        AND worker_lease_until IS NOT NULL
    )
);
