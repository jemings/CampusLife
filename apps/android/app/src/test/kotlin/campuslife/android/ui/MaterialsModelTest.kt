package campuslife.android.ui

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.data.MaterialShelf
import campuslife.android.sync.MaterialFiles.Opened
import campuslife.android.sync.MaterialFiles.Reason
import campuslife.android.ui.MaterialsModel.Purpose
import campuslife.android.ui.MaterialsModel.Step
import campuslife.android.ui.MaterialsModel.Subject
import campuslife.wire.Artifact
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.Jump
import campuslife.wire.Material
import campuslife.wire.wireJson
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * What "Hub의 자료" does with an open (#76 PR2): the step it shows, the reopen of a copy gone, an export that asks
 * where only once the bytes are here, a large Blob.
 */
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
    private val discarded = mutableListOf<Uri>()
    private var saving: (File) -> Unit = {}
    private lateinit var file: File

    @Before
    fun open() {
        store = ModelStore(Room.inMemoryDatabaseBuilder(context, CampusLifeDatabase::class.java).build())
        file = folder.newFile(PDF).apply { writeText("%PDF-1.7") }
        model = model()
    }

    @After
    fun close() = store.close()

    private fun model(scope: CoroutineScope = store.scope()) = MaterialsModel(
        shelf,
        open = { sha256, large ->
            asked += sha256 to large
            answers.removeFirstOrNull() ?: flowOf(Opened.Unavailable(Reason.OFFLINE))
        },
        save = { from, to ->
            saving(from)
            saved += from to to
        },
        discard = { discarded += it },
        scope = scope,
        named = { sha256 -> named[sha256] ?: MaterialShelf.Named(null, null) },
        held = { held },
        moves = MutableStateFlow(0),
        feed = feed,
    )

    /** Whether a row names the Blob shown, and how much of the feed is here. */
    private val held = MutableStateFlow(true)
    private val feed = MutableStateFlow(FeedRead.WHOLE)

    private fun turn(page: Int) = model.turned((step() as Step.Showing).attempt, page)

    /** What the cache knows of a cited Blob, by its sha256. */
    private val named = mutableMapOf(
        ORIGINAL to MaterialShelf.Named("1주차.pdf", Material.PDF),
        RENDITION to MaterialShelf.Named("과제.doc", Material.PDF),
    )

    private fun answer(vararg opened: Opened) {
        answers += flowOf(*opened)
    }

    private fun step() = model.session.value?.step

    @Test
    fun `viewing a PDF original fetches the Attachment's Blob and shows its copy`() {
        answer(Opened.Progress(0, 10), Opened.Ready(file))

        model.view(original)

        assertEquals(listOf(ORIGINAL to false), asked)
        assertEquals(MaterialsModel.Session(Subject.Shelved(original), Purpose.View, Step.Showing(file, 1)), model.session.value)
    }

    @Test
    fun `viewing a rendition fetches the rendition's PDF, not the original`() {
        answer(Opened.Ready(file))

        model.view(rendered)

        assertEquals(listOf(RENDITION to false), asked)
        assertEquals(Step.Showing(file, 1), step())
    }

    @Test
    fun `while the Blob comes, the step is its progress`() {
        answers += flow {
            emit(Opened.Progress(4, 10))
            awaitCancellation()
        }

        model.view(original)

        assertEquals(Step.Fetching(Opened.Progress(4, 10)), step())
    }

    @Test
    fun `each reason an open ends without a file is the step, as the open said it`() {
        for (reason in Reason.entries) {
            answer(Opened.Unavailable(reason))

            model.view(original)

            assertEquals(Step.Unavailable(reason), step())
        }
    }

    @Test
    fun `a copy the viewer finds gone is fetched again once, and a second loss is told, not looped`() {
        answer(Opened.Ready(file))
        answer(Opened.Progress(0, 10), Opened.Ready(file))
        model.view(original)

        model.lost()

        assertEquals(listOf(ORIGINAL to false, ORIGINAL to false), asked)
        assertEquals(Step.Showing(file, 2), step())

        model.lost()

        assertEquals(2, asked.size)
        assertEquals(Step.Unavailable(Reason.CLEARED), step())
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
        assertEquals(Step.Showing(file, 4), step())
    }

    @Test
    fun `the same copy opened again is a new step, so the viewer draws it again`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.view(original)
        val first = step()

        model.lost()

        assertNotEquals(first, step())
    }

    @Test
    fun `the page the viewer shows stays through a reopen, and a new open starts at the first`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.view(original)

        turn(7)
        model.lost()

        assertEquals(7, model.session.value?.page)

        model.view(rendered)

        assertEquals(0, model.session.value?.page)
    }

    @Test
    fun `a viewer that was given way to moves no page`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.view(original)
        val before = (step() as Step.Showing).attempt
        model.view(rendered)

        model.turned(before, 7)

        assertEquals(0, model.session.value?.page)
    }

    @Test
    fun `what the viewer shows is closed once the Hub purged it, and not while that is not known`() {
        answer(Opened.Ready(file))
        model.view(original)

        for (read in listOf(FeedRead.AGAIN, FeedRead.UNKNOWN)) {
            feed.value = read
            held.value = false
            assertEquals(Step.Showing(file, 1), step())
            held.value = true
        }
        feed.value = FeedRead.WHOLE
        assertEquals(Step.Showing(file, 1), step())

        held.value = false
        runBlocking { withTimeout(10_000) { model.session.first { it?.step == Step.Purged } } }
        assertEquals(Subject.Shelved(original), model.session.value?.subject)
    }

    /** The copy may still be on the phone, and what follows the purge may come to see only that the file shows, as before. */
    @Test
    fun `what is opened again just as the Hub's purge closed it is closed again`() {
        val threads = Held()
        try {
            model = model(store.scope(threads))
            answer(Opened.Ready(file))
            answer(Opened.Ready(file))
            model.view(original)
            threads.runAll()
            assertEquals(Step.Showing(file, 1), step())
            held.value = false
            while (step() != Step.Purged) assertTrue("the purge is not told of", threads.runLast())

            model.retry()
            while (step() != Step.Showing(file, 2)) assertTrue("it does not open again", threads.runLast())
            threads.runAll()

            assertEquals(Step.Purged, step())
        } finally {
            threads.release()
        }
    }

    /** The user asked for the file before it was purged, and what became of the save is still to be told. */
    @Test
    fun `an original on its way to where the user saves it is not taken by a purge`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.export(original)

        held.value = false
        assertEquals(Step.Choosing, step())
        model.chosen(original.attachment.id, TARGET)

        assertEquals(Step.Saved, step())
    }

    @Test
    fun `a large Blob on a metered network waits for the user's yes, then comes`() {
        answer(Opened.Large(80_000_000))
        answer(Opened.Ready(file))
        model.view(original)

        assertEquals(Step.Large(80_000_000), step())

        model.fetchLarge()

        assertEquals(listOf(ORIGINAL to false, ORIGINAL to true), asked)
        assertEquals(Step.Showing(file, 1), step())
    }

    @Test
    fun `after the user's yes, trying again and fetching again do not ask again`() {
        answer(Opened.Large(80_000_000))
        answer(Opened.Unavailable(Reason.OFFLINE))
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.view(original)
        model.fetchLarge()

        model.retry()
        model.lost()

        assertEquals(listOf(ORIGINAL to false, ORIGINAL to true, ORIGINAL to true, ORIGINAL to true), asked)
    }

    @Test
    fun `a new open asks again for a large Blob`() {
        answer(Opened.Large(80_000_000))
        answer(Opened.Ready(file))
        model.view(original)
        model.fetchLarge()

        model.view(original)

        assertEquals(ORIGINAL to false, asked.last())
    }

    @Test
    fun `an export fetches the original before it asks where, whatever opens for viewing`() {
        answer(Opened.Progress(1, 10), Opened.Ready(file))

        model.export(rendered)

        assertEquals(listOf(DOCX_SHA to false), asked)
        assertEquals(MaterialsModel.Session(Subject.Shelved(rendered), Purpose.Export, Step.Choosing), model.session.value)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `an export that cannot fetch the original says why and never asks where`() {
        answer(Opened.Unavailable(Reason.OFFLINE))

        model.export(unsupported)

        assertEquals(Step.Unavailable(Reason.OFFLINE), step())
        assertTrue(saved.isEmpty())
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `an export writes the copy where the user chose`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(listOf(file to TARGET), saved)
        assertEquals(Step.Saved, step())
        assertTrue(discarded.isEmpty())
    }

    /** Another open would drop the document the user chose, and nothing would say it was not saved. */
    @Test
    fun `an export under way is not ended by another open, and one that ended is`() {
        answer(Opened.Ready(file))
        model.export(unsupported)

        model.view(original)
        model.export(rendered)
        model.cite(Jump.Page(ORIGINAL, 2))

        assertEquals(MaterialsModel.Session(Subject.Shelved(unsupported), Purpose.Export, Step.Choosing), model.session.value)
        answer(Opened.Ready(file))
        model.chosen(unsupported.attachment.id, TARGET)
        assertEquals(Step.Saved, step())

        answer(Opened.Ready(file))
        model.view(original)
        assertEquals(Subject.Shelved(original), model.session.value?.subject)
    }

    /**
     * As a process begins again with a material open and its save answered: both read the shelf, then open. Threads meet
     * here by chance, so this tells of a gap between them in some of its turns only.
     */
    @Test
    fun `a material opened as the answer to its save comes does not stop the save`() {
        val written = AtomicInteger()
        val scope = store.scope(Dispatchers.IO)
        repeat(300) { turn ->
            val both = CyclicBarrier(2)
            val both10 = { both.await(10, TimeUnit.SECONDS) }
            val again = MaterialsModel(
                shelf = flow {
                    both10()
                    emit(listOf(original))
                },
                open = { _, _ -> flowOf(Opened.Ready(file)) },
                save = { _, _ -> written.incrementAndGet() },
                discard = {},
                scope = scope,
                named = { MaterialShelf.Named(null, null) },
                held = { flowOf(true) },
                moves = MutableStateFlow(0),
            )
            again.chosen(original.attachment.id, TARGET)
            both10()
            again.view(original)

            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (written.get() <= turn && System.nanoTime() < until) Thread.sleep(1)
            assertEquals("turn $turn", turn + 1, written.get())
        }
    }

    @Test
    fun `an export the user cancels in the picker ends with nothing written`() {
        answer(Opened.Ready(file))
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, null)

        assertNull(model.session.value)
        assertTrue(saved.isEmpty())
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `a write that fails drops the document it began and says it was not saved`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        saving = { throw IOException("the provider refused") }
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(Step.NotSaved, step())
        assertEquals(listOf(TARGET), discarded)
    }

    @Test
    fun `a provider that throws a runtime exception is a failed save, not a crash`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        saving = { throw SecurityException("no grant") }
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(Step.NotSaved, step())
        assertEquals(listOf(TARGET), discarded)
    }

    @Test
    fun `closing while the write runs either keeps the document or says it was not saved`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        saving = { model.close() }
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertTrue(
            "a document was deleted with nothing said: discarded=$discarded, step=${model.session.value?.step}",
            discarded.isEmpty() || model.session.value?.step == Step.NotSaved,
        )
    }

    @Test
    fun `a document written whole is kept even when the open is closed as the write ends`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        saving = { model.close() }
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(listOf(file to TARGET), saved)
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `closing while the original still comes for the write drops the empty document`() {
        answer(Opened.Ready(file))
        answers += flow<Opened> {
            emit(Opened.Progress(1, 10))
            awaitCancellation()
        }
        model.export(unsupported)
        model.chosen(unsupported.attachment.id, TARGET)

        model.close()

        assertTrue(saved.isEmpty())
        assertEquals(listOf(TARGET), discarded)
    }

    /** The system makes the document before the write is asked for, and the write waits for a thread. */
    @Test
    fun `a save closed before its write began leaves no empty document`() {
        val queued = LinkedBlockingQueue<Runnable>()
        val later = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued += block
            }
        }
        val run = { while (true) (queued.poll() ?: break).run() }
        val scope = CoroutineScope(SupervisorJob() + later)
        val slow = MaterialsModel(
            shelf,
            open = { _, _ -> flowOf(Opened.Ready(file)) },
            save = { from, to -> saved += from to to },
            discard = { discarded += it },
            scope = scope,
            named = { MaterialShelf.Named(null, null) },
            held = { held },
            moves = MutableStateFlow(0),
        )
        try {
            slow.export(original)
            run()
            assertEquals(Step.Choosing, slow.session.value?.step)

            slow.chosen(original.attachment.id, TARGET)
            slow.close()
            run()

            assertEquals(listOf(TARGET), discarded)
            assertEquals(emptyList<Pair<File, Uri>>(), saved)
        } finally {
            scope.cancel()
            run()
        }
    }

    @Test
    fun `an export's write never takes a yes the user did not give`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(DOCX_SHA to false, asked.last())
    }

    @Test
    fun `an export's write keeps the yes the user gave for that Blob`() {
        answer(Opened.Large(80_000_000))
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.export(unsupported)
        model.fetchLarge()

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(DOCX_SHA to true, asked.last())
        assertEquals(Step.Saved, step())
    }

    @Test
    fun `a write that meets a large Blob drops the document and asks`() {
        answer(Opened.Ready(file))
        answer(Opened.Large(80_000_000))
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(Step.Large(80_000_000), step())
        assertEquals(listOf(TARGET), discarded)
    }

    @Test
    fun `trying again after a failed save exports from the start`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        saving = { throw IOException("the provider refused") }
        model.export(unsupported)
        model.chosen(unsupported.attachment.id, TARGET)

        model.retry()

        assertEquals(Step.Choosing, step())
    }

    @Test
    fun `a save whose copy went before it was read fetches it again once`() {
        val gone = File(folder.root, "gone")
        answer(Opened.Ready(file))
        answer(Opened.Ready(gone))
        answer(Opened.Ready(file))
        saving = { from -> if (!from.exists()) throw FileNotFoundException(from.path) }
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(3, asked.size)
        assertEquals(listOf(file to TARGET), saved)
        assertEquals(Step.Saved, step())
        assertTrue(discarded.isEmpty())
    }

    @Test
    fun `a save whose copy goes twice is told as gone, not as a failed save`() {
        val gone = File(folder.root, "gone")
        answer(Opened.Ready(file))
        answer(Opened.Ready(gone))
        answer(Opened.Ready(gone))
        saving = { from -> if (!from.exists()) throw FileNotFoundException(from.path) }
        model.export(unsupported)

        model.chosen(unsupported.attachment.id, TARGET)

        assertEquals(3, asked.size)
        assertEquals(Step.Unavailable(Reason.CLEARED), step())
        assertTrue(saved.isEmpty())
        assertEquals(listOf(TARGET), discarded)
    }

    @Test
    fun `an export the process lost while the picker was open is written when the answer comes back`() {
        shelf.value = listOf(original, unsupported)
        answer(Opened.Ready(file))
        val after = model()

        after.chosen(unsupported.attachment.id, TARGET)

        runBlocking { withTimeout(10_000) { after.session.first { it?.step == Step.Saved } } }
        assertEquals(listOf(DOCX_SHA to false), asked)
        assertEquals(listOf(file to TARGET), saved)
        assertEquals(Subject.Shelved(unsupported), after.session.value?.subject)
    }

    @Test
    fun `an export whose material is gone when the answer comes back drops the document`() {
        shelf.value = listOf(original)
        val after = model()

        after.chosen(unsupported.attachment.id, TARGET)

        runBlocking { withTimeout(10_000) { while (discarded.isEmpty()) delay(10) } }
        assertEquals(listOf(TARGET), discarded)
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `an original the Hub has not identified can be exported`() {
        answer(Opened.Ready(file))

        model.export(identifying)

        assertEquals(listOf(IDENTIFYING_SHA to false), asked)
        assertEquals(Step.Choosing, step())
    }

    @Test
    fun `trying again repeats the open that failed`() {
        answer(Opened.Unavailable(Reason.OFFLINE))
        answer(Opened.Ready(file))
        model.view(rendered)

        model.retry()

        assertEquals(listOf(RENDITION to false, RENDITION to false), asked)
        assertEquals(Step.Showing(file, 1), step())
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

    @Test
    fun `a cited page opens the cited Blob itself, a rendition too, at that page`() {
        answer(Opened.Progress(0, 10), Opened.Ready(file))

        model.cite(Jump.Page(RENDITION, 6))

        assertEquals(listOf(RENDITION to false), asked)
        assertEquals(MaterialsModel.Session(Subject.Cited(RENDITION, "과제.doc", Material.PDF), Purpose.View, Step.Showing(file, 1), page = 6), model.session.value)
    }

    @Test
    fun `a cited page that comes large asks, and the yes fetches that Blob`() {
        answer(Opened.Large(80_000_000))
        answer(Opened.Ready(file))

        model.cite(Jump.Page(RENDITION, 2))
        assertEquals(Step.Large(80_000_000), step())
        model.fetchLarge()

        assertEquals(listOf(RENDITION to false, RENDITION to true), asked)
        assertEquals(Step.Showing(file, 1), step())
        assertEquals(2, model.session.value?.page)
    }

    @Test
    fun `a cited page gone from its copy is fetched again once, at the page the viewer was at`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        model.cite(Jump.Page(ORIGINAL, 3))
        turn(5)

        model.lost()

        assertEquals(listOf(ORIGINAL to false, ORIGINAL to false), asked)
        assertEquals(Step.Showing(file, 2), step())
        assertEquals(5, model.session.value?.page)
    }

    @Test
    fun `saving from a cited page saves the cited Blob itself`() {
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        answer(Opened.Ready(file))
        val cited = Subject.Cited(RENDITION, "과제.doc", Material.PDF)
        model.cite(Jump.Page(RENDITION, 0))

        model.export(cited)
        assertEquals(Step.Choosing, step())
        model.chosen(cited.key, TARGET)

        runBlocking { withTimeout(10_000) { model.session.first { it?.step == Step.Saved } } }
        assertEquals(listOf(RENDITION to false, RENDITION to false, RENDITION to false), asked)
        assertEquals(listOf(file to TARGET), saved)
    }

    @Test
    fun `a cited save the process lost while the picker was open is written when the answer comes back`() {
        answer(Opened.Ready(file))
        val after = model()

        after.chosen(Subject.Cited(RENDITION, "과제.doc").key, TARGET)

        runBlocking { withTimeout(10_000) { after.session.first { it?.step == Step.Saved } } }
        assertEquals(listOf(RENDITION to false), asked)
        assertEquals(listOf(file to TARGET), saved)
    }

    @Test
    fun `a cited page tapped before the shelf comes is still named, and typed, as the cache knows its Blob`() {
        answer(Opened.Ready(file))
        val before = MaterialsModel(
            MutableSharedFlow(),
            { sha256, large ->
                asked += sha256 to large
                answers.removeFirstOrNull() ?: flowOf(Opened.Unavailable(Reason.OFFLINE))
            },
            { _, _ -> },
            {},
            store.scope(),
            { named.getValue(it) },
            { flowOf(true) },
            MutableStateFlow(0),
        )

        before.cite(Jump.Page(RENDITION, 0))

        assertEquals(Subject.Cited(RENDITION, "과제.doc", Material.PDF), before.session.value?.subject)
    }

    @Test
    fun `a close while a cited Blob's name is read opens nothing`() {
        val reading = CountDownLatch(1)
        val go = CountDownLatch(1)
        val thread = Executors.newSingleThreadExecutor()
        val slow = MaterialsModel(shelf, { sha256, large ->
            asked += sha256 to large
            flowOf(Opened.Ready(file))
        }, { _, _ -> }, {}, store.scope(thread.asCoroutineDispatcher()), {
            reading.countDown()
            go.await()
            named.getValue(it)
        }, { flowOf(true) }, MutableStateFlow(0))
        try {
            slow.cite(Jump.Page(RENDITION, 0))
            reading.await()
            slow.close()
            go.countDown()
            // The read holds the model's one thread: a task after it runs once the read and what follows it ended.
            thread.submit {}.get(10, TimeUnit.SECONDS)

            assertNull(slow.session.value)
        } finally {
            thread.shutdownNow()
        }
    }

    @Test
    fun `a cited save picked up again after the process died still knows its name and type`() {
        answer(Opened.Unavailable(Reason.OFFLINE))
        answer(Opened.Ready(file))
        val target = Uri.parse("content://campuslife.test/documents/after-death")

        // A fresh model, as after the process died while the picker was open: only the saved key and document come back.
        model.chosen(Subject.Cited(RENDITION, "과제.doc", Material.PDF).key, target)
        model.retry()

        assertEquals(Step.Choosing, step())
        assertEquals(Subject.Cited(RENDITION, "과제.doc", Material.PDF), model.session.value?.subject)
    }

    private companion object {
        const val PDF = "copy.pdf"
        val ORIGINAL = "11".repeat(32)
        val DOCX_SHA = "12".repeat(32)
        val IDENTIFYING_SHA = "14".repeat(32)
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
                    ) as JsonObject,
                ),
            ),
        )

        val unsupported = MaterialShelf.Entry(
            attachment("00000000-0000-4000-8000-000000000023", DOCX_SHA, "text/plain", "메모.txt"),
            null,
            Material.Unsupported,
        )

        val identifying = MaterialShelf.Entry(
            attachment("00000000-0000-4000-8000-000000000024", IDENTIFYING_SHA, null, "스캔.bin"),
            null,
            Material.Identifying,
        )
    }
}
