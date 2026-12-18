
-- V3: Add S3 source metadata to render jobs

ALTER TABLE render_jobs
    ADD COLUMN source_bucket VARCHAR(255),
    ADD COLUMN source_s3_key VARCHAR(512),
    ADD COLUMN source_size_bytes BIGINT,
    ADD COLUMN source_content_type VARCHAR(128),
    ADD COLUMN source_etag VARCHAR(255),
    ADD COLUMN source_verified_at TIMESTAMPTZ;

-- Uploaded videos must have a positive size
ALTER TABLE render_jobs
    ADD CONSTRAINT chk_source_size_positive
    CHECK (
        source_size_bytes IS NULL
        OR source_size_bytes > 0
    );

-- Either all S3 source fields exist or none exist
ALTER TABLE render_jobs
    ADD CONSTRAINT chk_source_metadata_complete
    CHECK (
        (
            source_bucket IS NULL
            AND source_s3_key IS NULL
            AND source_size_bytes IS NULL
            AND source_content_type IS NULL
            AND source_etag IS NULL
            AND source_verified_at IS NULL
        )
        OR
        (
            source_bucket IS NOT NULL
            AND source_s3_key IS NOT NULL
            AND source_size_bytes IS NOT NULL
            AND source_content_type IS NOT NULL
            AND source_etag IS NOT NULL
            AND source_verified_at IS NOT NULL
        )
    );
