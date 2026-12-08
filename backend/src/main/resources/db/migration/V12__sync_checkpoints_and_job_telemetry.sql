-- Persist repository commit checkpoints for incremental drift checks and sync job stage telemetry.
ALTER TABLE project_repositories
    ADD COLUMN IF NOT EXISTS last_synced_commit VARCHAR(64),
    ADD COLUMN IF NOT EXISTS last_checked_commit VARCHAR(64),
    ADD COLUMN IF NOT EXISTS last_drift_checked_at TIMESTAMPTZ;

ALTER TABLE extraction_jobs
    ADD COLUMN IF NOT EXISTS stage VARCHAR(100),
    ADD COLUMN IF NOT EXISTS commit_sha VARCHAR(64);
