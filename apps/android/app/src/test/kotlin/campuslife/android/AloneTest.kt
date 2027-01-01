package campuslife.android

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.MainActivity.Destination
import campuslife.android.campus.Campus
import campuslife.android.data.listed
import campuslife.android.play.Sounds
import campuslife.android.record.RecordingService
import campuslife.android.record.Recordings
import campuslife.android.record.mpeg4
import campuslife.android.record.unfinished
import campuslife.android.ui.AGENDA_CREATE
import campuslife.android.ui.CREATE_BODY
import campuslife.android.ui.CREATE_DATE
import campuslife.android.ui.CREATE_SAVE
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.HOME_RECORD
import campuslife.android.ui.INBOX_LIST
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.MaterialsModel
import campuslife.android.ui.PHOTO_TAG
import campuslife.android.ui.Photo
import campuslife.android.ui.QUICK_NOTE_TEXT
import campuslife.android.ui.RENAME_FIELD
import campuslife.android.ui.RENAME_SAVE
import campuslife.android.ui.ShareActivity
import campuslife.android.ui.THINGS_LIST
import campuslife.android.ui.photoOf
import campuslife.wire.CourseFields
import campuslife.wire.DISPLAY_ZONE
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.LocalTimeRule
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.fakes.RoboCursor
import org.robolectric.shadows.ShadowActivity
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

