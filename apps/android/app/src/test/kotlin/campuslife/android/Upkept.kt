package campuslife.android

/**
 * Waits for the [Upkeep] the start of the process under test began. A test that makes a graph of its own beside the
 * application's has two over one folder, which the app never has, and the look of the one would not wait for the writes of the other.
 * One that has a WorkManager of its own shares it with the start, and a worker given to it while that asks for the daily work
 * runs later than the call returns.
 */
internal fun awaitUpkeep() = Thread.getAllStackTraces().keys.filter { it.name == "upkeep" }.forEach { it.join(30_000) }
