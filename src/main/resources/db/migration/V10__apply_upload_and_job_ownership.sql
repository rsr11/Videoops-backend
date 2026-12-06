CREATE TABLE videoops_uploads (
    object_key VARCHAR(512) PRIMARY KEY,
    bucket VARCHAR(255) NOT NULL,
    owner_id UUID NOT NULL REFERENCES videoops_users(id),
    expected_size_bytes BIGINT NOT NULL CHECK (expected_size_bytes BETWEEN 1 AND 104857600),
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
    upload_url_expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT videoops_upload_owner_key UNIQUE (bucket, object_key, owner_id),
    CONSTRAINT videoops_upload_key_format CHECK (object_key ~ '^uploads/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\.mp4$')
);
CREATE INDEX videoops_uploads_owner_idx ON videoops_uploads(owner_id, created_at DESC);

ALTER TABLE render_jobs ADD COLUMN owner_id UUID REFERENCES videoops_users(id);
ALTER TABLE render_jobs ADD CONSTRAINT render_jobs_owned_source_required
    CHECK (owner_id IS NULL OR (source_bucket IS NOT NULL AND source_s3_key IS NOT NULL));
ALTER TABLE render_jobs ADD CONSTRAINT render_jobs_owned_upload_fk
    FOREIGN KEY (source_bucket, source_s3_key, owner_id)
    REFERENCES videoops_uploads(bucket, object_key, owner_id);
CREATE INDEX render_jobs_owner_created_idx ON render_jobs(owner_id, created_at DESC, id DESC)
    WHERE owner_id IS NOT NULL;
CREATE INDEX render_jobs_owner_status_created_idx ON render_jobs(owner_id, status, created_at DESC, id DESC)
    WHERE owner_id IS NOT NULL;
