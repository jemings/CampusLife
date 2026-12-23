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
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/** The network the Hub is reached over, and whether it may cost the user by the byte, as that changes. */
@RunWith(AndroidJUnit4::class)
class MeteredTest {
    private val connectivity = ApplicationProvider.getApplicationContext<Context>().getSystemService(ConnectivityManager::class.java)

    private fun capabilities(metered: Boolean): NetworkCapabilities = ShadowNetworkCapabilities.newInstance().also {
        if (!metered) shadowOf(it).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    @Test
    fun `it is told at once and at each change, another network of the same cost too and none being a metered one, until nobody asks`() {
        val network = connectivity.activeNetwork!!
        shadowOf(connectivity).setNetworkCapabilities(network, capabilities(metered = true))
        val other = ShadowNetwork.newInstance(77)
        val told = mutableListOf<Route>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        scope.launch { connectivity.routes().collect { told += it } }
        assertEquals(listOf(Route("$network", metered = true)), told)
        val callback = shadowOf(connectivity).networkCallbacks.single()

        callback.onCapabilitiesChanged(network, capabilities(metered = false))
        callback.onCapabilitiesChanged(network, capabilities(metered = false))
        callback.onLost(network)
        callback.onCapabilitiesChanged(other, capabilities(metered = true))

        assertEquals(
            listOf(Route("$network", metered = true), Route("$network", metered = false), Route(null, metered = true), Route("$other", metered = true)),
            told,
        )
        scope.cancel()
        assertTrue(shadowOf(connectivity).networkCallbacks.isEmpty())
    }
}
