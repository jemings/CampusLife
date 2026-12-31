package campuslife.android

/**
 * Waits for the [Upkeep] the start of the process under test began. A test that makes a graph of its own beside the
 * application's has two over one folder, which the app never has, and the look of the one would not wait for the writes of the other.
 */
internal fun awaitUpkeep() = Thread.getAllStackTraces().keys.filter { it.name == "upkeep" }.forEach { it.join(30_000) }
