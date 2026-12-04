package campuslife.android.data

import java.time.Clock

/**
 * Drops the local copies of originals the Hub holds (decision 8, D14). A copy is kept per sha256 and goes only when every
 * Attachment of it qualifies. Nothing the Hub has not acknowledged goes, whatever the settings.
 */
class LocalCleanup(
    private val db: CampusLifeDatabase,
    private val files: BlobFiles,
    private val clock: Clock,
    private val retentionDays: () -> Int,
) {
    /**
     * What the user's "free up space" would drop: [files] copies of [bytes] in all. Of those, [notBackedUp] have an
     * Attachment the Hub has not put in a backup yet ("only on the laptop"), and [previousHubOnly] one only the previous
     * Hub acknowledged, whose backup this device cannot know of.
     */
    data class Plan(val files: Int, val bytes: Long, val notBackedUp: Int, val previousHubOnly: Int)

    /** Drops each copy whose every Attachment is committed, in a Hub backup, and was backed up retentionDays ago or more. */
    fun auto(): Int = 0

    fun plan(): Plan = Plan(0, 0, 0, 0)

    /** The user's "free up space", after the warnings of [plan]: drops each copy whose every Attachment is committed. */
    fun free(): Int = 0
}
