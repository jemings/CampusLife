package campuslife.android.ui

import campuslife.android.campus.Campus
import java.time.Clock
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest

/** Home (#15 decision 5): what it shows of the [timetable] and the "할 일" list of [agenda], as [clock] goes. */
class HomeModel(
    timetable: Flow<Campus.Timetable>,
    private val agenda: AgendaModel,
    private val clock: Clock,
    scope: CoroutineScope,
) {
    private val looks = MutableStateFlow(0)

    /** Null until the courses and the list are first read; followed only while home shows it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val board: StateFlow<HomeBoard?> = combine(timetable, agenda.list.filterNotNull(), looks) { courses, list, _ -> courses to list }
        .transformLatest { (courses, list) ->
            while (true) {
                val board = HomeBoard.of(courses, list, clock.instant())
                emit(board)
                delay(Duration.between(clock.instant(), board.until).toMillis().coerceAtLeast(1))
            }
        }
        .stateIn(scope, SharingStarted.WhileSubscribed(STOP_AFTER_MS), null)

    /** Home shows again, or the device's clock was set: the time is read again, as a sleeping phone's timer runs late. */
    fun lookAgain() {
        agenda.lookAgain()
        looks.value += 1
    }

    private companion object {
        const val STOP_AFTER_MS = 5_000L
    }
}