/**
 * The app on a new phone with nothing else: no computer, no account, no connection (#311). On the first day a lecture is recorded
 * with a photo in it, a note and a task are written, a card is reviewed, a text is shared by another app and a file is imported.
 * The process dies in the middle of a second recording, and the app opened again has all of it: both recordings play, the photo
 * of the lecture shows, the text is read, and the file is saved out as it came.
 *
 * All of this is pressed on the screens, except for what this runtime lacks or no screen offers yet. The test writes the sounds
 * of the microphone and the pictures of the camera, and puts the course and the card in the store.
 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = AppShellTest.FOLDED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AloneTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val sounds = Sounds()

    /** A picture of the board, 40 px wide and 30 high, and one of a notice on a wall, 20 px each way. */
    private val board = picture(40, 30)
    private val notice = picture(20, 20)

    @Test
    fun `the first day stays through the death of the process, and is played, seen and read`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        awaitUpkeep()
        val before = whose()

        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            store { Campus(app.graph.items).addCourse("자료구조", CourseFields(scheduleSlots = listOf(ALWAYS))) }
            record("앞 강의".toByteArray(), photo = board)
            photograph(notice)
            press(hasText(app.getString(R.string.home_note)))
            compose.onNode(hasTestTag(QUICK_NOTE_TEXT)).performTextInput("내일 휴강")
            press(hasText(app.getString(R.string.item_save)))
            waitFor(hasText(app.getString(R.string.capture_kept)))
            add("보고서")
            // No screen makes a card of nothing: they are made of a note.
            store { app.graph.items.create(ItemData(ItemKind.FLASHCARD, title = "스택은?", body = "나중에 넣은 것이 먼저 나옵니다.", fields = JsonObject(emptyMap()))) }
            review()
            share("동아리 모집, 3월 9일까지")
            import("강의계획서.pdf", SYLLABUS, screen)
            record("뒤 강의".toByteArray(), stopped = false)
        }
        startProcessAgain()

        assertEquals("another owner began", before, whose())
        val captures = store { app.graph.captures.listed() }
        assertEquals("$captures", 6, captures.size)
        assertTrue("a Capture is still open: $captures", captures.none { it.open })
        assertEquals(1, store { app.graph.db.cache().rowsOf("recall") }.size)
        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            compose.goTo(Destination.AGENDA)
            waitFor(hasText("보고서"))
            compose.goTo(Destination.CARDS)
            waitFor(hasText("오늘 복습할 카드가 없습니다.", substring = true))
            compose.goTo(Destination.INBOX)
            waitFor(hasText("내일 휴강"))
            compose.onNodeWithTag(INBOX_LIST).performScrollToNode(hasText("동아리 모집, 3월 9일까지"))
            compose.goTo(Destination.CAPTURE)
            bindNotice()
            compose.goTo(Destination.LECTURES)
            press(hasText("자료구조", substring = true))
            press(hasText(app.getString(R.string.lectures_to_materials)))
            assertEquals(setOf("앞 강의", "뒤 강의"), heard())
            assertEquals(setOf(40 to 30, 20 to 20), seen().toSet())
            assertArrayEquals(SYLLABUS, saved("강의계획서.pdf", screen))
        }
    }

    /** Its rows went with a damaged database, or the process died before it wrote them. */
    @Test
    fun `an original with no record is found in the settings, read there and saved, and stays`() {
        awaitUpkeep()
        val bytes = "동아리 회칙 초안".toByteArray()
        val original = File(app.filesDir, "${AppGraph.BLOBS}/${"5c".repeat(32)}").apply { parentFile!!.mkdirs() }.also { it.writeBytes(bytes) }

        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            compose.goTo(Destination.SETTINGS)
            press(hasText(app.getString(R.string.settings_unnamed_open)))
            press(hasContentDescription("5c5c5c5c", substring = true) and hasText(app.getString(R.string.materials_open)))
            waitFor(hasText("동아리 회칙 초안"))
            press(hasText(app.getString(R.string.materials_close)))
            assertArrayEquals(bytes, written(hasContentDescription("5c5c5c5c", substring = true) and hasText(app.getString(R.string.materials_save)), screen))
            press(hasText(app.getString(R.string.materials_close)))
            press(hasText(app.getString(R.string.settings_back)))
            waitFor(hasText("원본 1개", substring = true))
        }

        assertArrayEquals(bytes, original.readBytes())
    }

    /**
     * One of each original the app itself makes: a recording, one the process died in, the photo in it, one alone, and a text
     * shared. A note is no file: it goes with the database, which is kept aside.
     */
    @Test
    fun `what was recorded, photographed and shared is played, seen and read in the settings once its records are lost`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        awaitUpkeep()
        val sound = mpeg4("soun", recorded = "앞 강의".toByteArray())
        val cut = unfinished("뒤 강의".toByteArray())
        ActivityScenario.launch(MainActivity::class.java).use {
            store { Campus(app.graph.items).addCourse("자료구조", CourseFields(scheduleSlots = listOf(ALWAYS))) }
            record(sound, photo = board)
            photograph(notice)
            share("동아리 모집, 3월 9일까지")
            record(cut, stopped = false)
        }
        startProcessAgain()
        app.graph.db.close()
        assertTrue(File(app.filesDir, AppGraph.STORE).deleteRecursively())
        startProcessAgain()

        ActivityScenario.launch(MainActivity::class.java).use { screen ->
            waitFor(hasText(app.getString(R.string.settings_unnamed), substring = true))
            compose.goTo(Destination.SETTINGS)
            waitFor(hasText("원본 5개", substring = true))
            press(hasText(app.getString(R.string.settings_unnamed_open)))

            val listen = hasText(app.getString(R.string.lectures_listen)) and hasContentDescription(".m4a", substring = true)
            assertEquals(listOf(sound.toList()), each(listen) { press ->
                press()
                compose.waitUntil(TIMEOUT) { sounds.sounding() != null }
                sounds.made.last().file.readBytes().toList()
            })
            val open = hasText(app.getString(R.string.materials_open))
            val photos = each(open and hasContentDescription(".jpg", substring = true)) { press ->
                press()
                waitFor(hasTestTag(PHOTO_TAG))
                (app.graph.unnamed.evidence.material.value?.step as MaterialsModel.Step.Showing).file.readBytes().toList()
            }
            assertEquals(setOf(board.toList(), notice.toList()), photos.toSet())
            press(open and hasContentDescription(".txt", substring = true))
            waitFor(hasText("동아리 모집, 3월 9일까지"))
            press(hasText(app.getString(R.string.materials_close)))
            // No player plays it, with its records or without: what tells where its sounds are was never written.
            assertArrayEquals(cut, written(hasContentDescription(".mp4", substring = true) and hasText(app.getString(R.string.materials_save)), screen))
        }
    }

    @Test
    fun `a task thrown away is taken back, is restored from the trash, and once deleted for good is nowhere`() {
        awaitUpkeep()
        ActivityScenario.launch(MainActivity::class.java).use {
            add("비밀 보고서")
            // Half changed, and left for another.
            app.graph.agenda.creator.change(store { app.graph.items.items().single() })
            app.graph.agenda.creator.type { it.copy(body = "세 쪽까지") }
            app.graph.agenda.creator.setAside()
            throwAway("비밀 보고서")
            press(hasText(app.getString(R.string.agenda_undo)))
            throwAway("비밀 보고서")
            compose.goTo(Destination.TRASH)
            press(hasContentDescription(app.getString(R.string.trash_restore_named, "비밀 보고서")))
            waitFor(hasText(app.getString(R.string.trash_empty)))
            throwAway("비밀 보고서")
            compose.goTo(Destination.TRASH)
            press(hasContentDescription(app.getString(R.string.for_good_named, "비밀 보고서")))
            sayYes()
            waitFor(hasText(app.getString(R.string.trash_empty)))
            // The list shows the rows before their log is emptied and what was typed over them ends.
            val words = String("비밀 보고서".toByteArray(), Charsets.ISO_8859_1)
            compose.waitUntil(TIMEOUT) { app.dataDir.walk().none { it.isFile && words in it.readText(Charsets.ISO_8859_1) } }
            compose.waitUntil(TIMEOUT) { app.graph.agenda.creator.typed().isEmpty() }
        }
    }

    /** With no computer to make them on (#311, D55): what a semester asks for, changed once, and a note that was not to stay. */
    @Test
    // Unfolded: in a window 411dp wide Robolectric draws even the library's plainest text field in a dialog without end.
    @Config(qualifiers = "w750dp-h832dp")
    fun `an assignment, an exam and a card are made by hand and changed, a lecture is named, and a note goes for good`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        awaitUpkeep()
        val today = LocalDate.now(ZoneId.of(DISPLAY_ZONE))
        ActivityScenario.launch(MainActivity::class.java).use {
            store { Campus(app.graph.items).addCourse("자료구조", CourseFields(scheduleSlots = listOf(ALWAYS))) }
            record("강의".toByteArray())

            form(ItemKind.ASSIGNMENT, CREATE_TITLE to "트리 과제", CREATE_BODY to "3장 연습 문제", CREATE_DATE to "${today.plusDays(60)}")
            press(hasText("나중 1개 펼치기"))
            press(hasText("트리 과제"))
            press(hasText(app.getString(R.string.item_edit)))
            type(CREATE_TITLE, "트리 과제 2")
            press(hasTestTag(CREATE_SAVE))
            waitFor(hasText("트리 과제 2"))
            press(hasText(app.getString(R.string.item_back)))
            form(ItemKind.EXAM, CREATE_TITLE to "중간고사", CREATE_DATE to "$today")
            waitFor(hasText("중간고사"))

            openLecture("자료구조")
            press(hasText(app.getString(R.string.rename)))
            type(RENAME_FIELD, "트리의 순회")
            press(hasTestTag(RENAME_SAVE))
            waitFor(hasText("트리의 순회", substring = true))
            press(hasText(app.getString(R.string.cards_make)))
            type(CREATE_TITLE, "전위 순회란?")
            type(CREATE_BODY, "루트를 먼저 들르는 순회")
            press(hasTestTag(CREATE_SAVE))
            waitFor(hasText(app.getString(R.string.cards_start, 1)))

            compose.goTo(Destination.HOME)
            press(hasText(app.getString(R.string.home_note)))
            compose.onNode(hasTestTag(QUICK_NOTE_TEXT)).performTextInput("비밀 메모")
            press(hasText(app.getString(R.string.item_save)))
            waitFor(hasText(app.getString(R.string.capture_kept)))
            compose.goTo(Destination.CAPTURE)
            waitFor(hasTestTag(THINGS_LIST))
            press(named(R.string.for_good_named, R.string.things_text) and hasAnyAncestor(hasTestTag(THINGS_LIST)))
            sayYes()
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText("비밀 메모", substring = true)).fetchSemanticsNodes().isEmpty() }
        }
        startProcessAgain()

        ActivityScenario.launch(MainActivity::class.java).use {
            compose.goTo(Destination.AGENDA)
            waitFor(hasText("중간고사"))
            press(hasText("나중 1개 펼치기"))
            press(hasText("트리 과제 2"))
            waitFor(hasText("3장 연습 문제"))
            openLecture("트리의 순회")
            press(hasText("전위 순회란?"))
            waitFor(hasText("루트를 먼저 들르는 순회"))
        }
        val words = String("비밀 메모".toByteArray(), Charsets.ISO_8859_1)
        assertEquals(emptyList<File>(), app.dataDir.walk().filter { it.isFile && words in it.readText(Charsets.ISO_8859_1) }.toList())
    }

    /** Makes an Item of [kind], of the one course there is, with each text in its field. */
    private fun form(kind: ItemKind, vararg texts: Pair<String, String>) {
        compose.goTo(Destination.AGENDA)
        press(hasTestTag(AGENDA_CREATE))
        val here = hasAnyAncestor(hasTestTag(CREATE_SCREEN))
        press(hasText(app.getString(if (kind == ItemKind.EXAM) R.string.kind_exam else R.string.kind_assignment)) and here)
        press(hasText("자료구조") and here)
        for ((tag, text) in texts) type(tag, text)
        press(hasTestTag(CREATE_SAVE))
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasTestTag(CREATE_SCREEN)).fetchSemanticsNodes().isEmpty() }
    }

    private fun type(tag: String, text: String) {
        waitFor(hasTestTag(tag))
        compose.onNode(hasTestTag(tag)).performTextReplacement(text)
    }

    private fun openLecture(title: String) {
        compose.goTo(Destination.LECTURES)
        press(hasText(title, substring = true))
    }

    private fun throwAway(task: String) {
        compose.goTo(Destination.AGENDA)
        press(hasText(task))
        press(hasText(app.getString(R.string.trash_throw)))
        waitFor(hasText(app.getString(R.string.trash_thrown, task)))
    }

    private fun sayYes() = press(hasText(app.getString(R.string.for_good)) and hasAnyAncestor(isDialog()))

    /** Each from where it is open: a text with the task made of it, a recording as it plays, and an original no row names. */
    @Test
    fun `an original deleted for good is closed, stops, and is not back in the next process, and nothing else goes`() {
        shadowOf(app).grantPermissions(Manifest.permission.RECORD_AUDIO)
        awaitUpkeep()
        // With the sound this test hears.
        startProcessAgain()
        val unnamed = listOf("5c", "6d").map { File(app.filesDir, "${AppGraph.BLOBS}/${it.repeat(32)}").apply { parentFile!!.mkdirs() }.also { file -> file.writeText("이름 없음 $it") } }
        ActivityScenario.launch(MainActivity::class.java).use {
            store { Campus(app.graph.items).addCourse("자료구조", CourseFields(scheduleSlots = listOf(ALWAYS))) }
            record("앞 강의".toByteArray(), photo = board)
            share("동아리 모집, 3월 9일까지")
            compose.goTo(Destination.INBOX)
            val card = hasAnyAncestor(hasTestTag(INBOX_LIST))
            waitFor(hasSetTextAction() and card)
            compose.onNode(hasSetTextAction() and card).performScrollTo().performTextInput("동아리 지원")
            press(hasText(app.getString(R.string.tab_agenda)) and card)
            press(hasText(app.getString(R.string.inbox_make)) and card)
            waitFor(hasText(app.getString(R.string.inbox_empty)))

            compose.goTo(Destination.CAPTURE)
            press(named(R.string.materials_open_named, R.string.things_text) and hasAnyAncestor(hasTestTag(THINGS_LIST)))
            waitFor(hasText("동아리 모집, 3월 9일까지"))
            press(named(R.string.for_good_named, R.string.things_text))
            waitFor(hasText("동아리 지원 (할 일)"))
            sayYes()
            waitFor(hasText(app.getString(R.string.materials_purged)))
            press(hasText(app.getString(R.string.materials_close)))
            waitFor(hasText(app.getString(R.string.capture_deleted)))
            assertTrue(store { app.graph.items.items() }.none { it.title == "동아리 지원" })

            compose.goTo(Destination.LECTURES)
            press(hasText("자료구조", substring = true))
            press(hasText(app.getString(R.string.lectures_to_materials)))
            press(named(R.string.lectures_listen_named, R.string.lectures_recording))
            compose.waitUntil(TIMEOUT) { sounds.sounding() != null }
            press(named(R.string.for_good_named, R.string.lectures_recording))
            waitFor(hasText(app.getString(R.string.deleting_photos_stay, 1)))
            sayYes()
            waitFor(hasText(app.getString(R.string.materials_purged)))
            assertNull(sounds.sounding())
            press(hasText(app.getString(R.string.materials_close)))
            compose.onNodeWithTag(LECTURE_PAGE).performScrollToIndex(0)
            press(hasText(app.getString(R.string.trash_throw)))
            waitFor(hasText(app.getString(R.string.agenda_undo)))
            compose.goTo(Destination.TRASH)
            press(hasContentDescription("자료구조", substring = true) and hasText(app.getString(R.string.trash_restore)))
            waitFor(hasText(app.getString(R.string.trash_empty)))

            compose.goTo(Destination.SETTINGS)
            press(hasText(app.getString(R.string.settings_unnamed_open)))
            press(hasContentDescription("5c5c5c5c", substring = true) and hasText(app.getString(R.string.for_good)))
            sayYes()
            compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasContentDescription("5c5c5c5c", substring = true)).fetchSemanticsNodes().isEmpty() }
            press(hasText(app.getString(R.string.settings_back)))
            waitFor(hasText("원본 1개", substring = true))
        }
        startProcessAgain()

        val left = File(app.filesDir, AppGraph.BLOBS).listFiles().orEmpty()
        assertEquals(setOf(board.toList(), unnamed.last().readBytes().toList()), left.map { it.readBytes().toList() }.toSet())
        assertEquals("the record of each stays", 2, store { app.graph.captures.listed() }.size)
    }

    /** The photo taken outside a recording opens among the materials, and is bound to the lecture there is on the tab. */
    private fun bindNotice() {
        val inList = hasAnyAncestor(hasTestTag(THINGS_LIST))
        val photo = named(R.string.materials_open_named, R.string.lectures_photo)
        waitFor(hasTestTag(THINGS_LIST))
        compose.onNodeWithTag(THINGS_LIST).performScrollToNode(photo)
        press(photo and inList)
        waitFor(hasTestTag(PHOTO_TAG))
        assertArrayEquals(notice, (app.graph.stock.evidence.material.value?.step as MaterialsModel.Step.Showing).file.readBytes())
        press(hasText(app.getString(R.string.materials_close)))
        compose.onNodeWithTag(THINGS_LIST).performScrollToNode(photo)
        press(named(R.string.bind_named, R.string.lectures_photo) and inList)
        press(hasText("자료구조", substring = true) and hasAnyAncestor(isDialog()))
        waitFor(hasText(app.getString(R.string.agenda_undo)))
    }

    private fun whose() = store { app.graph.owner.identity() }.let { listOf(it.hubId, it.epoch, it.deviceId) }

    /**
     * Records from home while the microphone gives [sound], with a photo of [photo] taken meanwhile. Unless it is [stopped] it goes
     * on, and the process dies in it.
     */
    private fun record(sound: ByteArray, photo: ByteArray? = null, stopped: Boolean = true) {
        compose.goTo(Destination.HOME)
        press(hasTestTag(HOME_RECORD))
        val start = generateSequence { shadowOf(app).nextStartedService }.last { it.action == RecordingService.ACTION_START }
        val service = Robolectric.buildService(RecordingService::class.java, start).create()
        service.get().onStartCommand(start, 0, 1)
        val recordings = app.graph.recordings
        compose.waitUntil(TIMEOUT) { recordings.state.value is Recordings.State.Recording }
        val id = (recordings.state.value as Recordings.State.Recording).captureId
        File(app.filesDir, "${AppGraph.RECORDINGS}/$id/seg-00000.m4a").writeBytes(sound)
        photo?.let(::photograph)
        if (!stopped) return
        service.get().onStartCommand(Intent(app, RecordingService::class.java).setAction(RecordingService.ACTION_STOP), 0, 2)
        compose.waitUntil(TIMEOUT) { recordings.state.value == Recordings.State.Idle && shadowOf(service.get()).isStoppedBySelf }
        compose.waitForIdle()
        service.destroy()
    }

    /** The camera, which this runtime lacks, writes [picture] between the shutter and the keeping of it. */
    private fun photograph(picture: ByteArray) {
        store {
            val shot = app.graph.photos.shutter()
            shot.file.writeBytes(picture)
            app.graph.photos.keep(shot)
        }
    }

    private fun picture(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    /** Another app shares [text], and the user picks this one in the share sheet. */
    private fun share(text: String) {
        val sent = Intent(app, ShareActivity::class.java).setAction(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        val screen = Robolectric.buildActivity(ShareActivity::class.java, sent).setup()
        // Nothing asked here reads the screen, which would run what waits on the main thread.
        compose.waitUntil(TIMEOUT) {
            shadowOf(Looper.getMainLooper()).idle()
            screen.get().isFinishing
        }
        assertEquals(app.getString(R.string.share_kept), ShadowToast.getTextOfLatestToast())
        screen.pause().stop().destroy()
    }

    /** Presses the import and picks a document of [bytes] that its provider calls [name]. */
    private fun import(name: String, bytes: ByteArray, screen: ActivityScenario<MainActivity>) {
        val picked = Uri.parse("content://campuslife.test/documents/1")
        shadowOf(app.contentResolver).registerInputStreamSupplier(picked) { bytes.inputStream() }
        val row = RoboCursor().apply {
            setColumnNames(listOf(OpenableColumns.DISPLAY_NAME))
            setResults(arrayOf(arrayOf<Any>(name)))
        }
        shadowOf(app.contentResolver).setCursor(picked, row)
        compose.goTo(Destination.CAPTURE)
        press(hasText(app.getString(R.string.capture_import)))
        answer(screen, picked)
        waitFor(hasText(app.getString(R.string.capture_kept)))
        waitFor(hasText(name))
    }

    /** The other app that [screen] asked for a document gives [document]. */
    private fun answer(screen: ActivityScenario<MainActivity>, document: Uri) {
        compose.waitUntil(TIMEOUT) {
            var asked: ShadowActivity.IntentForResult? = null
            screen.onActivity { activity ->
                asked = shadowOf(activity).nextStartedActivityForResult?.also {
                    shadowOf(activity).receiveResult(it.intent, Activity.RESULT_OK, Intent().setData(document))
                }
            }
            asked != null
        }
        compose.waitForIdle()
    }

    private fun add(task: String) {
        compose.goTo(Destination.AGENDA)
        press(hasTestTag(AGENDA_CREATE))
        waitFor(hasTestTag(CREATE_TITLE))
        compose.onNode(hasTestTag(CREATE_TITLE)).performTextInput(task)
        press(hasTestTag(CREATE_SAVE))
        waitFor(hasText(task))
    }

    private fun review() {
        compose.goTo(Destination.CARDS)
        press(hasText(app.getString(R.string.cards_start, 1)))
        press(hasText(app.getString(R.string.cards_reveal)))
        press(hasText(app.getString(R.string.cards_good), substring = true))
        waitFor(hasText(app.getString(R.string.cards_rated, 1)))
    }

    /** What each recording of the lecture open plays once it is pressed. */
    private fun heard(): Set<String> = each(named(R.string.lectures_listen_named, R.string.lectures_recording)) { press ->
        val before = sounds.made.size
        press()
        compose.waitUntil(TIMEOUT) { sounds.made.size > before && sounds.sounding() == sounds.made.last() }
        sounds.made.last().file.readText()
    }.toSet()

    /** The width and height of what shows as each photo of the lecture open is pressed. */
    private fun seen(): List<Pair<Int, Int>> = each(named(R.string.materials_open_named, R.string.lectures_photo)) { press ->
        press()
        waitFor(hasTestTag(PHOTO_TAG))
        val open = app.graph.lectures.material.value?.step as MaterialsModel.Step.Showing
        (photoOf(open.file) as Photo.Shown).bitmap.let { shown -> shown.width to shown.height }
    }

    /** The buttons that do [what] to each [thing] of a lecture, whenever it was taken. */
    private fun named(what: Int, thing: Int): SemanticsMatcher =
        hasContentDescription(app.getString(what, app.getString(thing, "")).trim(), substring = true)

    /** What [look] says as each of the [buttons] is pressed in turn, each closed after. */
    private fun <T> each(buttons: SemanticsMatcher, look: (press: () -> Unit) -> T): List<T> {
        waitFor(buttons)
        return compose.onAllNodes(buttons).fetchSemanticsNodes().indices.map { at ->
            val said = look {
                compose.onAllNodes(buttons)[at].performScrollTo().performClick()
                compose.waitForIdle()
            }
            press(hasText(app.getString(R.string.materials_close)))
            waitFor(buttons)
            said
        }
    }

    /** What a document gets that the user saves the material called [name] to. */
    private fun saved(name: String, screen: ActivityScenario<MainActivity>): ByteArray {
        compose.goTo(Destination.CAPTURE)
        return written(hasContentDescription(app.getString(R.string.materials_save_named, name)), screen)
    }

    private fun written(save: SemanticsMatcher, screen: ActivityScenario<MainActivity>): ByteArray {
        val chosen = Uri.parse("content://campuslife.test/documents/saved")
        val written = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(chosen, written)
        press(save)
        answer(screen, chosen)
        waitFor(hasText(app.getString(R.string.materials_saved)))
        return written.toByteArray()
    }

    /** What the process held goes without a word, and its files stay; the next one begins as the app does. */
    private fun startProcessAgain() {
        ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))
        store { app.graph.upkeep.run() }
    }

    private fun press(button: SemanticsMatcher) {
        val here = button and hasClickAction()
        waitFor(here)
        val scrolls = compose.onAllNodes(here and hasAnyAncestor(hasScrollAction())).fetchSemanticsNodes().isNotEmpty()
        if (scrolls) compose.onNode(here).performScrollTo()
        compose.onNode(here).performClick()
        compose.waitForIdle()
    }

    private fun waitFor(what: SemanticsMatcher) {
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
    }

    private fun <T> store(work: () -> T): T = runBlocking(Dispatchers.IO) { work() }

    private companion object {
        const val TIMEOUT = 10_000L

        val SYLLABUS = "%PDF-1.7 강의계획서".toByteArray()

        /** A class all day of every day, so that home offers to record it now. */
        val ALWAYS = LocalTimeRule(
            listOf(1, 2, 3, 4, 5, 6, 7), LocalTime.of(0, 0), LocalTime.of(23, 59), "Asia/Seoul", LocalDate.of(2000, 1, 1), LocalDate.of(9999, 12, 31),
        )
    }
}
