package com.camhub.app.platform

import android.os.Looper
import io.ktor.client.engine.okhttp.OkHttpConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.ForwardingSource
import okio.buffer
import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.okhttp.OkHttp
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.media.AndroidAppContext
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = object : HttpClientEngineFactory<OkHttpConfig> {
    override fun create(block: OkHttpConfig.() -> Unit) = OkHttp.create { addInterceptor(::closedElsewhere); block() }
}

/**
 * Leaving a page gives up its requests on the thread that draws. Closing an answer reads what is left of it, which
 * Android forbids there: the app would crash.
 */
private fun closedElsewhere(chain: Interceptor.Chain): Response {
    val r = chain.proceed(chain.request())
    val body = r.body?.takeIf { r.code != 101 } ?: return r
    val source = object : ForwardingSource(body.source()) {
        override fun close() = if (Looper.myLooper() == Looper.getMainLooper()) Dispatchers.IO.asExecutor().execute { runCatching { super.close() } } else super.close()
    }
    return r.newBuilder().body(source.buffer().asResponseBody(body.contentType(), body.contentLength())).build()
}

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
        .flatMap { it.interfaceAddresses }
        .flatMap { a -> (a.address as? java.net.Inet4Address)?.hostAddress?.takeUnless { ip -> HtcReLinks.network?.let { ip.startsWith(it) } == true }?.let { neighbours(it, a.networkPrefixLength.toInt()) }.orEmpty() }
}.getOrDefault(emptyList())

/** [ip], and one address in each other /24 of its network: mesh routers (Deco…) often hand out a /22. Larger ones would take too long. */
internal fun neighbours(ip: String, prefix: Int): List<String> {
    if (prefix !in 22..23) return listOf(ip)
    val p = ip.split('.').map { it.toInt() }
    val size = 1 shl (24 - prefix)
    val first = p[2] / size * size
    return listOf(ip) + (first until first + size).filter { it != p[2] }.map { "${p[0]}.${p[1]}.$it.1" }
}

actual fun aesCfb(key: ByteArray, iv: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray =
    javax.crypto.Cipher.getInstance("AES/CFB/NoPadding").run {
        init(if (encrypt) javax.crypto.Cipher.ENCRYPT_MODE else javax.crypto.Cipher.DECRYPT_MODE, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.IvParameterSpec(iv))
        // Some providers want whole blocks; what follows never changes what comes before.
        doFinal(data.copyOf((data.size + 15) / 16 * 16)).copyOf(data.size)
    }
