package campuslife.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.data.Deleting
import campuslife.android.data.EntityRef
import campuslife.android.data.Lectures
import campuslife.android.data.Phone
import campuslife.android.data.Review
import campuslife.android.data.UnnamedOriginals
import campuslife.android.data.UserData
import campuslife.android.data.everything
import campuslife.android.data.hold
import campuslife.android.data.lose
import campuslife.android.lectures.Stock
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/** The question before an original is deleted for good, over a list of what was taken in: what it says, and what each answer does. */
@RunWith(AndroidJUnit4::class)
class DeletingScreenTest {
    @get:Rule
    val compose = createComposeRule()

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var phone: Phone
    private lateinit var store: ModelStore
    private lateinit var model: DeletingModel

    @Before
    fun open() {
        phone = Phone(folder.root)
        store = ModelStore(phone.db)
        model = DeletingModel(Deleting(phone.owner), store.scope())
    }

    @After
    fun close() = store.close()

    private fun capture(origin: OriginType, vararg files: Pair<String, NewFile>, note: String? = null): String =
        phone.captures.capture(Origin(origin), files.map { (content, file) -> Incoming({ content.byteInputStream() }, file) }, userNote = note)

    private fun file(role: AttachmentRole, name: String? = null, seq: Long? = null) = NewFile(role, CloudPolicy.LOCAL_ONLY, filename = name, seq = seq)

    private fun task(capture: String, title: String): String = Review(phone.owner, phone.files).makeItem(capture, title, ItemKind.TASK)!!

