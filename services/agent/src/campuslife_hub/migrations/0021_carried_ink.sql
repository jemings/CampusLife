-- The carries of handwriting from one PDF to another the user accepted (#17 decision 17, D42): the ink on target takes the
-- policy of source too, whoever wrote it and whatever was added since (policy.py). kept_policy is what the ink on source took
-- as a purge removed it, for what is still on target, and NULL until then. Neither names a Blob the Hub must hold. Not synced.
CREATE TABLE carried_ink (
    source TEXT NOT NULL CHECK (source != target),
    target TEXT NOT NULL,
    kept_policy TEXT CHECK (kept_policy IN ('blocked', 'local_only', 'cloud_allowed')),
    PRIMARY KEY (target, source)
) WITHOUT ROWID;
CREATE INDEX carried_ink_by_source ON carried_ink (source)
