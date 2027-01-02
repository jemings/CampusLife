package campuslife.android.github

/**
 * Spaces the requests of a long work as GitHub's documentation asks: a second after each that writes, and no more points in a minute
 * than it takes. [goesOn] is called before each request and throws when the work is to stop: a request that was sent is waited for, as
 * its answer may hold new tokens.
 */
class Paced(
    private val approval: Approval,
    private val elapsed: () -> Long,
    private val sleep: (ms: Long) -> Unit,
    private val goesOn: () -> Unit,
) : Approval by approval {
    private var free = Long.MIN_VALUE

    override fun send(ask: (token: String) -> Ask): Answer {
        while (true) {
            goesOn()
            val left = free - elapsed()
            if (free == Long.MIN_VALUE || left <= 0) break
            sleep(left.coerceAtMost(STEP_MS))
        }
        var writes = false
        try {
            return approval.send { token -> ask(token).also { writes = it.method != "GET" } }
        } finally {
            free = elapsed() + if (writes) AFTER_A_WRITE_MS else AFTER_A_READ_MS
        }
    }

    private companion object {
        const val AFTER_A_WRITE_MS = 1_000L

        /** 900 reads a minute. */
        const val AFTER_A_READ_MS = 67L
        const val STEP_MS = 250L
    }
}