    private fun show(things: Flow<Stock> = Lectures(phone.db, phone.items).observeStock(), damagedKept: Boolean = false) {
        val stock = things.stateIn<Stock?>(store.scope(), SharingStarted.Eagerly, null)
        compose.setContent {
            val shown by stock.collectAsState()
            CompositionLocalProvider(LocalDeletion provides model::ask) {
                Column {
                    deletingLine(model)?.content?.invoke()
                    DeletingDialog(model, damagedKept)
                    ThingList(shown, OnThing({}, {}))
                }
            }
        }
        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText(text(R.string.agenda_loading))).fetchSemanticsNodes().isEmpty() }
    }

    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private fun waitFor(what: SemanticsMatcher) = compose.waitUntil(TIMEOUT) { compose.onAllNodes(what).fetchSemanticsNodes().isNotEmpty() }

    /** Asks to delete the first thing that a button [of] names. */
    private fun ask(of: String) {
        val button = hasContentDescription(text(R.string.for_good_named, of))
        waitFor(button)
        compose.onAllNodes(button).onFirst().performScrollTo().performClick()
    }

    /** Whether the question says each of [ids], and none of the others there are. */
    private fun assertSays(vararg ids: String) {
        ids.forEach { waitFor(hasText(it)) }
        val all = listOf(
            text(R.string.deleting_goes), text(R.string.deleting_again), text(R.string.deleting_whole_recording), text(R.string.deleting_made),
            text(R.string.deleting_record_stays), text(R.string.deleting_words_stay), text(R.string.deleting_copies_stay), text(R.string.for_good_damaged),
        ) + (1..3).flatMap { listOf(text(R.string.deleting_also_in, it), text(R.string.deleting_photos_stay, it)) }
        assertEquals(ids.toSet(), all.filter { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty() }.toSet())
    }

    /** Answers the question with the button [id] of it. */
    private fun press(id: Int) = compose.onNode(hasText(text(id)) and hasAnyAncestor(isDialog())).performClick()

    @Test
    fun `it says all that goes and all that stays, and deletes along what is still checked`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"), note = "남는 메모")
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "같은 공지.txt"))
        val goes = task(capture, "함께 지울 일")
        show(damagedKept = true)

        ask("공지.txt")

        assertSays(
            text(R.string.deleting_goes), text(R.string.deleting_also_in, 1), text(R.string.deleting_made),
            text(R.string.deleting_words_stay), text(R.string.deleting_copies_stay), text(R.string.for_good_damaged),
        )
        compose.onNodeWithText("함께 지울 일 (할 일)").assertIsOn()
        assertTrue("nothing goes before the press", phone.items.items().any { it.id == goes })
        press(R.string.for_good)
        waitFor(hasText(text(R.string.materials_none)) or hasText("남는 메모"))
        compose.waitUntil(TIMEOUT) { phone.items.items().isEmpty() }
        assertEquals(emptySet<String>(), phone.files.all())
    }

    @Test
    fun `an Item no longer checked stays, one in the trash is said to be there, and closing the question deletes nothing`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        val stays = task(capture, "남길 일")
        phone.items.delete(EntityRef(MutableEntity.ITEM, stays))
        show()
        val rows = phone.db.everything()

        ask("공지.txt")
        waitFor(hasText("남길 일 (할 일, 휴지통에 있음)"))
        press(R.string.materials_cancel)
        compose.waitUntil(TIMEOUT) { model.state.value.asked == null }
        assertEquals(rows, phone.db.everything())

        ask("공지.txt")
        waitFor(hasText("남길 일 (할 일, 휴지통에 있음)"))
        compose.onNodeWithText("남길 일 (할 일, 휴지통에 있음)").performScrollTo().performClick().assertIsOff()
        press(R.string.for_good)
        compose.waitUntil(TIMEOUT) { phone.files.all().isEmpty() }
        phone.items.restore(EntityRef(MutableEntity.ITEM, stays))
        assertEquals(listOf(stays), phone.items.items().map { it.id })
    }

    @Test
    fun `a recording is said to go whole, and its photos to stay`() {
        capture(OriginType.RECORD, "소리" to file(AttachmentRole.AUDIO_SEGMENT, seq = 0), "뒤" to file(AttachmentRole.AUDIO_SEGMENT, seq = 1), "칠판" to file(AttachmentRole.PHOTO))
        show()

        compose.waitUntil(TIMEOUT) { compose.onAllNodes(hasText("녹음", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val button = hasContentDescription("녹음", substring = true) and hasText(text(R.string.for_good))
        compose.onAllNodes(button).onFirst().performScrollTo().performClick()

        assertSays(
            text(R.string.deleting_goes), text(R.string.deleting_whole_recording), text(R.string.deleting_photos_stay, 1),
            text(R.string.deleting_record_stays), text(R.string.deleting_copies_stay),
        )
    }

    @Test
    fun `an Item a conflict keeps is said to stay, with nothing to choose`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        val held = task(capture, "두 값이 있는 일")
        phone.db.hold(
            """{"id":"${HubRows.id(2)}","rev":1,"entity_ref":"item:$held","mutation_id":"${HubRows.id(3)}",
                "set":{"title":{"from":"가","to":"나"}},"created_at":"2026-03-02T00:00:00.000Z"}""",
            "conflict_record",
        )
        show()

        ask("공지.txt")

        waitFor(hasText(text(R.string.deleting_held, "두 값이 있는 일")))
        assertSays(text(R.string.deleting_goes), text(R.string.deleting_record_stays), text(R.string.deleting_copies_stay))
    }

    /** There is no record of it that would stay. */
    @Test
    fun `an original no row names is not said to leave a record`() {
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        phone.db.lose()
        show(UnnamedOriginals(phone.owner, phone.files).observe())

        val button = hasContentDescription(phone.files.all().single().take(8), substring = true) and hasText(text(R.string.for_good))
        waitFor(button)
        compose.onNode(button).performScrollTo().performClick()

        assertSays(text(R.string.deleting_goes), text(R.string.deleting_copies_stay))
    }

    /** As one made on the Inbox of another window, between the question and the answer. */
    @Test
    fun `what changed since the question is asked about again, what was kept is kept still, and nothing went`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        val kept = task(capture, "남길 일")
        show()
        ask("공지.txt")
        waitFor(hasText("남길 일 (할 일)"))
        compose.onNodeWithText("남길 일 (할 일)").performScrollTo().performClick()
        phone.items.patch(EntityRef(MutableEntity.ITEM, kept), UserData.Drawn(mapOf("title" to JsonPrimitive("남길 일")))) { mapOf("title" to JsonPrimitive("고친 일")) }

        press(R.string.for_good)

        waitFor(hasText(text(R.string.deleting_again)))
        compose.onNodeWithText("고친 일 (할 일)").assertIsOff()
        assertEquals(1, phone.files.all().size)
        press(R.string.for_good)
        compose.waitUntil(TIMEOUT) { phone.files.all().isEmpty() }
        assertEquals(listOf(kept), phone.items.items().map { it.id })
    }

    @Test
    fun `a deletion that could not be done is said, and one whose file is left is`() {
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        show()
        store.fillDisk()
        ask("공지.txt")
        waitFor(hasText(text(R.string.deleting_goes)))
        press(R.string.for_good)
        waitFor(hasText(text(R.string.deleting_failed, "공지.txt")))
        assertEquals(1, phone.files.all().size)
        store.freeDisk()

        phone.files.failing = phone.files.all().single()
        ask("공지.txt")
        waitFor(hasText(text(R.string.deleting_goes)))
        press(R.string.for_good)
        waitFor(hasText(text(R.string.deleting_files_left, "공지.txt")))
    }

    @Test
    fun `one a recording going on holds too is not asked about, and says why`() {
        capture(OriginType.IMPORT, "칠판" to file(AttachmentRole.FILE, "칠판.jpg"))
        val live = phone.captures.open(Origin(OriginType.RECORD))
        phone.captures.addFile(live, "칠판".byteInputStream(), file(AttachmentRole.PHOTO))
        show()

        ask("칠판.jpg")

        waitFor(hasText(text(R.string.deleting_unfinished, "칠판.jpg")))
        assertEquals(null, model.state.value.asked)
    }

    @Test
    fun `a quick note, which is in no file, has no button that would delete it`() {
        capture(OriginType.MANUAL, note = "내일 휴강")
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        show()

        waitFor(hasText("내일 휴강"))
        waitFor(hasText("공지.txt"))
        assertEquals(1, compose.onAllNodes(hasText(text(R.string.for_good))).fetchSemanticsNodes().size)
    }

    private companion object {
        const val TIMEOUT = 10_000L
    }
}
