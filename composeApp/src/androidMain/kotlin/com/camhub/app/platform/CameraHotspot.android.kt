package com.camhub.app.platform

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import android.provider.Settings
import com.camhub.app.CamHubApplication
import com.camhub.app.media.AndroidAppContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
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

    actual fun join(ssid: String, password: String, exact: Boolean) {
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
            val wifi = WifiNetworkSpecifier.Builder().apply { if (exact) setSsid(ssid) else setSsidPattern(PatternMatcher(ssid, PatternMatcher.PATTERN_PREFIX)) }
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

    actual val mayLook get() = supported && AndroidAppContext.context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // mayLook
    @Suppress("DEPRECATION") // startScan and SSID: the replacements need newer systems.
    actual suspend fun nearby(ask: Boolean): HotspotSearch {
        val app = AndroidAppContext.context
        if (!supported) return HotspotSearch.Unsupported
        if (!mayLook) {
            val asking = (app as? CamHubApplication)?.permissionRequester?.takeIf { ask } ?: return HotspotSearch.NoPermission
            asking(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
            if (!mayLook) return HotspotSearch.NoPermission
        }
        val wifi = app.getSystemService(WifiManager::class.java) ?: return HotspotSearch.Unsupported
        if (!wifi.isWifiEnabled || app.getSystemService(LocationManager::class.java)?.isLocationEnabled != true) return HotspotSearch.Off
        val done = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) { done.complete(Unit) } }
        app.registerReceiver(receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION))
        try {
            // Refused when asked too often: then the last results have to do.
            if (wifi.startScan()) withTimeoutOrNull(8_000) { done.await() }
        } finally {
            app.unregisterReceiver(receiver)
        }
        return HotspotSearch.Found(
            wifi.scanResults.filter { !it.SSID.isNullOrBlank() }.sortedByDescending { it.level }
                .map { r -> NearbyHotspot(r.SSID, listOf("WPA", "WEP", "SAE", "PSK").any { it in r.capabilities }) }.distinctBy { it.ssid },
        )
    }

    actual fun openWifiSettings() {
        runCatching { AndroidAppContext.context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }
}
