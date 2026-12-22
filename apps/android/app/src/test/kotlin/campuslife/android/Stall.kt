package campuslife.android

import kotlin.concurrent.thread

/** Probe: prints where a test's own thread is when the test goes on for 90 s, then ends the test process. */
internal object Stall {
    @Volatile
    private var latest = 0

    fun watch() {
        val mine = ++latest
        val main = Thread.currentThread()
        thread(isDaemon = true) {
            Thread.sleep(90_000)
            fun stack() = main.stackTrace.map { it.toString() }
            if (latest == mine && stack().any { "AppShell" in it || "MainActivity" in it }) {
                repeat(6) {
                    println("STALL ${main.name}\n" + stack().take(140).joinToString("\n") { "  at $it" })
                    Thread.sleep(700)
                }
                Thread.sleep(5_000)
                Runtime.getRuntime().halt(3)
            }
        }
    }
}
