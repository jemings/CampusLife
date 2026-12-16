-- The course defaults the Hub's pages saved (#8 decision 32(b), D8): the Item form, a Suggestion accepted on its page
-- and a conflict taken on the Conflicts page (the Inbox's accept of several sends such a Suggestion to its page). One
-- row a form, keyed by its Mutation's id, written before the applier takes it, so a default made cloud_allowed through
-- a Hub page always has its confirmation
-- (이 과목은 녹음 처리 허용을 확인함) here, and a result page can say what the save changed. Whether the save applied
-- is the applier's record of the same id. Like audit_log, it is the Hub's own record: never synced, append-only. A
-- default a client device sets through sync is not saved by these pages and has no row.
CREATE TABLE course_default_policy_saves (
    mutation_id TEXT PRIMARY KEY,
    course_id TEXT NOT NULL,
    from_policy TEXT CHECK (from_policy IN ('blocked', 'local_only', 'cloud_allowed')),
    to_policy TEXT CHECK (to_policy IN ('blocked', 'local_only', 'cloud_allowed')),
    confirmed INTEGER NOT NULL CHECK (confirmed IN (0, 1)),
    at TEXT NOT NULL,
    CHECK (to_policy IS NOT 'cloud_allowed' OR from_policy IS 'cloud_allowed' OR confirmed = 1)
) WITHOUT ROWID;
CREATE INDEX course_default_policy_saves_by_course ON course_default_policy_saves (course_id, at);
CREATE TRIGGER course_default_policy_saves_keeps_its_rows BEFORE UPDATE ON course_default_policy_saves
BEGIN
    SELECT RAISE(ABORT, 'course_default_policy_saves is append-only');
END;
CREATE TRIGGER course_default_policy_saves_loses_no_rows BEFORE DELETE ON course_default_policy_saves
BEGIN
    SELECT RAISE(ABORT, 'course_default_policy_saves is append-only');
END
