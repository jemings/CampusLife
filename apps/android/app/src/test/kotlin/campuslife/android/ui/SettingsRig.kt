package campuslife.android.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import campuslife.android.data.BlobEvent
import campuslife.android.data.BlobFiles
import campuslife.android.data.HubCopies
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.CaptureOutbox
import campuslife.android.data.LocalCleanup
import campuslife.android.data.SyncStore
import campuslife.android.settings.LocalSettings
import campuslife.wire.AttachmentRole
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.CloudPolicy
import campuslife.wire.EntityName
import campuslife.wire.MutationOutcome
import campuslife.wire.MutationResult
import campuslife.wire.Origin
import campuslife.wire.OriginType
import java.io.File
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject

/** A settings model over an in-memory store whose captures the Hub committed, and in no backup yet. */
class SettingsRig(dir: File, secure: Boolean = true) : AutoCloseable {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = Clock.fixed(Instant.parse("2026-03-02T01:00:00.123Z"), ZoneOffset.UTC)
    val db: CampusLifeDatabase = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
    val files = BlobFiles(File(dir, "blobs").apply { mkdirs() })
    private val captures = CaptureOutbox(db, files, clock)
    private val copiesDir = File(dir, "hub-copies")
    private val copies = HubCopies(copiesDir, clock)
    private val sync = SyncStore(db, files, clock, copies).apply { knowHub(HUB_ID, EPOCH) }
    val settings = LocalSettings(context.getSharedPreferences("settings-rig", Context.MODE_PRIVATE))
    val model = SettingsModel(
        settings,
        LocalCleanup(db, files, clock) { settings.retentionDays },
        copies::clear,
        { secure },
        CoroutineScope(Dispatchers.Unconfined),
    )

    /** A copy of [sha256] fetched from the Hub to be opened. */
    fun copy(sha256: String): File = File(copiesDir.apply { mkdirs() }, sha256).apply { writeText("%PDF-1.7") }

    /** A capture of [content] the Hub applied, its pull done; returns the sha256 of its copy. */
    fun committed(content: String): String {
        val id = captures.open(Origin(OriginType.CAMERA))
        captures.addFile(id, content.byteInputStream(), CaptureOutbox.NewFile(AttachmentRole.PHOTO, CloudPolicy.LOCAL_ONLY))
        captures.seal(id)
        val attachment = db.captures().attachments(id).single()
        val sha256 = attachment.sha256
        sync.onUpload(sha256, BlobEvent.SESSION_OPENED)
        sync.onUpload(sha256, BlobEvent.HUB_HAS_BLOB)
        val commit = db.outbox().overlayOf("capture", id).single().mutationId
        sync.onResults(listOf(MutationResult(commit, MutationOutcome.APPLIED)))
        sync.beginPull()
        val rows = listOf(EntityName.CAPTURE to id, EntityName.ATTACHMENT to attachment.id)
            .map { (entity, rowId) -> Change(entity, rowId, 1, deleted = false, data = JsonObject(emptyMap())) }
        sync.applyPage(ChangesPage(HUB_ID, EPOCH, rows, nextSince = 1, hasMore = false))
        return sha256
    }

    /** The user paired with another Hub: what the Hub there was answered is kept apart as previous_hub (decision Q1). */
    fun movedHub() = sync.changeHub()

    override fun close() = db.close()

    private companion object {
        const val HUB_ID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
    }
}
