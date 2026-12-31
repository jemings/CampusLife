package campuslife.android.data

import campuslife.android.lectures.Thing
import campuslife.owner.Purge
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.Delete
import campuslife.wire.EntityName
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Patch
import campuslife.wire.RelationType
import campuslife.wire.Restore
import campuslife.wire.SetEntry
import campuslife.wire.wireJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID

/**
 * Every place the app puts the bytes of an original or words read from it in, one to each entry, in the order a purge empties them.
 * Its test (EveryTraceTest) goes through the same list: a place added here has to be emptied by the one and looked into by the
 * other, or neither compiles.
 */
enum class Trace {
    /** The folder a recording is written in, when it could not be deleted as the recording was sealed. */
    RECORDING_FOLDER,

    /** The folder the camera writes a photo in, when it could not be deleted as the photo was stored. */
    PHOTO_FOLDER,

    /** The rows: an Attachment with the name of its file, and the Items the words were copied into. */
    ROWS,

    /** What the Mutations that wrote those rows say. */
    OUTBOX,

    /** The file in "blobs", and the part of a copy that a process which died left there. */
    FILE,

    /** Rows as they were, in the free space of the database's file and in its -wal. */
    DATABASE_FILE,

    /** The excerpts of originals the cards of "Inbox" and "카드 복습" showed. */
    EXCERPTS,

    /** The alarms and the notifications that say the title of an Item. */
    NOTIFICATIONS,
}

/**
 * Deleting an original for good (D53). What may go, what goes with it and what stays is asked of the rows here alone: a screen
 * shows the [Plan] and gives back the one the user said yes to, and what the rows say otherwise by then is asked about again.
 * [clear] empties a place that is not the [owner]'s.
 */
class Deleting(private val owner: OwnerDevice, private val clear: (Trace, Gone) -> Unit = { _, _ -> }) {
    private val db = owner.db

    /** What a purge takes: the [originals] by their sha256, and the Captures whose sound it is. */
    data class Gone(val originals: Set<String>, val recordings: Set<String>)

    /** An Item made of the original, which may hold its words. */
    data class Made(val id: String, val kind: ItemKind, val title: String, val isTrashed: Boolean, val isHeld: Boolean)

    /** What goes and what the user has a say in: [made]; and what stays of what they may take for a part of it. */
    data class Plan(
        val originals: Set<String>,
        val recordings: Set<String> = emptySet(),
        /** The Captures it was taken in with, whose rows stay. */
        val captures: Int = 0,
        /** The other places the same bytes were taken in, which lose them too. */
        val alsoIn: Int = 0,
        val made: List<Made> = emptyList(),
        val photosStay: Int = 0,
        /** Whether what was typed or shared with it, a note or an address, stays. */
        val wordsStay: Boolean = false,
    )

    /** What there is to say to a wish to delete a [Thing]. */
    sealed interface Answer {
        data class Ask(val plan: Plan) : Answer

        /** A recording still going on, or not stored yet, holds it too. */
        data object Unfinished : Answer

        data object Gone : Answer
    }

    sealed interface Outcome {
        /** [filesLeft] when the rows are gone and a file could not be deleted; the next look tries again ([OwnerDevice.look]). */
        data class Deleted(val filesLeft: Boolean) : Outcome

        /** Nothing was deleted: by now the answer is [answer]. */
        data class Changed(val answer: Answer) : Outcome
    }

    /** Ends the transaction it is thrown in. */
    private class Otherwise(val answer: Answer) : RuntimeException()

    fun plan(thing: Thing): Answer = db.inTransaction {
        val own = partsOf(thing)
        val originals = own.mapTo(HashSet()) { it.blobSha256 }.ifEmpty { unnamed(thing) ?: return@inTransaction Answer.Gone }
        if (originals.any(db.captures()::hasBlob)) return@inTransaction Answer.Unfinished
        val all = attachments(blobs = originals)
        val captures = all.mapTo(HashSet()) { it.captureId }
        val inThese = attachments(captures = captures)
        Answer.Ask(
            Plan(
                originals,
                recordings = all.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.mapTo(HashSet()) { it.captureId },
                captures = captures.size,
                alsoIn = (all.map { it.id } - own.map { it.id }.toSet()).size,
                made = madeOf(all, originals),
                photosStay = if (thing is Thing.Sound) inThese.count { it.role == AttachmentRole.PHOTO && it.blobSha256 !in originals } else 0,
                wordsStay = captures.any { db.cache().get(EntityName.CAPTURE.value, it)?.let(::saysWords) == true },
            ),
        )
    }

