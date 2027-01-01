package campuslife.android.ui

import campuslife.android.data.CampusLifeDatabase
import campuslife.android.agenda.ItemCreate
import campuslife.android.data.Recalls
import campuslife.android.data.UserData
import campuslife.wire.CreateRecall
import campuslife.wire.MutationSerializer
import campuslife.wire.RecallData
import campuslife.wire.wireJson
import java.time.Instant
import kotlinx.coroutines.CoroutineScope

/** "카드 복습" over the store [db], with the time as the test sets it. */
internal class CardsRig(private val db: CampusLifeDatabase) {
    /** Wednesday 2026-03-04, 10:00 in Seoul. */
    @Volatile
    var now: Instant = Instant.parse("2026-03-04T01:00:00Z")
    val clock = TestClock { now }

    fun model(scope: CoroutineScope) = CardsModel(Recalls(db), clock, scope, ItemCreator(UserData(db)::createAll, scope, blank = ItemCreate.CARD))

    /** What the Outbox has of ratings, in the order made. */
    fun recorded(): List<RecallData> = db.outbox().all().filter { it.entity == "recall" }
        .map { (wireJson.decodeFromString(MutationSerializer, it.body) as CreateRecall).data }
}
