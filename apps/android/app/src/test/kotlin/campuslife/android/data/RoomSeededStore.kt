package campuslife.android.data

import campuslife.owner.AnsweredMutation
import campuslife.owner.CreatedContent
import campuslife.owner.Entity
import campuslife.owner.OwnerState
import campuslife.owner.OwnerStore
import campuslife.owner.Ref
import campuslife.owner.Row
import campuslife.owner.SeededStore
import campuslife.owner.Tombstone

/** The app's own store over [db], filled and read back for the vectors of the owner's rules. */
internal class RoomSeededStore(private val db: CampusLifeDatabase) : SeededStore, OwnerStore by RoomOwnerStore(db, { ANSWERED_AT }) {
    private var loaded = emptyList<String>()

    /** What always holds and no longer does. The generator draws the revs of a state it begins with, so the last is not its change_seq. */
    fun broken(): List<String> = db.broken() - loaded.toSet()

    override fun load(state: OwnerState) {
        db.clearAllTables()
        db.inTransaction {
            db.owner().begin(OwnerRow(hubId = "hub", epoch = "epoch", deviceId = "device", changeSeq = state.changeSeq))
            for (row in state.rows) db.cache().put(CachedRow(row.ref.entity.wire, row.ref.id, row.rev, row.data))
            for (gone in state.tombstones) db.owner().put(TombstoneRow(gone.ref.entity.wire, gone.ref.id, gone.rev, gone.purgedAt))
            for (created in state.created) db.owner().remember(CreatedRow(created.ref.entity.wire, created.ref.id, created.sha256))
            for ((id, op, entity, entityId, body, result) in state.answered) {
                db.outbox().add(OutboxRow(mutationId = id, op = op, entity = entity, entityId = entityId, body = body, result = result, answeredAtMs = 0))
            }
        }
        loaded = db.broken()
    }

    override fun state() = OwnerState(
        db.owner().changeSeq(),
        db.cache().rowsOfAny(Entity.entries.map { it.wire }).map { Row(refOf(it.entity, it.id), it.rev, it.data) },
        db.owner().tombstones().map { Tombstone(refOf(it.entity, it.id), it.rev, it.purgedAt) },
        db.owner().created().map { CreatedContent(refOf(it.entity, it.id), it.contentSha256) },
        db.outbox().all().map { AnsweredMutation(it.mutationId, it.op, it.entity, it.entityId, it.body, checkNotNull(it.result)) },
    )

    private fun refOf(entity: String, id: String) = Ref(checkNotNull(Entity.ofWire(entity)), id)

    companion object {
        const val ANSWERED_AT = 1_772_409_600_000
    }
}
