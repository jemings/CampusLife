package campuslife.android.agenda

import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle

/**
 * Dates and times as the 할 일 tab's fields take them: a date yyyy-MM-dd (a year past 9999 with its sign, as ISO writes
 * it, so the years check can name it) and a time HH:mm, both read strictly. "24:00" is no time, as in the contract's
 * wall_time and the Hub's time fields; a lenient read takes it for 00:00 of the same day, a day early.
 */
object Typed {
    fun date(text: String): LocalDate? = runCatching { LocalDate.parse(text.trim(), DATE) }.getOrNull()

    fun time(text: String): LocalTime? = runCatching { LocalTime.parse(text.trim(), TIME) }.getOrNull()

    private val DATE: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE.withResolverStyle(ResolverStyle.STRICT)
    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm").withResolverStyle(ResolverStyle.STRICT)
}
