package campuslife.android.data

/** One fault at a time, for the proof commit alone: its revert takes this file away. */
internal object Mutants {
    /** A system property, as Robolectric loads the classes of each test anew. */
    const val NOW = "campuslife.mutant"

    fun on(name: String): Boolean = System.getProperty(NOW) == name
}
