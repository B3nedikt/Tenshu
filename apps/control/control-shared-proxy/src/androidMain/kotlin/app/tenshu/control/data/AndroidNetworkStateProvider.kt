package app.tenshu.control.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * Android network classification via `ConnectivityManager` (Path A,
 * `bgproc-scheduling-roles.md`). `NOT_METERED` → [NetworkStatus.UNMETERED]
 * (Wi-Fi / unmetered Ethernet); a live metered transport → [NetworkStatus.METERED]
 * (cellular / metered Wi-Fi); no validated internet → [NetworkStatus.NONE].
 */
class AndroidNetworkStateProvider(
    private val context: Context,
) : NetworkStateProvider {

    override fun current(): NetworkStatus {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return NetworkStatus.NONE
        val network = cm.activeNetwork ?: return NetworkStatus.NONE
        val caps = cm.getNetworkCapabilities(network) ?: return NetworkStatus.NONE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return NetworkStatus.NONE
        }
        return if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            NetworkStatus.UNMETERED
        } else {
            NetworkStatus.METERED
        }
    }

    /**
     * Whether the default network is unmetered, now and on each change (`photos-feature-onboarding.md`
     * §12.4: a Wi-Fi-only model download says it waits). `null` when no watch could be registered.
     */
    fun unmeteredChanges(): Flow<Boolean?> = callbackFlow {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (cm == null) {
            trySend(null)
            awaitClose()
            return@callbackFlow
        }
        // ⚠ From what each callback is handed, never from `activeNetwork`: inside a callback the
        // synchronous reads may still answer with the network that is going away.
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onLost(network: Network) { trySend(false) }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                trySend(
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
                )
            }
        }
        // The state now, before the watch, so a callback that lands at once is never overtaken by it.
        trySend(current() == NetworkStatus.UNMETERED)
        val registered = runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess
        if (!registered) trySend(null)
        awaitClose { if (registered) runCatching { cm.unregisterNetworkCallback(callback) } }
    }.distinctUntilChanged()
}
