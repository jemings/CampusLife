package campuslife.android.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.HubRows
import campuslife.android.R
import campuslife.android.data.EntityRef
import campuslife.android.data.PhoneTime
import campuslife.android.data.Trash
import campuslife.android.data.UserData
import campuslife.android.data.hold
import campuslife.android.data.memoryDatabase
import campuslife.android.data.ownerOf
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.MutableEntity
import campuslife.wire.Progress
import campuslife.wire.TaskFields
import java.time.Duration
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** "휴지통" over the store: what was thrown away comes back, or goes for good after one question. */
@RunWith(AndroidJUnit4::class)
class TrashScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val store = ModelStore(memoryDatabase())
    private val time = PhoneTime()
    private val owner by lazy { ownerOf(store.db, clock = time) { time.elapsedMs } }
    private val items by lazy { UserData(owner) }
    private val model by lazy { TrashModel(items, Trash(owner), time, store.scope()) }

    @After
    fun close() = store.close()

    private fun task(title: String, thrown: Boolean = true): String {
        val id = items.create(ItemData(ItemKind.TASK, title, fields = TaskFields(Progress.PLANNED).toJson()))
        if (thrown) items.delete(EntityRef(MutableEntity.ITEM, id))
        return id
    }

    /** The user has two values of the Item [id] to choose from. */
    private fun conflictOf(id: String) = store.db.hold(
        """{"id":"${HubRows.id(2)}","rev":1,"entity_ref":"item:$id","mutation_id":"${HubRows.id(3)}",
            "set":{"title":{"from":"가","to":"나"}},"created_at":"2026-03-02T00:00:00.000Z"}""",
        "conflict_record",
    )

    private fun show(damagedKept: Boolean = false) = compose.setContent {
        Column {
            trashLine(model)?.content?.invoke()
            TrashScreen(model, time.instant(), damagedKept)
        }
    }

    private fun text(id: Int, vararg args: Any): String = ApplicationProvider.getApplicationContext<Context>().getString(id, *args)

    private fun waitForText(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun pressNamed(description: Int, of: String) {
        val named = text(description, of)
        compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(named).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription(named).performClick()
    }

    private fun shown() = items.items().map { it.title }

    /** The titles in the trash, once the last press is stored. */
    private fun waitForTrash(vararg titles: String) = compose.waitUntil(10_000) { model.entries.value?.map { it.title }?.toSet() == titles.toSet() }

    @Test
    fun `one thrown away is said, and taken back right after`() {
        val id = task("읽기 과제", thrown = false)
        show()

        model.throwAway(id, "읽기 과제")

        waitForText(text(R.string.trash_thrown, "읽기 과제"))
        waitForTrash("읽기 과제")
        compose.onNodeWithText(text(R.string.agenda_undo)).performClick()
        waitForText(text(R.string.trash_empty))
        assertEquals(listOf("읽기 과제"), shown())
        compose.onNodeWithText(text(R.string.agenda_undo)).assertDoesNotExist()
    }

    @Test
    fun `a row says the kind and until when it stays at the least, and brings the Item back`() {
        task("읽기 과제")
        show()

        waitForText("할 일 · 빨라야 4월 1일에 영구 삭제")
        pressNamed(R.string.trash_restore_named, "읽기 과제")

        waitForText(text(R.string.trash_empty))
        assertEquals(listOf("읽기 과제"), shown())
    }

    /** The clock says that the thirty days are over, and the phone was off for some of them. */
    @Test
    fun `one that is still there after its day is promised no day`() {
        task("읽기 과제")
        time.off(Duration.ofDays(40))
        show()

        waitForText("할 일 · 휴대폰이 켜져 있던 시간이 30일이 되면 영구 삭제")
    }

    /** No screen of this phone settles a conflict yet (#316). */
    @Test
    fun `one that a conflict keeps says so, has no button, and is not among those the trash is emptied of`() {
        val held = task("두 값이 있는 일")
        task("지울 일")
        conflictOf(held)
        show()

        waitForText("할 일 · " + text(R.string.trash_held))
        compose.onNodeWithContentDescription(text(R.string.for_good_named, "두 값이 있는 일")).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.trash_empty_out)).performClick()
        compose.onNodeWithText(text(R.string.trash_empty_ask, 1)).assertIsDisplayed()
        compose.onNode(hasText(text(R.string.for_good)) and hasAnyAncestor(isDialog())).performClick()
        waitForTrash("두 값이 있는 일")
    }

    @Test
    fun `one is deleted for good after one question, and none that was not named`() {
        listOf("지울 일", "남을 일").forEach { task(it) }
        show()

        pressNamed(R.string.for_good_named, "지울 일")
        compose.onNodeWithText(text(R.string.trash_delete_ask, "지울 일")).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.trash_delete_stays)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.for_good_damaged)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.materials_cancel)).performClick()
        compose.onNodeWithText(text(R.string.trash_delete_ask, "지울 일")).assertDoesNotExist()
        waitForTrash("지울 일", "남을 일")

        pressNamed(R.string.for_good_named, "지울 일")
        compose.onAllNodesWithText(text(R.string.for_good))[2].performClick()

        waitForTrash("남을 일")
        assertEquals(false, "지울 일" in store.db.query("SELECT group_concat(body) FROM mutation_outbox", null).use { it.moveToFirst(); it.getString(0) })
    }

    @Test
    fun `all are deleted after one question that says how many, and what a damaged copy keeps`() {
        listOf("하나", "둘").forEach { task(it) }
        show(damagedKept = true)
        waitForTrash("하나", "둘")

        waitForText(text(R.string.trash_empty_out))
        compose.onNodeWithText(text(R.string.trash_empty_out)).performClick()
        compose.onNodeWithText(text(R.string.trash_empty_ask, 2)).assertIsDisplayed()
        compose.onNodeWithText(text(R.string.for_good_damaged)).assertIsDisplayed()
        compose.onAllNodesWithText(text(R.string.for_good))[2].performClick()

        waitForText(text(R.string.trash_empty))
        // The question is not asked again of what comes to the trash next.
        task("셋")
        waitForTrash("셋")
        compose.waitForIdle()
        compose.onAllNodesWithText(text(R.string.trash_empty_ask, 1)).assertCountEquals(0)
    }

    @Test
    fun `a full disk is said, and everything is where it was`() {
        val kept = task("쓰던 일", thrown = false)
        task("버린 일")
        show()
        waitForTrash("버린 일")
        store.fillDisk()

        model.throwAway(kept, "쓰던 일")
        waitForText(text(R.string.trash_not_thrown))
        pressNamed(R.string.trash_restore_named, "버린 일")
        waitForText(text(R.string.trash_not_restored))
        pressNamed(R.string.for_good_named, "버린 일")
        compose.onAllNodesWithText(text(R.string.for_good))[1].performClick()
        waitForText(text(R.string.trash_not_deleted))

        waitForTrash("버린 일")
        assertEquals(listOf("쓰던 일"), shown())
    }

    /** With an original it was made of, by the trash itself, and by the end of its thirty days. */
    @Test
    fun `one that was deleted for good is offered no undo, whichever way it went`() {
        owner.look()
        val ways = listOf<(String) -> Unit>(
            { id -> owner.purge(emptySet()) { letGo(setOf(id)) } },
            { id -> model.deleteForGood(setOf(id)) },
            { _ -> repeat(2) { time.pass(Duration.ofDays(31)); owner.look() } },
        )
        show()
        for ((at, way) in ways.withIndex()) {
            val id = task("버린 일 $at", thrown = false)
            model.throwAway(id, "버린 일 $at")
            waitForText(text(R.string.trash_thrown, "버린 일 $at"))

            way(id)

            compose.waitUntil("way $at", 5_000) { model.state.value.undo == null }
            waitForText(text(R.string.trash_empty))
            assertEquals(null, model.state.value.told)
        }
    }

    /** As one pressed on a row that is about to go, or right as the undo is taken away. */
    @Test
    fun `a restore of what was deleted for good says that it was, and not that it is in the trash`() {
        val id = task("지운 일")
        owner.letGo(setOf(id))
        show()

        for ((at, press) in listOf({ model.restore(id) }, { model.throwAway(id, "지운 일") }, { model.restore(id) }).withIndex()) {
            // What is wrong is not the space, full or not.
            if (at == 2) store.fillDisk()
            press()
            waitForText(text(R.string.trash_gone))
            compose.onNodeWithText(text(R.string.trash_not_restored)).assertDoesNotExist()
            model.dismissTold()
            compose.waitUntil(5_000) { model.state.value.told == null }
        }
    }

    /** As before the list shows the first. */
    @Test
    fun `a second press of restore says nothing, as the Item is back`() {
        val id = task("되돌릴 일")
        show()

        repeat(2) { model.restore(id) }

        waitForText(text(R.string.trash_empty))
        assertEquals(listOf("되돌릴 일"), shown())
        assertEquals(null, model.state.value.told)
    }

    @Test
    fun `where only what a conflict keeps is in the trash nothing is said to go by itself`() {
        store.db.hold(HubRows.course(1, "두 값이 있는 과목", deleted = true).data)
        conflictOf(HubRows.id(1))
        show()

        waitForText("과목 · " + text(R.string.trash_held))
        compose.onNodeWithText(text(R.string.trash_about)).assertDoesNotExist()
    }

    @Test
    fun `an undo pressed too late, as after a sleep, does nothing`() {
        val id = task("읽기 과제", thrown = false)
        show()
        model.throwAway(id, "읽기 과제")
        waitForText(text(R.string.agenda_undo))
        waitForTrash("읽기 과제")
        time.now += Duration.ofMinutes(1)

        compose.onNodeWithText(text(R.string.agenda_undo)).performClick()

        compose.waitForIdle()
        assertEquals(emptyList<String>(), shown())
    }
}
