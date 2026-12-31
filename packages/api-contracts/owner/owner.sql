-- The tables the device that owns the data has beside those of ddl/client.sql (D50). There is one owner, and it is the
-- phone. The owner alone writes these tables and gives out change_seq, in the transaction of the write they belong to;
-- a device that is not the owner has none of them, and a backup only reads them.
--
-- On the owner, three tables of client.sql mean this:
--   entity_cache     every row there is, not a copy of a Hub's: data is the row as the changes feed has it, without a
--                    processing_summary, and rev the change_seq of its last write (repeated in data where the entity's
--                    schema has a rev). A row in the trash is here, with its deleted_at.
--   mutation_outbox  the owner's own Mutations, each with its result. A mutation_id that has a result here is answered
--                    duplicate; a retry is no result. When a purge takes a row, and when a row leaves the trash after its
--                    thirty days, the body of every answered Mutation that names it loses its content in the same
--                    transaction and keeps mutation_id, op, entity and id: what was purged is in no body either, and the
--                    result still answers. A conflict.resolve names a row through its ConflictRecord, so it is found
--                    before that record goes; a capture.commit names its Attachments (D50).
--   meta             empty. It says where a device stands against an owner that is another device.
-- An (entity, id) is in entity_cache or in tombstone, never in both. Every write gives one of the two the next
-- change_seq, so no two of them have the same rev and the largest rev is the change_seq.
--
-- The file keeps to the rules of client.sql (what Room can declare, tests/test_owner.py) but for one: purged_at is an
-- instant in the contract's form and not epoch milliseconds, as it is written as it is into an Item's evidence_purged_at.
-- owner/vectors holds rows of these tables, column by column, before and after every kind of write.

-- One row with id 0, made at the first start. hub_id and epoch are the names of the wire (D3): hub_id stays, and epoch is
-- issued again only by a restore or a move to another device. device_id is the owner's own, which its Captures carry.
-- change_seq is the rev the last write got, 0 before the first.
CREATE TABLE owner (
    id INTEGER NOT NULL PRIMARY KEY,
    hub_id TEXT NOT NULL,
    epoch TEXT NOT NULL,
    device_id TEXT NOT NULL,
    change_seq INTEGER NOT NULL
);

-- A row that is gone, kept for good: what a backup and a later device learn a deletion from. rev is the change_seq of the
-- deletion. purged_at is when a purge took the row, null when something else did (a Relation or a Tag deleted, an Item
-- whose time in the trash was over): a patch of a purged row keeps nothing of what it sent (D24), and an Item written
-- from a purged Artifact is marked with the time. A row created again leaves this table.
CREATE TABLE tombstone (
    entity TEXT NOT NULL,
    id TEXT NOT NULL,
    rev INTEGER NOT NULL,
    purged_at TEXT,
    PRIMARY KEY (entity, id)
);

-- The first content of every Item, Tag, recall and Capture ever created, deleted or not: the sha256 of the canonical JSON
-- of a create's data or a capture.commit's capture. The same content again is applied without a write, other content under
-- the id is id_reuse. A Relation has none, as its id is its content. It has no rev: a backup that reads what is newer than
-- a change_seq takes the content of an (entity, id) with that id's row or tombstone, and a restore needs it, as a row does
-- not say what it was created from.
CREATE TABLE created_content (
    entity TEXT NOT NULL,
    id TEXT NOT NULL,
    content_sha256 TEXT NOT NULL,
    PRIMARY KEY (entity, id)
);
