-- When this Hub was restored from a backup, an instant; NULL for a Hub never restored (D24, #18 PR4). A restore writes
-- it in the statement that gives the snapshot its new epoch, before the snapshot takes the database's place. Devices
-- send again for SENT_RETENTION_DAYS what they sent, so the trash keeps what it held before the restore that long.
ALTER TABLE hub_state ADD COLUMN restored_at TEXT
