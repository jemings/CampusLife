package campuslife.wire

import kotlinx.serialization.Serializable

// Open values are ^[a-z][a-z_]*$ strings the Hub may extend (HARNESS.md). A value this build does
// not know decodes and is kept as it came; the constants are the contract's known values.

/** item/item kind. A kind this build does not know keeps its title, dates and body (E21). */
@Serializable
@JvmInline
value class ItemKind(val value: String) {
    companion object {
        val TERM = ItemKind("term")
        val COURSE = ItemKind("course")
        val LECTURE_SESSION = ItemKind("lecture_session")
        val ASSIGNMENT = ItemKind("assignment")
        val EXAM = ItemKind("exam")
        val TASK = ItemKind("task")
        val NOTE = ItemKind("note")
        val EVENT = ItemKind("event")
        val ANNOUNCEMENT = ItemKind("announcement")
        val OPPORTUNITY = ItemKind("opportunity")
        val ORGANIZATION = ItemKind("organization")
        val FLASHCARD = ItemKind("flashcard")
    }
}

/** Attachment role; a client sends only the known ones. */
@Serializable
@JvmInline
value class AttachmentRole(val value: String) {
    companion object {
        val AUDIO_SEGMENT = AttachmentRole("audio_segment")
        val PHOTO = AttachmentRole("photo")
        val FILE = AttachmentRole("file")
        val WEB_SNAPSHOT = AttachmentRole("web_snapshot")
        val TEXT = AttachmentRole("text")
    }
}

/** artifact/artifact artifact_type; a client keeps one it does not know but does not interpret it. */
@Serializable
@JvmInline
value class ArtifactType(val value: String) {
    companion object {
        val TRANSCRIPT = ArtifactType("transcript")
        val OCR = ArtifactType("ocr")
        val SUMMARY = ArtifactType("summary")
        val RENDITION = ArtifactType("rendition")
        val OVERLAY = ArtifactType("overlay")
        val IDENTIFY = ArtifactType("identify")
        val EXTRACTION = ArtifactType("extraction")
        val WEB_SNAPSHOT = ArtifactType("web_snapshot")
        val LECTURE_NOTE = ArtifactType("lecture_note")
    }
}

/** Capture origin type; a client sends only the known ones. */
@Serializable
@JvmInline
value class OriginType(val value: String) {
    companion object {
        val RECORD = OriginType("record")
        val CAMERA = OriginType("camera")
        val SHARE = OriginType("share")
        val IMPORT = OriginType("import")
        val MANUAL = OriginType("manual")
    }
}

/** Relation type; a create sends only the known ones. */
@Serializable
@JvmInline
value class RelationType(val value: String) {
    companion object {
        val ABOUT = RelationType("about")
        val SUPERSEDES = RelationType("supersedes")
        val RENDITION_OF = RelationType("rendition_of")
        val EVIDENCE = RelationType("evidence")
        val TAGGED = RelationType("tagged")
        val CONFLICTS_WITH = RelationType("conflicts_with")
    }
}

/** Suggestion action; a client accepts only the known ones and shows the rest (HARNESS "Locator·Suggestion"). */
@Serializable
@JvmInline
value class SuggestionAction(val value: String) {
    companion object {
        val CREATE_ITEM = SuggestionAction("create_item")
        val PATCH_ITEM = SuggestionAction("patch_item")
        val ADD_RELATION = SuggestionAction("add_relation")
        val CARRY_INK = SuggestionAction("carry_ink")
    }
}

/** The entity of a changes row; a client does not interpret rows of entities it does not know. */
@Serializable
@JvmInline
value class EntityName(val value: String) {
    companion object {
        val CAPTURE = EntityName("capture")
        val ATTACHMENT = EntityName("attachment")
        val ITEM = EntityName("item")
        val RELATION = EntityName("relation")
        val TAG = EntityName("tag")
        val ARTIFACT = EntityName("artifact")
        val SUGGESTION = EntityName("suggestion")
        val CONFLICT_RECORD = EntityName("conflict_record")
        val RECALL = EntityName("recall")
        val ANNOTATION_LAYER = EntityName("annotation_layer")
    }
}

/** What a stroke was drawn with; a renderer draws one it does not know as [PEN]. */
@Serializable
@JvmInline
value class Ink(val value: String) {
    companion object {
        val PEN = Ink("pen")
        val PENCIL = Ink("pencil")
        val MARKER = Ink("marker")
    }
}

/** common/error code; a code this build does not know is a plain failure. */
@Serializable
@JvmInline
value class ErrorCode(val value: String) {
    companion object {
        val INVALID_REQUEST = ErrorCode("invalid_request")
        val NOT_CANONICAL = ErrorCode("not_canonical")
        val ID_REUSE = ErrorCode("id_reuse")
        val HASH_MISMATCH = ErrorCode("hash_mismatch")
        val CHUNK_MISMATCH = ErrorCode("chunk_mismatch")
        val INCOMPLETE = ErrorCode("incomplete")
        val UNAUTHORIZED = ErrorCode("unauthorized")
        val DEVICE_REVOKED = ErrorCode("device_revoked")
        val DEVICE_DORMANT = ErrorCode("device_dormant")
        val NOT_FOUND = ErrorCode("not_found")
        val CONTRACT_TOO_OLD = ErrorCode("contract_too_old")
        val HUB_STORAGE_FULL = ErrorCode("hub_storage_full")
        val INTERNAL_ERROR = ErrorCode("internal_error")
        val EPOCH_CHANGED = ErrorCode("epoch_changed")
    }
}
