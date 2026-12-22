package com.camhub.app.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest

/**
 * Keeps the app's sockets on Wi-Fi while Wi-Fi is up.
 *
 * Android routes traffic over mobile data when the joined Wi-Fi has no internet
 * (e.g. a V720 camera hotspot at 192.168.169.1), so LAN devices become unreachable.
 * Binding the process to the Wi-Fi network fixes that; it is released when Wi-Fi drops.
 */
object LanNetworkBinder {
    private var wifi: Network? = null
    private var hotspot: Network? = null
    private var cm: ConnectivityManager? = null

    /** A camera hotspot joined from inside the app goes before the phone's own Wi-Fi, which may stay connected beside it. */
    @Synchronized fun useHotspot(n: Network?) { hotspot = n; bind() }

    @Synchronized private fun useWifi(n: Network?) { wifi = n; bind() }
    private fun bind() { cm?.bindProcessToNetwork(hotspot ?: wifi) }

    fun start(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        this.cm = cm
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (network != hotspot) useWifi(network)
            }

            override fun onLost(network: Network) {
                if (wifi == network) useWifi(null)
            }
        })
    }
}
