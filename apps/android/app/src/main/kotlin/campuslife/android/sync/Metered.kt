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

/** [isMetered] now, and again each time that changes. */
internal fun ConnectivityManager.meteredChanges(): Flow<Boolean> = callbackFlow {
    trySend(isMetered())
    // The callback is given the capabilities: asking the manager from within it may still answer for the network before.
    val told = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
            trySend(capabilities.isMetered())
        }

        override fun onLost(network: Network) {
            trySend(true)
        }
    }
    registerDefaultNetworkCallback(told)
    awaitClose { unregisterNetworkCallback(told) }
}.conflate().distinctUntilChanged()

private fun NetworkCapabilities?.isMetered(): Boolean = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
