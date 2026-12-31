package campuslife.wire

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Android's java.util.regex (ICU, under ART) refuses flags the JDK takes: Pattern.compile throws on
 * UNICODE_CHARACTER_CLASS and CANON_EQ, and on any flag but CASE_INSENSITIVE, COMMENTS, DOTALL, LITERAL, MULTILINE,
 * UNICODE_CASE and UNIX_LINES (AOSP libcore Pattern.java). The unit tests run on the JDK, so they would pass a pattern
 * the app cannot build; no main source names such a flag, inline or as a constant.
 */
class ArtRegexTest {
    private val sources = checkNotNull(System.getProperty("campuslife.android.sources")) { "the build sets campuslife.android.sources" }
        .split(File.pathSeparator).map(::File)

    @Test
    fun `no main source names a regex flag ART refuses`() {
        val found = sources.flatMap { root -> root.walk().filter { it.isFile && it.extension == "kt" }.toList() }
            .flatMap { file ->
                file.readLines().withIndex()
                    .filter { (_, line) -> REFUSED.any { it in line } }
                    .map { (n, line) -> "${file.name}:${n + 1}: ${line.trim()}" }
            }

        assertEquals(emptyList<String>(), found)
    }

    @Test
    fun `the sources read are the main sources of every module`() {
        assertEquals(listOf("app", "owner", "wire"), sources.map { it.parentFile.parentFile.name }.sorted())
        sources.forEach { assertEquals(true, it.resolve("kotlin").isDirectory) }
    }

    private companion object {
        /** The two flags by name (Pattern's and RegexOption's), and UNICODE_CHARACTER_CLASS as an inline flag. */
        val REFUSED = listOf("UNICODE_CHARACTER_CLASS", "CANON_EQ", "(?U")
    }
}
