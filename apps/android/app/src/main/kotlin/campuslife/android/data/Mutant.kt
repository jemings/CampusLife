package campuslife.android.data

/** Which mutant of #253 runs; this commit is taken back by the next. */
internal object Mutant {
    @Volatile
    var on = ""

    fun of(name: String): Boolean = on == name
}
