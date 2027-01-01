package campuslife.android.agenda

import campuslife.android.data.UserData
import campuslife.wire.Agenda
import campuslife.wire.DateRange
import campuslife.wire.DateValue
import campuslife.wire.Item
import campuslife.wire.ItemKind
import campuslife.wire.Progress
import campuslife.wire.wireJson
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The "할 일" list (#117 decision 3): the entries [Agenda.entries] places within [window] of today, a course's classes
 * and lecture sessions left out, each in the first bucket it fits, and below them the Items of a kind with progress that
 * have no date. A done Item shows in them, checked, only from today on. A value: any thread may read it.
 */
data class AgendaList(
    val buckets: Map<Bucket, List<Row>>,
    /** What no bucket shows, once an Item. No other list has them (D55), and they can be opened, checked and taken back. */
    val folded: Map<Fold, List<Row>> = emptyMap(),
) {
    /** In the order they show. */
    enum class Bucket {
        /** Its last day is before today, and it is not done. */
        PAST,

        /** It falls on today. */
        TODAY,

        /** From tomorrow to the Sunday of this week (weeks run Monday to Sunday). */
        THIS_WEEK,

        /** After this week, within the window. */
        LATER,

        /** No date at all: a task, an assignment or an opportunity, not done. */
        UNDATED,
    }

    /** In the order they show, below the buckets. */
    enum class Fold {
        /** Not done and after the window, the soonest first. */
        LATER,

        /** Not done and before the window, the latest first. */
        PAST,

        /** Done, the last changed first. */
        DONE,
    }

    /** One row: an entry of an Item, or an Item with no date ([role] null). */
    data class Row(
        val itemId: String,
        val title: String,
        val kind: ItemKind,
        val role: Agenda.Role?,
        val start: DateValue?,
        val end: DateValue?,
        val allDay: Boolean,
        /** fields.progress as shown, JsonNull when absent: what a check goes over (D18). */
        val shownProgress: JsonElement,
        /** The progress shown; null when there is none, or one this build does not know. */
        val progress: Progress?,
        /** An edit of the Item met a value written since it was drawn, which stayed (#117 decision 5). */
        val conflicted: Boolean,
        /** What this device had written of the Item as it was read, which a check goes over with [shownProgress]. */
        val mark: UserData.Mark = UserData.Mark(),
    ) {
        val key: String get() = "$itemId:${role?.wire ?: UNDATED_KEY}"

        /** A task, an assignment or an opportunity, not cancelled, takes a check (#117 decision 4). */
        val checkable: Boolean get() = kind in CHECKABLE && progress != Progress.CANCELLED

        val checked: Boolean get() = progress == Progress.COMPLETED

        val cancelled: Boolean get() = progress == Progress.CANCELLED
    }

    /** The rows of the buckets in the order they show. */
    val rows: List<Row> get() = Bucket.entries.flatMap { buckets[it].orEmpty() }

    val done: List<Row> get() = folded[Fold.DONE].orEmpty()

    companion object {
        const val DAYS_BEFORE = 14L
        const val DAYS_AFTER = 27L

        /** The kinds a check marks done: those with progress. */
        val CHECKABLE: Set<ItemKind> = setOf(ItemKind.TASK, ItemKind.ASSIGNMENT, ItemKind.OPPORTUNITY)

        /** Seoul's today − 14 days to today + 27: the Hub's list of 28 days ahead, and its 14 days of what is coming. */
        fun window(today: LocalDate): DateRange = DateRange(today.minusDays(DAYS_BEFORE), today.plusDays(DAYS_AFTER))

        /** The list of [items] as shown on [today] in Seoul; [conflicted] are the ids of UserData.observeConflicted. */
        fun of(items: List<UserData.ItemView>, conflicted: Set<String>, today: LocalDate): AgendaList {
            val shown = items.associateBy { it.id }
            // The agenda reads a lecture session's fields for its date: one whose fields do not read is left out rather
            // than the list. Another kind's fields are read leniently, a progress this build does not know as none.
            val wire = items.mapNotNull(::itemOf)
                .filter { it.kind != ItemKind.LECTURE_SESSION || runCatching { it.typedFields() }.isSuccess }
            val sunday = today.with(TemporalAdjusters.nextOrSame(DayOfWeek.SUNDAY))
            val dated = Agenda.entries(wire, window(today))
                .filter { it.role != Agenda.Role.SESSION }
                .mapNotNull { entry ->
                    val view = shown.getValue(entry.item.id)
                    val done = Agenda.isDone(entry.item.fields)
                    bucketOf(entry.days, today, sunday, done)?.let { bucket ->
                        bucket to row(view, entry.item, entry.role, entry.start, entry.end, entry.allDay, conflicted)
                    }
                }
            val undated = wire
                .filter { it.kind in CHECKABLE && it.startsAt == null && it.dueAt == null && !Agenda.isDone(it.fields) }
                .sortedWith(compareBy<Item>({ it.title }, { it.id }))
                .map { Bucket.UNDATED to row(shown.getValue(it.id), it, null, null, null, it.allDay == true, conflicted) }
            val buckets = (dated + undated).groupBy({ it.first }, { it.second })
            val inBuckets = buckets.values.flatten().mapTo(HashSet()) { it.itemId }
            // The rev of an Item is the owner's change_seq of its last write.
            val done = wire
                .filter { it.kind in CHECKABLE && Agenda.isDone(it.fields) && it.id !in inBuckets }
                .sortedByDescending { it.rev }
                .map { item ->
                    val last = Agenda.entries(listOf(item), ALWAYS).lastOrNull()
                    row(shown.getValue(item.id), item, last?.role, last?.start, last?.end, last?.allDay ?: (item.allDay == true), conflicted)
                }
            val (past, later) = beyond(wire.filter { it.id !in inBuckets }, window(today))
                .map { row(shown.getValue(it.item.id), it.item, it.role, it.start, it.end, it.allDay, conflicted) to (it.days.last < today) }
                .partition { it.second }
            val folded = mapOf(Fold.LATER to later.map { it.first }, Fold.PAST to past.map { it.first }.asReversed(), Fold.DONE to done)
            return AgendaList(buckets, folded.filterValues { it.isNotEmpty() })
        }

        /** The last entry of each of [items], all of whose entries are beyond [window], in the order of time. */
        private fun beyond(items: List<Item>, window: DateRange): List<Agenda.Entry> =
            Agenda.entries(items.filter { !Agenda.isDone(it.fields) }, ALWAYS)
                .filter { it.role != Agenda.Role.SESSION && !it.days.meets(window) }
                .associateBy { it.item.id }.values.sortedBy { it.days.first }

        private fun bucketOf(days: DateRange, today: LocalDate, sunday: LocalDate, done: Boolean): Bucket? = when {
            days.last < today -> if (done) null else Bucket.PAST
            days.first <= today -> Bucket.TODAY
            days.first <= sunday -> Bucket.THIS_WEEK
            else -> Bucket.LATER
        }

        private fun row(
            view: UserData.ItemView,
            item: Item,
            role: Agenda.Role?,
            start: DateValue?,
            end: DateValue?,
            allDay: Boolean,
            conflicted: Set<String>,
        ) = Row(
            itemId = item.id,
            title = item.title,
            kind = item.kind,
            role = role,
            start = start,
            end = end,
            allDay = allDay,
            shownProgress = item.fields[PROGRESS] ?: JsonNull,
            progress = Agenda.progressOf(item.fields),
            conflicted = item.id in conflicted,
            mark = view.mark,
        )

        /**
         * The Item [view] shows, read as the contract's Item; null for one that does not read. A create not answered yet
         * has no rev and no schema_version, which the agenda does not read.
         */
        fun itemOf(view: UserData.ItemView): Item? =
            runCatching { wireJson.decodeFromJsonElement(Item.serializer(), JsonObject(UNSENT + view.row)) }.getOrNull()

        private val UNSENT: Map<String, JsonElement> =
            mapOf("rev" to JsonPrimitive(0), "schema_version" to JsonPrimitive(1), "fields" to JsonObject(emptyMap()))
        private val ALWAYS = DateRange(LocalDate.MIN, LocalDate.MAX)
        private const val PROGRESS = "progress"
        private const val UNDATED_KEY = "undated"
    }
}
