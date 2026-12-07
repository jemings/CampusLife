-- A job a restart fails ends where no end hook runs: the Hub's opening, which may serve no runner (a CLI command), or a
-- runner's recovery as it starts (#8 decision 3). The transaction that fails it marks its end hooks owed, and a
-- runner's start runs them and clears the mark in their transaction, so they run once and a Hub that closes before a
-- runner starts does not lose them.
ALTER TABLE processing_jobs ADD COLUMN end_hooks_owed INTEGER NOT NULL DEFAULT 0 CHECK (end_hooks_owed IN (0, 1))
