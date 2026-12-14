-- What a job blocked for a confirmation or the budget waits to have approved (#8 decision 20): the Estimate.to_json it
-- was denied with, kept on its own row so the Approvals page shows it and checks an approval against it. A job's
-- finish writes it or clears it, and a retry clears it; a job from before has none.
ALTER TABLE processing_jobs ADD COLUMN estimate TEXT CHECK (estimate IS NULL OR json_valid(estimate))
