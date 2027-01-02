package campuslife.owner

/**
 * Takes what a commit changes apart into requests, each of which makes a tree on top of the one before (backup/README.md). A
 * request that did not come through is made half as long, and once some have, they grow back.
 */
class Bundles(changes: Map<String, ByteArray?>) {
    private val left = ArrayDeque(changes.entries.map { it.toPair() })
    private var entries = BackupShape.TREE_ENTRIES
    private var bytes = BackupShape.TREE_BYTES
    private var through = 0

    /** What the next request holds; null when everything went. A text that is longer than a request may be goes alone. */
    fun next(): List<Pair<String, ByteArray?>>? {
        var size = 0
        return left.withIndex().takeWhile { (at, change) ->
            size += change.second.length
            at == 0 || at < entries && size <= bytes
        }.map { it.value }.ifEmpty { null }
    }

    /** What [next] gave is in a tree. */
    fun went() {
        repeat(next().orEmpty().size) { left.removeFirst() }
        if (++through < ENOUGH) return
        through = 0
        entries = (entries * 2).coerceAtMost(BackupShape.TREE_ENTRIES)
        bytes = (bytes * 2).coerceAtMost(BackupShape.TREE_BYTES)
    }

    /** What [next] gave was too much for one request. False when it is a single change, which cannot be less. */
    fun halve(): Boolean {
        val whole = next().orEmpty()
        through = 0
        if (whole.size < 2) return false
        entries = whole.size / 2
        // What goes has no length, and says nothing of how much text may come after it.
        if (whole.take(entries).any { it.second.length > 0 }) bytes = whole.sumOf { it.second.length } / 2
        return true
    }

    private val ByteArray?.length: Int get() = this?.size ?: 0

    private companion object {
        /** How many requests come through before the next may be longer. */
        const val ENOUGH = 4
    }
}
