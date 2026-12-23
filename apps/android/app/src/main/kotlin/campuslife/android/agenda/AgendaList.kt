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
 * have no date. A done Item shows, checked, only from today on. A value: any thread may read it.
 */
data class AgendaList(val buckets: Map<Bucket, List<Row>>) {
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

        /** No date at all: a task, an assignment or an opportunity, not done (search is the Hub's, #11). */
        UNDATED,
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
        /** A Mutation of the Item has not been answered: what shows is laid over the Hub's value. */
        val pending: Boolean,
        /** The Hub kept another device's value over one of this device's (#117 decision 5). */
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

    /** The rows in the order they show, bucket by bucket. */
    val rows: List<Row> get() = Bucket.entries.flatMap { buckets[it].orEmpty() }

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
            return AgendaList((dated + undated).groupBy({ it.first }, { it.second }))
        }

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
            pending = view.pending,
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
        private const val PROGRESS = "progress"
        private const val UNDATED_KEY = "undated"
    }
}
