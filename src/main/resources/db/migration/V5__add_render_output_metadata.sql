
ALTER TABLE render_jobs
ADD COLUMN output_bucket VARCHAR(255),
ADD COLUMN output_s3_key TEXT,
ADD COLUMN output_size_bytes BIGINT,
ADD COLUMN output_etag TEXT,
ADD COLUMN output_uploaded_at TIMESTAMPTZ;

ALTER TABLE render_jobs
ADD CONSTRAINT chk_render_output_metadata
CHECK (
    (
        output_bucket IS NULL
        AND output_s3_key IS NULL
        AND output_size_bytes IS NULL
        AND output_etag IS NULL
        AND output_uploaded_at IS NULL
    )
    OR
    (
        status = 'COMPLETED'
        AND output_bucket IS NOT NULL
        AND output_s3_key IS NOT NULL
        AND output_size_bytes > 0
        AND output_etag IS NOT NULL
        AND output_uploaded_at IS NOT NULL
    )
);
