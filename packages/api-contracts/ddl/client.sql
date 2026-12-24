-- Reference shape of a client's local sync store (D17, #3 decision 17). The Android Room database
-- creates exactly these tables, columns, keys and indexes, and its tests compare the two; the iPad
-- store (#16) follows the same file.
--
-- The file keeps to column types, NOT NULL, primary keys, foreign keys and plain indexes, which every
-- client store declares alike: no CHECK, COLLATE, generated column, DEFERRABLE, MATCH, ON CONFLICT,
-- inline UNIQUE, DESC, expression or partial index, STRICT, WITHOUT ROWID, trigger or view.
-- tests/test_ddl.py holds this file to that list; the Room comparison holds the PRAGMAs of both and
-- Room's own statements to it.
-- The allowed values of the state columns are listed here because no constraint can hold them.
-- Times are epoch milliseconds (*_ms); JSON columns hold the text exactly as received or made.

-- Where this device stands against its Hub, one row with id 0: epoch is the base epoch, set from
-- the first GET /v1/hub and replaced only by a 409 epoch_changed; cursor is the next since.
-- stopped: null while the sync runs; else why it stopped until the user acts, which a pass
-- answers with and asks the Hub nothing: device_revoked, wrong_hub, or
-- contract_too_old:<the contract version the Hub refused>. Pairing again clears it; an app
-- whose contract version differs, or that does not write the value, drops it and asks the Hub.
-- unauthorized is not kept: the next pass asks again, with the newest token (#19).
CREATE TABLE meta (
    id INTEGER NOT NULL PRIMARY KEY,
    hub_id TEXT NOT NULL,
    epoch TEXT NOT NULL,
    cursor INTEGER NOT NULL,
    stopped TEXT
);

-- The Hub's last state of every changes-feed row, of any entity: a version that does not read an
-- entity keeps its rows for one that does. The Hub owns it and only the feed writes it. data is the
-- row JSON as the Hub sent it, rev the row's change_seq.
CREATE TABLE entity_cache (
    entity TEXT NOT NULL,
    id TEXT NOT NULL,
    rev INTEGER NOT NULL,
    data TEXT NOT NULL,
    PRIMARY KEY (entity, id)
);

-- Every Mutation this device made, in the order it made them; a seq is never reused. body is the
-- mutation/mutation JSON, sent unchanged on every resend. entity and entity_id name the row it
-- writes (capture for capture.commit, suggestion for suggestion.*, conflict_record for conflict.resolve).
-- state: held (a capture.commit or layer.save whose Blobs are not all stored, or a layer.save behind
-- handwriting of its page that waits for its answer), pending (to send), acked (applied,
-- a conflict with applied_fields, or id_reuse for a capture.commit a Hub took before, waiting for a
-- pull that began after the ACK), pulling (such a pull is running), settled (the result is in entity_cache, or the Hub wrote nothing and kept the
-- keys in a ConflictRecord: a conflict without applied_fields, a rejected with conflict_record_ids),
-- rejected (the rejected list, for the user: refused without a ConflictRecord, a Blob of a
-- capture.commit or layer.save lost from this device, or one answered retry 3 times in a row),
-- previous_hub (a capture.commit the previous Hub answered, kept after pairing with another Hub as
-- long as its originals are: never sent again, and only the user's "free up space" drops them).
-- acked, pulling and settled are kept as sent and go again after a 409 epoch_changed; the rejected
-- list does not, as sending it again is the user's call (MULTI-DEVICE §3.2, §3.3). But a Relation or
-- a capture.commit refused with link_target_missing goes back to pending by itself, in its place and
-- under a new mutation_id, with the last page of a pull that leaves every row it names in
-- entity_cache, unless a later Mutation deletes its row (#253). Pairing with
-- another Hub drops the acked, pulling and settled rows but a capture.commit, which goes to
-- previous_hub, and sends the rejected but a layer.save to the new Hub (#3 decision B, PR8 decision Q1). A
-- capture.commit goes with its originals when the local copies are cleaned up (D14). One a Hub took
-- before, answered retry when some of its originals are gone from this device and others are left,
-- gives its row to a new capture.commit of those left, with a mutation_id of its own (#218).
-- result is the mutation/result that ended the sending; the device adds "taken_before": true to the
-- refusal of a capture.commit that a Hub took before it, and the iPad "target_dropped": true to that
-- of a Relation whose Capture the user dropped, which does not wait for it. To that of a layer.save
-- whose PDF was purged after it was refused the iPad adds "target_purged": true, and false once the PDF
-- is in the feed again; without it neither was seen. Either may be all that result holds. A PDF purged
-- so does not stay for the sake of the handwriting (#17). answered_at_ms is where the
-- retention of a Mutation kept as sent starts (D24 decision 5, MULTI-DEVICE §3.3): an answer the
-- Hub decided (applied, conflict, rejected) sets it to its time, after a 409 too; a duplicate sets
-- it only when it is empty, so a resend the restored Hub still had moves nothing; a retry leaves
-- it. Pairing with another Hub clears it, but on a capture.commit still to send, held or pending:
-- there it says that a Hub took it before. So a refused row that goes again is cleared of it, but a
-- capture.commit with taken_before. retries counts the retry answers a capture.commit or layer.save got in a row,
-- its Blobs uploaded after each; a new mutation_id, a 409 epoch_changed or another Hub starts it at 0.
CREATE TABLE mutation_outbox (
    seq INTEGER NOT NULL PRIMARY KEY AUTOINCREMENT,
    mutation_id TEXT NOT NULL,
    op TEXT NOT NULL,
    entity TEXT NOT NULL,
    entity_id TEXT NOT NULL,
    body TEXT NOT NULL,
    state TEXT NOT NULL,
    result TEXT,
    answered_at_ms INTEGER,
    retries INTEGER NOT NULL
);
CREATE UNIQUE INDEX index_mutation_outbox_mutation_id ON mutation_outbox (mutation_id);
CREATE INDEX index_mutation_outbox_entity_entity_id ON mutation_outbox (entity, entity_id);

-- One row per Blob file this device keeps, by sha256; the row goes when the copy is found lost.
-- state: waiting (to upload), uploading (a session is open), retry_wait (failed for now), stored.
CREATE TABLE blob_transfer (
    sha256 TEXT NOT NULL PRIMARY KEY,
    size INTEGER NOT NULL,
    state TEXT NOT NULL
);

-- Captures made on this device (D1: the client owns the seal state). seal: open, sealed.
-- draft is the capture/commit JSON without its attachments, which local_attachment holds in order.
CREATE TABLE local_capture (
    id TEXT NOT NULL PRIMARY KEY,
    seal TEXT NOT NULL,
    draft TEXT NOT NULL
);

-- body is the capture/commit_attachment JSON; sha256 repeats its blob_sha256 for joins.
CREATE TABLE local_attachment (
    id TEXT NOT NULL PRIMARY KEY,
    capture_id TEXT NOT NULL REFERENCES local_capture (id) ON DELETE CASCADE,
    position INTEGER NOT NULL,
    sha256 TEXT NOT NULL,
    body TEXT NOT NULL
);
CREATE UNIQUE INDEX index_local_attachment_capture_id_position ON local_attachment (capture_id, position);
CREATE INDEX index_local_attachment_sha256 ON local_attachment (sha256);
