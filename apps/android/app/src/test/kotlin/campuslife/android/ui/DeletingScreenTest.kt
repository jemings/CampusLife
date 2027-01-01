package campuslife.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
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
import campuslife.android.data.Captures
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
import campuslife.android.data.listed
import campuslife.android.data.lose
import campuslife.android.lectures.Stock
import campuslife.android.lectures.Thing
import campuslife.wire.Attachment
import campuslife.wire.AttachmentRole
import campuslife.wire.Capture
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import campuslife.wire.wireJson
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.time.Duration
import java.util.UUID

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

    private fun capture(origin: OriginType, vararg files: Pair<String, NewFile>, note: String? = null, url: String? = null): String =
        phone.captures.capture(Origin(origin), files.map { (content, file) -> Incoming({ content.byteInputStream() }, file) }, url = url, userNote = note)

    private fun wordsOf(capture: String) = Thing.Words(wireJson.decodeFromString(Capture.serializer(), phone.db.cache().get("capture", capture)!!.data))

    private fun file(role: AttachmentRole, name: String? = null, seq: Long? = null) = NewFile(role, CloudPolicy.LOCAL_ONLY, filename = name, seq = seq)

    private fun task(capture: String, title: String): String = Review(phone.owner, phone.files).makeItem(capture, title, ItemKind.TASK)!!

    private fun stock() = Lectures(phone.db, phone.items).observeStock()

    private fun show(things: Flow<Stock> = stock(), damagedKept: Boolean = false) {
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

    /** Asks to delete the first sound in the list. */
    private fun askSound() {
        val button = hasContentDescription("녹음", substring = true) and hasText(text(R.string.for_good))
        waitFor(button)
        compose.onAllNodes(button).onFirst().performScrollTo().performClick()
    }

    /** Whether the question says each of [ids], and none of the others there are. */
    private fun assertSays(vararg ids: String) {
        ids.forEach { waitFor(hasText(it)) }
        val all = listOf(
            text(R.string.deleting_goes), text(R.string.deleting_goes_capture), text(R.string.deleting_again), text(R.string.deleting_whole_recording),
            text(R.string.deleting_made), text(R.string.deleting_made_capture), text(R.string.deleting_made_beside), text(R.string.deleting_record_stays),
            text(R.string.deleting_no_sound_stays), text(R.string.deleting_words_stay), text(R.string.deleting_whole_capture), text(R.string.deleting_copies_stay),
            text(R.string.for_good_damaged),
        ) + (1..3).flatMap { count ->
            listOf(
                R.string.deleting_also_in, R.string.deleting_twins, R.string.deleting_photos_stay, R.string.deleting_others_stay,
                R.string.deleting_with_photos, R.string.deleting_with_files, R.string.deleting_stays_elsewhere,
            ).map { text(it, count) }
        }
        assertEquals(ids.toSet(), all.filter { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty() }.toSet() + ids.filter { it !in all })
        assertEquals(ids.count { CUT in it }, compose.onAllNodes(hasText(CUT, substring = true)).fetchSemanticsNodes().size)
    }

    /** Answers the question with the button [id] of it. */
    private fun press(id: Int) = compose.onNode(hasText(text(id)) and hasAnyAncestor(isDialog())).performClick()

    /** Its recalls are in the answer of no other question (#325 review, row 13). */
    @Test
    fun `it says that the recalls of a card that goes along go too, and not of one kept or of what is no card`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        task(capture, "읽기")
        val row = phone.db.cache().attachmentsOf(emptySet(), setOf(capture), emptySet()).single()
        val blob = wireJson.decodeFromString(Attachment.serializer(), row.data).blobSha256
        val cited = wireJson.parseToJsonElement("""{"refs":[{"key":"1","locators":[{"v":1,"kind":"document","blob":"$blob"}]}]}""").jsonObject
        phone.items.create(ItemData(ItemKind.FLASHCARD, "공지의 마감은?", fields = cited))
        show()

        ask("공지.txt")
        waitFor(hasText(text(R.string.deleting_recalls)))
        compose.onNode(hasText("공지의 마감은?", substring = true)).performScrollTo().performClick()

        compose.waitForIdle()
        compose.onNodeWithText(text(R.string.deleting_recalls)).assertDoesNotExist()
    }

    @Test
    fun `it says all that goes and all that stays, and deletes along what is still checked`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"), note = "남는 메모")
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "같은 공지.txt"))
        val goes = task(capture, "함께 지울 일")
        show(damagedKept = true)

        ask("공지.txt")

        assertSays(
            text(R.string.deleting_goes), text(R.string.deleting_also_in, 1), text(R.string.deleting_made_beside),
            text(R.string.deleting_words_stay), text(R.string.deleting_copies_stay), text(R.string.for_good_damaged),
        )
        compose.onNodeWithText("함께 지울 일 (할 일)").assertIsOff().performScrollTo().performClick().assertIsOn()
        assertTrue("nothing goes before the press", phone.items.items().any { it.id == goes })
        press(R.string.for_good)
        waitFor(hasText(text(R.string.materials_none)) or hasText("남는 메모"))
        compose.waitUntil(TIMEOUT) { phone.items.items().isEmpty() }
        assertEquals(emptySet<String>(), phone.files.all())
    }

    /** What goes unasked cannot be brought back, and what stays can still be deleted. */
    @Test
    fun `chosen beforehand is what may say what goes, and what was only taken in with it is named and stays`() {
        val capture = capture(OriginType.SHARE, "사진" to file(AttachmentRole.FILE, "사진.jpg"), "모임 안내" to file(AttachmentRole.TEXT, "안내.txt"))
        val stays = task(capture, "모임 가기")
        show()

        ask("안내.txt")
        assertSays(text(R.string.deleting_goes), text(R.string.deleting_made), text(R.string.deleting_others_stay, 1), text(R.string.deleting_copies_stay))
        compose.onNodeWithText("모임 가기 (할 일)").assertIsOn()
        press(R.string.materials_cancel)

        ask("사진.jpg")
        assertSays(text(R.string.deleting_goes), text(R.string.deleting_made_beside), text(R.string.deleting_others_stay, 1), text(R.string.deleting_copies_stay))
        compose.onNodeWithText("모임 가기 (할 일)").assertIsOff()
        press(R.string.for_good)
        compose.waitUntil(TIMEOUT) { phone.files.all().size == 1 }
        assertEquals(listOf(stays), phone.items.items().map { it.id })
    }

    /** Of a recording with photos, of one of several files, of words, of an address, of both words and a file, and of nothing else. */
    @Test
    fun `the list of captures says of each record what the question said of it`() {
        val photo = "칠판" to file(AttachmentRole.PHOTO)
        fun sound(of: String) = of to file(AttachmentRole.AUDIO_SEGMENT, seq = 0)
        fun one(of: String) = of to file(AttachmentRole.FILE, "$of.pdf")
        val noSound = text(R.string.capture_no_sound)
        val deleted = text(R.string.capture_deleted)
        val here = text(R.string.capture_only_here)
        val words = text(R.string.materials_open_named, text(R.string.things_text, "2026-03-02 10:00"))
        val states = listOf(
            Triple(capture(OriginType.RECORD, sound("가"), photo), listOf(text(R.string.deleting_photos_stay, 1), text(R.string.deleting_no_sound_stays)), listOf(noSound)),
            Triple(
                capture(OriginType.RECORD, sound("차"), photo, one("카")),
                listOf(text(R.string.deleting_photos_stay, 1), text(R.string.deleting_others_stay, 1)),
                listOf(here, text(R.string.materials_open_named, "카.pdf")),
            ),
            Triple(capture(OriginType.RECORD, sound("나"), note = "살린 녹음"), listOf(text(R.string.deleting_words_stay)), listOf(here, words)),
            Triple(capture(OriginType.RECORD, sound("다")), listOf(text(R.string.deleting_record_stays)), listOf(deleted)),
            Triple(capture(OriginType.SHARE, one("라"), one("마"), one("바")), listOf(text(R.string.deleting_others_stay, 2)), listOf(here, "마.pdf")),
            Triple(capture(OriginType.SHARE, one("사"), note = "적은 말"), listOf(text(R.string.deleting_words_stay)), listOf(here, words)),
            Triple(capture(OriginType.SHARE, one("아"), url = "https://example.invalid/a"), listOf(text(R.string.deleting_words_stay)), listOf(here, words)),
            Triple(
                capture(OriginType.SHARE, one("타"), one("파"), note = "함께 적은 말"),
                listOf(text(R.string.deleting_others_stay, 1), text(R.string.deleting_words_stay)),
                listOf(here, text(R.string.materials_open_named, "파.pdf"), words),
            ),
            Triple(
                capture(OriginType.RECORD, sound("하"), "판서" to file(AttachmentRole.PHOTO), note = "사진과 적은 말"),
                listOf(text(R.string.deleting_photos_stay, 1), text(R.string.deleting_words_stay)),
                listOf(here, words),
            ),
            Triple(capture(OriginType.SHARE, one("자")), listOf(text(R.string.deleting_record_stays)), listOf(deleted)),
        )
        val stock = stock().stateIn<Stock?>(store.scope(), SharingStarted.Eagerly, null)
        val row = MutableStateFlow<Captures.Listed?>(null)
        compose.setContent {
            val shown by stock.collectAsState()
            val of by row.collectAsState()
            DeletingDialog(model, damagedKept = false)
            CaptureList(listOfNotNull(of), { shown?.leftOf(it) })
        }

        for ((capture, says, shows) in states) {
            row.value = phone.captures.listed().single { it.id == capture }
            compose.waitUntil(TIMEOUT) { stock.value?.of(capture).orEmpty().isNotEmpty() }
            val thing = stock.value!!.of(capture).first { it is Thing.Sound || it is Thing.File && it.entry.attachment.originalFilename!! in "라.pdf 사.pdf 아.pdf 자.pdf 타.pdf" }
            model.ask(thing, "원본")
            val whole = if (thing is Thing.Sound) arrayOf(text(R.string.deleting_whole_recording)) else emptyArray()
            assertSays(text(R.string.deleting_goes), *whole, *says.toTypedArray(), text(R.string.deleting_copies_stay))

            press(R.string.for_good)

            for (word in shows) waitFor(hasText(word) or hasContentDescription(word))
            for (label in listOf(noSound, deleted, here) - shows.toSet()) compose.onNodeWithText(label).assertDoesNotExist()
        }
    }

    @Test
    fun `a file that is a part of a recording too says which, and the recording keeps the rest`() {
        val lecture = capture(OriginType.RECORD, "앞" to file(AttachmentRole.AUDIO_SEGMENT, seq = 0), "뒤" to file(AttachmentRole.AUDIO_SEGMENT, seq = 1))
        phone.time.pass(Duration.ofMinutes(5))
        capture(OriginType.IMPORT, "앞" to file(AttachmentRole.FILE, "앞.m4a"), "앞" to file(AttachmentRole.FILE, "또 앞.m4a"))
        show()

        ask("앞.m4a")

        val name = "2026-03-02 10:00 녹음"
        assertSays(
            text(R.string.deleting_goes), text(R.string.deleting_cut_recording, name), text(R.string.deleting_twins, 1), text(R.string.deleting_also_in, 1),
            text(R.string.deleting_record_stays), text(R.string.deleting_copies_stay),
        )
        press(R.string.for_good)
        compose.waitUntil(TIMEOUT) { phone.files.all().size == 1 }
        waitFor(hasContentDescription(text(R.string.for_good_named, name)))
        assertEquals(1, runBlocking { stock().first() }.of(lecture).size)
    }

    @Test
    fun `an Item no longer checked stays, one in the trash is said to be there, and closing the question deletes nothing`() {
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.TEXT, "공지.txt"))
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

        askSound()

        assertSays(
            text(R.string.deleting_goes), text(R.string.deleting_whole_recording), text(R.string.deleting_photos_stay, 1),
            text(R.string.deleting_no_sound_stays), text(R.string.deleting_copies_stay),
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
        val capture = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.TEXT, "공지.txt"))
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
    fun `asked again, what was chosen goes still, and what was made since is chosen as the first were`() {
        val capture = capture(OriginType.SHARE, "사진" to file(AttachmentRole.FILE, "사진.jpg"))
        task(capture, "고른 일")
        show()
        ask("사진.jpg")
        waitFor(hasText("고른 일 (할 일)"))
        compose.onNodeWithText("고른 일 (할 일)").performScrollTo().performClick().assertIsOn()
        val blob = phone.files.all().single()
        for ((title, fields) in listOf("그사이 만든 카드" to """{"refs":[{"key":"p","locators":[{"v":1,"kind":"document","blob":"$blob"}]}]}""", "그사이 만든 메모" to "{}")) {
            val made = phone.items.create(ItemData(ItemKind.NOTE, title, fields = wireJson.parseToJsonElement(fields).jsonObject))
            if (fields == "{}") phone.owner.write {
                val relation = RelationData("item:$made", RelationType.EVIDENCE, "capture:$capture")
                apply(CreateRelation(UUID.randomUUID().toString(), "${relation.from}|evidence|${relation.to}", relation))
            }
        }

        press(R.string.for_good)

        waitFor(hasText(text(R.string.deleting_again)))
        compose.onNodeWithText("고른 일 (할 일)").assertIsOn()
        compose.onNodeWithText("그사이 만든 카드 (메모)").assertIsOn()
        compose.onNodeWithText("그사이 만든 메모 (메모)").assertIsOff()
    }

    /** The list on the screen may be older than the rows. */
    @Test
    fun `of an original that is not there to delete it is not said that it was deleted when it was taken in again`() {
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))
        phone.db.lose()
        val before = runBlocking { UnnamedOriginals(phone.owner, phone.files).observe().first() }
        val name = (before.things.single() as Thing.File).entry.attachment.originalFilename!!
        show(flowOf(before))
        val again = capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "공지.txt"))

        ask(name)

        waitFor(hasText(text(R.string.deleting_gone, name)))
        assertEquals(null, model.state.value.asked)
        assertEquals(1, runBlocking { stock().first() }.of(again).size)
        assertEquals(1, phone.files.all().size)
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
        waitFor(hasText(text(R.string.deleting_files_left)))
        assertEquals("what is gone is not named any more", null, model.state.value.told?.name)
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
    fun `a quick note is asked about as the record it is, and goes`() {
        val capture = capture(OriginType.MANUAL, note = "내일 휴강")
        task(capture, "함께 지울 일")
        val words = wordsOf(capture)
        show()
        waitFor(hasText("내일 휴강"))
        compose.onNode(hasText(text(R.string.for_good))).performScrollTo().performClick()

        assertSays(text(R.string.deleting_goes_capture), text(R.string.deleting_made_capture), text(R.string.deleting_whole_capture), text(R.string.deleting_copies_stay))
        compose.onAllNodes(hasText("원본", substring = true) and hasAnyAncestor(isDialog())).assertCountEquals(0)
        store.fillDisk()
        press(R.string.for_good)
        compose.waitUntil(TIMEOUT) { model.state.value.told != null }
        waitFor(hasText(text(R.string.deleting_failed_capture, model.state.value.told!!.name!!)))
        store.freeDisk()

        compose.onNode(hasText(text(R.string.for_good))).performScrollTo().performClick()
        waitFor(hasText(text(R.string.deleting_goes_capture)))
        press(R.string.for_good)
        waitFor(hasText(text(R.string.materials_none)))
        assertEquals(emptyList<String>(), phone.items.items().map { it.title })
        compose.runOnIdle { model.ask(words, "내일 휴강") }
        waitFor(hasText(text(R.string.deleting_gone_capture)))
        assertEquals(null, model.state.value.told?.name)
    }

    /** Before anything of it is deleted: else its words would be in no list while its files are there. */
    @Test
    fun `the words of a record with a file are read in the list, and go with the record`() {
        capture(OriginType.SHARE, "공지" to file(AttachmentRole.FILE, "공지.txt"), note = "3층 게시판에서")
        show()
        waitFor(hasText("3층 게시판에서"))
        val words = hasContentDescription(" 글 ", substring = true)
        compose.onNode(words and hasText(text(R.string.materials_open))).performScrollTo().performClick()
        waitFor(hasText("3층 게시판에서") and hasAnyAncestor(isDialog()))
        press(R.string.capture_close)

        compose.onNode(words and hasText(text(R.string.for_good))).performScrollTo().performClick()
        assertSays(text(R.string.deleting_goes_capture), text(R.string.deleting_whole_capture), text(R.string.deleting_with_files, 1), text(R.string.deleting_copies_stay))
        press(R.string.for_good)

        waitFor(hasText(text(R.string.materials_none)))
        assertEquals(emptySet<String>(), phone.files.all())
        assertEquals(emptyList<Any>(), phone.db.cache().rowsOf("capture"))
    }

    @Test
    fun `it counts what else a record holds, and what of that another record keeps`() {
        val photo = file(AttachmentRole.PHOTO)
        val whole = capture(OriginType.SHARE, "칠판" to photo, "창문" to photo, "공지" to file(AttachmentRole.FILE, "공지.txt"), note = "내일 휴강")
        capture(OriginType.IMPORT, "공지" to file(AttachmentRole.FILE, "같은 공지.txt"))
        show()

        compose.runOnIdle { model.ask(wordsOf(whole), "내일 휴강") }

        assertSays(
            text(R.string.deleting_goes_capture), text(R.string.deleting_whole_capture), text(R.string.deleting_with_photos, 2),
            text(R.string.deleting_with_files, 1), text(R.string.deleting_stays_elsewhere, 1), text(R.string.deleting_copies_stay),
        )
    }

    private companion object {
        const val TIMEOUT = 10_000L

        /** What is said of a recording that loses a part, whichever it is. */
        const val CUT = "일부 구간이기도 합니다"
    }
}
