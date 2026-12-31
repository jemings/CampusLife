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
 * The Mutations this phone keeps of one row, in [rows], and from its patches what an edit goes over: its `seen` (D18, D39). An
 * edit begins at the value the screen drew and follows this phone's own writes since, as nobody else's value is in between; a
 * value another device wrote is never followed, so the owner answers with a conflict. A write that met one itself is not
 * followed either. An answer that cannot be read throws [IllegalStateException]: what stands is then not known.
 */
internal class OwnWrites(private val entity: MutableEntity, private val rows: List<OutboxRow>) {
    /**
     * What an edit goes over, and the write of this phone that put it there; null for a value it did not write. It is [passed]
     * when the last write of this phone is not gone over: another device's value came between, or won over it.
     */
    class Over(val value: Seen, val by: String?, val passed: Boolean = false)

    /** One patch, for one key it sets; it [stands] when it met no conflict there. */
    private class Write(val id: String, val seq: Long, val stands: Boolean, val from: Seen, val to: Seen)

    private val patches: List<Pair<OutboxRow, Patch>> by lazy(LazyThreadSafetyMode.NONE) {
        rows.mapNotNull { row -> (read(row.mutationId) { wireJson.decodeFromString(MutationSerializer, row.body) } as? Patch)?.let { row to it } }
    }

    private val byKey = HashMap<String, List<Write>>()

    private fun writes(key: String): List<Write> = byKey.getOrPut(key) {
        patches.mapNotNull { (row, patch) ->
            patch.set[key]?.let { entry ->
                val from = (entry.seen as? Seen.Value)?.let { seenOf(entity, key, it.from) } ?: entry.seen
                Write(row.mutationId, row.seq, stands(row, key), from, seenOf(entity, key, entry.to))
            }
        }
    }

    private fun stands(row: OutboxRow, key: String): Boolean {
        val answer = row.result?.let { read(row.mutationId) { wireJson.decodeFromString(MutationResult.serializer(), it) } }?.decided()
        return answer == null || (answer.result != MutationOutcome.REJECTED && !answer.lost(key))
    }

    /** What an edit of [key] goes over that was made on a screen that drew [drawn] there, with [mark]. */
    fun over(key: String, drawn: Seen, mark: UserData.Mark): Over {
        val upto = rows.find { it.mutationId == mark.newest }?.seq ?: 0
        var over = Over(drawn, null)
        val since = writes(key).filter { it.seq > upto }
        since.forEachIndexed { at, write ->
            if (!write.stands) return@forEachIndexed
            // The write that put there what this one went over is the one stood on, or it is another way to an equal value.
            val writer = since.take(at).lastOrNull { it.stands && it.to == write.from }
            if (write.from == over.value && (writer == null || writer.id == over.by)) over = Over(write.to, write.id)
        }
        return Over(over.value, over.by, passed = since.isNotEmpty() && since.last().id != over.by)
    }

    /** Whether the write [id] set [key], and met no conflict there. */
    fun stands(id: String, key: String): Boolean = writes(key).any { it.id == id && it.stands }

    /** What taking back the write [id] at [key] goes over, and what it puts back; null when the write does not stand. */
    fun back(id: String, key: String): Pair<Seen, Seen>? = writes(key).find { it.id == id && it.stands }?.let { it.to to it.from }

    private fun <T> read(id: String, body: () -> T): T = try {
        body()
    } catch (unreadable: IllegalArgumentException) {
        throw IllegalStateException("the mutation $id does not read", unreadable)
    }

    companion object {
        /** The canonical form of [value] at [key], as [heldAs] names it: what a screen drew or an edit sets. */
        fun seenOf(entity: MutableEntity, key: String, value: JsonElement): Seen = heldAs(entity, key, value.canonical())

        /** [value] of [key] as a patch names what it goes over, its text as it is held: an x-text column by its hash. */
        fun heldAs(entity: MutableEntity, key: String, value: JsonElement): Seen {
            if (key !in textColumns[entity].orEmpty()) return Seen.Value(value.withExactNumbers())
            return Seen.TextHash((value as? JsonPrimitive)?.takeIf { it.isString }?.content?.let(::textHash))
        }
    }
}
