package campuslife.owner

/** Everything the tables of an owner hold that a vector says. */
data class OwnerState(
    val changeSeq: Long,
    val rows: List<Row>,
    val tombstones: List<Tombstone>,
    val created: List<CreatedContent>,
    val answered: List<AnsweredMutation>,
)

data class CreatedContent(val ref: Ref, val sha256: String)

/** A store the vectors can fill and read back. Every implementation of [OwnerStore] is tested through one of these. */
interface SeededStore : OwnerStore {
    /** Holds [state] and nothing else from here on. */
    fun load(state: OwnerState)

    fun state(): OwnerState
}
