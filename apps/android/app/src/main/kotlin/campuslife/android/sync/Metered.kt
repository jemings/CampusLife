package campuslife.android.sync

import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow

/** Whether the network now may cost the user by the byte; no network counts as one that may. */
internal fun ConnectivityManager.isMetered(): Boolean = getNetworkCapabilities(activeNetwork).isMetered()

/** [isMetered] now, and again each time that changes. */
internal fun ConnectivityManager.meteredChanges(): Flow<Boolean> = flow { emit(isMetered()) }.conflate().distinctUntilChanged()

private fun NetworkCapabilities?.isMetered(): Boolean = this?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) != true
