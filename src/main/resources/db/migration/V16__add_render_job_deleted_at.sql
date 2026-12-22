-- Soft delete for workspace jobs. A deleted job is hidden from list/get/download;
-- the row stays so usage history and quota counters are unaffected.
-- Only finished jobs (COMPLETED or FAILED) can be deleted, and they never change status again.
ALTER TABLE render_jobs
    ADD COLUMN deleted_at TIMESTAMPTZ,
    ADD CONSTRAINT render_jobs_deleted_only_when_finished CHECK (
        deleted_at IS NULL OR status IN ('COMPLETED', 'FAILED')
    );