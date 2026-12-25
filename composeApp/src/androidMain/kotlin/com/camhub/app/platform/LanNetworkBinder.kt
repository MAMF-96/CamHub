package com.camhub.app.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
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

    private val vpns = LinkedHashSet<Network>()

    private fun bind() {
        val to = hotspot ?: if (direct) null else wifis.lastOrNull()?.takeUnless(::homeIsElsewhere)
        cm?.run { if (boundNetworkForProcess != to) bindProcessToNetwork(to) }
    }

    /**
     * A VPN that leads into a home network (Tailscale, WireGuard…), and the phone is on another Wi-Fi: bound to that, the app
     * would go past the VPN. One for everything (default route only) may as well be the kind that hides the cameras at home.
     */
    private fun homeIsElsewhere(wifi: Network): Boolean {
        val cm = cm ?: return false
        // A camera's own Wi-Fi, where only this binding leads to the camera.
        if (cm.getNetworkCapabilities(wifi)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) != true) return false
        val here = cm.getLinkProperties(wifi)?.linkAddresses.orEmpty().map { it.address }.filterIsInstance<Inet4Address>()
        val ways = vpns.flatMap { cm.getLinkProperties(it)?.routes.orEmpty() }.map { it.destination }
            .filter { d -> d.prefixLength in 8..30 && (d.address as? Inet4Address)?.isSiteLocalAddress == true }
        return ways.isNotEmpty() && ways.none { d -> here.any(d::contains) }
    }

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

            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = synchronized(LanNetworkBinder) { bind() }
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = synchronized(LanNetworkBinder) { bind() }

            override fun onLost(network: Network) {
                synchronized(LanNetworkBinder) { wifis -= network; bind() }
            }
        })
        val vpn = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_VPN).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).removeCapability(NetworkCapabilities.NET_CAPABILITY_TRUSTED).build()
        cm.registerNetworkCallback(vpn, object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = synchronized(LanNetworkBinder) { vpns += network; bind() }
            override fun onLost(network: Network) = synchronized(LanNetworkBinder) { vpns -= network; bind() }
        })
    }
}
