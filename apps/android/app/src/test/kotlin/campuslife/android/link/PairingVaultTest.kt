package campuslife.android.link

import java.io.File
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The vault with a key held in memory, as the JVM has no Android Keystore. */
class PairingVaultTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val key = newKey()
    private val file by lazy { File(folder.root, "link") }
    private val vault by lazy { PairingVault(file, GcmSealer { key }) }

    @Test
    fun `a sealed record reads back as written`() {
        vault.write(RECORD)
        assertEquals(RECORD, PairingVault(file, GcmSealer { key }).read())

        val pending = RECORD.copy(pendingToken = "fake-token-1")
        vault.write(pending)
        assertEquals(pending, vault.read())
        assertEquals(listOf("link"), folder.root.list()!!.toList())
    }

    @Test
    fun `the file holds no token in the clear`() {
        vault.write(RECORD.copy(pendingToken = "fake-token-1"))

        val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(bytes.contains("fake-token"))
        assertFalse(bytes.contains(RECORD.deviceId))
    }

    @Test
    fun `no file is no link, and the key is not asked for`() {
        val vault = PairingVault(file, GcmSealer { error("the key was asked for") })

        assertNull(vault.read())
    }

    @Test
    fun `a file the key no longer opens is no link`() {
        vault.write(RECORD)

        assertNull(PairingVault(file, GcmSealer { newKey() }).read())
    }

    @Test
    fun `a vault path that is a directory is no link`() {
        file.mkdirs()

        assertNull(vault.read())
    }

    @Test
    fun `a key the Keystore fails to give is no link`() {
        vault.write(RECORD)

        assertNull(PairingVault(file, GcmSealer { throw ProviderException("keystore") }).read())
    }

    @Test
    fun `a write that fails leaves the record there was and nothing else`() {
        vault.write(RECORD)
        val failing = object : Sealer {
            override fun seal(plain: ByteArray): ByteArray = throw IOException("disk full")

            override fun open(sealed: ByteArray): ByteArray = GcmSealer { key }.open(sealed)
        }

        assertThrows(IOException::class.java) { PairingVault(file, failing).write(RECORD.copy(token = "aaaa")) }

        assertEquals(RECORD, vault.read())
        assertEquals(listOf("link"), folder.root.list()!!.toList())
    }

    @Test
    fun `requests carry the token the Hub gave last`() {
        assertEquals("fake-token", RECORD.latest)
        assertEquals("fake-token-1", RECORD.copy(pendingToken = "fake-token-1").latest)
    }

    @Test
    fun `a reissued token is pending until a request with it goes through`() {
        vault.write(RECORD)

        vault.reissued("fake-token", "fake-token-1")
        assertEquals(RECORD.copy(pendingToken = "fake-token-1"), vault.read())
        vault.worked("fake-token")
        assertEquals(RECORD.copy(pendingToken = "fake-token-1"), vault.read())
        vault.worked("fake-token-1")
        assertEquals(RECORD.copy(token = "fake-token-1"), vault.read())
    }

    @Test
    fun `a reissue asked for with the pending token makes it the token, and only the last one given is used`() {
        vault.write(RECORD.copy(pendingToken = "fake-token-1"))

        vault.reissued("fake-token-1", "fake-token-2")

        assertEquals(RECORD.copy(token = "fake-token-1", pendingToken = "fake-token-2"), vault.read())
    }

    @Test
    fun `a reissue asked for with the token replaces a pending one never used`() {
        vault.write(RECORD.copy(pendingToken = "fake-token-1"))

        vault.reissued("fake-token", "fake-token-2")

        assertEquals(RECORD.copy(pendingToken = "fake-token-2"), vault.read())
    }

    @Test
    fun `GCM seals the same bytes differently each time and opens only what it sealed`() {
        val sealer = GcmSealer { key }
        val plain = "같은 내용".toByteArray()

        val first = sealer.seal(plain)
        val second = sealer.seal(plain)

        assertFalse(first.contentEquals(second))
        assertArrayEquals(plain, sealer.open(first))
        first[first.size - 1] = (first[first.size - 1].toInt() xor 1).toByte()
        assertThrows(GeneralSecurityException::class.java) { sealer.open(first) }
        assertThrows(GeneralSecurityException::class.java) { GcmSealer { newKey() }.open(second) }
    }

    @Test
    fun `a new pairing whose key no longer seals renews it once, and the record is sealed under the new key`() {
        val keystore = FakeKeystore().apply { sealFailures = 1 }
        val vault = PairingVault(file, keystore)

        vault.replace(RECORD)

        assertEquals(1, keystore.renewals)
        assertEquals(RECORD, vault.read())
    }

    @Test
    fun `a new pairing whose key fails under the new key too throws, and the record there was no longer opens`() {
        val keystore = FakeKeystore()
        val vault = PairingVault(file, keystore)
        vault.write(RECORD)
        keystore.sealFailures = FakeKeystore.ALWAYS

        assertThrows(ProviderException::class.java) { vault.replace(RECORD.copy(token = "fake-token-2")) }

        assertEquals(1, keystore.renewals)
        keystore.sealFailures = 0
        assertNull(vault.read())
    }

    @Test
    fun `a token the Keystore cannot seal throws, keeps the key, and the record there was still opens`() {
        val keystore = FakeKeystore()
        val vault = PairingVault(file, keystore)
        val pending = RECORD.copy(pendingToken = "fake-token-1")
        vault.write(pending)
        keystore.sealFailures = FakeKeystore.ALWAYS

        assertThrows(ProviderException::class.java) { vault.reissued(RECORD.token, "fake-token-2") }
        assertThrows(ProviderException::class.java) { vault.worked("fake-token-1") }

        assertEquals(0, keystore.renewals)
        keystore.sealFailures = 0
        assertEquals(pending, vault.read())
    }

    @Test
    fun `a seal that fails for another reason keeps the key`() {
        val keystore = FakeKeystore().apply {
            sealFailures = 1
            failure = { IllegalStateException("not a Keystore failure") }
        }

        assertThrows(IllegalStateException::class.java) { PairingVault(file, keystore).replace(RECORD) }

        assertEquals(0, keystore.renewals)
    }

    @Test
    fun `a record that cannot be written for another reason keeps the key`() {
        var forgotten = 0
        val vault = PairingVault(File(folder.root, "missing/link"), GcmSealer({ forgotten++ }) { key })

        assertThrows(IOException::class.java) { vault.replace(RECORD) }

        assertEquals(0, forgotten)
    }

    private fun newKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private companion object {
        val RECORD = PairingVault.Record(
            hubUrl = "https://hub.example.invalid/".toHttpUrl(),
            hubId = "8a1d6f0e-3c2b-4e5f-9a7b-1c2d3e4f5a6b",
            deviceId = "5b4a3c2d-1e0f-4a9b-8c7d-6e5f4a3b2c1d",
            token = "fake-token",
        )
    }
}
