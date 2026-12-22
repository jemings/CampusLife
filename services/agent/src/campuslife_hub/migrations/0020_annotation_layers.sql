-- Handwriting (#17, D12, D42): what one Device wrote on one page of a PDF Blob, as layer.save, layer.adopt and
-- layer.resolve leave it (packages/api-contracts/HARNESS.md "레이어 op의 적용 규칙"). An id the Hub ever held as a layer is
-- in exactly one of annotation_layers, lost_annotation_layers and purged_annotation_layers.
CREATE TABLE annotation_layers (
    id TEXT PRIMARY KEY,
    data TEXT NOT NULL CHECK (json_valid(data)),
    target_blob_sha256 TEXT GENERATED ALWAYS AS (json_extract(data, '$.target_blob_sha256')) VIRTUAL,
    page_number INTEGER GENERATED ALWAYS AS (json_extract(data, '$.page_number')) VIRTUAL,
    conflict_of TEXT GENERATED ALWAYS AS (json_extract(data, '$.conflict_of')) VIRTUAL
);
CREATE INDEX annotation_layers_by_page ON annotation_layers (target_blob_sha256, page_number);
CREATE INDEX annotation_layers_by_root ON annotation_layers (conflict_of) WHERE conflict_of IS NOT NULL;

-- Every revision a layer had, the current one too (#17 decision 6): an evidence Locator may name old strokes, so both
-- Blobs of each are references that keep them from collection and put them in a backup. id is the layer's, rev the one its
-- row took with the revision. Only a purge removes any, a lost layer has its own still. Not synced.
CREATE TABLE annotation_layer_revisions (
    id TEXT NOT NULL,
    rev INTEGER NOT NULL,
    strokes_blob TEXT NOT NULL,
    drawing_blob TEXT NOT NULL,
    has_ink INTEGER NOT NULL CHECK (has_ink IN (0, 1)),
    saved_at TEXT NOT NULL,
    PRIMARY KEY (id, rev)
) WITHOUT ROWID;
CREATE INDEX annotation_layer_revisions_by_strokes ON annotation_layer_revisions (strokes_blob);
CREATE INDEX annotation_layer_revisions_by_drawing ON annotation_layer_revisions (drawing_blob);

-- The layers a layer.resolve removed, tombstones in the feed, and the layer each lost to: what a late save or adopt of one
-- follows to the layer drawn now. Not synced.
CREATE TABLE lost_annotation_layers (
    id TEXT PRIMARY KEY,
    lost_to TEXT NOT NULL CHECK (lost_to != id),
    target_blob_sha256 TEXT NOT NULL,
    page_number INTEGER NOT NULL
) WITHOUT ROWID;
CREATE INDEX lost_annotation_layers_by_page ON lost_annotation_layers (target_blob_sha256, page_number);

-- The ids no save or adopt brings back: the layers purges removed, and the copy a refused layer.adopt of one would have
-- made. A restore takes this back to the backup's, as it does the purges themselves (D24). Not synced.
CREATE TABLE purged_annotation_layers (
    id TEXT PRIMARY KEY
) WITHOUT ROWID
