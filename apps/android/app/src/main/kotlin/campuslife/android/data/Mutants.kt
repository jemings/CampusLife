package campuslife.android.data

/** Proof only: the fault named by a system property is in the code. */
object Mutants {
    const val NOW = "campuslife.mutant"

    fun on(name: String): Boolean = System.getProperty(NOW) == name
}
