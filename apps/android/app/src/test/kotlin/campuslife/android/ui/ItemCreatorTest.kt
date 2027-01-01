package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.agenda.ItemChange
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.UserData
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import campuslife.wire.wireJson
import java.io.IOException
import java.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The create form's save against its store (#117 PR4 Fix 1 row 5, #205): the form stays until the Items are stored, a
 * store that fails says so on the form it was pressed on or, that form closed, on the tab, and while a save is stored
 * its form takes no typing and a second press makes nothing.
 */
@RunWith(AndroidJUnit4::class)
class ItemCreatorTest {
    private val scopes = mutableListOf<CoroutineScope>()
    private val stored = mutableListOf<List<ItemData>>()

    @After
    fun close() = scopes.forEach { it.cancel() }

    @Test
    fun `a save the store fails keeps the form as typed and says so, and the next one stores it`() {
        var full = true
        val creator = ItemCreator({ items, _ -> if (full) throw IllegalStateException("disk full", IOException()) else items.also { stored += it }.map { "id" } }, scope(Dispatchers.Unconfined))
        typed(creator)

        creator.save()

        assertEquals("보고서", creator.form.value?.draft?.title)
        assertEquals(true, creator.form.value?.failed)
        assertNull(creator.savingForm.value)
        assertEquals(emptyList<List<ItemData>>(), stored)

        full = false
        creator.save()
        assertEquals(1, stored.single().size)
        assertNull(creator.form.value)
    }

    @Test
    fun `the form stays until its Items are stored, and a second press meanwhile stores nothing more`() {
        val held = Held()
        val creator = ItemCreator({ items, _ -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)

        assertEquals(true, creator.save())
        assertEquals(false, creator.save())
        assertEquals("보고서", creator.form.value?.draft?.title)
        assertEquals(creator.form.value?.id, creator.savingForm.value)

        held.runAll()
        assertEquals(1, stored.size)
        assertNull(creator.form.value)
        assertNull(creator.savingForm.value)
    }

    @Test
    fun `a form started anew while one is being stored is not closed by that save, and takes typing`() {
        val held = Held()
        val creator = ItemCreator({ items, _ -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()
        creator.start()
        creator.type { it.copy(title = "다음") }

        held.runAll()

        assertEquals(1, stored.size)
        assertEquals("다음", creator.form.value?.draft?.title)
    }

    @Test
    fun `a save that fails after its form was cancelled says so on the tab, and the next form starts with no failure`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()

        held.runAll()
        creator.start()

        assertEquals(false, creator.form.value?.failed)
        assertEquals(ItemCreator.Lost("보고서", 1), creator.lost.value)
    }

    @Test
    fun `a save that fails while a form started anew is open says so on the tab, not on that form`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        repeating(creator)
        creator.save()
        creator.cancel()
        creator.start()
        creator.type { it.copy(title = "다음") }

        held.runAll()

        assertEquals(false, creator.form.value?.failed)
        assertEquals("다음", creator.form.value?.draft?.title)
        assertEquals(ItemCreator.Lost("동아리", 2), creator.lost.value)
    }

    @Test
    fun `what is typed while the form's save is stored is not taken, and the form closes once it is stored`() {
        val held = Held()
        val creator = ItemCreator({ items, _ -> items.also { stored += it }.map { "id" } }, scope(held))
        typed(creator)
        creator.typeReminder("2026-03-05", "08:00")
        creator.addReminder()
        val reminder = Instant.parse("2026-03-04T23:00:00Z")
        creator.save()

        creator.type { it.copy(title = "고친 제목") }
        creator.removeReminder(reminder)
        creator.typeReminder("2026-03-05", "09:00")
        creator.addReminder()

        assertEquals("보고서", creator.form.value?.draft?.title)
        assertEquals(listOf(reminder), creator.form.value?.draft?.reminders)
        assertEquals(ItemCreator.Reminder(), creator.form.value?.reminder)
        held.runAll()
        assertEquals("보고서", stored.single().single().title)
        assertNull(creator.form.value)
    }

    @Test
    fun `a save that fails on its open form says so there and lets it be typed again`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()

        held.runAll()
        creator.type { it.copy(title = "보고서 2") }

        assertEquals(true, creator.form.value?.failed)
        assertEquals("보고서 2", creator.form.value?.draft?.title)
        assertNull(creator.lost.value)
    }

    @Test
    fun `a lost save stays through the form cleared and another opened, and ends with 닫기`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()
        creator.cancel()
        held.runAll()

        creator.start()
        creator.leave()
        creator.start()

