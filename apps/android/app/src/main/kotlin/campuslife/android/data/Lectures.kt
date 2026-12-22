package campuslife.android.data

import campuslife.android.lectures.LectureDetail
import campuslife.android.lectures.LectureList
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map

/** What "강의" shows (#179): nothing yet. */
class Lectures(private val db: CampusLifeDatabase, private val items: UserData, private val feed: StateFlow<FeedRead>) {
    fun observeList(): Flow<LectureList> = feed.map { LectureList(emptyList(), it) }

    fun observe(session: String): Flow<LectureDetail> = flowOf(LectureDetail(session, null, read = feed.value))

    fun extractionOf(blob: String): String? = null
}
