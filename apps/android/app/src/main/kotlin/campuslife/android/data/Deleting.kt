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
import java.time.Instant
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

    /** What the search read of the rows and what it found in them, held in memory while it is open. */
    SEARCH,

    /** What is typed on a note and not stored, in a file of its own ([Notes]). */
    NOTE_DRAFTS,

    /** What is half typed over an Item, in memory until the form ends and in what the system keeps of a screen put away. */
    FORMS,

    /** The alarms and the notifications that say the title of an Item. */
    NOTIFICATIONS,
}

/**
 * Deleting an original for good (D53), or a Capture with all that is in it, which [Thing.Words] name (D55). What may go, what goes
 * with it and what stays is asked of the rows here alone: a screen shows the [Plan] and gives back the one the user said yes to,
 * and what the rows say otherwise by then is asked about again.
 * [clear] empties a place that is not the [owner]'s.
 */
class Deleting(private val owner: OwnerDevice, private val clear: (Trace, Gone) -> Unit = { _, _ -> }) {
    private val db = owner.db

    /** What a purge takes: the [originals] by their sha256, and the Captures whose sound it is. */
    data class Gone(val originals: Set<String>, val recordings: Set<String>)

    /** An Item made of a Capture with the original in it, or citing it or a recording it is a part of. One that [mayHoldIt] may say what the original says. */
    data class Made(val id: String, val kind: ItemKind, val title: String, val isTrashed: Boolean, val isHeld: Boolean, val mayHoldIt: Boolean)

