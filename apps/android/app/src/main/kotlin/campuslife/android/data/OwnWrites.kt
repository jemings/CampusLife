package campuslife.android.data

import campuslife.wire.MutableEntity
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.MutationSerializer
import campuslife.wire.Patch
import campuslife.wire.Seen
import campuslife.wire.textColumns
import campuslife.wire.textHash
import campuslife.wire.withExactNumbers
import campuslife.wire.wireJson
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * The Mutations this device keeps of one row, in [rows], and from its patches what an edit goes over: its `seen` (D18, D39). An edit begins at
 * the value the screen drew and follows this device's own writes queued since, as nobody else's value is in between; a
 * value of another device is never followed, so the Hub answers with a conflict. A write the Hub refused, or kept another
 * device's value over, is not followed either, and one the screen drew is gone back over. An answer that cannot be read
 * throws [IllegalStateException]: what stands is then not known.
 */
internal class OwnWrites(private val entity: MutableEntity, private val rows: List<OutboxRow>) {
    /**
     * What an edit goes over, and the write of this device that put it there; null for a value it did not write. [beyond] tells
     * that a later write of this device is not gone over though the Hub did not refuse it: another device's value came between,
     * so what the edit goes over need not be at the Hub.
     */
    class Over(val value: Seen, val by: String?, val beyond: Boolean = false)

    private enum class End { WAITS, TAKEN, LOST, REFUSED }

    /** One patch, for one key it sets. */
    private class Write(val id: String, val seq: Long, val laidOver: Boolean, val from: Seen, val to: Seen, end: () -> End) {
        val end: End by lazy(LazyThreadSafetyMode.NONE, end)
        val stands: Boolean get() = end == End.WAITS || end == End.TAKEN
    }

    private val patches: List<Pair<OutboxRow, Patch>> by lazy(LazyThreadSafetyMode.NONE) {
        rows.mapNotNull { row -> (read(row.mutationId) { wireJson.decodeFromString(MutationSerializer, row.body) } as? Patch)?.let { row to it } }
    }

    private val byKey = HashMap<String, List<Write>>()

    private fun writes(key: String): List<Write> = byKey.getOrPut(key) {
        patches.mapNotNull { (row, patch) ->
            patch.set[key]?.let { entry ->
                val from = (entry.seen as? Seen.Value)?.let { seenOf(entity, key, it.from) } ?: entry.seen
                Write(row.mutationId, row.seq, row.state in LAID_OVER, from, seenOf(entity, key, entry.to)) { endOf(row, key) }
            }
        }
    }

    private fun endOf(row: OutboxRow, key: String): End {
        if (row.state == TransferState.REJECTED.column) return End.REFUSED
        if (row.state in UNANSWERED) return End.WAITS
        val answer = row.result?.let { read(row.mutationId) { wireJson.decodeFromString(MutationResult.serializer(), it) } }?.decided()
        return when {
            answer == null -> End.TAKEN
            answer.result == MutationOutcome.REJECTED -> End.REFUSED
            answer.lost(key) -> End.LOST
            else -> End.TAKEN
        }
    }

    /** What an edit of [key] goes over that was made on a screen that drew [drawn] there, with [mark]. */
    fun over(key: String, drawn: Seen, mark: UserData.Mark): Over {
        val writes = writes(key)
        val upto = rows.find { it.mutationId == mark.newest }?.seq ?: 0
        val shown = writes.find { it.id == mark.by[key] }
        var over = if (shown == null || shown.stands) Over(drawn, shown?.id) else Over(under(key, shown), null)
        // Queued since the drawing, or sent again since: a changed epoch lays over the cache again what was settled (D24).
        val since = writes.filter { it.seq > (shown?.seq ?: 0) && (it.seq > upto || it.laidOver) }
        since.forEachIndexed { at, write ->
            if (!write.stands) return@forEachIndexed
            // The write that put there what this one went over is the one stood on, or it is another way to an equal value.
            val writer = since.take(at).lastOrNull { it.stands && it.seq > upto && it.to == write.from }
            val goesOver = write.from == over.value && (writer == null || writer.id == over.by)
            // One that waits behind writes the Hub refused goes over what those did.
            val without = if (write.end == End.WAITS) under(key, write) else write.from
            if (goesOver || (without != write.from && without == over.value)) over = Over(write.to, write.id)
        }
        val last = (listOfNotNull(shown).filter { !campuslife.android.data.Mutants.on("drawn-one-not-counted") } + since).lastOrNull { it.end != End.REFUSED || campuslife.android.data.Mutants.on("refused-counts") }
        return Over(over.value, over.by, beyond = last != null && last.id != over.by && !campuslife.android.data.Mutants.on("never-beyond") && (last.end == End.LOST || !campuslife.android.data.Mutants.on("only-one-lost-already")))
    }

    /** What [write] went over, and what that went over in turn as long as the Hub refused it: what is there without them. */
    private fun under(key: String, write: Write): Seen {
        var at = write
        while (true) {
            val before = writes(key).lastOrNull { it.seq < at.seq && it.to == at.from }
            if (before == null || before.end != End.REFUSED) return at.from
            at = before
        }
    }

    /** Whether the value the write [id] set at [key] is what the Hub has, or will as far as this device knows. */
    fun stands(id: String, key: String): Boolean = writes(key).any { it.id == id && it.stands }

    /**
     * What taking back [made] at [key] goes over, and what it puts back: what the write went over, or, when that was a write
     * of this device that does not stand, what is there without it. Null when the write itself does not stand.
     */
    fun back(made: UserData.Wrote, key: String): Pair<Seen, Seen>? {
        val write = writes(key).find { it.id == made.mutationId }?.takeIf { it.stands } ?: return null
        val over = made.over ?: return write.to to under(key, write)
        val below = writes(key).find { it.id == over[key] }
        return write.to to if (below == null || below.stands) write.from else under(key, below)
    }

    private fun <T> read(id: String, body: () -> T): T = try {
        body()
    } catch (unreadable: IllegalArgumentException) {
        throw IllegalStateException("the mutation $id does not read", unreadable)
    }

    companion object {
        private val UNANSWERED = setOf(TransferState.HELD.column, TransferState.PENDING.column)
        private val LAID_OVER = UNANSWERED + setOf(TransferState.ACKED.column, TransferState.PULLING.column)

        /** The canonical form of [value] at [key], as [heldAs] names it: what a screen drew or an edit sets. */
        fun seenOf(entity: MutableEntity, key: String, value: JsonElement): Seen = heldAs(entity, key, value.canonical())

        /** [value] of [key] as a patch names what it goes over, its text as it is held: an x-text column by its hash. */
        fun heldAs(entity: MutableEntity, key: String, value: JsonElement): Seen {
            if (key !in textColumns[entity].orEmpty()) return Seen.Value(value.withExactNumbers())
            return Seen.TextHash((value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::textHash))
        }
    }
}
