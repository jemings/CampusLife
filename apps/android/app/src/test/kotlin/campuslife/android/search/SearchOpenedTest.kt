package campuslife.android.search

import android.content.Intent
import android.os.Bundle
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.AppGraph
import campuslife.android.CampusLifeApplication
import campuslife.android.MainActivity
import campuslife.android.MainActivity.Destination
import campuslife.android.R
import campuslife.android.agenda.ItemCreate
import campuslife.android.awaitUpkeep
import campuslife.android.data.Captures.Incoming
import campuslife.android.data.Captures.NewFile
import campuslife.android.data.EntityRef
import campuslife.android.data.Lectures
import campuslife.android.goTo
import campuslife.android.lectures.Lecture
import campuslife.android.lectures.Playing
import campuslife.android.lectures.Stop
import campuslife.android.play.Sounds
import campuslife.android.record.mpeg4
import campuslife.android.ui.AGENDA_CREATE
import campuslife.android.ui.AGENDA_LIST
import campuslife.android.ui.CREATE_SCREEN
import campuslife.android.ui.CREATE_TITLE
import campuslife.android.ui.DETAIL_PANE
import campuslife.android.ui.ITEM_SCREEN
import campuslife.android.ui.LECTURES_LIST
import campuslife.android.ui.LECTURE_PAGE
import campuslife.android.ui.RENAME_FIELD
import campuslife.android.ui.RENAME_SAVE
import campuslife.android.ui.SEARCH_RESULTS
import campuslife.android.ui.THINGS_LIST
import campuslife.wire.AttachmentRole
import campuslife.wire.CloudPolicy
import campuslife.wire.CreateRelation
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Origin
import campuslife.wire.OriginType
import campuslife.wire.RelationData
import campuslife.wire.RelationType
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

