package campuslife.android.data

import android.util.Log
import campuslife.android.lectures.CitedRows
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.LectureCard
import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureList
import campuslife.android.lectures.LecturePhoto
import campuslife.android.lectures.LectureRecording
import campuslife.android.lectures.NoteVersion
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.wire.Artifact
import campuslife.wire.ArtifactType
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CaptureCommit
import campuslife.wire.EntityName
import campuslife.wire.ItemKind
import campuslife.wire.LectureSessionFields
import campuslife.wire.Locator
import campuslife.wire.MediaAnchor
import campuslife.wire.OriginType
import campuslife.wire.Recording
import campuslife.wire.RelationType
import campuslife.wire.currentArtifact
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * What "강의" shows (#179): the list from the Items alone, the page of a session from its own rows. [feed] is how much of
 * them is here, which on the owner is all. All of it is computed on [Dispatchers.IO].
 */
class Lectures(
    private val db: CampusLifeDatabase,
    private val items: UserData,
    private val feed: StateFlow<FeedRead> = MutableStateFlow(FeedRead.WHOLE),
) {
    private val shelf = MaterialShelf(db)

    fun observeList(): Flow<LectureList> = feed.over(items.observeItems()) { shown, read ->
        val titles = shown.filter { it.kind == ItemKind.COURSE }.associate { it.id to it.title }
        LectureList.of(shown.filter { it.kind == ItemKind.LECTURE_SESSION }.map(::lectureOf), titles, read)
    }.conflate().distinctUntilChanged().flowOn(Dispatchers.IO)

    fun observe(session: String): Flow<LectureDetail> {
        val ref = "$ITEM$session"
        return feed.over(
            combine(
                items.observeItem(session),
                db.cache().observeRelationsOf(ref).map { rowsOf(ref, it) },
                db.captures().observeHolding(ref).map { drafts -> drafts.any { it.records(ref) } },
                items.observeItems().map { shown -> shown.filter { it.kind == ItemKind.FLASHCARD }.associate { it.id to it.title } }.distinctUntilChanged(),
            ) { held, rows, unfinished, fronts ->
                { read: FeedRead -> detailOf(session, held, rows, unfinished, read, rows.cards.mapNotNull { id -> fronts[id]?.let { LectureCard(id, it) } }) }
            },
        ) { detail, read -> detail(read) }
            .conflate().distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    /**
     * What evidence at [locators], cited elsewhere than in a lecture's note, opens from (#236 decision 11): the files and
     * photos that are the Blobs cited, and whole recordings, of the Captures cited or with a part that is cited.
     */
    fun observeCited(locators: Set<Locator>): Flow<CitedRows> {
        val captures = locators.mapNotNull { ((it as? Locator.MediaTime)?.anchor as? MediaAnchor.Capture)?.id }
        val cited = db.cache().observeAttachmentsOf(ids = emptyList(), captures, locators.mapNotNull { it.blob })
        return feed.over(cited) { rows, read -> citedOf(locators, rows, read) }.conflate().distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    /** All that was taken in and is on this phone. */
    fun observeStock(): Flow<Stock> = db.cache().observeMaterialRows().map(::stockOf).conflate().distinctUntilChanged().flowOn(Dispatchers.IO)

    private fun stockOf(rows: List<CachedRow>): Stock {
        val attachments = rows.filter { it.entity == EntityName.ATTACHMENT.value }.mapNotNull { read(it, Attachment.serializer()) }
        val captures = capturesIn(rows.filter { it.entity == EntityName.CAPTURE.value })
        val sessions = items.items().filter { it.kind == ItemKind.LECTURE_SESSION }.associate { "$ITEM${it.id}" to lectureOf(it) }
        val tied = db.cache().abouts().map { it.split('|') }.filter { it.last() in sessions }.groupBy({ it.first() }) { sessions.getValue(it.last()) }
        val filled = attachments.mapTo(HashSet()) { it.captureId }
        val things = shelf.shelfOf(rows).map(Thing::File) +
            photosOf(attachments, captures).map(Thing::Photo) +
            recordingsOf(attachments, attachments, captures).map(Thing::Sound) +
            captures.values.filter { it.id !in filled }.mapNotNull(::wordsOf)
        val parts = attachments.groupBy { if (it.role == AttachmentRole.AUDIO_SEGMENT) it.captureId else it.id }
        val shownIn = things.associate { thing ->
            val refs = parts[thing.id].orEmpty().map { "$ATTACHMENT${it.id}" } + "$CAPTURE${thing.capture}"
            thing.id to refs.flatMap { tied[it].orEmpty() }.distinct()
        }.filterValues { it.isNotEmpty() }
        return Stock(things.sortedWith(compareByDescending<Thing, Instant?>(nullsFirst<Instant>()) { it.at }.thenBy { it.id }), shownIn, captures.keys)
    }

    /** What [capture], which has no file, says; null when it says nothing. */
    private fun wordsOf(capture: Capture): Thing.Words? = Thing.Words(capture).takeIf { it.text.isNotEmpty() }

    private fun citedOf(locators: Set<Locator>, rows: List<CachedRow>, read: FeedRead): CitedRows {
        val cited = rows.mapNotNull { read(it, Attachment.serializer()) }
        val captureRows = db.cache().rowsIn(EntityName.CAPTURE.value, cited.map { it.captureId }.distinct())
        val captures = capturesIn(captureRows)
        val artifactRows = artifactsOnFiles(cited)
        val recorded = cited.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.map { it.captureId }.distinct()
        val parts = db.cache().attachmentsOf(ids = emptyList(), recorded, blobs = emptyList()).mapNotNull { read(it, Attachment.serializer()) }
        return CitedRows(
            files = filesOf(rows, captureRows, artifactRows),
            photos = photosOf(cited, captures),
            recordings = recordingsOf(cited, parts, captures),
            read = read,
            of = locators,
        )
    }

    /** The owner the lectures are of; null while there is none. */
    fun observeHub(): Flow<String?> = db.owner().observeHubId()

    /** Whether [note] is gone from the rows ([purged]). */
    fun observePurged(note: NoteVersion): Flow<Boolean> = feed.purged(db.cache().observeHas(EntityName.ARTIFACT.value, note.id))

    /** The current transcript of the audio file [blob], as the cache changes, and how much of the feed that is of. */
    fun observeTranscript(blob: String): Flow<Pair<NoteVersion?, FeedRead>> {
        val ref = "$BLOB$blob"
        return feed.over(db.cache().observeArtifactsOf(item = "", listOf(ref))) { rows, read ->
            currentArtifact(artifacts(rows), ref, ArtifactType.TRANSCRIPT.value)?.let(::artifactOf)?.let(::versionOf) to read
        }.distinctUntilChanged().flowOn(Dispatchers.IO)
    }

    /** The content Blob of the current extraction of [blob]; off the main thread. */
    fun extractionOf(blob: String): String? =
        currentArtifact(artifacts(db.cache().artifactsOf(item = "", listOf("$BLOB$blob"))), "$BLOB$blob", ArtifactType.EXTRACTION.value)
            ?.let(::artifactOf)?.contentBlob

    /** The rows about a session: its notes, its files as the shelf lists them, and what else its Captures hold. */
    private class Rows(
        val notes: List<NoteVersion>,
        val current: NoteVersion?,
        val files: List<MaterialShelf.Entry>,
        val photos: List<LecturePhoto>,
        val recordings: List<LectureRecording>,
        val words: List<Thing.Words>,
        /** The Items about it, by their ids. */
        val cards: List<String>,
    )

    /**
     * The rows [relations] tie to the session [ref]. A photo and a recording are about it as session_inputs of the services has
     * them, by an about Relation of theirs or of their Capture; a file by any Relation of it, its Capture or its Blob, as
     * on the shelf of the iPad.
     */
    private fun rowsOf(ref: String, relations: List<String>): Rows {
        val ties = relations.mapNotNull { id -> id.split('|').takeIf { it.size == 3 } }
        val tied = ties.map { (from, _, to) -> if (from == ref) to else from }.toSet()
        val about = ties.filter { (_, type, to) -> type == RelationType.ABOUT.value && to == ref }.map { it.first() }.toSet()
        fun ends(kind: String) = tied.filter { it.startsWith(kind) }.map { it.removePrefix(kind) }

        val held = db.cache().attachmentsOf(ends(ATTACHMENT), ends(CAPTURE), ends(BLOB))
        val attachments = held.mapNotNull { read(it, Attachment.serializer()) }
            .filter { listOf("$ATTACHMENT${it.id}", "$CAPTURE${it.captureId}", "$BLOB${it.blobSha256}").any(tied::contains) }
        val captureRows = db.cache().rowsIn(EntityName.CAPTURE.value, (attachments.map { it.captureId } + ends(CAPTURE)).distinct())
        val captures = capturesIn(captureRows)
        val artifactRows = artifactsOnFiles(attachments, ref)
        val artifacts = artifacts(artifactRows)

        val inputs = attachments.filter { "$ATTACHMENT${it.id}" in about || "$CAPTURE${it.captureId}" in about }
        val kept = attachments.mapTo(HashSet()) { it.id }
        return Rows(
            notes = artifacts.mapNotNull(::artifactOf).filter { it.subjectRef == ref && it.artifactType == ArtifactType.LECTURE_NOTE }
                .sortedWith(compareByDescending<Artifact> { it.createdAt }.thenByDescending { it.id })
                .map(::versionOf),
            current = currentArtifact(artifacts, ref, ArtifactType.LECTURE_NOTE.value)?.let(::artifactOf)?.let(::versionOf),
            files = filesOf(held.filter { it.id in kept }, captureRows, artifactRows),
            photos = photosOf(inputs, captures),
            recordings = recordingsOf(inputs, attachments, captures),
            words = (captures.values - attachments.mapNotNullTo(HashSet()) { captures[it.captureId] }).filter { "$CAPTURE${it.id}" in about }
                .mapNotNull(::wordsOf).sortedWith(compareBy({ it.at }, { it.id })),
            cards = about.filter { it.startsWith(ITEM) }.map { it.removePrefix(ITEM) },
        )
    }

    private fun capturesIn(rows: List<CachedRow>): Map<String, Capture> = rows.mapNotNull { read(it, Capture.serializer()) }.associateBy { it.id }

    /** The Artifacts of the files among [attachments], and those about the Item [ref] when one is given. */
    private fun artifactsOnFiles(attachments: List<Attachment>, ref: String = ""): List<CachedRow> =
        db.cache().artifactsOf(ref, attachments.filter { it.role == AttachmentRole.FILE }.map { "$BLOB${it.blobSha256}" })

    /** The files among [attachments], as the shelf lists them. */
    private fun filesOf(attachments: List<CachedRow>, captures: List<CachedRow>, artifacts: List<CachedRow>): List<MaterialShelf.Entry> {
        val renditions = artifacts(artifacts).mapNotNull(::artifactOf).filter { it.artifactType == ArtifactType.RENDITION }.map { it.contentBlob }
        return shelf.shelfOf(attachments + captures + artifacts + db.cache().layersOn(renditions))
    }

    private fun photosOf(attachments: List<Attachment>, captures: Map<String, Capture>): List<LecturePhoto> =
        attachments.filter { it.role == AttachmentRole.PHOTO }
            .map { LecturePhoto(it.id, it.capturedAt ?: captures[it.captureId]?.createdAt, it.blobSha256, it.captureId, it.detectedMime) }
            .sortedWith(compareBy<LecturePhoto, Instant?>(nullsLast<Instant>()) { it.at }.thenBy { it.id })

    /** The recordings that the audio among [attachments] is of, each with those of its parts that [held] has. */
    private fun recordingsOf(attachments: List<Attachment>, held: List<Attachment>, captures: Map<String, Capture>): List<LectureRecording> =
        attachments.filter { it.role == AttachmentRole.AUDIO_SEGMENT }.map { it.captureId }.distinct()
            .map { id ->
                val capture = captures[id]
                // Without its Capture's row nothing tells how its parts follow each other; the row may still come.
                LectureRecording(id, capture?.createdAt, capture?.let { Recording.of(it, held) } ?: Recording(null, emptyMap()))
            }
            .sortedWith(compareBy<LectureRecording, Instant?>(nullsLast<Instant>()) { it.at }.thenBy { it.capture })

    private fun detailOf(session: String, held: UserData.Held, rows: Rows, unfinished: Boolean, read: FeedRead, cards: List<LectureCard>): LectureDetail {
        val item = held.item?.takeIf { it.kind == ItemKind.LECTURE_SESSION }
        val lecture = item?.let(::lectureOf)
        return LectureDetail(
            id = session,
            lecture = lecture,
            trashed = held.trashed,
            course = lecture?.courseId?.let(items::item)?.takeIf { it.kind == ItemKind.COURSE }?.title,
            current = rows.current,
            earlier = rows.notes.filter { it != rows.current },
            files = rows.files,
            photos = rows.photos,
            recordings = rows.recordings,
            words = rows.words,
            cards = cards.sortedWith(compareBy({ it.front }, { it.id })),
            unfinished = unfinished,
            read = read,
        )
    }

    private fun lectureOf(item: UserData.ItemView): Lecture {
        val fields = runCatching { item.typedFields() }.getOrNull() as? LectureSessionFields
        return Lecture(item.id, item.title, fields?.date?.date, fields?.courseId)
    }

    private fun versionOf(note: Artifact) = NoteVersion(note.id, note.contentBlob, note.createdAt)

    /** Whether this draft of a Capture is of a recording about [ref]. */
    private fun String.records(ref: String): Boolean =
        wireJson.decodeFromString(CaptureCommit.serializer(), this).let { it.origin.type == OriginType.RECORD && it.links.any { link -> link.to == ref } }

    private fun artifacts(rows: List<CachedRow>): List<JsonObject> =
        rows.mapNotNull { row -> runCatching { wireJson.parseToJsonElement(row.data).jsonObject }.getOrNull() }

    private fun artifactOf(json: JsonObject): Artifact? = runCatching { Artifact.read(json) }.getOrNull()

    private fun <T> read(row: CachedRow, serializer: KSerializer<T>): T? = try {
        wireJson.decodeFromString(serializer, row.data)
    } catch (unreadable: IllegalArgumentException) {
        Log.w(TAG, "a cached ${row.entity} ${row.id} cannot be read", unreadable)
        null
    }

    private companion object {
        const val TAG = "Lectures"
        const val ITEM = "item:"
        const val ATTACHMENT = "attachment:"
        const val CAPTURE = "capture:"
        const val BLOB = "blob:"
    }
}
