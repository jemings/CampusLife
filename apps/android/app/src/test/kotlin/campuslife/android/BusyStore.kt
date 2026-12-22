package campuslife.android

import campuslife.android.data.CampusLifeDatabase
import campuslife.android.data.inTransaction
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Runs [act] while another write holds the store, so that a write [act] makes ends only after it. */
internal fun CampusLifeDatabase.whileBusy(act: () -> Unit) {
    val holding = CountDownLatch(1)
    val release = CountDownLatch(1)
    val holder = thread {
        inTransaction {
            holding.countDown()
            release.await()
        }
    }
    try {
        holding.await()
        act()
    } finally {
        release.countDown()
        holder.join()
    }
}
