package campuslife.android.data

import campuslife.owner.BackedRow
import campuslife.owner.Moment
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged

/** What a backup reads of the [owner]'s tables. It writes none of them. */
class OwnerMoments(private val owner: OwnerDevice) {
    private val db = owner.db

    /** All the rows at one moment: a write that comes meanwhile is whole in it or not in it. */
    fun read(): Moment {
        owner.identity()
        return db.inTransaction {
            val self = checkNotNull(db.owner().get())
            val created = db.owner().created().associate { (entity, id, sha256) -> (entity to id) to sha256 }
            val rows = db.cache().rows().map { BackedRow(it.entity, it.id, it.rev, it.data, null, created[it.entity to it.id]) }
            val gone = db.owner().tombstones().map { BackedRow(it.entity, it.id, it.rev, null, it.purgedAt, created[it.entity to it.id]) }
            Moment(self.hubId, self.epoch, self.changeSeq, rows + gone)
        }
    }

    /** The count of the owner's changes, now and after each; null before there is an owner. */
    fun observeChangeSeq(): Flow<Long?> = db.owner().observeChangeSeq().distinctUntilChanged()

    /** How many rows are other than when the count was [changeSeq] in the [epoch]; every one, where this is not that count going on. */
    fun observeChangedSince(epoch: String?, changeSeq: Long): Flow<Int> = db.owner().observeChangedSince(epoch, changeSeq).distinctUntilChanged()
}
