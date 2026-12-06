package campuslife.android.data

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.SyncStoreTest.MovingClock
import campuslife.wire.Change
import campuslife.wire.ChangesPage
import campuslife.wire.EntityName
import campuslife.wire.wireJson
import java.io.File
import java.time.Instant
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The copies fetched from the Hub follow the feed (#76 decision 5): what the store does to hub-copies/. */
@RunWith(AndroidJUnit4::class)
class HubCopiesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val clock = MovingClock(Instant.parse("2026-03-02T01:00:00.123Z"))
    private lateinit var copiesDir: File
    private lateinit var db: CampusLifeDatabase
    private lateinit var sync: SyncStore
    private var rev = 0L

    @Before
    fun open() {
        copiesDir = File(folder.root, "hub-copies").apply { mkdirs() }
        db = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build()
        sync = SyncStore(db, BlobFiles(folder.newFolder("blobs")), clock, HubCopies(copiesDir, clock))
        sync.knowHub(HUB_ID, EPOCH)
        for (name in listOf(ORIGINAL, RENDITION, PURGED, "$PURGED.part", "$ORIGINAL.part")) File(copiesDir, name).writeBytes(ByteArray(3))
    }

    @After
    fun close() = db.close()

    private fun held(): Set<String> = copiesDir.list().orEmpty().toSet()

    private fun page(vararg changes: Change, hasMore: Boolean = false, epoch: String = EPOCH) =
        ChangesPage(HUB_ID, epoch, changes.toList(), nextSince = rev, hasMore = hasMore)

    private fun row(entity: EntityName, id: String, data: String) = Change(entity, id, ++rev, false, json(data))

    private fun gone(entity: EntityName, id: String) = Change(entity, id, ++rev, true)

    private fun json(text: String): JsonObject = wireJson.parseToJsonElement(text).jsonObject

    private val attachment = row(
        EntityName.ATTACHMENT,
        ATTACHMENT,
        """{"id": "$ATTACHMENT", "capture_id": "$CAPTURE", "blob_sha256": "$ORIGINAL", "role": "file", "cloud_policy": "local_only"}""",
    )

    private val rendition = row(
        EntityName.ARTIFACT,
        ARTIFACT,
        """{"id": "$ARTIFACT", "artifact_type": "rendition", "subject_ref": "blob:$ORIGINAL", "job_key": "${"33".repeat(32)}",
           "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["$ORIGINAL"], "content_blob": "$RENDITION",
           "created_at": "2026-03-02T01:00:00.000Z"}""",
    )

    /** An Artifact that names [PURGED] as an input only: it opens nothing of it. */
    private val extraction = row(
        EntityName.ARTIFACT,
        "00000000-0000-4000-8000-000000000032",
        """{"id": "00000000-0000-4000-8000-000000000032", "artifact_type": "extraction", "subject_ref": "blob:$PURGED",
           "job_key": "${"34".repeat(32)}", "pipeline_version": "pdf-1", "input_hashes": ["$PURGED"],
           "content_blob": "${"35".repeat(32)}", "created_at": "2026-03-02T01:00:00.000Z"}""",
    )

    @Test
    fun `a whole pull drops the copies and parts of Blobs no cached Attachment or Artifact opens`() {
        sync.applyPage(page(attachment, rendition, extraction))

        assertEquals(setOf(ORIGINAL, RENDITION, "$ORIGINAL.part"), held())
    }

    @Test
    fun `a purge reaches the copies with the pull that brings its tombstones`() {
        sync.applyPage(page(attachment, rendition))
        sync.applyPage(page(gone(EntityName.ARTIFACT, ARTIFACT)))

        assertEquals(setOf(ORIGINAL, "$ORIGINAL.part"), held())
    }

    @Test
    fun `a page with more to come leaves every copy`() {
        sync.applyPage(page(hasMore = true))

        assertEquals(setOf(ORIGINAL, RENDITION, PURGED, "$PURGED.part", "$ORIGINAL.part"), held())
    }

    @Test
    fun `an epoch change leaves every copy, and the whole pull from 0 under the new epoch decides`() {
        sync.applyPage(page(attachment, rendition))
        sync.epochChanged(EPOCH_2)

        assertEquals(setOf(ORIGINAL, RENDITION, "$ORIGINAL.part"), held())

        rev = 0
        sync.applyPage(page(attachment, epoch = EPOCH_2, hasMore = true))
        assertEquals(setOf(ORIGINAL, RENDITION, "$ORIGINAL.part"), held())
        sync.applyPage(page(epoch = EPOCH_2))
        assertEquals(setOf(ORIGINAL, "$ORIGINAL.part"), held())
    }

    @Test
    fun `a cached row this build cannot read keeps the copies it names`() {
        val unreadableAttachment = row(EntityName.ATTACHMENT, ATTACHMENT, """{"id": "$ATTACHMENT", "blob_sha256": "$ORIGINAL"}""")
        val unreadableArtifact = row(EntityName.ARTIFACT, ARTIFACT, """{"id": "$ARTIFACT", "content_blob": "$RENDITION"}""")

        sync.applyPage(page(unreadableAttachment, unreadableArtifact))

        assertEquals(setOf(ORIGINAL, RENDITION, "$ORIGINAL.part"), held())
    }

    @Test
    fun `a cached row whose time is in another form keeps the copies it names, and the pull does not throw`() {
        val attachmentOtherTime = row(
            EntityName.ATTACHMENT,
            ATTACHMENT,
            """{"id": "$ATTACHMENT", "capture_id": "$CAPTURE", "blob_sha256": "$ORIGINAL", "role": "file", "cloud_policy": "local_only",
               "captured_at": "2026-03-02T01:00:00Z"}""",
        )
        val renditionOtherTime = row(
            EntityName.ARTIFACT,
            ARTIFACT,
            """{"id": "$ARTIFACT", "artifact_type": "rendition", "subject_ref": "blob:$ORIGINAL", "job_key": "${"33".repeat(32)}",
               "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["$ORIGINAL"], "content_blob": "$RENDITION",
               "created_at": "2026-03-02T01:00:00Z"}""",
        )

        sync.applyPage(page(attachmentOtherTime, renditionOtherTime))

        assertEquals(setOf(ORIGINAL, RENDITION, "$ORIGINAL.part"), held())
    }

    @Test
    fun `a whole pull with no copies here reads no rows to prune by`() {
        val asked = mutableListOf<String>()
        val watched = Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries()
            .setQueryCallback({ sql, _ -> synchronized(asked) { asked += sql } }, Runnable::run)
            .build()
        try {
            val store = SyncStore(watched, BlobFiles(folder.newFolder("blobs-2")), clock, HubCopies(folder.newFolder("empty"), clock))
            store.knowHub(HUB_ID, EPOCH)

            store.applyPage(page(attachment, rendition))

            synchronized(asked) {
                assertTrue(asked.any { "entity_cache" in it })
                assertEquals(emptyList<String>(), asked.filter { "entity IN" in it })
            }
        } finally {
            watched.close()
        }
    }

    @Test
    fun `moving to another Hub empties the copies`() {
        sync.applyPage(page(attachment, rendition))

        sync.changeHub()

        assertEquals(emptySet<String>(), held())
    }

    private companion object {
        const val HUB_ID = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b"
        const val EPOCH = "0d9c8b7a-6f5e-4d3c-8b2a-1f0e9d8c7b6a"
        const val EPOCH_2 = "1e2d3c4b-5a69-4788-9a0b-c1d2e3f4a5b6"
        const val CAPTURE = "00000000-0000-4000-8000-000000000011"
        const val ATTACHMENT = "00000000-0000-4000-8000-000000000021"
        const val ARTIFACT = "00000000-0000-4000-8000-000000000031"
        val ORIGINAL = "11".repeat(32)
        val RENDITION = "31".repeat(32)
        val PURGED = "12".repeat(32)
    }
}
