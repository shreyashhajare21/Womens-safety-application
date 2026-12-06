package com.safeher.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.safeher.app.data.GuardianState

/**
 * Watches for internet connectivity changes and flips [GuardianState.isOnline].
 * [LocationTrackingService] and [SensorMonitorService] read this flag to
 * decide whether to call the backend directly or fall back to SMS +
 * local queuing (see [SmsFallbackSender] and [LocationSyncWorker]).
 *
 * Note: this tracks *internet* reachability, not cell signal. GPS and SMS
 * both keep working as long as there's a cellular/GPS signal at all, even
 * with zero mobile data — that's exactly the gap this class exists to
 * cover.
 */
class NetworkMonitor(context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            GuardianState.setOnline(true)
        }

        override fun onLost(network: Network) {
            // Only flip to offline if there is truly no other validated network
            val stillOnline = connectivityManager.allNetworks.any { n ->
                val caps = connectivityManager.getNetworkCapabilities(n)
                caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            }
            GuardianState.setOnline(stillOnline)
        }
    }

    fun start() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(request, callback)

        // Set the initial state immediately rather than waiting for a callback
        val active = connectivityManager.activeNetwork
        val caps = active?.let { connectivityManager.getNetworkCapabilities(it) }
        GuardianState.setOnline(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)
    }

    fun stop() {
        runCatching { connectivityManager.unregisterNetworkCallback(callback) }
    }
}
