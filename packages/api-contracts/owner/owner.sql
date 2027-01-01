-- The tables the device that owns the data has beside those of ddl/client.sql (D50). There is one owner, and it is the
-- phone. The owner alone writes these tables and gives out change_seq, in the transaction of the write they belong to;
-- a device that is not the owner has none of them, and a backup only reads them.
--
-- On the owner, these tables of client.sql mean this:
--   entity_cache     every row there is, not a copy of a Hub's: data is the row as the changes feed has it, without a
--                    processing_summary, and rev the change_seq of its last write (repeated in data where the entity's
--                    schema has a rev). A row in the trash is here, with its deleted_at.
--   mutation_outbox  the owner's own Mutations, each with its result. A mutation_id that has a result here is answered
--                    duplicate; a retry is no result. What always holds: no answered Mutation here has content for an Item, a
--                    Capture or an Attachment that is in tombstone, nor has a conflict.resolve whose ConflictRecord, or
--                    whose record's row, is gone. The content of a body is its data, set or capture; a capture.commit has
--                    it for its Capture and for every Attachment in it, and loses it whole. So the content goes in the
--                    transaction in which the row goes (a purge, the end of the thirty days in the trash), and a Mutation
--                    answered after that is stored without it from the start. mutation_id, op, entity, entity_id and
--                    result always stay. A ConflictRecord the Hub's rule keeps for a row that was not purged stays as it
--                    is, where the user sees it (D50).
--   local_capture, local_attachment
--                    a Capture that still takes files, as a recording that goes on does, and the files it has so far. It
--                    becomes rows of entity_cache in the transaction in which it is finished, and leaves these two in the
--                    same one, so seal is always open here. A Capture that is whole at once never comes here. A purge deletes
--                    the local_attachment rows of the Blob with the others that name it.
--   meta, blob_transfer
--                    not on the owner: they say where a device stands against an owner that is another device. A file is
--                    named by the rows that name its sha256 and by nothing else. A purge deletes these rows in its own
--                    transaction, which writes the file down in purged_blob, and the file after it.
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

-- When the owner looked at what goes for good, and how far it had written by then. The time set on the phone cannot say
-- alone that thirty or sixty days are over, as it may be set wrong. steady_ms is the time the owner has seen the phone run since the
-- first look: what passed between two looks by the count the system keeps from its start, elapsed_ms, or all of that count
-- after a new start, so the time the phone was off is left out. change_seq and outbox_seq are the last rev and the last seq
-- of mutation_outbox at the look. What was written up to a look that is thirty days of steady_ms ago has been there for thirty
-- days at least. The rows of one day are one, and those no question asks for any more are deleted.
CREATE TABLE owner_look (
    steady_ms INTEGER NOT NULL PRIMARY KEY,
    elapsed_ms INTEGER NOT NULL,
    change_seq INTEGER NOT NULL,
    outbox_seq INTEGER NOT NULL
);

-- A file whose rows a purge removed and which is still to be deleted: written in the purge's transaction, and gone once the
-- file is. An original is deleted for a row here and for nothing else. That no row names a file is no reason, as rows can be
-- lost with nothing said (a -wal cut short, a fault of the app) and the original is then all there is; if this row is lost with
-- the others, the file stays. A write after which a row names the Blob again takes the row here away in its transaction.
-- written_ms is when the file was written, by the file system, in epoch milliseconds: a file put there since is another copy
-- and stays. It is of this device: a backup leaves this table out.
CREATE TABLE purged_blob (
    sha256 TEXT NOT NULL,
    written_ms INTEGER NOT NULL,
    PRIMARY KEY (sha256)
);

-- How far what went for good is in no -wal any more. The -wal holds rows as they were until it is emptied into the file, where
-- what goes is written over. change_seq is that of the owner as the -wal was last emptied: one row with id 0, written once it was and
-- for nothing else, and none before the first time. While a tombstone has a greater rev, the -wal may say what that row said,
-- and every look empties it until it is done. It is of this device: a backup leaves this table out.
CREATE TABLE emptied_log (
    id INTEGER NOT NULL PRIMARY KEY,
    change_seq INTEGER NOT NULL
);