    /**
     * What goes and what the user has a say in: [made]; and what stays of what they may take for a part of it. What is of its own
     * Capture is told of the one the user sees it in, and there is none of an original without a record.
     */
    data class Plan(
        val originals: Set<String>,
        /** The Captures of the recordings that go whole. */
        val recordings: Set<String> = emptySet(),
        /** The recordings that lose a part of their sound and keep the rest, by when each was made; null when its row does not tell. */
        val cutRecordings: List<Instant?> = emptyList(),
        /** The Captures it was taken in with, whose rows stay. */
        val captures: Int = 0,
        /** The other Captures with the same bytes, which lose them too. */
        val alsoIn: Int = 0,
        /** The other files of its own Capture with the same bytes, which go too. */
        val twins: Int = 0,
        val made: List<Made> = emptyList(),
        /** The photos that stay of its own Capture, of a recording whose sound goes. */
        val photosStay: Int = 0,
        /** What else stays of its own Capture, its sound as one. */
        val othersStay: Int = 0,
        /** Whether what was typed or shared with it, a note or an address, stays. */
        val wordsStay: Boolean = false,
        /** The Capture that goes whole, with what was typed or shared in it; null when originals alone go. */
        val whole: String? = null,
        /** The photos and the files that go with [whole]. */
        val withPhotos: Int = 0,
        val withFiles: Int = 0,
        /** The files of [whole] whose bytes another Capture has too, where they stay. */
        val staysElsewhere: Int = 0,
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

    fun plan(thing: Thing): Answer = db.inTransaction { if (thing is Thing.Words) planOfWhole(thing) else planOfOriginal(thing) }

    private fun planOfWhole(thing: Thing.Words): Answer {
        val capture = thing.capture
        if (db.cache().get(EntityName.CAPTURE.value, capture) == null) return Answer.Gone
        val own = partsOf(thing)
        val elsewhere = attachments(blobs = own.mapTo(HashSet()) { it.blobSha256 }).filter { it.captureId != capture }.mapTo(HashSet()) { it.blobSha256 }
        val originals = own.mapTo(HashSet()) { it.blobSha256 } - elsewhere
        if (originals.any(db.captures()::hasBlob)) return Answer.Unfinished
        val recordings = own.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.mapTo(HashSet()) { it.captureId }
        return Answer.Ask(
            Plan(
                originals,
                recordings,
                // What is made of it has its words copied, whatever its files are.
                made = madeOf(own, originals + capture, setOf(capture), cut = emptyList()).map { it.copy(mayHoldIt = true) },
                whole = capture,
                withPhotos = own.count { it.role == AttachmentRole.PHOTO },
                withFiles = own.count { it.role != AttachmentRole.PHOTO && it.role != AttachmentRole.AUDIO_SEGMENT },
                staysElsewhere = own.count { it.blobSha256 in elsewhere },
            ),
        )
    }

    private fun planOfOriginal(thing: Thing): Answer {
        val own = partsOf(thing)
        val originals = own.mapTo(HashSet()) { it.blobSha256 }.ifEmpty { unnamed(thing) ?: return Answer.Gone }
        if (originals.any(db.captures()::hasBlob)) return Answer.Unfinished
        val all = attachments(blobs = originals)
        val captures = all.mapTo(HashSet()) { it.captureId }
        val here = own.mapTo(HashSet()) { it.captureId }
        val (sound, others) = attachments(captures = here).filter { it.blobSha256 !in originals }.partition { it.role == AttachmentRole.AUDIO_SEGMENT }
        val photos = if (thing is Thing.Sound) others.count { it.role == AttachmentRole.PHOTO } else 0
        val (cut, whole) = all.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.map { it.captureId }.distinct()
            .partition { recording -> soundOf(recording).any { it.blobSha256 !in originals } }
        return Answer.Ask(
            Plan(
                originals,
                recordings = whole.toSet(),
                cutRecordings = cut.map { capture(it)?.createdAt }.sortedWith(nullsLast()),
                captures = captures.size,
                alsoIn = (captures - here).size,
                twins = all.count { it.captureId in here } - own.size,
                made = madeOf(all, originals + whole, captures, cut),
                photosStay = photos,
                othersStay = others.size - photos + (if (sound.isEmpty()) 0 else 1),
                wordsStay = here.mapNotNull(::capture).any { it.userNote != null || it.url != null },
            ),
        )
    }

    /** Deletes what the user said yes to, [plan], and of the Items it names those of [together]; all of it or nothing. */
    fun delete(thing: Thing, plan: Plan, together: Set<String>): Outcome {
        plan(thing).let { if (it != Answer.Ask(plan)) return Outcome.Changed(it) }
        val gone = Gone(plan.originals, plan.recordings)
        // The bytes are stored: what is left of them where they came from goes first, or a start after a death would take it in anew.
        for (place in Trace.entries.filter { it < Trace.ROWS }) clear(place, gone)
        val purge = try {
            val first: OwnerDevice.Writing.() -> Unit = {
                val now = plan(thing)
                if (now != Answer.Ask(plan)) throw Otherwise(now)
                val (going, staying) = plan.made.partition { it.id in together && !it.isHeld }
                for (each in going) if (!each.isTrashed) apply(Delete(newId(), MutableEntity.ITEM, each.id))
                check(letGo(going.mapTo(HashSet()) { it.id }).size == going.size) { "an Item chosen to go stayed" }
                // With the Capture goes the way to its text, though another has the same.
                val shortened = if (plan.whole != null) evidencedBy(listOf("capture:${plan.whole}")) else madeOfWords(attachments(blobs = plan.originals))
                for (each in staying) if (each.id in shortened) noLongerWhole(each)
            }
            if (plan.whole == null) owner.purge(plan.originals, first) else owner.purgeCapture(plan.whole, first)
        } catch (changed: Otherwise) {
            return Outcome.Changed(changed.answer)
        }
        check(purge is Purge.Purged) { "the owner refused to delete $plan: $purge" }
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
        is Thing.Sound -> soundOf(thing.capture)
        is Thing.Words -> attachments(captures = setOf(thing.capture))
    }

    private fun soundOf(capture: String): List<Attachment> = attachments(captures = setOf(capture)).filter { it.role == AttachmentRole.AUDIO_SEGMENT }

    /** [thing] as an original that no row names ([UnnamedOriginals]); null when it is none, or there is none any more. */
    private fun unnamed(thing: Thing): Set<String>? =
        (thing as? Thing.File)?.entry?.attachment?.blobSha256?.takeIf { it == thing.id && owner.isUnnamed(it) }?.let(::setOf)

    private fun attachments(ids: Set<String> = emptySet(), captures: Set<String> = emptySet(), blobs: Set<String> = emptySet()): List<Attachment> =
        db.cache().attachmentsOf(ids, captures, blobs).map { wireJson.decodeFromString(Attachment.serializer(), it.data) }

    /**
     * The Items made of [captures], as [Review.makeItem] makes one, and those that cite one of their [files], one of [going], the
     * Blobs and the whole recordings, or a recording [cut]. Of a Capture only the text is copied into an Item, and what is cited
     * may be; of a recording that is cut most of it stays.
     */
    private fun madeOf(files: List<Attachment>, going: Set<String>, captures: Set<String>, cut: List<String>): List<Made> {
        val holding = madeOfWords(files) + evidencedBy(files.map { "attachment:${it.id}" }) + citing(going)
        val beside = evidencedBy(captures.map { "capture:$it" }) + citing(cut)
        val held = heldItems(db.cache().rowsOf(EntityName.CONFLICT_RECORD.value))
        return (holding + beside).sorted().chunked(IDS_PER_QUERY).flatMap { db.cache().rowsIn(EntityName.ITEM.value, it) }.map { row ->
            val item = json(row)
            Made(
                row.id,
                ItemKind(item.getValue("kind").jsonPrimitive.content),
                item.getValue("title").jsonPrimitive.content,
                isTrashed = item["deleted_at"] is JsonPrimitive,
                isHeld = row.id in held,
                mayHoldIt = row.id in holding,
            )
        }.sortedWith(compareBy({ it.title }, { it.id }))
    }

    /** The ids of the Items made of a Capture that has a text among [files]: the text was copied into them. */
    private fun madeOfWords(files: List<Attachment>): Set<String> =
        evidencedBy(files.filter { it.role == AttachmentRole.TEXT }.map { "capture:${it.captureId}" })

    private fun evidencedBy(ends: List<String>): Set<String> = ends.distinct().flatMap(db.cache()::relationsTo).map { it.split('|') }
        .filter { (from, type) -> type == RelationType.EVIDENCE.value && from.startsWith(ITEM) }
        .mapTo(HashSet()) { (from) -> from.removePrefix(ITEM) }

    /** The ids of the Items whose fields name one of [names], a Blob or the Capture of a recording. */
    private fun citing(names: Collection<String>): Set<String> = names.flatMap { db.cache().holding(EntityName.ITEM.value, it) }
        .filter { row -> json(row)["fields"].toString().let { fields -> names.any(fields::contains) } }
        .mapTo(HashSet()) { it.id }

    private fun capture(id: String): Capture? = db.cache().get(EntityName.CAPTURE.value, id)?.let { wireJson.decodeFromString(Capture.serializer(), it.data) }

    private fun json(row: CachedRow): JsonObject = wireJson.parseToJsonElement(row.data).jsonObject

    private companion object {
        const val ITEM = "item:"

        /** Under SQLite's least limit of bound variables, 999. */
        const val IDS_PER_QUERY = 500

        fun newId(): String = UUID.randomUUID().toString()
    }
}
