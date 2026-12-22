-- The reviews of flashcards (#66 decision 2): created once and never changed, and tombstoned with their card.
CREATE TABLE recalls (
    id TEXT PRIMARY KEY,
    data TEXT NOT NULL CHECK (json_valid(data)),
    item_id TEXT GENERATED ALWAYS AS (json_extract(data, '$.item_id')) VIRTUAL
);
CREATE INDEX recalls_by_item ON recalls (item_id)
