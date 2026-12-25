package com.camhub.app.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import java.net.Inet4Address

/**
 * Keeps the app's sockets on Wi-Fi while Wi-Fi is up.
 *
 * Android routes traffic over mobile data when the joined Wi-Fi has no internet
 * (e.g. a V720 camera hotspot at 192.168.169.1), so LAN devices become unreachable.
 * Binding the process to the Wi-Fi network fixes that; it is released when Wi-Fi drops.
 */
object LanNetworkBinder {
    /** Newest last. A joined camera hotspot shows up here too. */
    private val wifis = LinkedHashSet<Network>()
    private var hotspot: Network? = null
    private var cm: ConnectivityManager? = null

    /** A camera hotspot joined from inside the app goes before the phone's own Wi-Fi, which may stay connected beside it. */
    @Synchronized fun useHotspot(n: Network?) { hotspot?.let { wifis -= it }; hotspot = n; bind() }

    val hotspotNetwork: Network? @Synchronized get() = hotspot

    /** The camera whose hotspot it is. */
    fun gateway(n: Network): String? = cm?.getLinkProperties(n)?.routes?.firstNotNullOfOrNull { r -> (r.gateway as? Inet4Address)?.takeUnless { it.isAnyLocalAddress }?.hostAddress }
        ?: if (Build.VERSION.SDK_INT >= 30) cm?.getLinkProperties(n)?.dhcpServerAddress?.hostAddress else null

    /** Android keeps bound sockets off a Wi-Fi Direct group of the phone: the home Wi-Fi is not bound while a camera is on one. */
    @Synchronized fun useDirect(on: Boolean) { direct = on; bind() }
    private var direct = false

    private fun bind() { cm?.bindProcessToNetwork(hotspot ?: if (direct) null else wifis.lastOrNull()) }

    fun start(context: Context) {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        this.cm = cm
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                synchronized(LanNetworkBinder) { wifis -= network; wifis += network; bind() }
            }

            override fun onLost(network: Network) {
                synchronized(LanNetworkBinder) { wifis -= network; bind() }
            }
        })
    }
}
