package campuslife.android.github

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.shadows.ShadowLog

/** The connection on the disk: whole, sealed, and told of truthfully when it no longer opens. */
@RunWith(AndroidJUnit4::class)
class ConnectionFileTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val key = MemoryKey()
    private val at by lazy { File(folder.root, "connection") }
    private val file by lazy { ConnectionFile(at, key.sealer) }

    @Test
    fun `each connection reads back as it was written`() {
        for (each in EVERY) {
            file.write(each)
            assertEquals(each, ConnectionFile(at, key.sealer).read())
        }
    }

    @Test
    fun `no connection leaves no file`() {
        file.write(EVERY.first())
        file.write(Connection.None)

        assertEquals(emptyList<String>(), folder.root.list()!!.toList())
        assertEquals(Connection.None, file.read())
    }

    @Test
    fun `no secret is in the file, nor in what a connection says of itself`() {
        for (each in EVERY) {
            file.write(each)
            for (secret in listOf("ghu_", "ghr_", "the-state", "the-verifier")) {
                assertFalse(at.readText().contains(secret))
                assertFalse(each.toString(), each.toString().contains(secret))
            }
        }
    }

    @Test
    fun `a lost key ends the connection, and leaves the repository known`() {
        file.write(Connection.Connected(TOKENS, CHOSEN))
        key.lose()
        assertEquals(Connection.MustRenew(CHOSEN, loose = true), file.read())

        file.write(Connection.Unchosen(TOKENS))
        key.lose()
        assertEquals(Connection.MustRenew(null, loose = true), file.read())
        // The tokens may open again, as after a Keystore that only failed once: reading has not touched them.
        assertTrue(at.readText().contains("sealed"))

        file.write(Connection.Unchosen(TOKENS, loose = false, WISH))
        key.lose()
        assertEquals("the repository that was asked for", Connection.MustRenew(null, loose = true, WISH), file.read())
    }

    @Test
    fun `a file that is damaged is a connection that has to be made again`() {
        for (text in listOf("", "{", "[]", "{}", "{\"chosen\":{}}", "{\"chosen\":{\"id\":\"x\"},\"sealed\":\"AAAA\"}", "{\"sealed\":\"%%\"}", "\u0000\u0001")) {
            at.writeText(text)
            assertEquals(text, Connection.MustRenew(null, loose = true), file.read())
        }
        at.delete()
        at.mkdirs()
        assertEquals(Connection.MustRenew(null, loose = true), file.read())
    }

    /** A parser's own words hold what it read. */
    @Test
    fun `what is logged of a damaged file holds nothing of it`() {
        at.writeText("{\"sealed\": ghu_secret")
        file.read()

        assertTrue(ShadowLog.getLogs().any { it.tag == "ConnectionFile" })
        assertFalse(ShadowLog.getLogs().any { "ghu_secret" in it.msg || "ghu_secret" in it.throwable?.stackTraceToString().orEmpty() })
    }

    @Test
    fun `a key that no longer seals is made anew, once`() {
        var renewed = 0
        val broken = object : Sealer {
            override fun seal(plain: ByteArray): ByteArray = if (renewed == 0) throw ProviderException("keystore") else key.sealer.seal(plain)

            override fun open(sealed: ByteArray): ByteArray = key.sealer.open(sealed)

            override fun renew() {
                renewed++
            }
        }
        ConnectionFile(at, broken).write(Connection.Unchosen(TOKENS))
        assertEquals(Connection.Unchosen(TOKENS), file.read())
        assertEquals(1, renewed)
    }

    @Test
    fun `a write that fails leaves what there was`() {
        file.write(Connection.Connected(TOKENS, CHOSEN))
        val none = object : Sealer {
            override fun seal(plain: ByteArray): ByteArray = throw GeneralSecurityException("no key")

            override fun open(sealed: ByteArray): ByteArray = throw GeneralSecurityException("no key")
        }

        assertThrows(IOException::class.java) { ConnectionFile(at, none).write(Connection.Unchosen(TOKENS)) }

        assertEquals(Connection.Connected(TOKENS, CHOSEN), file.read())
    }

    private companion object {
        val TOKENS = Tokens("ghu_a", 5, "ghr_b", 6)
        val CHOSEN = Chosen("someone", Repository(7, 8, "someone/notes", made = true))
        val WISH = Wish("0b4e6f5c-7a63-4d1e-9a52-0d3f0c1b2a99", 9, "campuslife-backup")
        val EVERY = listOf(
            Connection.UnderWay(Attempt("the-state", "the-verifier", 9), null),
            Connection.UnderWay(Attempt("the-state", "the-verifier", 9), Connection.MustRenew(CHOSEN, loose = false)),
            Connection.UnderWay(Attempt("the-state", "the-verifier", 9), Connection.MustRenew(null, loose = true)),
            Connection.Unchosen(TOKENS),
            Connection.Unchosen(Tokens("ghu_a", null, null, null)),
            Connection.Connected(TOKENS, CHOSEN),
            Connection.Connected(TOKENS, CHOSEN.copy(account = null)),
            Connection.MustRenew(CHOSEN, loose = false),
            Connection.MustRenew(CHOSEN, loose = true),
            Connection.MustRenew(null, loose = false),
            Connection.UnderWay(Attempt("the-state", "the-verifier", 9), Connection.MustRenew(CHOSEN, loose = true, WISH)),
            Connection.Unchosen(TOKENS.spent(), loose = true, WISH),
            Connection.Connected(TOKENS, CHOSEN, loose = true, WISH),
            Connection.MustRenew(null, loose = false, WISH),
        )
    }
}