        assertEquals(ItemCreator.Lost("보고서", 1), creator.lost.value)
        creator.dismissLost()
        assertNull(creator.lost.value)
    }

    /** The form says it failed a moment before the save says it ended. */
    @Test
    fun `a form set aside just as its save fails comes back`() {
        val held = Held()
        val creator = ItemCreator(::full, scope(held))
        typed(creator)
        creator.save()
        var storing: Long? = null
        scope(Dispatchers.Unconfined).launch {
            creator.form.first { it?.failed == true }
            storing = creator.savingForm.value
            creator.setAside()
        }

        held.runAll()

        assertEquals("the save is still named", true, storing != null)
        creator.start()
        assertEquals("보고서", creator.form.value?.draft?.title)
    }

    /** A form is over an Item that is deleted for good, and a card's over a lecture that is (D55). */
    @Test
    fun `what is typed over an Item that is gone for good is forgotten, and so is a card for a lecture that is`() {
        val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        val (gone, here) = listOf("gone", "here").map { UserData.ItemView(it, ItemKind.TASK, buildJsonObject { put("title", "할 일 $it") }) }
        for (view in listOf(gone, here)) {
            creator.change(view)
            creator.type { it.copy(body = "typed") }
        }
        creator.start(ItemCreate.CARD.copy(lecture = ItemCreate.OfLecture("lecture", "트리")))
        creator.type { it.copy(title = "루트란?") }
        creator.forget { it == "here" || it == "lecture" }
        assertEquals(listOf("lecture", "here"), creator.typed().map { it.key })

        creator.forget { it == "here" }

        assertEquals(listOf("here"), creator.typed().map { it.key })
        creator.start(ItemCreate.CARD)
        creator.type { it.copy(title = "과목 카드") }
        creator.forget { false }
        assertEquals("a card of no lecture", listOf("과목 카드"), creator.typed().map { it.draft.title })
    }

    @Test
    fun `a card half made for a lecture waits for that lecture alone, in this process and in the one after it`() {
        val ofLecture = ItemCreate.CARD.copy(lecture = ItemCreate.OfLecture("lecture", "트리"))
        for (dies in listOf(false, true)) {
            var creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined), blank = ItemCreate.CARD)
            creator.start(ofLecture)
            creator.type { it.copy(title = "루트란?") }
            creator.setAside()
            if (dies) creator.saved()!!.let { saved -> creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined), blank = ItemCreate.CARD).also { it.restore(saved) { LECTURE } } }

            creator.start()
            assertEquals("", creator.form.value?.draft?.title)
            creator.start(ofLecture)
            assertEquals("루트란?", creator.form.value?.draft?.title)

            val gone = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined), blank = ItemCreate.CARD)
            gone.restore(creator.saved()!!) { null }
            assertEquals("the lecture went with the process", emptyList<Any>(), gone.typed())
        }
    }

    /** Its Item is read beside the screen, where a notification may have opened another meanwhile. */
    @Test
    fun `a form that comes back after something else was opened waits, and one that comes before is open`() {
        val before = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        before.change(LECTURE)
        before.type { it.copy(title = "트리 순회") }
        for (isLate in listOf(false, true)) {
            val held = Held()
            val creator = ItemCreator({ _, _ -> emptyList() }, scope(held))
            creator.restore(before.saved()!!) { LECTURE }
            if (isLate) creator.setAside()

            held.runAll()

            assertEquals("late: $isLate", if (isLate) null else "트리 순회", creator.form.value?.draft?.title)
            assertEquals(listOf("트리 순회"), creator.typed().map { it.draft.title })
        }
    }

    /** It was typed since the process began, and what the one before saved is older. */
    @Test
    fun `what comes back does not take the place of what is typed for the same since`() {
        val before = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        for ((of, title) in listOf(before to "전에 적은 것", creator to "새로 적은 것")) {
            of.start()
            of.type { it.copy(title = title) }
            of.setAside()
        }

        creator.restore(before.saved()!!)

        assertEquals(listOf("새로 적은 것"), creator.typed().map { it.draft.title })
    }

    @Test
    fun `every field of a new form is there after the process is gone`() {
        val typed = ItemCreate.Draft(
            kind = ItemKind.EVENT, title = "동아리", repeat = true, date = "2026-03-02", time = "10:00", endDate = "2026-03-03", endTime = "11:00",
            reminders = listOf(Instant.parse("2026-03-01T00:00:00Z")), weekdays = setOf(1, 3), start = "18:00", end = "20:00", from = "2026-03-02", until = "2026-03-30",
            body = "글", courseId = "course", dates = ItemCreate.Dates.SPAN, moveReminders = false,
        )
        val before = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        before.start()
        before.type { typed }
        before.typeReminder("2026-03-01", "08:")
        val after = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))

        after.restore(before.saved()!!)

        assertEquals(typed to ItemCreator.Reminder("2026-03-01", "08:"), after.typed().single().run { draft to reminder })
    }

    @Test
    fun `a reminder half typed over an Item is there as its form opens again`() {
        val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        val task = UserData.ItemView("item", ItemKind.TASK, buildJsonObject { put("title", "보고서") })
        creator.change(task)
        creator.typeReminder("2026-03-04", "08")
        creator.setAside()

        creator.change(task)

        assertEquals(ItemCreator.Reminder("2026-03-04", "08"), creator.form.value?.reminder)
    }

    /** Set aside, and the Item changed on its own screen before the process went. */
    @Test
    fun `what was not typed follows the Item, in this process and in the one after it`() {
        fun view(kind: String, json: String) = UserData.ItemView("item", ItemKind(kind), wireJson.parseToJsonElement("""{"id":"item","kind":"$kind",$json}""").jsonObject)
        val at = Instant.parse("2026-02-01T00:00:00Z")
        val words = mapOf<String, (ItemCreate.Draft) -> ItemCreate.Draft>(
            "title" to { it.copy(title = "적은 제목") },
            "body" to { it.copy(body = "") },
        )
        val course = mapOf<String, (ItemCreate.Draft) -> ItemCreate.Draft>("fields.course_id" to { it.copy(courseId = "c") })
        val reminders = mapOf<String, (ItemCreate.Draft) -> ItemCreate.Draft>("fields.reminders" to { it.copy(reminders = it.reminders + at) })
        val rows = listOf(
            Triple(
                view("assignment", """"title":"보고서","body":"한 쪽","due_at":"2026-03-05T10:00:00.000Z","fields":{"course_id":"a","reminders":["2026-03-04T10:00:00.000Z"]}"""),
                view("assignment", """"title":"새 보고서","body":"두 쪽","due_at":"2026-03-12T10:00:00.000Z","fields":{"course_id":"b","reminders":["2026-03-11T10:00:00.000Z"]}"""),
                words + course + reminders + mapOf("due_at" to { it.copy(date = "2026-04-01", moveReminders = false) }),
            ),
            Triple(
                view("event", """"title":"모임","body":"가","starts_at":"2026-03-05T10:00:00.000Z","ends_at":"2026-03-06T11:00:00.000Z","fields":{}"""),
                view("event", """"title":"큰 모임","body":"나","starts_at":"2026-03-12T10:00:00.000Z","ends_at":"2026-03-13T12:00:00.000Z","fields":{}"""),
                words + reminders,
            ),
            Triple(view("flashcard", """"title":"앞","body":"뒤","fields":{"course_id":"a"}"""), view("flashcard", """"title":"새 앞","body":"새 뒤","fields":{"course_id":"b"}"""), words + course),
        )
        for ((old, now, typings) in rows) for ((key, type) in typings) for (dies in listOf(false, true)) {
            var creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
            creator.change(old)
            creator.type(type)
            creator.setAside()
            if (dies) creator.saved()!!.let { saved -> creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined)).also { it.restore(saved) { now } } }

            creator.change(now)

            val draft = creator.form.value!!.draft
            assertEquals("$key of ${now.kind.value}, dies: $dies, $draft", setOf(key), (ItemChange.check(now, draft) as ItemChange.Checked.Ok).values.keys)
            if (key == "fields.reminders") assertEquals(ItemChange.draftOf(now).reminders + at, draft.reminders)
        }
    }

    /** The states of the app share what the system keeps. */
    @Test
    fun `the forms together say no more than the system keeps, and those that fit are saved`() {
        val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        for (id in listOf("first", "second")) {
            creator.change(UserData.ItemView(id, ItemKind.NOTE, buildJsonObject { put("title", id) }))
            creator.type { it.copy(body = "가".repeat(60_000)) }
        }
        assertEquals(1, creator.saved()?.size())

        creator.type { it.copy(body = "가".repeat(30_000)) }
        assertEquals(2, creator.saved()?.size())

        // The title it began with is saved too.
        val named = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        named.change(UserData.ItemView("item", ItemKind.NOTE, buildJsonObject { put("title", "가".repeat(60_000)) }))
        named.type { it.copy(title = it.title + "나") }
        assertEquals(null, named.saved())
    }

    /** A field of a date takes what is pasted into it as any other does. */
    @Test
    fun `no field of a form outgrows what the system keeps, and the other forms are saved`() {
        val long = "a".repeat(600_000)
        val pasted = listOf<(ItemCreate.Draft) -> ItemCreate.Draft>(
            { it.copy(title = long) }, { it.copy(body = long) }, { it.copy(date = long) }, { it.copy(time = long) }, { it.copy(endDate = long) }, { it.copy(endTime = long) },
            { it.copy(start = long) }, { it.copy(end = long) }, { it.copy(from = long) }, { it.copy(until = long) },
        ).map<(ItemCreate.Draft) -> ItemCreate.Draft, (ItemCreator) -> Unit> { field -> { it.type(field) } } +
            listOf<(ItemCreator) -> Unit>({ it.typeReminder(long, "") }, { it.typeReminder("", long) })
        for ((at, paste) in pasted.withIndex()) {
            val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
            creator.change(UserData.ItemView("item", ItemKind.NOTE, buildJsonObject { put("title", "메모") }))
            creator.type { it.copy(body = "짧게") }
            creator.start()
            paste(creator)

            assertEquals("field $at", listOf("item"), typedOf(creator.saved()!!).map { it.of })
        }
    }

    @Test
    fun `a reminder longer than a text is said to be so`() {
        val creator = ItemCreator({ _, _ -> emptyList() }, scope(Dispatchers.Unconfined))
        creator.start()
        creator.typeReminder("a".repeat(600_000), "08:00")

        creator.addReminder()

        assertEquals(ItemCreate.Refusal.TOO_LONG, creator.form.value?.refusal)
    }

    @Test
    fun `a course in the trash is not chosen any more, and the one an Item came with stays`() {
        var courses = setOf("a", "b")
        val changes = mutableListOf<Set<String>>()
        val creator = ItemCreator(
            { items, _ -> items.also { stored += it }.map { "id" } },
            scope(Dispatchers.Unconfined),
            store = { _, values -> changes += values.keys },
            hasCourse = { it in courses },
        )
        creator.start()
        creator.type { it.copy(kind = ItemKind.ASSIGNMENT, title = "보고서", courseId = "b") }
        courses = setOf("a")
        creator.save()
        assertEquals(ItemCreate.Refusal.NO_COURSE, creator.form.value?.refusal)
        creator.start(ItemCreate.CARD.copy(title = "루트란?", courseId = "b"))
        creator.cancel()
        creator.start(ItemCreate.CARD.copy(title = "루트란?", courseId = "b", lecture = ItemCreate.OfLecture("lecture", "트리")))
        creator.save()
        assertEquals(listOf("{}"), stored.map { "${it.single().fields}" })

        creator.change(UserData.ItemView("exam", ItemKind.EXAM, wireJson.parseToJsonElement("""{"title":"시험","fields":{"course_id":"a"}}""").jsonObject))
        creator.type { it.copy(courseId = "b") }
        creator.save()
        assertEquals("chosen over an Item", ItemCreate.Refusal.NO_COURSE to emptyList<Any>(), creator.form.value?.refusal to changes)
        creator.cancel()

        courses = emptySet()
        creator.change(UserData.ItemView("item", ItemKind.ASSIGNMENT, wireJson.parseToJsonElement("""{"title":"보고서","fields":{"course_id":"a"}}""").jsonObject))
        creator.type { it.copy(title = "고친 보고서") }
        creator.save()
        assertEquals(listOf(setOf("title")), changes)
    }

    private fun typed(creator: ItemCreator) {
        creator.start()
        creator.type { it.copy(title = "보고서", date = "2026-03-05", time = "10:00") }
    }

    /** Two Mondays of a weekly event. */
    private fun repeating(creator: ItemCreator) {
        creator.start()
        creator.type {
            it.copy(title = "동아리", repeat = true, weekdays = setOf(1), start = "18:00", end = "20:00", from = "2026-03-02", until = "2026-03-09")
        }
    }

    @Suppress("UNUSED_PARAMETER")
    private fun full(items: List<ItemData>, about: String?): List<String> = throw IllegalStateException("disk full ahead of ${items.size}", IOException())

    private fun scope(dispatcher: CoroutineDispatcher) = CoroutineScope(SupervisorJob() + dispatcher).also { scopes += it }

    private companion object {
        val LECTURE = UserData.ItemView("lecture", ItemKind.LECTURE_SESSION, buildJsonObject { put("title", "트리") })
    }
}
