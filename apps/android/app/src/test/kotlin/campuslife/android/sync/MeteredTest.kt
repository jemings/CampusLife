package campuslife.android.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/** Whether the network may cost the user by the byte, as it changes. */
@RunWith(AndroidJUnit4::class)
class MeteredTest {
    private val connectivity = ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)

    private fun capabilities(metered: Boolean): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        if (!metered) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    @Test
    fun `it is told at once and at each change, no network being a metered one, until nobody asks`() {
        val network = connectivity.activeNetwork!!
        shadowOf(connectivity).setNetworkCapabilities(network, capabilities(metered = true))
        val told = mutableListOf<Boolean>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { connectivity.meteredChanges().collect { told += it } }
        assertEquals(listOf(true), told)
        val callback = shadowOf(connectivity).networkCallbacks.single()

        callback.onCapabilitiesChanged(network, capabilities(metered = false))
        callback.onCapabilitiesChanged(network, capabilities(metered = false))
        callback.onLost(network)

        assertEquals(listOf(true, false, true), told)
        scope.cancel()
        assertTrue(shadowOf(connectivity).networkCallbacks.isEmpty())
    }
}
