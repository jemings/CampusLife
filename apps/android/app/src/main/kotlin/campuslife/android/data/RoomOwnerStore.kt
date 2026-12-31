package campuslife.android.data

import campuslife.owner.AnsweredMutation
import campuslife.owner.Entity
import campuslife.owner.OwnerStore
import campuslife.owner.OwnerTables
import campuslife.owner.Ref
import campuslife.owner.Row
import campuslife.owner.Tombstone

/** The owner's tables in [db]. [now] is when a Mutation is answered, in epoch milliseconds. */
class RoomOwnerStore(private val db: CampusLifeDatabase, private val now: () -> Long) : OwnerStore {
    private val tables = Tables()

    override fun <R> transaction(work: (OwnerTables) -> R): R = db.inTransaction { work(tables) }

    private inner class Tables : OwnerTables {
        override fun nextRev(): Long {
            check(db.owner().countUp() == 1) { "the database has no owner" }
            return db.owner().changeSeq()
        }

        override fun row(ref: Ref): String? = db.cache().get(ref.entity.wire, ref.id)?.data

        override fun rowsHolding(entity: Entity, text: String): List<Row> =
            db.cache().holding(entity.wire, text).map { Row(Ref(entity, it.id), it.rev, it.data) }

        override fun put(row: Row) {
            requireReadable(row.data)
            db.owner().removeTombstone(row.ref.entity.wire, row.ref.id)
            db.cache().put(CachedRow(row.ref.entity.wire, row.ref.id, row.rev, row.data))
        }

        override fun bury(tombstone: Tombstone) {
            val (ref, rev, purgedAt) = tombstone
            db.cache().remove(ref.entity.wire, ref.id)
            db.owner().put(TombstoneRow(ref.entity.wire, ref.id, rev, purgedAt))
        }

        override fun tombstone(ref: Ref): Tombstone? = db.owner().tombstone(ref.entity.wire, ref.id)?.let { Tombstone(ref, it.rev, it.purgedAt) }

        override fun createdContent(ref: Ref): String? = db.owner().createdContent(ref.entity.wire, ref.id)

        override fun rememberCreated(ref: Ref, contentSha256: String) = db.owner().remember(CreatedRow(ref.entity.wire, ref.id, contentSha256))

        override fun answer(mutationId: String): String? = db.outbox().byMutationId(mutationId)?.result

        override fun remember(answered: AnsweredMutation) {
            val (id, op, entity, entityId, body, result) = answered
            requireReadable(body, result)
            val there = db.outbox().byMutationId(id)
            when {
                there == null -> db.outbox().add(
                    OutboxRow(mutationId = id, op = op, entity = entity, entityId = entityId, body = body, result = result, answeredAtMs = now()),
                )
                there.result == null -> db.outbox().answer(there.seq, op, entity, entityId, body, result, now())
                else -> db.outbox().setBody(there.seq, body)
            }
        }

        override fun answeredHolding(id: String): List<AnsweredMutation> = db.outbox().answeredHolding(id).map {
            AnsweredMutation(it.mutationId, it.op, it.entity, it.entityId, it.body, checkNotNull(it.result))
        }

        override fun forgetBlob(sha256: String) = db.captures().forgetBlob(sha256)
    }
}