/** What is opened in the search is the search's until it is left: each event, and what becomes of the sound, of a form and of the tab. */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = SearchRig.FOLDED)
class SearchOpenedTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<CampusLifeApplication>()
    private val shelf = Shelf(app)
    private val rig = SearchRig(compose, app)
    private val sounds = Sounds()
    private val graph get() = app.graph

    @Before
    fun open() {
        begin()
        awaitUpkeep()
    }

    private fun begin() = ReflectionHelpers.setField(app, "graph\$delegate", lazyOf(AppGraph(app, openSound = sounds::open)))

    private fun sound(name: String): String = graph.captures.capture(
        Origin(OriginType.IMPORT),
        listOf(Incoming({ (mpeg4("soun") + name.toByteArray()).inputStream() }, NewFile(AttachmentRole.FILE, CloudPolicy.LOCAL_ONLY, filename = name, declaredMime = "audio/mp4"))),
    )

    private fun lecture(title: String) =
        shelf.item(ItemKind.LECTURE_SESSION, title, fields = """{"course_id":"${shelf.item(ItemKind.COURSE, "자료구조")}","date":{"date":"2026-03-02","tz":"Asia/Seoul"}}""")

    private fun bind(capture: String, lecture: String, title: String) {
        val thing = runBlocking { Lectures(graph.db, graph.items).observeStock().first() }.of(capture).single()
        graph.binding.bind(thing, Lecture(lecture, title, LocalDate.parse("2026-03-02"), courseId = null))
        runBlocking { withTimeout(10_000) { graph.binding.state.first { it.undo != null } } }
    }

    private fun text(id: Int) = hasText(app.getString(id))

    private fun listen(name: String) = hasContentDescription(app.getString(R.string.lectures_listen_named, name))

    private val isSounding get() = sounds.sounding() != null

    private fun View.isKeptLit(): Boolean = keepScreenOn || (this is ViewGroup && (0 until childCount).any { getChildAt(it).isKeptLit() })

    private fun listenFromSearch(name: String) {
        rig.press(name)
        rig.until { isSounding }
        compose.waitForIdle()
    }

    private fun listenInLecture(lecture: String, name: String) {
        rig.press(lecture)
        rig.waitFor(hasTestTag(LECTURE_PAGE))
        rig.waitFor(listen(name))
        compose.onNode(listen(name)).performScrollTo()
        rig.press(listen(name))
        rig.until { isSounding }
        compose.waitForIdle()
    }

    /** What sounds can be paused on the screen. */
    private fun assertPausable() {
        assertEquals(isSounding, compose.onAllNodes(text(R.string.player_pause)).fetchSemanticsNodes().isNotEmpty())
    }

    private fun typeOnForm(words: String) {
        rig.press(text(R.string.item_edit))
        rig.waitFor(hasTestTag(CREATE_TITLE))
        compose.onNode(hasTestTag(CREATE_TITLE)).performTextInput(words)
        compose.waitForIdle()
    }

    @Test
    fun `what plays goes on as the window folds, unfolds and turns`() = rig.launched {
        offMain { sound("특강.m4a") }
        rig.search("특강")
        listenFromSearch("특강.m4a")

        for (window in listOf(SearchRig.UNFOLDED, SearchRig.TURNED, SearchRig.FOLDED)) {
            rig.becomes(it, window)
            assertEquals(window, true, isSounding)
            assertPausable()
            it.onActivity { shown -> assertEquals("a dark screen would stop it", true, shown.window.decorView.isKeptLit()) }
        }
        assertEquals("opened once", 1, sounds.made.size)
    }

    @Test
    fun `the tab the search is opened over sounds no more`() = rig.launched {
        offMain { sound("특강.m4a") }
        compose.goTo(Destination.CAPTURE)
        rig.waitFor(listen("특강.m4a"))
        compose.onAllNodes(listen("특강.m4a")).onFirst().performScrollTo()
        rig.press(listen("특강.m4a") and hasAnyAncestor(hasTestTag(THINGS_LIST)))
        rig.until { isSounding }

        rig.press(hasContentDescription(app.getString(R.string.search)))

        assertEquals(false, isSounding)
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `another result ends what plays, and the one pressed again does not`() = rig.launched {
        offMain {
            sound("특강.m4a")
            shelf.note("특강 메모")
        }
        rig.search("특강")
        listenFromSearch("특강.m4a")

        val playing = sounds.sounding()
        rig.press("특강.m4a")
        compose.waitForIdle()
        assertSame("not begun again", playing, sounds.sounding())
        assertPausable()

        rig.press("특강 메모")
        rig.waitFor(hasText("특강 메모") and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        assertEquals(false, isSounding)
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `a recording open on a tab is there, where it rested, after another was heard in the search`() = rig.launched {
        offMain {
            sound("특강.m4a")
            sound("세미나.m4a")
        }
        compose.goTo(Destination.CAPTURE)
        rig.press(listen("특강.m4a") and hasAnyAncestor(hasTestTag(THINGS_LIST)))
        rig.until { isSounding }
        sounds.sounding()!!.atMs = 5_000
        rig.search("세미나")
        listenFromSearch("세미나.m4a")

        rig.back(it)
        assertEquals(false, isSounding)
        rig.back(it)

        rig.waitFor(hasText("특강.m4a") and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        assertEquals(false, isSounding)
        rig.press(text(R.string.player_play))
        rig.until { isSounding }
        assertEquals(5_000, sounds.sounding()!!.atMs)
    }

    @Test
    fun `another destination and a notification end what plays, and it is not open there`() = rig.launched {
        offMain { sound("특강.m4a") }
        for (leave in listOf<() -> Unit>({ compose.goTo(Destination.CAPTURE) }, { it.onActivity { shown -> shown.openItem("00000004-0000-4000-8000-000000000004") } })) {
            rig.search("특강")
            listenFromSearch("특강.m4a")

            leave()
            compose.waitForIdle()

            compose.onNode(rig.field).assertDoesNotExist()
            assertEquals(false, isSounding)
        }
        compose.goTo(Destination.CAPTURE)
        rig.waitFor(text(R.string.capture_photo))
    }

    @Test
    fun `a lecture's recording ends as its material is closed, and the lecture stays until back again`() = rig.launched {
        offMain {
            val capture = sound("특강.m4a")
            bind(capture, lecture("3강 트리"), "3강 트리")
        }
        rig.search("3강")
        listenInLecture("3강 트리", "특강.m4a")

        rig.becomes(it, SearchRig.UNFOLDED)
        assertEquals(true, isSounding)
        assertPausable()
        rig.becomes(it, SearchRig.FOLDED)

        rig.back(it)
        assertEquals(false, isSounding)
        rig.waitFor(hasTestTag(LECTURE_PAGE))

        rig.back(it)
        rig.waitFor(rig.result("3강 트리"))
        rig.back(it)
        compose.goTo(Destination.LECTURES)
        rig.waitFor(hasTestTag(LECTURES_LIST))
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `another result ends what plays in a lecture, and leaves the lecture`() = rig.launched {
        offMain {
            bind(sound("특강.m4a"), lecture("3강 트리"), "3강 트리")
            shelf.note("3강 메모")
        }
        rig.search("3강")
        listenInLecture("3강 트리", "특강.m4a")

        rig.press("3강 메모")

        rig.waitFor(hasText("3강 메모") and hasAnyAncestor(hasTestTag(DETAIL_PANE)))
        assertEquals(false, isSounding)
        assertNull(graph.searchDetails.lectures.open.value)
    }

    @Test
    fun `a lecture left by its own button leads back to the results`() = rig.launched {
        offMain { lecture("3강 트리") }
        rig.search("3강")
        rig.press("3강 트리")

        rig.press(text(R.string.lectures_back))

        rig.waitFor(rig.result("3강 트리"))
        compose.onNode(hasTestTag(LECTURES_LIST)).assertDoesNotExist()
    }

    @Test
    fun `a lecture open on its tab is there after another was open in the search`() = rig.launched {
        offMain {
            lecture("1강 그래프")
            lecture("3강 트리")
        }
        compose.goTo(Destination.LECTURES)
        rig.press(hasText("1강 그래프") and hasClickAction())
        rig.waitFor(hasTestTag(LECTURE_PAGE))

        rig.search("3강")
        rig.press("3강 트리")
        rig.waitFor(hasText("3강 트리") and hasAnyAncestor(hasTestTag(LECTURE_PAGE)))
        rig.back(it)
        rig.back(it)

        rig.waitFor(hasText("1강 그래프") and hasAnyAncestor(hasTestTag(LECTURE_PAGE)))
    }

    @Test
    fun `a card of a lecture opens in the search, in the place of the lecture`() = rig.launched {
        offMain {
            val card = shelf.item(ItemKind.FLASHCARD, "뿌리란?", body = "맨 위")
            val lecture = lecture("3강 트리")
            graph.owner.write { apply(CreateRelation(UUID.randomUUID().toString(), "item:$card|about|item:$lecture", RelationData("item:$card", RelationType.ABOUT, "item:$lecture"))) }
        }
        rig.search("3강")
        rig.press("3강 트리")
        rig.waitFor(text(R.string.cards_make))
        compose.onNode(hasText("뿌리란?")).performScrollTo()

        rig.press(hasText("뿌리란?"))

        rig.waitFor(hasText("맨 위") and hasAnyAncestor(hasTestTag(ITEM_SCREEN)))
        rig.back(it)
        rig.waitFor(rig.result("3강 트리"))
    }

    @Test
    fun `a card made for a lecture of the search leaves the search`() = rig.launched {
        offMain { lecture("3강 트리") }
        rig.search("3강")
        rig.press("3강 트리")
        rig.waitFor(text(R.string.cards_make))
        compose.onNode(text(R.string.cards_make)).performScrollTo()

        rig.press(text(R.string.cards_make))

        rig.waitFor(hasTestTag(CREATE_SCREEN))
        compose.onNode(rig.field).assertDoesNotExist()
        compose.goTo(Destination.LECTURES)
        rig.waitFor(hasTestTag(LECTURES_LIST))
    }

    @Test
    fun `a form opened in the search stays as the window folds, though nothing is typed on it`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.search("트리")
        rig.press("트리 과제")
        rig.press(text(R.string.item_edit))
        rig.waitFor(hasTestTag(CREATE_SCREEN))

        rig.becomes(it, SearchRig.UNFOLDED)
        compose.onNode(hasTestTag(CREATE_SCREEN)).assertExists()
        rig.becomes(it, SearchRig.FOLDED)
        compose.onNode(hasTestTag(CREATE_SCREEN)).assertExists()
    }

    @Test
    fun `back leaves the form, then the Item, then the search, and what was typed waits at the Item`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.search("트리")
        rig.press("트리 과제")
        typeOnForm(" 급함")

        rig.back(it)
        rig.waitFor(hasTestTag(ITEM_SCREEN))
        rig.back(it)
        rig.waitFor(hasTestTag(SEARCH_RESULTS))
        rig.back(it)
        compose.onNode(rig.field).assertDoesNotExist()

        compose.goTo(Destination.AGENDA)
        compose.onNode(hasTestTag(AGENDA_LIST)).assertExists()
        assertNull(graph.agenda.openItem.value)
        assertEquals(listOf("트리 과제 급함"), graph.agenda.creator.waiting.value.values.map { form -> form.draft.title })
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `another result leaves what is typed on a form to wait at its Item`() = rig.launched {
        offMain {
            shelf.task("트리 과제")
            shelf.task("트리 읽기")
        }
        rig.search("트리")
        rig.press("트리 과제")
        typeOnForm(" 급함")

        rig.press("트리 읽기")
        rig.waitFor(hasText("트리 읽기") and hasAnyAncestor(hasTestTag(ITEM_SCREEN)))
        rig.press("트리 과제")
        rig.press(text(R.string.item_edit))

        rig.waitFor(hasText("트리 과제 급함") and hasTestTag(CREATE_TITLE))
    }

    @Test
    fun `a form typed on in the search waits at its Item as another destination is gone to`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.search("트리")
        rig.press("트리 과제")
        typeOnForm(" 급함")

        compose.goTo(Destination.CAPTURE)
        compose.waitForIdle()

        assertNull(graph.agenda.creator.form.value)
        assertEquals(listOf("트리 과제 급함"), graph.agenda.creator.waiting.value.values.map { form -> form.draft.title })
    }

    @Test
    fun `a form put back on the tab and given up is gone`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        compose.goTo(Destination.AGENDA)
        it.onActivity { graph.agenda.creator.start() }
        rig.waitFor(hasTestTag(CREATE_TITLE))
        compose.onNode(hasTestTag(CREATE_TITLE)).performTextInput("중간 보고서")
        rig.search("트리")
        rig.press("트리 과제")
        rig.waitFor(hasTestTag(ITEM_SCREEN))
        compose.goTo(Destination.AGENDA)
        rig.waitFor(hasText("중간 보고서") and hasTestTag(CREATE_TITLE))

        it.onActivity { graph.agenda.creator.cancel() }
        compose.waitForIdle()

        assertEquals(0, graph.agenda.creator.waiting.value.size)
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `the search button pressed in the search changes nothing`() = rig.launched {
        offMain {
            shelf.task("트리 과제")
            bind(shelf.note("다른 메모"), lecture("4강"), "4강")
        }
        rig.search("트리")
        rig.press("트리 과제")
        offMain { bind(shelf.note("트리 메모"), lecture("3강"), "3강") }
        rig.press(text(R.string.item_edit))
        rig.waitFor(hasTestTag(CREATE_SCREEN))

        rig.press(hasContentDescription(app.getString(R.string.search)))

        compose.onNode(hasTestTag(CREATE_SCREEN)).assertExists()
        assertEquals("트리", graph.search.words.value)
        assertNotNull(graph.binding.state.value.undo)
    }

    private val arrow get() = hasContentDescription(app.getString(R.string.search_back))

    /** One way back (One UI): the arrow beside the words is the system's. */
    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `the arrow goes back a step as the system does, and leaves the search last`() = rig.launched {
        offMain { bind(sound("특강.m4a"), lecture("3강 트리"), "3강 트리") }
        rig.search("3강")
        listenInLecture("3강 트리", "특강.m4a")

        rig.press(arrow)
        assertEquals(false, isSounding)
        rig.waitFor(hasTestTag(LECTURE_PAGE))

        rig.press(arrow)
        compose.onNode(hasTestTag(LECTURE_PAGE)).assertDoesNotExist()
        rig.waitFor(rig.result("3강 트리"))

        rig.press(arrow)
        compose.onNode(rig.field).assertDoesNotExist()
    }

    /** The results stand beside it, where the "강의" tab has what the lecture has. */
    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `a lecture of the search has its materials on its page, beside the results`() = rig.launched {
        offMain { bind(sound("특강.m4a"), lecture("3강 트리"), "3강 트리") }
        rig.search("3강")
        rig.press("3강 트리")

        rig.waitFor(hasText("특강.m4a", substring = true) and hasAnyAncestor(hasTestTag(LECTURE_PAGE)))

        compose.onNode(hasTestTag(SEARCH_RESULTS)).assertExists()
    }

    @Test
    fun `words open in the search are deleted for good from there`() = rig.launched {
        offMain { shelf.note("트리 메모") }
        rig.search("트리")
        rig.press("트리 메모")

        rig.press(hasContentDescription(app.getString(R.string.for_good_named, app.getString(R.string.things_text, "")).trim(), substring = true))
        rig.press(text(R.string.for_good) and hasAnyAncestor(isDialog()))

        rig.waitFor(text(R.string.search_none))
    }

    /** What is pressed is looked for first, and has no part in the player until it is found (#179 decision 4). */
    @Test
    fun `a recording pressed as the app is left is silent behind another app, and open as it is back`() {
        offMain {
            repeat(1500) { shelf.file("자료 $it.txt", "$it") }
            sound("특강.m4a")
        }
        shown { screen ->
            rig.search("특강")
            rig.waitFor(rig.result("특강.m4a"))
            val key = graph.search.found.value!!.hits.single().key
            compose.runOnUiThread { graph.search.open(key) }
            screen.pause().stop()

            val heard = graph.searchDetails.stock.evidence.heard
            runBlocking { withTimeout(10_000) { heard.first { it?.playing is Playing.Silent || isSounding } } }

            assertEquals(false, isSounding)
            assertEquals(Playing.Paused(Stop.AWAY), heard.value?.playing)
            screen.start().resume()
            rig.waitFor(text(R.string.player_play))
        }
    }

    @Test
    fun `an original saved from the search asks where`() {
        offMain { shelf.file("자료.bin", "\u0000\u0001\u0002") }
        shown { screen ->
            rig.search("자료")
            rig.press("자료.bin")
            rig.press(hasContentDescription(app.getString(R.string.materials_save_named, "자료.bin")))

            var asked: Intent? = null
            rig.until { shadowOf(screen.get()).nextStartedActivity.also { asked = it } != null }

            assertEquals(Intent.ACTION_CREATE_DOCUMENT, asked?.action)
        }
    }

    @Test
    fun `the to-do tab has the Item open that it had before one was open in the search`() = rig.launched {
        var ours = ""
        offMain {
            ours = shelf.task("보고서")
            shelf.task("트리 과제")
        }
        compose.goTo(Destination.AGENDA)
        it.onActivity { graph.agenda.open(ours) }
        rig.search("트리")
        rig.press("트리 과제")
        rig.waitFor(hasTestTag(ITEM_SCREEN))

        rig.back(it)
        rig.back(it)

        rig.waitFor(hasText("보고서") and hasAnyAncestor(hasTestTag(ITEM_SCREEN)))
        assertEquals(ours, graph.agenda.openItem.value)
    }

    @Test
    fun `a new Item half typed on the to-do tab is open there after an Item was open in the search`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        compose.goTo(Destination.AGENDA)
        rig.press(hasTestTag(AGENDA_CREATE))
        compose.onNode(hasTestTag(CREATE_TITLE)).performTextInput("중간 보고서")
        rig.search("트리")
        rig.press("트리 과제")
        rig.waitFor(hasTestTag(ITEM_SCREEN))

        compose.goTo(Destination.AGENDA)

        rig.waitFor(hasText("중간 보고서") and hasTestTag(CREATE_TITLE))
    }

    private fun shown(saved: Bundle? = null, intent: Intent = Intent(app, MainActivity::class.java), work: (ActivityController<MainActivity>) -> Unit) {
        val screen = Robolectric.buildActivity(MainActivity::class.java, intent).let { if (saved == null) it.setup() else it.setup(saved) }
        try {
            work(screen)
        } finally {
            if (!screen.get().isDestroyed) screen.pause().stop().destroy()
        }
    }

    /** What [work] left on the screen, in the process after the one it was in; [between] is done after the screen was saved. */
    private fun afterProcess(work: () -> Unit, between: () -> Unit = {}, then: (ActivityController<MainActivity>) -> Unit) {
        val saved = Bundle()
        shown { screen ->
            work()
            screen.pause().stop().saveInstanceState(saved).destroy()
        }
        between()
        begin()
        shown(saved, work = then)
    }

    private fun back(screen: ActivityController<MainActivity>) {
        screen.get().onBackPressedDispatcher.onBackPressed()
        compose.waitForIdle()
    }

    @Test
    fun `after the process is gone the tab still has what it had before the search opened an Item`() {
        var ours = ""
        offMain {
            ours = shelf.task("보고서")
            shelf.task("트리 과제")
        }
        afterProcess({
            compose.goTo(Destination.AGENDA)
            graph.agenda.open(ours)
            rig.search("트리")
            rig.press("트리 과제")
            rig.waitFor(hasTestTag(ITEM_SCREEN))
        }) {
            rig.waitFor(hasText("트리 과제") and hasAnyAncestor(hasTestTag(ITEM_SCREEN)))
            back(it)
            rig.waitFor(hasTestTag(SEARCH_RESULTS))
            back(it)
            rig.waitFor(hasText("보고서") and hasAnyAncestor(hasTestTag(ITEM_SCREEN)))
            assertEquals(ours, graph.agenda.openItem.value)
        }
    }

    private fun item(id: String) = EntityRef(MutableEntity.ITEM, id)

    private val waits get() = text(R.string.campus_edit_kept)

    /** One may change one's mind for as long as the trash keeps it (D55). */
    @Test
    fun `what was typed over an Item in the search is there as the Item is back from the trash, the process dead between`() {
        var task = ""
        offMain { task = shelf.task("트리 과제") }
        afterProcess({
            rig.search("트리")
            rig.press("트리 과제")
            typeOnForm(" 급함")
            compose.runOnIdle { graph.search.back() }
            rig.waitFor(text(R.string.trash_throw))
            compose.onNode(text(R.string.trash_throw)).performScrollTo()
            rig.press(text(R.string.trash_throw))
            rig.waitFor(text(R.string.search_none))
        }) {
            rig.waitFor(text(R.string.search_none))
            offMain { graph.items.restore(item(task)) }

            rig.press("트리 과제")
            rig.waitFor(waits)
            rig.press(text(R.string.item_edit))

            rig.waitFor(hasText("트리 과제 급함") and hasTestTag(CREATE_TITLE))
        }
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `a name half typed for a lecture of the search stays over turning, back and the trash`() = rig.launched {
        var lecture = ""
        offMain { lecture = lecture("3강 트리") }
        val rename = hasContentDescription(app.getString(R.string.rename_named, "3강 트리"))
        rig.search("3강")
        rig.press("3강 트리")
        rig.waitFor(rename)
        rig.press(rename)
        rig.waitFor(hasTestTag(RENAME_FIELD))
        compose.onNode(hasTestTag(RENAME_FIELD)).performTextInput("의 순회")

        rig.becomes(it, SearchRig.TURNED)
        rig.waitFor(hasTestTag(RENAME_FIELD) and hasText("3강 트리의 순회"))
        compose.runOnIdle { graph.renaming.setAside() }
        compose.onNode(text(R.string.trash_throw)).performScrollTo()
        rig.press(text(R.string.trash_throw))
        rig.waitFor(text(R.string.search_none))
        offMain { graph.items.restore(item(lecture)) }

        rig.press("3강 트리")
        rig.waitFor(rename)
        rig.press(rename)
        rig.waitFor(hasTestTag(RENAME_FIELD) and hasText("3강 트리의 순회"))
        rig.press(hasTestTag(RENAME_SAVE))
        rig.waitFor(rig.result("3강 트리의 순회"))
    }

    @Test
    fun `a card half typed for a lecture of the search waits at the lecture, in the trash between or not`() = rig.launched {
        var lecture = ""
        offMain { lecture = lecture("3강 트리") }
        rig.search("3강")
        rig.press("3강 트리")
        rig.press(text(R.string.cards_make))
        rig.waitFor(hasTestTag(CREATE_TITLE))
        compose.onNode(hasTestTag(CREATE_TITLE)).performTextInput("루트란?")
        compose.runOnIdle { graph.cards.writer.setAside() }
        offMain {
            graph.items.delete(item(lecture))
            graph.items.restore(item(lecture))
        }

        rig.search("3강")
        rig.press("3강 트리")
        rig.waitFor(waits)
        rig.press(text(R.string.cards_make))

        rig.waitFor(hasText("루트란?") and hasTestTag(CREATE_TITLE))
    }

    /** As the thirty days of the trash end while the app is not there. */
    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `what went for good before the process began again is open nowhere, nor is what was typed for it`() {
        var lecture = ""
        offMain { lecture = lecture("3강 트리") }
        afterProcess({
            compose.runOnIdle { graph.cards.writer.run { start(ItemCreate.CARD.copy(lecture = ItemCreate.OfLecture(lecture, "3강 트리"))); type { it.copy(title = "루트란?") }; setAside() } }
            rig.search("3강")
            rig.press("3강 트리")
            rig.waitFor(hasTestTag(LECTURE_PAGE))
            compose.runOnIdle { graph.renaming.lecture(lecture) }
            rig.until { graph.renaming.asked.value != null }
            compose.runOnIdle { graph.renaming.type("3강 트리의 순회") }
            compose.runOnIdle { graph.renaming.setAside() }
        }, between = {
            offMain {
                graph.items.delete(item(lecture))
                graph.trash.deleteForGood(setOf(lecture))
                runBlocking { withTimeout(10_000) { while (graph.db.cache().get("item", lecture) != null) delay(20) } }
            }
        }) {
            rig.waitFor(text(R.string.search_none))
            awaitUpkeep()
            rig.until { graph.renaming.asked.value == null && graph.cards.writer.typed().isEmpty() }
            assertNull(graph.searchDetails.lectures.open.value)
            assertEquals(emptyList<String>(), graph.search.holding().filter { "3강" in it })
        }
    }

    /** All the states of the app share about a megabyte, and with more the app dies as it is put away. */
    @Test
    fun `words longer than the system keeps are not saved, and what is open is`() {
        offMain { shelf.task("트리 과제") }
        val saved = Bundle()
        shown { screen ->
            rig.search("트리")
            rig.press("트리 과제")
            rig.waitFor(hasTestTag(ITEM_SCREEN))
            graph.search.type("가".repeat(300_000))
            rig.until { graph.search.found.value?.query?.length == 300_000 }
            compose.waitForIdle()
            screen.pause().stop().saveInstanceState(saved).destroy()
        }
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(saved)
            assertTrue("${parcel.dataSize()}", parcel.dataSize() < 200_000)
        } finally {
            parcel.recycle()
        }
        begin()
        shown(saved) {
            rig.waitFor(hasText("트리 과제") and hasAnyAncestor(hasTestTag(ITEM_SCREEN)))
            assertEquals("", graph.search.words.value)
        }
    }

    @Test
    fun `a lecture open in the search is open there after the process is gone`() {
        offMain { lecture("3강 트리") }
        afterProcess({
            rig.search("3강")
            rig.press("3강 트리")
            rig.waitFor(hasTestTag(LECTURE_PAGE))
        }) { rig.waitFor(hasTestTag(LECTURE_PAGE)) }
    }

    private fun formOfTheTabAfterProcess(first: () -> Unit) {
        var ours = ""
        offMain {
            ours = shelf.task("보고서")
            shelf.task("트리 과제")
        }
        afterProcess({
            compose.goTo(Destination.AGENDA)
            compose.runOnUiThread { graph.agenda.open(ours) }
            typeOnForm(" 급함")
            rig.search("트리")
            rig.press("트리 과제")
            rig.waitFor(hasTestTag(ITEM_SCREEN))
        }) {
            first()
            compose.goTo(Destination.AGENDA)
            rig.waitFor(hasText("보고서 급함") and hasTestTag(CREATE_TITLE))
        }
    }

    @Test
    fun `a form of the tab is open there after the process went under the search`() =
        formOfTheTabAfterProcess { rig.until { graph.agenda.creator.waiting.value.isNotEmpty() } }

    @Test
    fun `a form of the tab is open there though the search is left before the forms are read again`() = formOfTheTabAfterProcess {}

    @Test
    fun `after the process is gone the results are where they were`() {
        offMain {
            repeat(30) { shelf.shared("트리 글 $it") }
            repeat(40) { shelf.task("트리 %02d".format(it)) }
        }
        var before = 0
        afterProcess({
            rig.search("트리")
            rig.until { graph.search.found.value?.let { found -> found.hits.size == 70 && !found.pending } == true }
            rig.scrollTo("트리 20")
            before = rig.place()
            assertNotEquals(0, before)
        }) {
            rig.until { graph.search.found.value?.pending == false }
            compose.waitForIdle()
            assertEquals(before, rig.place())
        }
    }

    @Test
    fun `a recording that was heard in the search is open and silent after the process is gone`() {
        offMain { sound("특강.m4a") }
        afterProcess({
            rig.search("특강")
            listenFromSearch("특강.m4a")
        }) {
            rig.waitFor(text(R.string.player_play))
            assertEquals(false, isSounding)
        }
    }

    @Test
    fun `what is thrown away from the search leaves it, and the tab is as it was`() = rig.launched {
        offMain { shelf.task("트리 과제") }
        rig.search("트리")
        rig.press("트리 과제")
        compose.onNode(text(R.string.trash_throw)).performScrollTo()

        rig.press(text(R.string.trash_throw))

        rig.waitFor(text(R.string.search_none))
        assertNull(graph.agenda.openItem.value)
    }

    @Test
    @Config(qualifiers = SearchRig.UNFOLDED)
    fun `what goes while it is open in the search is heard no more, nor open on a tab`() = rig.launched {
        var capture = ""
        var item = ""
        offMain {
            capture = sound("특강.m4a")
            item = shelf.task("특강 과제")
        }
        rig.search("특강")
        listenFromSearch("특강.m4a")

        offMain { graph.owner.purgeCapture(capture) {} }
        rig.until { rig.shown(listOf("특강.m4a")).isEmpty() && !isSounding }

        rig.press("특강 과제")
        rig.waitFor(hasTestTag(ITEM_SCREEN))
        offMain { graph.items.delete(EntityRef(MutableEntity.ITEM, item)) }
        rig.waitFor(text(R.string.search_none_open))
        assertNull(graph.agenda.openItem.value)
    }

    @Test
    fun `what was bound in the search can be taken back after a fold, until the search is left`() = rig.launched {
        offMain { bind(shelf.note("트리 메모"), lecture("3강"), "3강") }
        rig.search("트리")
        rig.press("트리 메모")
        offMain { bind(shelf.note("다른 메모"), lecture("4강"), "4강") }

        rig.becomes(it, SearchRig.UNFOLDED)
        assertNotNull(graph.binding.state.value.undo)

        rig.back(it)
        rig.back(it)
        compose.waitForIdle()
        assertNull("the search was left", graph.binding.state.value.undo)
    }

    /** The window was swiped away while a recording goes on, which keeps the process and with it the search. */
    @Test
    fun `a notification that opens the app anew shows its own tab, and not the search left behind`() {
        offMain { shelf.task("트리 과제") }
        shown {
            rig.search("트리")
            rig.press("트리 과제")
        }

        shown(intent = Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_SHOW_RECORDING)) {
            compose.waitForIdle()
            compose.onNode(rig.field).assertDoesNotExist()
            assertEquals(false to Destination.RECORD, graph.search.searching.value to it.get().shown)
            assertNull(graph.agenda.openItem.value)
        }
    }
}
