package campuslife.android.ui

import campuslife.android.link.DeviceLink
import campuslife.android.link.Linked
import campuslife.android.link.PairingInput
import campuslife.android.link.SentSecrets
import campuslife.android.sync.HubTrouble
import campuslife.android.sync.Pairing
import campuslife.wire.ErrorCode
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * What the pairing screen shows, and the work it starts in [scope]. The work belongs to the app, not to the screen:
 * a pairing whose answer is lost leaves a Device the Hub paired that this device never hears of, and its secret spent.
 */
class PairingModel(
    private val link: DeviceLink,
    private val scope: CoroutineScope,
    private val deviceName: String,
    private val sent: SentSecrets,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class State(
        val linked: Linked? = null,
        val busy: Boolean = false,
        val notice: Notice? = null,
        /** Mutations that go to another Hub if the user confirms moving to it; null while no such answer is asked for. */
        val otherHub: Long? = null,
        /** When [notice] is [Notice.TRY_LATER], the minutes the Hub asked to wait. */
        val retryInMinutes: Long? = null,
        /** When [notice] is [Notice.PAIRED_NOT_KEPT], the first characters of the Device id the Hub keeps for nothing. */
        val orphanDevice: String? = null,
    )

    enum class Notice {
        NOT_AN_OFFER,
        BAD_CODE,
        BAD_ADDRESS,
        SECRET_SENT,
        PAIRED,
        REFUSED,
        NOT_REACHED,
        OTHER_HUB_ANSWERED,
        FAILED,
        REISSUED,
        REISSUE_REFUSED,
        REISSUE_NOT_REACHED,
        TRY_LATER,

        /** The Hub paired this device, but the link could not be kept here: revoke that Device on the Hub, pair again. */
        PAIRED_NOT_KEPT,
    }

    private val current = MutableStateFlow(State())
    private val lock = Any()
    private val sentHere = mutableSetOf<String>()

    /** Secrets of QR codes the Hub put off: the camera keeps reading them, and only the user's next scan sends one. */
    private val putOff = mutableSetOf<String>()
    private var other: DeviceLink.Paired.OtherHub? = null

    /** When the Hub takes a pairing again after it put one off (Retry-After), in [now]'s milliseconds. */
    private var retryAt = 0L

    val state: StateFlow<State> = current.asStateFlow()

    private val opened = MutableStateFlow(false)

    /** Whether the link kept on this device was read: before that, [State.linked] being null says nothing. */
    val read: StateFlow<Boolean> = opened.asStateFlow()

    /** Reads the link kept on this device, as the app opens. */
    fun load() {
        scope.launch {
            val linked = try {
                link.opened()
            } catch (_: Exception) {
                null
            }
            current.update { it.copy(linked = linked) }
            opened.value = true
        }
    }

    /** A QR code the camera read; it is read many times a second, and an offer's secret is sent once. */
    fun scanned(text: String) {
        if (waiting()) return
        val offer = PairingInput.offer(text) ?: return note(Notice.NOT_AN_OFFER)
        start(offer.hubUrl.toHttpUrl(), offer.secret, offer.hubId, quiet = true)
    }

    fun typed(hubUrl: String, code: String) {
        val secret = PairingInput.secret(code) ?: return note(Notice.BAD_CODE)
        val url = PairingInput.hubUrl(hubUrl) ?: return note(Notice.BAD_ADDRESS)
        start(url, secret, null, quiet = false)
    }

    fun confirmOtherHub() {
        val chosen = synchronized(lock) {
            other.also {
                other = null
                if (it != null) current.update { state -> state.copy(busy = true, otherHub = null) }
            }
        } ?: return
        finish {
            try {
                link.confirm(chosen)
                Notice.PAIRED
            } catch (notKept: DeviceLink.NotKept) {
                notKept(notKept)
            }
        }
    }

    fun cancelOtherHub() {
        synchronized(lock) {
            other = null
            current.update { it.copy(otherHub = null) }
        }
    }

    /** The user tapped to scan again: a QR code the Hub put off may go once more. */
    fun rescan() {
        synchronized(lock) { putOff.clear() }
    }

    fun reissue() {
        synchronized(lock) {
            if (waiting()) return
            current.update { it.copy(busy = true, notice = null) }
        }
        finish {
            try {
                when (link.reissue()) {
                    DeviceLink.Reissued.Done -> Notice.REISSUED
                    DeviceLink.Reissued.NotPaired -> Notice.FAILED
                    is DeviceLink.Reissued.Refused -> Notice.REISSUE_REFUSED
                }
            } catch (_: IOException) {
                Notice.REISSUE_NOT_REACHED
            }
        }
    }

    /**
     * Sends [secret] unless it was sent before, in this process or an earlier one: the Hub revokes a Device paired with
     * a secret used twice (D23). A QR code read again after it was sent here is passed over [quiet]ly.
     */
    private fun start(url: HttpUrl, secret: String, expectedHubId: String?, quiet: Boolean) {
        synchronized(lock) {
            if (waiting()) return
            if (retryAt > now()) return note(Notice.TRY_LATER)
            if (quiet && (secret in sentHere || secret in putOff)) return
            val fresh = try {
                sent.add(secret)
            } catch (_: IOException) {
                return note(Notice.FAILED)
            }
            if (!fresh) return note(Notice.SECRET_SENT)
            sentHere += secret
            putOff -= secret
            current.update { it.copy(busy = true, notice = null) }
        }
        finish {
            try {
                when (val paired = link.pair(url, secret, expectedHubId, deviceName)) {
                    DeviceLink.Paired.Linked -> Notice.PAIRED
                    is DeviceLink.Paired.OtherHub -> {
                        synchronized(lock) {
                            other = paired
                            current.update { it.copy(otherHub = paired.unsent) }
                        }
                        null
                    }
                }
            } catch (refused: Pairing.Refused) {
                val seconds = refused.retryAfterSeconds
                if (seconds == null || refused.status != UNAUTHORIZED || refused.error?.code != ErrorCode.UNAUTHORIZED) {
                    return@finish Notice.REFUSED
                }
                // The Hub put the attempt off before it judged the secret, which is still good.
                synchronized(lock) {
                    sentHere -= secret
                    putOff += secret
                    retryAt = now().saturatingPlus(maxOf(0L, seconds).saturatingTimes(1000L))
                    try {
                        sent.remove(secret)
                    } catch (_: IOException) {
                        // Still kept as sent on disk: after a restart the user needs a new code, and nothing is revoked.
                    }
                }
                Notice.TRY_LATER
            } catch (notKept: DeviceLink.NotKept) {
                notKept(notKept)
            } catch (_: HubTrouble.OtherHub) {
                Notice.OTHER_HUB_ANSWERED
            } catch (_: HubTrouble.NotReached) {
                Notice.NOT_REACHED
            }
        }
    }

    /** Runs [work] and shows what it ends with; anything it did not expect fails the step, not the app. */
    private fun finish(work: () -> Notice?) {
        scope.launch {
            val notice = try {
                work()
            } catch (_: Exception) {
                Notice.FAILED
            }
            val linked = linked()
            current.update {
                it.copy(
                    linked = linked,
                    busy = false,
                    notice = notice,
                    retryInMinutes = minutesFor(notice),
                    orphanDevice = it.orphanDevice.takeIf { notice == Notice.PAIRED_NOT_KEPT },
                )
            }
        }
    }

    /** The Hub paired a Device whose link this device could not keep: the user revokes it on the Hub (decision Q2). */
    private fun notKept(failure: DeviceLink.NotKept): Notice {
        current.update { it.copy(orphanDevice = failure.deviceId.take(ORPHAN_SHOWN)) }
        return Notice.PAIRED_NOT_KEPT
    }

    /** A link that cannot be read is shown as none: the user can pair again. */
    private fun linked(): Linked? = try {
        link.linked()
    } catch (_: Exception) {
        null
    }

    private fun waiting(): Boolean = current.value.let { it.busy || it.otherHub != null }

    private fun note(notice: Notice) =
        current.update { it.copy(notice = notice, retryInMinutes = minutesFor(notice), orphanDevice = null) }

    /** The whole minutes, rounded up, until the Hub takes a pairing again; only [Notice.TRY_LATER] has them. */
    private fun minutesFor(notice: Notice?): Long? =
        if (notice == Notice.TRY_LATER) maxOf(1L, retryAt.saturatingMinus(now()).saturatingPlus(MINUTE - 1) / MINUTE) else null

    private companion object {
        const val MINUTE = 60_000L
        const val UNAUTHORIZED = 401

        /** The first characters of a Device id, enough to find it among the Hub's devices (decision Q2). */
        const val ORPHAN_SHOWN = 8
    }
}

/** The Hub's Retry-After can be any number, so the times made from it stop at the ends of the range. */
private fun Long.saturatingPlus(other: Long): Long =
    try {
        Math.addExact(this, other)
    } catch (_: ArithmeticException) {
        if (other > 0) Long.MAX_VALUE else Long.MIN_VALUE
    }

private fun Long.saturatingMinus(other: Long): Long =
    try {
        Math.subtractExact(this, other)
    } catch (_: ArithmeticException) {
        if (other < 0) Long.MAX_VALUE else Long.MIN_VALUE
    }

private fun Long.saturatingTimes(other: Long): Long =
    try {
        Math.multiplyExact(this, other)
    } catch (_: ArithmeticException) {
        if ((this < 0) == (other < 0)) Long.MAX_VALUE else Long.MIN_VALUE
    }