    /** Deletes what the user said yes to, [plan], and of the Items it names those of [together]; all of it or nothing. */
    fun delete(thing: Thing, plan: Plan, together: Set<String>): Outcome {
        val gone = Gone(plan.originals, plan.recordings)
        // The bytes are stored: what is left of them where they came from goes first, or a start after a death would take it in anew.
        for (place in Trace.entries.filter { it < Trace.ROWS }) clear(place, gone)
        val purge = try {
            owner.purge(plan.originals) {
                val now = plan(thing)
                if (now != Answer.Ask(plan)) throw Otherwise(now)
                val (going, staying) = plan.made.partition { it.id in together && !it.isHeld }
                for (each in going) if (!each.isTrashed) apply(Delete(newId(), MutableEntity.ITEM, each.id))
                check(letGo(going.mapTo(HashSet()) { it.id }).size == going.size) { "an Item chosen to go stayed" }
                if (attachments(blobs = plan.originals).any { it.role == AttachmentRole.TEXT }) for (each in staying) noLongerWhole(each)
            }
        } catch (changed: Otherwise) {
            return Outcome.Changed(changed.answer)
        }
        check(purge is Purge.Purged) { "the owner refused to delete ${plan.originals}: $purge" }
        for (place in Trace.entries.filter { it > Trace.DATABASE_FILE }) afterCommit { clear(place, gone) }
        return Outcome.Deleted(filesLeft = owner.holdsAny(plan.originals))
    }

    /** Has the shortened body of [item] say that the whole is gone. One in the trash comes out of it for that, and goes back. */
    private fun OwnerDevice.Writing.noLongerWhole(item: Made) {
        val row = wireJson.parseToJsonElement(db.cache().get(EntityName.ITEM.value, item.id)!!.data).jsonObject
        val before = row["body"] as? JsonPrimitive ?: return
        val after = withoutOriginal(before.content) ?: return
        if (item.isTrashed) apply(Restore(newId(), MutableEntity.ITEM, item.id))
        apply(Patch(newId(), MutableEntity.ITEM, item.id, mapOf("body" to SetEntry(OwnWrites.seenOf(MutableEntity.ITEM, "body", before), JsonPrimitive(after)))))
        if (item.isTrashed) apply(Delete(newId(), MutableEntity.ITEM, item.id))
    }

    /** The files that [thing] is, as the rows have them now. */
    private fun partsOf(thing: Thing): List<Attachment> = when (thing) {
        is Thing.File, is Thing.Photo -> attachments(ids = setOf(thing.id))
        is Thing.Sound -> attachments(captures = setOf(thing.capture)).filter { it.role == AttachmentRole.AUDIO_SEGMENT }
        is Thing.Words -> emptyList()
    }

    /** [thing] as an original that no row names ([UnnamedOriginals]); null when it is none, or there is none any more. */
    private fun unnamed(thing: Thing): Set<String>? =
        (thing as? Thing.File)?.entry?.attachment?.blobSha256?.takeIf { it == thing.id && owner.isUnnamed(it) }?.let(::setOf)

    private fun attachments(ids: Set<String> = emptySet(), captures: Set<String> = emptySet(), blobs: Set<String> = emptySet()): List<Attachment> =
        db.cache().attachmentsOf(ids, captures, blobs).map { wireJson.decodeFromString(Attachment.serializer(), it.data) }

    /** The Items made of the Captures of [files], as [Review.makeItem] makes one, and those that cite one of [originals], as a card does. */
    private fun madeOf(files: List<Attachment>, originals: Set<String>): List<Made> {
        val ends = files.flatMapTo(HashSet()) { listOf("capture:${it.captureId}", "attachment:${it.id}") }
        val evidenced = ends.flatMap(db.cache()::relationsTo).map { it.split('|') }
            .filter { (from, type) -> type == RelationType.EVIDENCE.value && from.startsWith(ITEM) }
            .map { (from) -> from.removePrefix(ITEM) }
        val sounds = files.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.map { it.captureId }
        val citing = (originals + sounds).flatMap { db.cache().holding(EntityName.ITEM.value, it) }
            .filter { row -> json(row)["fields"].toString().let { fields -> (originals + sounds).any(fields::contains) } }
            .map { it.id }
        val held = heldItems(db.cache().rowsOf(EntityName.CONFLICT_RECORD.value))
        return (evidenced + citing).distinct().sorted().chunked(IDS_PER_QUERY).flatMap { db.cache().rowsIn(EntityName.ITEM.value, it) }.map { row ->
            val item = json(row)
            Made(
                row.id,
                ItemKind(item.getValue("kind").jsonPrimitive.content),
                item.getValue("title").jsonPrimitive.content,
                isTrashed = item["deleted_at"] is JsonPrimitive,
                isHeld = row.id in held,
            )
        }.sortedWith(compareBy({ it.title }, { it.id }))
    }

    private fun saysWords(row: CachedRow): Boolean = wireJson.decodeFromString(Capture.serializer(), row.data).let { it.userNote != null || it.url != null }

    private fun json(row: CachedRow): JsonObject = wireJson.parseToJsonElement(row.data).jsonObject

    private companion object {
        const val ITEM = "item:"

        /** Under SQLite's least limit of bound variables, 999. */
        const val IDS_PER_QUERY = 500

        fun newId(): String = UUID.randomUUID().toString()
    }
}
