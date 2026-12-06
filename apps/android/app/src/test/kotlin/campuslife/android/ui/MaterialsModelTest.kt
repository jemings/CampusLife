package campuslife.android.ui

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Step
import campuslife.wire.Artifact
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Material
import campuslife.wire.wireJson
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** What "Hub의 자료" does with an open (#76 PR2): the step it shows, the reopen of a copy gone, a save, a large Blob. */
@RunWith(AndroidJUnit4::class)
class MaterialsModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var store: ModelStore
    private lateinit var model: MaterialsModel
    private val shelf = MutableStateFlow<List<MaterialShelf.Entry>>(emptyList())
    private val asked = mutableListOf<Pair<String, Boolean>>()
    private val answers = ArrayDeque<Flow<Opened>>()
    private val saved = mutableListOf<Pair<File, Uri>>()
    private var saving: (File) -> Unit = {}
    private lateinit var file: File

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).allowMainThreadQueries().build())
        file = folder.newFile(PDF).apply { writeText("%PDF-1.7") }
        model = MaterialsModel(
            shelf,
            open = { sha256, large ->
                asked += sha256 to large
                answers.removeFirstOrNull() ?: flowOf(Opened.Unavailable(Reason.OFFLINE))
            },
            save = { from, to ->
                saving(from)
                saved += from to to
            },
            scope = store.scope(),
        )
    }

    @After
    fun close() = store.close()

    private fun answer(vararg opened: Opened) {
        answers += flowOf(*opened)
    }

    @Test
    fun `viewing a PDF original fetches the Attachment's Blob and shows its copy`() {
        answer(Opened.Progress(0, 10), Opened.Ready(file))

        model.view(original)

        assertEquals(listOf(ORIGINAL to false), asked)
        assertEquals(MaterialsModel.Session(original, Purpose.View, Step.Showing(file)), model.session.value)
    }

    @Test
    fun `viewing a rendition fetches the rendition's PDF, not the original`() {
        answer(Opened.Ready(file))

        model.view(rendered)

        assertEquals(listOf(RENDITION to false), asked)
        assertEquals(Step.Showing(file), model.session.value?.step)
    }

    @Test
    fun `while the Blob comes, the step is its progress`() {
        answers += flow {
            emit(Opened.Progress(4, 10))
            awaitCancellation()
        }

        model.view(original)

        assertEquals(Step.Fetching(Opened.Progress(4, 10)), model.session.value?.step)
    }

    @Test
    fun `each reason an open ends without a file is the step, as the open said it`() {
        for (reason in Reason.entries) {
            answer(Opened.Unavailable(reason))

            model.view(original)

            assertEquals(Step.Unavailable(reason), model.session.value?.step)
        }
    }

    @Test
    fun `a copy the viewer finds gone is fetched again once, and a second loss is told, not looped`() {
        answer(Opened.Ready(file))
        answer(Opened.Progress(0, 10), Opened.Ready(file))
        model.view(original)

        model.lost()

        assertEquals(listOf(ORIGINAL to false, ORIGINAL to false), asked)
        assertEquals(Step.Showing(file), model.session.value?.step)

        model.lost()

        assertEquals(2, asked.size)
        assertEquals(Step.Unavailable(Reason.CLEARED), model.session.value?.step)
    }

    @Test
    fun `a new open gets its own refetch after an earlier open used one`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.view(original)
        model.lost()
        model.close()
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))

        model.view(original)
        model.lost()

        assertEquals(4, asked.size)
        assertEquals(Step.Showing(file), model.session.value?.step)
    }

    @Test
    fun `a save whose copy goes twice is told as gone, not as a failed save`() {
        val gone = File(folder.root, "gone")
        answer(Opened.Ready(gone))
        answer(Opened.Ready(gone))
        saving = { from -> if (!from.exists()) throw FileNotFoundException(from.path) }

        model.save(unsupported, TARGET)

        assertEquals(2, asked.size)
        assertEquals(Step.Unavailable(Reason.CLEARED), model.session.value?.step)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `a large Blob on a metered network waits for the user's yes, then comes`() {
        answer(Opened.Large(80_000_000))
        answer(Opened.Ready(file))
        model.view(original)

        assertEquals(Step.Large(80_000_000), model.session.value?.step)

        model.fetchLarge()

        assertEquals(listOf(ORIGINAL to false, ORIGINAL to true), asked)
        assertEquals(Step.Showing(file), model.session.value?.step)
    }

    @Test
    fun `saving fetches the original, whatever opens for viewing, and writes it where the user chose`() {
        answer(Opened.Ready(file))

        model.save(rendered, TARGET)

        assertEquals(listOf(DOCX_SHA to false), asked)
        assertEquals(listOf(file to TARGET), saved)
        assertEquals(MaterialsModel.Session(rendered, Purpose.Save(TARGET), Step.Saved), model.session.value)
    }

    @Test
    fun `a save that fails is told, and trying again saves`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        saving = { throw IOException("the provider refused") }
        model.save(unsupported, TARGET)

        assertEquals(Step.NotSaved, model.session.value?.step)

        saving = {}
        model.retry()

        assertEquals(Step.Saved, model.session.value?.step)
        assertEquals(listOf(file to TARGET), saved)
    }

    @Test
    fun `a save whose copy went before it was read fetches it again once`() {
        val gone = File(folder.root, "gone")
        answer(Opened.Ready(gone))
        answer(Opened.Ready(file))
        saving = { from -> if (!from.exists()) throw FileNotFoundException(from.path) }

        model.save(unsupported, TARGET)

        assertEquals(2, asked.size)
        assertEquals(listOf(file to TARGET), saved)
        assertEquals(Step.Saved, model.session.value?.step)
    }

    @Test
    fun `a save that cannot fetch the original says why`() {
        answer(Opened.Unavailable(Reason.NOT_ON_HUB))

        model.save(unsupported, TARGET)

        assertEquals(Step.Unavailable(Reason.NOT_ON_HUB), model.session.value?.step)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `trying again repeats the open that failed`() {
        answer(Opened.Unavailable(Reason.OFFLINE))
        answer(Opened.Ready(file))
        model.view(rendered)

        model.retry()

        assertEquals(listOf(RENDITION to false, RENDITION to false), asked)
        assertEquals(Step.Showing(file), model.session.value?.step)
    }

    @Test
    fun `closing stops the fetch and leaves no session`() {
        val stopped = CompletableDeferred<Unit>()
        answers += flow<Opened> {
            emit(Opened.Progress(1, 10))
            awaitCancellation()
        }.onCompletion { stopped.complete(Unit) }
        model.view(original)

        model.close()

        assertNull(model.session.value)
        runBlocking { withTimeout(10_000) { stopped.await() } }
    }

    @Test
    fun `the shelf the model shows is the store's`() {
        shelf.value = listOf(original, rendered)

        assertEquals(listOf(original, rendered), runBlocking { withTimeout(10_000) { model.entries.first { it.isNotEmpty() } } })
    }

    private companion object {
        const val PDF = "copy.pdf"
        val ORIGINAL = "11".repeat(32)
        val DOCX_SHA = "12".repeat(32)
        val RENDITION = "31".repeat(32)
        val TARGET: Uri = Uri.parse("content://campuslife.test/documents/saved")

        fun attachment(id: String, sha: String, detected: String?, name: String) = Attachment(
            id = id,
            captureId = "00000000-0000-4000-8000-000000000011",
            blobSha256 = sha,
            role = AttachmentRole.FILE,
            originalFilename = name,
            detectedMime = detected,
            cloudPolicy = CloudPolicy.LOCAL_ONLY,
        )

        val original = MaterialShelf.Entry(
            attachment("00000000-0000-4000-8000-000000000021", ORIGINAL, Material.PDF, "1주차.pdf"),
            null,
            Material.Original(ORIGINAL),
        )

        val rendered = MaterialShelf.Entry(
            attachment("00000000-0000-4000-8000-000000000022", DOCX_SHA, "application/msword", "과제.doc"),
            null,
            Material.Rendition(
                Artifact.read(
                    wireJson.parseToJsonElement(
                        """{"id": "00000000-0000-4000-8000-000000000031", "artifact_type": "rendition", "subject_ref": "blob:$DOCX_SHA",
                           "job_key": "${"33".repeat(32)}", "pipeline_version": "libreoffice-1_24.2", "input_hashes": ["$DOCX_SHA"],
                           "content_blob": "$RENDITION", "created_at": "2026-03-02T01:00:00.000Z"}""",
                    ) as kotlinx.serialization.json.JsonObject,
                ),
            ),
        )

        val unsupported = MaterialShelf.Entry(
            attachment("00000000-0000-4000-8000-000000000023", DOCX_SHA, "text/plain", "메모.txt"),
            null,
            Material.Unsupported,
        )
    }
}
