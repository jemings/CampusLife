-- The Blobs each external provider send reached (#8 decisions 30 and 31, D8 "이미 N회 전송됨(회수 불가)"): written with
-- the provider_send it belongs to, in the gateway's one send transaction, from the trace that judged the send; a send to a
-- provider on this computer writes none. N of a Blob is the number of its rows, read by providers.sent, so it never
-- shrinks when what a send read (an Artifact, another Blob) is purged later. Like audit_log, it is the Hub's own record:
-- never synced, append-only.
CREATE TABLE provider_send_blobs (
    call_id TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    PRIMARY KEY (call_id, sha256)
) WITHOUT ROWID;
CREATE INDEX provider_send_blobs_by_blob ON provider_send_blobs (sha256);
-- providers.sent joins a row to its send for the provider and the time.
CREATE INDEX audit_log_provider_sends_by_call ON audit_log (json_extract(details_json, '$.call_id')) WHERE event = 'provider_send';
CREATE TRIGGER provider_send_blobs_keeps_its_rows BEFORE UPDATE ON provider_send_blobs
BEGIN
    SELECT RAISE(ABORT, 'provider_send_blobs is append-only');
END;
CREATE TRIGGER provider_send_blobs_loses_no_rows BEFORE DELETE ON provider_send_blobs
BEGIN
    SELECT RAISE(ABORT, 'provider_send_blobs is append-only');
END;

-- The sends before this migration, once: a blob: input is its Blob, an artifact: input the Blobs it was made of. These
-- are the only input kinds a provider call made before it; an Artifact purged since reaches nothing here.
INSERT OR IGNORE INTO provider_send_blobs (call_id, sha256)
SELECT json_extract(sends.details_json, '$.call_id'), substr(input.value, 6)
FROM audit_log AS sends, json_each(sends.details_json, '$.inputs') AS input
WHERE sends.event = 'provider_send' AND json_extract(sends.details_json, '$.local') = 0 AND input.value LIKE 'blob:%'
UNION
SELECT json_extract(sends.details_json, '$.call_id'), made.value
FROM audit_log AS sends, json_each(sends.details_json, '$.inputs') AS input
JOIN artifacts ON artifacts.id = substr(input.value, 10), json_each(artifacts.data, '$.input_hashes') AS made
WHERE sends.event = 'provider_send' AND json_extract(sends.details_json, '$.local') = 0 AND input.value LIKE 'artifact:%'
