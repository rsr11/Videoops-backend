CREATE TABLE videoops_daily_usage (
    owner_id UUID NOT NULL REFERENCES videoops_users(id),
    usage_day DATE NOT NULL,
    jobs BIGINT NOT NULL DEFAULT 0 CHECK (jobs >= 0),
    uploads BIGINT NOT NULL DEFAULT 0 CHECK (uploads >= 0),
    upload_bytes BIGINT NOT NULL DEFAULT 0 CHECK (upload_bytes >= 0),
    PRIMARY KEY (owner_id, usage_day)
);
-- Seed usage from existing owned records; unowned legacy jobs are excluded.
INSERT INTO videoops_daily_usage(owner_id, usage_day, jobs)
SELECT owner_id, (created_at AT TIME ZONE 'UTC')::date, count(*)
FROM render_jobs WHERE owner_id IS NOT NULL GROUP BY 1,2;
INSERT INTO videoops_daily_usage(owner_id, usage_day, uploads, upload_bytes)
SELECT owner_id, (created_at AT TIME ZONE 'UTC')::date, count(*), sum(expected_size_bytes)
FROM videoops_uploads GROUP BY 1,2
ON CONFLICT (owner_id, usage_day) DO UPDATE SET
    uploads=EXCLUDED.uploads, upload_bytes=EXCLUDED.upload_bytes;

CREATE TABLE videoops_rate_windows (
    scope VARCHAR(24) NOT NULL,
    subject VARCHAR(64) NOT NULL,
    window_start BIGINT NOT NULL,
    hits INTEGER NOT NULL CHECK (hits > 0),
    PRIMARY KEY (scope,subject,window_start)
);
CREATE INDEX videoops_rate_windows_expiry_idx ON videoops_rate_windows(window_start);
