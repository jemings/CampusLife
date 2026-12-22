package campuslife.android.ui

import androidx.test.ext.junit.runners.AndroidJUnit4
import campuslife.android.link.FakeKeystore
import campuslife.android.link.LinkRig
import campuslife.android.link.LinkRig.Companion.FIRST
import campuslife.android.link.LinkRig.Companion.FIRST_RECORD
import campuslife.android.link.LinkRig.Companion.SECOND
import campuslife.android.link.LinkRig.Companion.SECOND_HUB_ID
import campuslife.android.link.Linked
import campuslife.android.link.SentSecrets
import campuslife.android.sync.FakeHub
import campuslife.android.sync.RecordedSchedule
import campuslife.android.sync.SyncOutcome
import campuslife.android.ui.PairingModel.Notice
import campuslife.android.ui.PairingModel.State
import campuslife.wire.ItemData
import campuslife.wire.ItemKind
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PairingModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var rig: LinkRig
    private lateinit var model: PairingModel
    private var time = 0L

    @Before
    fun open() {
        rig = LinkRig(folder.root)
        model = started()
    }

    /** A model as the app makes it when it starts: what it sent before is read from the same file. */
    private fun started() =
        PairingModel(rig.link, CoroutineScope(Dispatchers.Unconfined), "phone", SentSecrets(File(folder.root, "sent"))) { time }

    @After
    fun close() = rig.close()

    @Test
    fun `the kept link is read`() {
        rig.vault.write(FIRST_RECORD)

        model.load()

        assertEquals(State(linked = FIRST_LINKED), model.state.value)
    }

    @Test
    fun `opening the app with a kept link keeps the passes that run by themselves`() {
        model.load()
        assertEquals(RecordedSchedule(), rig.schedule)

        rig.vault.write(FIRST_RECORD)
        model.load()

        assertEquals(RecordedSchedule(periodic = 1), rig.schedule)
    }

    @Test
    fun `a link the vault cannot read is no link`() {
        File(folder.root, "link").mkdirs()

        model.load()

        assertEquals(State(), model.state.value)
    }

    /** Home says "not connected" only of a link that was looked for (#15 decision 4). */
    @Test
    fun `whether the kept link was read is told apart from there being none`() {
        assertFalse(model.read.value)

        model.load()

        assertTrue(model.read.value)
        assertNull(model.state.value.linked)
    }

    @Test
    fun `an offer sent before the app restarted is not sent again`() {
        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        val restarted = started()

        restarted.scanned(offer(FIRST, FakeHub.HUB_ID))
        assertEquals(State(notice = Notice.SECRET_SENT), restarted.state.value)
        restarted.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.SECRET_SENT), restarted.state.value)

        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
        assertEquals(false, rig.first.revoked)
    }

    @Test
    fun `a pairing the Hub put off waits as long as it asked and may then send the same secret`() {
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            rig.first.refusal(request, 401, "unauthorized").newBuilder().header("Retry-After", "90").build()
        }

        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        assertEquals(State(notice = Notice.TRY_LATER, retryInMinutes = 2), model.state.value)
        time = 30_000
        model.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.TRY_LATER, retryInMinutes = 1), model.state.value)
        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)

        time = 90_000
        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
        model.rescan()
        model.scanned(offer(FIRST, FakeHub.HUB_ID))

        assertEquals(2, rig.first.asked("POST", "/v1/pair").size)
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.PAIRED), model.state.value)
        val restarted = started()
        restarted.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(Notice.SECRET_SENT, restarted.state.value.notice)
    }

    @Test
    fun `a code the Hub put off goes again when typed once the wait is over`() {
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            rig.first.refusal(request, 401, "unauthorized").newBuilder().header("Retry-After", "60").build()
        }
        model.typed("first.example.invalid", FakeHub.SECRET)
        time = 60_000

        model.typed("first.example.invalid", FakeHub.SECRET)

        assertEquals(2, rig.first.asked("POST", "/v1/pair").size)
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.PAIRED), model.state.value)
    }

    @Test
    fun `a Retry-After of the largest Long keeps the secret put off`() = putOffForever("9223372036854775807")

    @Test
    fun `a Retry-After whose milliseconds overflow keeps the secret put off`() = putOffForever("9223372036854776")

    private fun putOffForever(retryAfter: String) {
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            rig.first.refusal(request, 401, "unauthorized").newBuilder().header("Retry-After", retryAfter).build()
        }

        model.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.TRY_LATER, retryInMinutes = Long.MAX_VALUE / 60_000), model.state.value)
        time = 10L * 365 * 24 * 3_600_000
        model.typed("first.example.invalid", FakeHub.SECRET)

        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
        assertEquals(Notice.TRY_LATER, model.state.value.notice)
    }

    @Test
    fun `a negative Retry-After is no wait at all`() {
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            rig.first.refusal(request, 401, "unauthorized").newBuilder().header("Retry-After", "-9223372036854775808").build()
        }

        model.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.TRY_LATER, retryInMinutes = 1), model.state.value)
        model.typed("first.example.invalid", FakeHub.SECRET)

        assertEquals(2, rig.first.asked("POST", "/v1/pair").size)
    }

    @Test
    fun `an unauthorized 401 with Retry-After under another code is refused and puts nothing off`() {
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            rig.first.refusal(request, 401, "invalid_request").newBuilder().header("Retry-After", "60").build()
        }

        model.typed("first.example.invalid", FakeHub.SECRET)

        assertEquals(State(notice = Notice.REFUSED), model.state.value)
    }

    @Test
    fun `only an unauthorized 401 with Retry-After is a pairing put off`() {
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            rig.first.refusal(request, 400, "invalid_request").newBuilder().header("Retry-After", "60").build()
        }

        model.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.REFUSED), model.state.value)
        time = 60_000
        model.rescan()
        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        model.typed("first.example.invalid", FakeHub.SECRET)

        assertEquals(State(notice = Notice.SECRET_SENT), model.state.value)
        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
    }

    @Test
    fun `a pairing whose link cannot be kept says which Device the Hub keeps for nothing, and the code is spent`() {
        rig.close()
        val keystore = FakeKeystore().apply { sealFailures = FakeKeystore.ALWAYS }
        rig = LinkRig(folder.root, sealer = keystore)
        val model = started()

        model.scanned(offer(FIRST, FakeHub.HUB_ID))

        assertEquals(State(notice = Notice.PAIRED_NOT_KEPT, orphanDevice = FakeHub.DEVICE_ID.take(8)), model.state.value)
        assertEquals(1, keystore.renewals)
        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        model.typed("first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.SECRET_SENT), model.state.value)
        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
    }

    @Test
    fun `secrets that cannot be kept fail the pairing before it is sent`() {
        File(folder.root, "sent").mkdirs()
        val model = started()

        model.scanned(offer(FIRST, FakeHub.HUB_ID))

        assertEquals(State(notice = Notice.FAILED), model.state.value)
        assertEquals(0, rig.first.asked("POST", "/v1/pair").size)
    }

    @Test
    fun `a pairing cut off while it was sent is not sent again after a restart`() {
        rig.first.once({ it.path == "/v1/pair" }) { throw IOException("connection cut") }
        model.scanned(offer(FIRST, FakeHub.HUB_ID))
        assertEquals(State(notice = Notice.NOT_REACHED), model.state.value)

        val restarted = started()
        restarted.scanned(offer(FIRST, FakeHub.HUB_ID))

        assertEquals(State(notice = Notice.SECRET_SENT), restarted.state.value)
        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
    }

    @Test
    fun `a WorkManager not set up yet as the app opens still shows the kept link`() {
        rig.close()
        rig = LinkRig(folder.newFolder(), workManagerUp = false)
        rig.vault.write(FIRST_RECORD)
        val model = started()

        model.load()

        assertEquals(State(linked = FIRST_LINKED), model.state.value)
    }

    @Test
    fun `an offer read again while pairing or after it is not sent again`() {
        val offer = offer(FIRST, FakeHub.HUB_ID)
        rig.first.once({ it.path == "/v1/pair" }) { request ->
            model.scanned(offer)
            rig.first.response(request, 200, """{"device_id":"${FakeHub.DEVICE_ID}","token":"${FakeHub.TOKEN}"}""")
        }

        model.scanned(offer)
        model.scanned(offer)

        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.PAIRED), model.state.value)
    }

    @Test
    fun `a QR code of something else says so and sends nothing`() {
        model.scanned("https://example.invalid/menu")

        assertEquals(State(notice = Notice.NOT_AN_OFFER), model.state.value)
        assertEquals(emptyList<FakeHub.Asked>(), rig.first.requests)
    }

    @Test
    fun `a typed code goes once to the typed address`() {
        model.typed("first.example.invalid", "0000-0000-0000-0000-0000-0000-0000-0000")
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.PAIRED), model.state.value)

        model.typed("first.example.invalid", FakeHub.SECRET)

        assertEquals(State(linked = FIRST_LINKED, notice = Notice.SECRET_SENT), model.state.value)
        assertEquals(1, rig.first.asked("POST", "/v1/pair").size)
    }

    @Test
    fun `a typed code or address that cannot be one says so and sends nothing`() {
        model.typed("first.example.invalid", "0000")
        assertEquals(State(notice = Notice.BAD_CODE), model.state.value)

        model.typed("http://first.example.invalid", FakeHub.SECRET)
        assertEquals(State(notice = Notice.BAD_ADDRESS), model.state.value)

        assertEquals(emptyList<FakeHub.Asked>(), rig.first.requests)
    }

    @Test
    fun `a pairing that was refused, went unanswered or met another Hub says so`() {
        rig.first.once({ it.path == "/v1/pair" }) { request -> rig.first.refusal(request, 401, "unauthorized") }
        model.scanned(offer(FIRST, FakeHub.HUB_ID, "1".repeat(32)))
        assertEquals(State(notice = Notice.REFUSED), model.state.value)

        rig.first.once({ it.path == "/v1/pair" }) { throw IOException("connection cut") }
        model.scanned(offer(FIRST, FakeHub.HUB_ID, "2".repeat(32)))
        assertEquals(State(notice = Notice.NOT_REACHED), model.state.value)

        model.scanned(offer(FIRST, SECOND_HUB_ID, "3".repeat(32)))
        assertEquals(State(notice = Notice.OTHER_HUB_ANSWERED), model.state.value)
    }

    @Test
    fun `a pairing with another Hub waits for the user, who may keep the Hub there was`() {
        syncedWithFirst()

        model.scanned(offer(SECOND, SECOND_HUB_ID))
        assertEquals(State(linked = FIRST_LINKED, otherHub = 1), model.state.value)
        model.cancelOtherHub()

        assertEquals(State(linked = FIRST_LINKED), model.state.value)
        assertEquals(FIRST_RECORD, rig.vault.read())
    }

    @Test
    fun `a pairing with another Hub the user confirms moves to it`() {
        syncedWithFirst()

        model.scanned(offer(SECOND, SECOND_HUB_ID))
        model.confirmOtherHub()

        assertEquals(State(linked = Linked(SECOND, SECOND_HUB_ID, FakeHub.DEVICE_ID), notice = Notice.PAIRED), model.state.value)
        assertEquals(SECOND_HUB_ID, rig.vault.read()?.hubId)
    }

    @Test
    fun `moving to another Hub whose link cannot be kept, not even under a new key, says which Device the Hub keeps for nothing`() {
        rig.close()
        val keystore = FakeKeystore()
        rig = LinkRig(folder.root, sealer = keystore)
        model = started()
        syncedWithFirst()
        keystore.sealFailures = FakeKeystore.ALWAYS

        model.scanned(offer(SECOND, SECOND_HUB_ID))
        model.confirmOtherHub()

        assertEquals(Notice.PAIRED_NOT_KEPT, model.state.value.notice)
        assertEquals(FakeHub.DEVICE_ID.take(8), model.state.value.orphanDevice)
        assertEquals(1, keystore.renewals)
    }

    @Test
    fun `a reissue says whether a new token came`() {
        rig.vault.write(FIRST_RECORD)
        model.load()

        model.reissue()
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.REISSUED), model.state.value)

        rig.first.once({ it.path == "/v1/devices/me/token" }) { throw IOException("connection cut") }
        model.reissue()
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.REISSUE_NOT_REACHED), model.state.value)

        rig.first.refuseToken = "device_revoked"
        model.reissue()
        assertEquals(State(linked = FIRST_LINKED, notice = Notice.REISSUE_REFUSED), model.state.value)
    }

    private fun syncedWithFirst() {
        rig.link.pair(FIRST, FakeHub.SECRET, FakeHub.HUB_ID, "phone")
        assertEquals(SyncOutcome.Synced(), rig.link.sync(false))
        rig.items.create(ItemData(kind = ItemKind.COURSE, title = "운영체제", fields = JsonObject(emptyMap())))
        model.load()
    }

    private fun offer(url: HttpUrl, hubId: String, secret: String = FakeHub.SECRET) =
        """{"hub_url":"${url.toString().removeSuffix("/")}","hub_id":"$hubId","secret":"$secret"}"""

    private companion object {
        val FIRST_LINKED = Linked(FIRST, FakeHub.HUB_ID, FakeHub.DEVICE_ID)
    }
}
