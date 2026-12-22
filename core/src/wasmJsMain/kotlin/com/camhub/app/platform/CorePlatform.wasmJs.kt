package com.camhub.app.platform

import io.ktor.client.engine.HttpClientEngineFactory
import io.ktor.client.engine.js.Js

actual fun httpEngineFactory(): HttpClientEngineFactory<*> = Js

private fun jsDateNow(): Double = js("Date.now()")

/** One 32-bit value from the browser CSPRNG (`crypto.getRandomValues`). */
private fun cryptoRandomInt(): Int = js("(crypto.getRandomValues(new Uint32Array(1))[0] | 0)")

actual fun secureRandomBytes(n: Int): ByteArray {
    val out = ByteArray(n)
    var i = 0
    while (i < n) {
        var r = cryptoRandomInt()
        var k = 0
        while (k < 4 && i < n) { out[i++] = r.toByte(); r = r ushr 8; k++ }
    }
    return out
}

actual fun currentTimeMillis(): Long = jsDateNow().toLong()

/** Browsers do not expose the LAN address; LAN scanning needs the desktop/mobile app anyway. */
actual fun localIpv4(): String? = null

actual fun networkChanges(): kotlinx.coroutines.flow.Flow<String?> = kotlinx.coroutines.flow.emptyFlow()
