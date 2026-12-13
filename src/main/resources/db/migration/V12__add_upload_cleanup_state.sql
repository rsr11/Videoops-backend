ALTER TABLE videoops_uploads
    ADD COLUMN retired_at TIMESTAMPTZ,
    ADD COLUMN cleanup_deleted_at TIMESTAMPTZ,
    ADD COLUMN cleanup_next_attempt_at TIMESTAMPTZ,
    ADD CONSTRAINT videoops_upload_cleanup_state CHECK (
        (retired_at IS NULL AND cleanup_deleted_at IS NULL AND cleanup_next_attempt_at IS NULL)
        OR (retired_at IS NOT NULL AND (
            (cleanup_deleted_at IS NULL AND cleanup_next_attempt_at IS NOT NULL)
            OR (cleanup_deleted_at IS NOT NULL AND cleanup_next_attempt_at IS NULL)
        ))
    );
CREATE INDEX videoops_upload_cleanup_candidate_idx
    ON videoops_uploads(bucket, upload_url_expires_at, object_key) WHERE retired_at IS NULL;
CREATE INDEX videoops_upload_cleanup_retry_idx
    ON videoops_uploads(bucket, cleanup_next_attempt_at, object_key)
    WHERE retired_at IS NOT NULL AND cleanup_deleted_at IS NULL;
CREATE INDEX render_jobs_cleanup_source_idx ON render_jobs(source_bucket, source_s3_key);

-- Even a direct SQL job writer must not attach a source after retirement.
-- Lock the upload row before checking its state; an absent row is permitted for legacy jobs.
CREATE FUNCTION videoops_guard_retired_upload() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE retired TIMESTAMPTZ;
BEGIN
    IF NEW.source_bucket IS NULL OR NEW.source_s3_key IS NULL THEN RETURN NEW; END IF;
    SELECT retired_at INTO retired FROM videoops_uploads
      WHERE bucket=NEW.source_bucket AND object_key=NEW.source_s3_key FOR SHARE;
    IF retired IS NOT NULL THEN
        RAISE EXCEPTION 'Cannot reference a retired upload' USING ERRCODE='23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER render_jobs_guard_retired_upload
    BEFORE INSERT OR UPDATE OF source_bucket, source_s3_key, owner_id ON render_jobs
    FOR EACH ROW EXECUTE FUNCTION videoops_guard_retired_upload();
