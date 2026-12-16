BEGIN IMMEDIATE;
-- One previous package is retained for each switched standalone app. The
-- profile follows a dead-worker retry and is deleted on permanent removal.
CREATE TABLE service_rollback (
    profile_id TEXT PRIMARY KEY REFERENCES instance_browser_identity(profile_id) ON DELETE CASCADE,
    reference TEXT NOT NULL REFERENCES artifacts(reference) ON DELETE RESTRICT,
    digest TEXT NOT NULL
);
PRAGMA user_version = 8;
COMMIT;
