package com.camhub.app.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.darwin.Darwin
import platform.Foundation.NSDate
import platform.Foundation.timeIntervalSince1970
import platform.Security.SecRandomCopyBytes
import platform.Security.kSecRandomDefault
import platform.posix.arc4random_buf
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = Darwin

actual fun currentTimeMillis(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()

/** iOS needs getifaddrs via cinterop; the scanner falls back to the subnets of configured integrations. */
actual fun localIpv4(): String? = null

@OptIn(ExperimentalForeignApi::class)
actual fun secureRandomBytes(n: Int): ByteArray {
    val out = ByteArray(n)
    if (n == 0) return out
    out.usePinned { pinned ->
        if (SecRandomCopyBytes(kSecRandomDefault, n.convert(), pinned.addressOf(0)) != 0) {
            // Extremely unlikely; arc4random_buf never fails.
            arc4random_buf(pinned.addressOf(0), n.convert())
        }
    }
    return out
}

// iOS has no cheap reachability callback from common Kotlin: poll (localIpv4() is null there until getifaddrs is bound).
actual fun networkChanges(): Flow<String?> = flow {
    while (true) {
        emit(localIpv4())
        delay(30_000)
    }
}

actual fun wifiIpv4s(): List<String> = emptyList()

// To do with the next iOS version: CommonCrypto.
actual fun aesCfb(key: ByteArray, iv: ByteArray, data: ByteArray, encrypt: Boolean): ByteArray = throw UnsupportedOperationException("This camera is not supported on iOS yet")
