package campuslife.android.link

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SentSecretsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "sent") }

    @Test
    fun `a secret is sent once, also after a restart`() {
        assertTrue(SentSecrets(file).add(FIRST))

        val restarted = SentSecrets(file)
        assertFalse(restarted.add(FIRST))
        assertTrue(restarted.add(SECOND))
        assertFalse(SentSecrets(file).add(SECOND))
        assertEquals(listOf("sent"), folder.root.list()!!.toList())
    }

    @Test
    fun `a secret the Hub put off may go again`() {
        val sent = SentSecrets(file)
        sent.add(FIRST)
        sent.add(SECOND)

        sent.remove(FIRST)

        assertTrue(SentSecrets(file).add(FIRST))
        assertFalse(SentSecrets(file).add(SECOND))
    }

    @Test
    fun `the file keeps no secret in the clear`() {
        SentSecrets(file).add(FIRST)

        assertFalse(file.readText().contains(FIRST))
    }

    private companion object {
        const val FIRST = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val SECOND = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    }
}
