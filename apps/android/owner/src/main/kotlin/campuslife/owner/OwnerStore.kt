package campuslife.owner

/** The entities a row of the owner can be of; [wire] is the name the tables and the feed have for each. */
enum class Entity(val wire: String) {
    CAPTURE("capture"),
    ATTACHMENT("attachment"),
    ITEM("item"),
    RELATION("relation"),
    TAG("tag"),
    ARTIFACT("artifact"),
    SUGGESTION("suggestion"),
    CONFLICT_RECORD("conflict_record"),
    RECALL("recall"),
    ANNOTATION_LAYER("annotation_layer"),
    ;

    companion object {
        fun ofWire(name: String): Entity? = entries.firstOrNull { it.wire == name }
    }
}

/** Names a row. Its text, `<entity>:<id>`, is what a Relation's ends and a ConflictRecord's entity_ref hold. */
data class Ref(val entity: Entity, val id: String) {
    override fun toString(): String = "${entity.wire}:$id"

    companion object {
        /** null for what no row is: a `blob:<sha256>`, and an entity this module does not know. */
        fun parse(text: String): Ref? = Entity.ofWire(text.substringBefore(':'))?.let { Ref(it, text.substringAfter(':')) }
    }
}

/** A row of entity_cache. [data] is canonical JSON. */
data class Row(val ref: Ref, val rev: Long, val data: String)

/** A row of tombstone. [purgedAt] is null when something other than a purge took the row. */
data class Tombstone(val ref: Ref, val rev: Long, val purgedAt: String?)

/**
 * A Mutation the owner answered, as mutation_outbox is to hold it. [entity] and [entityId] name the row it writes, as
 * client.sql says, and are empty in a Mutation the contract refused that names none.
 *
 * [body] is the Mutation, without its content when a row it is the content of is gone (D50). It is stored as it is
 * here and never as it was sent: that is what keeps the content of a purged row out of the Outbox and out of a backup.
 */
data class AnsweredMutation(
    val mutationId: String,
    val op: String,
    val entity: String,
    val entityId: String,
    val body: String,
    val result: String,
)

/**
 * The tables of the device that owns the data: entity_cache and mutation_outbox of ddl/client.sql and those of
 * owner/owner.sql. The rules are this module's; a store only keeps what it is given.
 *
 * A store guarantees:
 * - [transaction] is one database transaction. All of what [OwnerTables] was told in it is kept, also through the death of
 *   the process right after it returned, or none of it. When the work throws, nothing is kept and the exception goes on.
 * - No other writer of these tables runs beside it. What it reads is what was last written, by itself too.
 */
interface OwnerStore {
    fun <R> transaction(work: (OwnerTables) -> R): R
}

/** What one transaction of an [OwnerStore] reads and writes. It is not used after the transaction. */
interface OwnerTables {
    /** Counts owner.change_seq up by one and returns it. */
    fun nextRev(): Long

    /** The data of the row, null when there is none. A row in the trash is there. */
    fun row(ref: Ref): String?

    /**
     * Every row of [entity] whose data holds [text], letter for letter. [text] is a UUID, a sha256, a [Ref] of these, or the name of
     * a member, which JSON writes as they are. It may give more rows, and never fewer: this module reads each to see whether it
     * is meant.
     */
    fun rowsHolding(entity: Entity, text: String): List<Row>

    /** Writes the row whole, in place of the row or the tombstone the ref has. */
    fun put(row: Row)

    /** Writes the tombstone, in place of the row the ref has. */
    fun bury(tombstone: Tombstone)

    fun tombstone(ref: Ref): Tombstone?

    /** The content_sha256 of created_content, null for what was never created here. */
    fun createdContent(ref: Ref): String?

    /** Told once for each ref. The row stays when the ref is deleted or purged. */
    fun rememberCreated(ref: Ref, contentSha256: String)

    /** The result the Mutation was given; null when it is not known, or not answered yet. */
    fun answer(mutationId: String): String?

    /**
     * Writes the Mutation with its result, in place of the row it has: one held back until now, or one answered before whose body
     * loses its content. In the second case nothing but the body is new: what else the table has of it (seq,
     * answered_at_ms) stays as it is.
     */
    fun remember(answered: AnsweredMutation)

    /** Every answered Mutation whose body holds [id], a UUID. It may give more, and never fewer, as [rowsHolding]. */
    fun answeredHolding(id: String): List<AnsweredMutation>

    /** Deletes the rows of blob_transfer and local_attachment that name the Blob, whose file goes after this transaction. */
    fun forgetBlob(sha256: String)
}
