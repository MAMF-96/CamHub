package com.camhub.app.platform

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import com.camhub.app.media.AndroidAppContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main thread only. */
actual object CameraHotspot {
    actual val supported = Build.VERSION.SDK_INT >= 29
    private val _state = MutableStateFlow(HotspotState.OFF)
    actual val state: StateFlow<HotspotState> = _state.asStateFlow()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private val cm get() = AndroidAppContext.context.getSystemService(ConnectivityManager::class.java)

    actual fun join(ssidPrefix: String, password: String) {
        if (Build.VERSION.SDK_INT < 29) return
        leave()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (callback !== this) return
                LanNetworkBinder.useHotspot(network)
                _state.value = HotspotState.JOINED
            }
            /** Declined, or no such hotspot. */
            override fun onUnavailable() = end(HotspotState.FAILED)
            override fun onLost(network: Network) = end(HotspotState.OFF)
            private fun end(s: HotspotState) { if (callback === this) { leave(); _state.value = s } }
        }
        _state.value = HotspotState.JOINING
        callback = cb
        runCatching {
            val wifi = WifiNetworkSpecifier.Builder().setSsidPattern(PatternMatcher(ssidPrefix, PatternMatcher.PATTERN_PREFIX))
                .apply { if (password.isNotEmpty()) setWpa2Passphrase(password) }.build()
            cm.requestNetwork(
                NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(wifi).build(),
                cb, android.os.Handler(android.os.Looper.getMainLooper()),
            )
        }.onFailure { callback = null; _state.value = HotspotState.FAILED }
    }

    actual fun leave() {
        callback?.let { cb -> callback = null; runCatching { cm.unregisterNetworkCallback(cb) } }
        LanNetworkBinder.useHotspot(null)
        _state.value = HotspotState.OFF
    }
}
