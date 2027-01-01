package campuslife.android.data

import campuslife.android.lectures.Thing
import campuslife.wire.CreateRelation
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.wireJson
import java.util.UUID
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Which lecture a [Thing] is of (#311): the about Relations between its rows and a LectureSession, written through [owner]. */
class Binding(private val owner: OwnerDevice, private val items: UserData) {
    private val db = owner.db

    /** What one [bind] changed, by the ids of the Relations. */
    data class Made(val gone: Set<String>, val come: Set<String>)

    /**
     * Has [thing] be of the lecture [session] and of no other, one in the trash included; of none when that is null. Whatever
     * else it is about stays. Null when it was so already. A recording takes along the photos taken in it that are of the same
     * lecture as it is.
     */
    fun bind(thing: Thing, session: String?): Made? = owner.write {
        if (session != null) require(items.item(session)?.kind == ItemKind.LECTURE_SESSION) { "$session is no lecture here" }
        val before = ties()
        val own = partsOf(thing, before)
        val whole = "$CAPTURE${thing.capture}"
        val after = before.filterNot { it.from in own || it.from == whole }.toMutableSet()
        // One tie of the whole Capture holds all in it: what is not moved keeps it as a tie of its own.
        for (tie in before.filter { it.from == whole && whole !in own }) partsIn(thing.capture).filterNot(own::contains).mapTo(after) { Tie(it, tie.to) }
        if (session != null) own.mapTo(after) { Tie(it, "$ITEM$session") }
        change(Made(gone = (before - after).ids(), come = (after - before).ids())).takeIf { it.gone.isNotEmpty() || it.come.isNotEmpty() }
    }

    /** Puts back what [made] changed; false, with nothing written, when one of those ties changed since. */
    fun takeBack(made: Made): Boolean = owner.write {
        val now = db.cache().abouts().toSet()
        if (!now.containsAll(made.come) || made.gone.any(now::contains)) return@write false
        change(Made(gone = made.come, come = made.gone))
        true
    }

    private data class Tie(val from: String, val to: String)

    private fun Collection<Tie>.ids(): Set<String> = mapTo(HashSet()) { "${it.from}|${RelationType.ABOUT.value}|${it.to}" }

    /** What is about a lecture, in the trash or not. */
    private fun ties(): Set<Tie> {
        val all = db.cache().abouts().map { it.split('|') }.map { Tie(it.first(), it.last()) }
        val lectures = db.cache().rowsIn(EntityName.ITEM.value, all.map { it.to.removePrefix(ITEM) }.distinct())
            .filter { wireJson.parseToJsonElement(it.data).jsonObject["kind"]?.jsonPrimitive?.content == ItemKind.LECTURE_SESSION.value }
            .mapTo(HashSet()) { "$ITEM${it.id}" }
        return all.filterTo(HashSet()) { it.to in lectures }
    }

    private fun attachmentsIn(capture: String): List<Pair<String, Boolean>> = db.cache().attachmentsOf(emptyList(), listOf(capture), emptyList()).map {
        val row = wireJson.parseToJsonElement(it.data).jsonObject
        "$ATTACHMENT${it.id}" to (row["role"]?.jsonPrimitive?.content == AUDIO)
    }

    private fun partsIn(capture: String): List<String> = attachmentsIn(capture).map { it.first }

    /** The refs that are [thing]. */
    private fun partsOf(thing: Thing, ties: Set<Tie>): Set<String> = when (thing) {
        is Thing.File, is Thing.Photo -> setOf("$ATTACHMENT${thing.id}")
        is Thing.Words -> setOf("$CAPTURE${thing.capture}")
        is Thing.Sound -> {
            fun of(ref: String) = ties.filter { it.from == ref }.map { it.to }.toSet()
            val held = attachmentsIn(thing.capture)
            val sound = held.filter { (_, audio) -> audio }.map { it.first }
            val here = sound.flatMap(::of).toSet()
            held.filter { (ref, audio) -> audio || of(ref) == here }.mapTo(HashSet()) { it.first }
        }
    }

    private fun OwnerDevice.Writing.change(made: Made): Made {
        for (id in made.gone) apply(Delete(UUID.randomUUID().toString(), MutableEntity.RELATION, id))
        for (id in made.come) {
            val (from, _, to) = id.split('|')
            apply(CreateRelation(UUID.randomUUID().toString(), id, RelationData(from, RelationType.ABOUT, to)))
        }
        return made
    }

    private companion object {
        const val ITEM = "item:"
        const val ATTACHMENT = "attachment:"
        const val CAPTURE = "capture:"
        const val AUDIO = "audio_segment"
    }
}
