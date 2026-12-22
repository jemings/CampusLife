package campuslife.android.ui

import campuslife.android.campus.Campus
import java.time.Clock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@Suppress("UNUSED_PARAMETER")
class HomeModel(timetable: Flow<Campus.Timetable>, agenda: AgendaModel, clock: Clock, scope: CoroutineScope) {
    val board: StateFlow<HomeBoard?> = MutableStateFlow(null)

    fun lookAgain() = Unit
}
