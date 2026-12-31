ALTER TABLE video_uploads
    ADD COLUMN cleanup_due_at DATETIME(3) NULL,
    ADD COLUMN cleanup_lease_until DATETIME(3) NULL,
    ADD COLUMN cleanup_token VARCHAR(36) NULL,
    ADD COLUMN cleanup_attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN cleanup_completed_at DATETIME(3) NULL,
    ADD COLUMN cleanup_failure_code VARCHAR(64) NULL,
    ADD KEY idx_failed_media_cleanup
        (status, cleanup_due_at, cleanup_lease_until);

-- Legacy FAILED uploads receive a fresh 24-hour retention window at migration.
-- No object is deleted by this migration.
UPDATE video_uploads
SET cleanup_due_at = DATE_ADD(UTC_TIMESTAMP(3), INTERVAL 24 HOUR)
WHERE status = 'FAILED' AND video_id IS NULL;
