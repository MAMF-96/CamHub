package com.camhub.app.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.cio.CIO
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = CIO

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

actual fun networkChanges(): Flow<String?> = flow {
    while (true) {
        emit(localIpv4())
        delay(30_000)
    }
}
