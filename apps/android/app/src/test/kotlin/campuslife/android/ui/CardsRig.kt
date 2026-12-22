package campuslife.android.ui

import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.FeedRead
import campuslife.android.data.Recalls
import campuslife.android.data.UserData
import campuslife.android.sync.HubClock
import campuslife.wire.CreateRecall
import campuslife.wire.MutationSerializer
import campuslife.wire.RecallData
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

/** "카드 복습" over the store [db], with the time and how much of the feed the store holds as the test sets them. */
internal class CardsRig(private val db: CampusLifeDatabase) {
    /** Wednesday 2026-03-04, 10:00 in Seoul. */
    @Volatile
    var now: Instant = Instant.parse("2026-03-04T01:00:00Z")
    val feed = MutableStateFlow(FeedRead.WHOLE)
    val clock = TestClock { now }
    val hubClock = HubClock(clock) { 0 }

    fun model(scope: CoroutineScope) = CardsModel(Recalls(db, UserData(db), feed), clock, scope, hubClock)

    /** What the Outbox has of ratings, in the order made. */
    fun recorded(): List<RecallData> = db.outbox().inState("pending").filter { it.entity == "recall" }
        .map { (wireJson.decodeFromString(MutationSerializer, it.body) as CreateRecall).data }
}
