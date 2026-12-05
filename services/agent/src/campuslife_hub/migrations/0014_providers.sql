-- The provider layer (#8 decisions 9 and 16).
--
-- A job that waits for the user to confirm a cloud send ends blocked with confirmation_required; budget_blocked stays
-- for a budget the send would pass, so the local UI can tell the two apart. One that has no provider to send to (no
-- route, adapter or usable key) ends not_set_up, apart from policy_blocked, which decision 10 offers to retry with a
-- cloud permission that would not help it. SQLite changes a CHECK only by making the
-- table again (lang_altertable "Making Other Kinds Of Table Schema Changes"): every row is copied as it was, and the
-- indexes and the trigger 0010 put on blobs, whose body names this table, are made again as they were.
DROP TRIGGER blob_gone_releases_its_jobs;
CREATE TABLE processing_jobs_rebuilt (
    id TEXT PRIMARY KEY,
    job_key TEXT NOT NULL UNIQUE,
    job_type TEXT NOT NULL,
    subject_ref TEXT NOT NULL,
    inputs TEXT NOT NULL CHECK (json_valid(inputs)),
    params TEXT NOT NULL CHECK (json_valid(params)),
    pipeline_version TEXT NOT NULL,
    provider TEXT,
    model TEXT,
    prompt_version TEXT,
    state TEXT NOT NULL CHECK (state IN ('pending', 'running', 'retry_wait', 'succeeded', 'failed', 'blocked', 'cancelled')),
    outcome_code TEXT CHECK (outcome_code IN (
        'unsupported', 'password_required', 'corrupt', 'needs_conversion', 'partial', 'policy_blocked', 'budget_blocked', 'unsafe_input',
        'confirmation_required', 'not_set_up'
    )),
    attempts INTEGER NOT NULL CHECK (attempts >= 0),
    next_attempt_at TEXT CHECK ((next_attempt_at IS NOT NULL) = (state IN ('pending', 'retry_wait'))),
    error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);
INSERT INTO processing_jobs_rebuilt (
    rowid, id, job_key, job_type, subject_ref, inputs, params, pipeline_version, provider, model, prompt_version, state, outcome_code,
    attempts, next_attempt_at, error, created_at, updated_at
)
SELECT
    rowid, id, job_key, job_type, subject_ref, inputs, params, pipeline_version, provider, model, prompt_version, state, outcome_code,
    attempts, next_attempt_at, error, created_at, updated_at
FROM processing_jobs;
DROP TABLE processing_jobs;
ALTER TABLE processing_jobs_rebuilt RENAME TO processing_jobs;
CREATE INDEX processing_jobs_due ON processing_jobs (next_attempt_at) WHERE next_attempt_at IS NOT NULL;
CREATE INDEX processing_jobs_by_subject ON processing_jobs (subject_ref);
CREATE INDEX processing_jobs_running ON processing_jobs (state) WHERE state = 'running';
CREATE TRIGGER blob_gone_releases_its_jobs AFTER DELETE ON blobs
BEGIN
    UPDATE processing_jobs SET job_key = 'released:' || id
    WHERE state IN ('succeeded', 'failed', 'blocked', 'cancelled')
      AND EXISTS (SELECT 1 FROM json_each(processing_jobs.inputs) WHERE value = OLD.sha256);
END;

-- The Hub's own provider settings (D8, #8 decision 16): never synced, never sent to a client. A new Hub allows no
-- provider, routes no capability and knows no price, so nothing leaves it until the user sets these. Amounts are
-- decimal text in USD; a NULL monthly budget is one not set, under which a send that costs anything waits for an
-- approval, and a NULL job cap is no cap.
CREATE TABLE provider_settings (
    singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
    confirm_each_send INTEGER NOT NULL DEFAULT 0 CHECK (confirm_each_send IN (0, 1)),
    monthly_budget_usd TEXT,
    job_cap_usd TEXT
);
INSERT INTO provider_settings (singleton) VALUES (1);

-- The external providers a cloud_allowed input may be sent to (D8's allow-list). A provider inside the Hub needs none.
CREATE TABLE provider_allowed (
    provider TEXT PRIMARY KEY
);

-- The provider and model each capability goes to when a caller names none.
CREATE TABLE provider_routes (
    capability TEXT PRIMARY KEY CHECK (capability IN ('transcribe', 'see', 'generate')),
    provider TEXT NOT NULL,
    model TEXT NOT NULL
);

-- USD per unit a model's use is counted in; a unit with no row is a price the Hub does not know.
CREATE TABLE provider_prices (
    provider TEXT NOT NULL,
    model TEXT NOT NULL,
    unit TEXT NOT NULL CHECK (unit IN ('input_tokens', 'output_tokens', 'audio_seconds', 'images')),
    usd_per_unit TEXT NOT NULL,
    PRIMARY KEY (provider, model, unit)
);

-- Every provider call reads what was spent this month and by its job from the audit log, in the one write
-- transaction, and the log only grows: these let it find the sends and each send's result without reading the rest.
CREATE INDEX audit_log_provider_sends_by_time ON audit_log (at) WHERE event = 'provider_send';
CREATE INDEX audit_log_provider_sends_by_job ON audit_log (json_extract(details_json, '$.job_key')) WHERE event = 'provider_send';
CREATE INDEX audit_log_provider_results ON audit_log (json_extract(details_json, '$.call_id')) WHERE event = 'provider_result';

-- What the user approved for a job, or for a request outside the job runner under a key of its own (#8 decision 9):
-- a confirmation of a cloud send or a send past the budget, up to estimate USD for the whole job (NULL: a cost the
-- Hub could not price, approved as unknown).
CREATE TABLE provider_approvals (
    job_key TEXT NOT NULL,
    kind TEXT NOT NULL CHECK (kind IN ('confirmation', 'budget')),
    estimate TEXT,
    approved_at TEXT NOT NULL,
    PRIMARY KEY (job_key, kind)
);
