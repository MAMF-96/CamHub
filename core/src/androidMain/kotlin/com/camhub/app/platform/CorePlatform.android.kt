package com.camhub.app.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.camhub.app.media.AndroidAppContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = OkHttp

actual fun currentTimeMillis(): Long = System.currentTimeMillis()


actual fun localIpv4(): String? = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isVirtual }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<java.net.Inet4Address>()
        .map { it.hostAddress }
        .sortedBy { if (it.startsWith("192.168.")) 0 else if (it.startsWith("10.")) 1 else 2 }
        .firstOrNull()
}.getOrNull()

private val secureRandom by lazy { java.security.SecureRandom() }

actual fun secureRandomBytes(n: Int): ByteArray = ByteArray(n).also { secureRandom.nextBytes(it) }

actual fun networkChanges(): Flow<String?> = callbackFlow {
    trySend(localIpv4())
    val cm = runCatching { AndroidAppContext.context.getSystemService(ConnectivityManager::class.java) }.getOrNull()
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { trySend(localIpv4()) }
        override fun onLost(network: Network) { trySend(localIpv4()) }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) { trySend(localIpv4()) }
    }
    // Like LanNetworkBinder: camera hotspots have no internet, so do not require it.
    val request = NetworkRequest.Builder()
        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        .build()
    val registered = cm != null && runCatching { cm.registerNetworkCallback(request, callback) }.isSuccess
    awaitClose { if (registered) runCatching { cm?.unregisterNetworkCallback(callback) } }
}

private val WIFI_INTERFACES = listOf("wlan", "swlan", "eth", "p2p", "ap")

actual fun wifiIpv4s(): List<String> = runCatching {
    java.net.NetworkInterface.getNetworkInterfaces().toList()
        .filter { n -> n.isUp && WIFI_INTERFACES.any { n.name.startsWith(it) } }
        .flatMap { it.inetAddresses.toList() }.filterIsInstance<java.net.Inet4Address>().mapNotNull { it.hostAddress }
}.getOrDefault(emptyList())

actual fun aesCfb(key: ByteArray, iv: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray =
    javax.crypto.Cipher.getInstance("AES/CFB/NoPadding").run {
        init(if (encrypt) javax.crypto.Cipher.ENCRYPT_MODE else javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        // Some providers want whole blocks; what follows never changes what comes before.
        doFinal(data.copyOf((data.size + 15) / 16 * 16)).copyOf(data.size)
    }
