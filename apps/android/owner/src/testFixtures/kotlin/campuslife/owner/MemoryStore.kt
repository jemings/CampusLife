package campuslife.owner

/**
 * An [OwnerStore] in memory that keeps to its guarantees: work that throws leaves nothing behind. A generous one uses every
 * leave [OwnerTables] gives: it answers with all the rows there are where it may give more than were asked for.
 */
class MemoryStore(private val isGenerous: Boolean = false) : SeededStore {
    private data class Tables(
        var changeSeq: Long = 0,
        val rows: MutableMap<Ref, Row> = linkedMapOf(),
        val tombstones: MutableMap<Ref, Tombstone> = linkedMapOf(),
        val created: MutableMap<Ref, String> = linkedMapOf(),
        val answered: MutableMap<String, AnsweredMutation> = linkedMapOf(),
        val forgottenBlobs: MutableList<String> = mutableListOf(),
    ) {
        fun copied() = Tables(changeSeq, LinkedHashMap(rows), LinkedHashMap(tombstones), LinkedHashMap(created), LinkedHashMap(answered), ArrayList(forgottenBlobs))
    }

    private var tables = Tables()

    /** What transactions there were: true for each that was kept. */
    val transactions = mutableListOf<Boolean>()

    /** The Blobs whose rows of a transfer the owner had deleted. */
    val forgottenBlobs: List<String> get() = tables.forgottenBlobs

    override fun load(state: OwnerState) {
        tables = Tables(
            state.changeSeq,
            state.rows.associateByTo(linkedMapOf()) { it.ref },
            state.tombstones.associateByTo(linkedMapOf()) { it.ref },
            state.created.associateTo(linkedMapOf()) { it.ref to it.sha256 },
            state.answered.associateByTo(linkedMapOf()) { it.mutationId },
        )
    }

    override fun state() = OwnerState(
        tables.changeSeq,
        tables.rows.values.toList(),
        tables.tombstones.values.toList(),
        tables.created.map { CreatedContent(it.key, it.value) },
        tables.answered.values.toList(),
    )

    override fun <R> transaction(work: (OwnerTables) -> R): R {
        val before = tables.copied()
        try {
            return work(View(tables, isGenerous)).also { transactions += true }
        } catch (thrown: Throwable) {
            tables = before
            transactions += false
            throw thrown
        }
    }

    private class View(private val tables: Tables, private val isGenerous: Boolean) : OwnerTables {
        override fun nextRev(): Long = ++tables.changeSeq

        override fun row(ref: Ref): String? = tables.rows[ref]?.data

        override fun rowsHolding(entity: Entity, text: String): List<Row> = tables.rows.values.filter { it.ref.entity == entity && (isGenerous || text in it.data) }

        override fun put(row: Row) {
            tables.tombstones -= row.ref
            tables.rows[row.ref] = row
        }

        override fun bury(tombstone: Tombstone) {
            tables.rows -= tombstone.ref
            tables.tombstones[tombstone.ref] = tombstone
        }

        override fun tombstone(ref: Ref): Tombstone? = tables.tombstones[ref]

        override fun createdContent(ref: Ref): String? = tables.created[ref]

        override fun rememberCreated(ref: Ref, contentSha256: String) {
            check(tables.created.put(ref, contentSha256) == null) { "$ref was created before" }
        }

        override fun answer(mutationId: String): String? = tables.answered[mutationId]?.result

        override fun remember(answered: AnsweredMutation) {
            tables.answered[answered.mutationId] = answered
        }

        override fun answeredHolding(id: String): List<AnsweredMutation> = tables.answered.values.filter { isGenerous || id in it.body }

        override fun forgetBlob(sha256: String) {
            tables.forgottenBlobs += sha256
        }
    }
}
