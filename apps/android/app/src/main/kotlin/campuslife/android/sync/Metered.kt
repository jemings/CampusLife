package campuslife.android.sync

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged

/** Whether the network now may cost the user by the byte; no network counts as one that may. */
internal fun ConnectivityManager.isMetered(): Boolean = getNetworkCapabilities(activeNetwork).isMetered()

/** The [network] this phone reaches others over, null without one, and whether it [isMetered]. */
data class Route(val network: String?, val metered: Boolean)

/** The [Route] now, and again each time it is another. */
internal fun ConnectivityManager.routes(): Flow<Route> = callbackFlow {
    trySend(Route(activeNetwork?.toString(), isMetered()))
    // The callback is given the capabilities: asking the manager from within it may still answer for the network before.
    val told = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(Route(network.toString(), capabilities.isMetered()))
        }

        override fun onLost(network: Network) {
            trySend(Route(null, metered = true))
        }
    }
    registerDefaultNetworkCallback(told)
    awaitClose { unregisterNetworkCallback(told) }
}.conflate().distinctUntilChanged()

private fun NetworkCapabilities?.isMetered(): Boolean = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
