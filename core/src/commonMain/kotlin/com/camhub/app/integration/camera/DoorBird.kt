package com.camhub.app.integration.camera

import com.camhub.app.integration.str
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject

/** DoorBird door stations: the official LAN API, all below `/bha-api/`. User and password are those of the DoorBird app. */
internal object DoorBird {
    /** `doorbird://…` → `http://…`. */
    fun base(url: String) = "http://" + url.substringAfter("://").trimEnd('/')

    /** Model, or throws. */
    suspend fun model(http: HttpClient, url: String, host: String): String? {
        val o = Json.parseToJsonElement(fetchText(http, base(url) + "/bha-api/info.cgi", host)) as? JsonObject
        val v = ((o?.get("BHA") as? JsonObject ?: throw CameraHttpException("Not a DoorBird"))["VERSION"] as? JsonArray)?.firstOrNull()
        return v.str("DEVICE-TYPE")
    }

    /** Whether it looks like one without a login: only its own path asks for a password. */
    suspend fun looksLike(host: String, port: Int): Boolean {
        val a = CameraAddress("http://$host:$port", port)
        suspend fun status(path: String) = rawHttp(a, "GET", path, listOf("Connection: close")) { c, h -> h.status to if (h.status == 200) runCatchingCancellable { c.readText(h) }.getOrDefault("") else "" }
        val (own, text) = status("/bha-api/info.cgi")
        return if (own == 200) "\"BHA\"" in text else own == 401 && status("/camhub-no-such-page").first.let { it != 401 }
    }
}

fun doorBirdFrames(http: HttpClient, url: String, credentialHost: String?): Flow<ByteArray> = channelFlow {
    val base = DoorBird.base(url)
    val sounds = RtspSounds.of(url)
    launch {
        // It lets one listener in at a time: only while somebody here really listens.
        sounds.subscriptionCount.map { it > 0 }.distinctUntilChanged().collectLatest { wanted ->
            while (wanted) {
                val e = runCatchingCancellable { doorBirdSound(http, "$base/bha-api/audio-receive.cgi", credentialHost) { sounds.tryEmit(it) } }.exceptionOrNull()
                // A user who may watch but not listen: many refusals could lock the account.
                delay(if (e is LoginRefusedException) 600_000 else 3_000)
            }
        }
    }
    httpMjpegFrames(http, "$base/bha-api/video.cgi", credentialHost).collect { send(it) }
}

/** Endless G.711 µ-law. */
private suspend fun doorBirdSound(http: HttpClient, url: String, credentialHost: String?, onSound: (ShortArray) -> Unit) = authenticatedGet(
    http, url, credentialHost, { timeout { requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS; connectTimeoutMillis = 5_000; socketTimeoutMillis = 15_000 } },
) { r ->
    if (r.status.value == 401) throw LoginRefusedException()
    if (!r.status.isSuccess()) throw CameraHttpException("Camera answered HTTP ${r.status.value}")
    val ch = r.bodyAsChannel()
    val b = ByteArray(1_600)
    while (true) {
        val n = ch.readAvailable(b, 0, b.size)
        if (n < 0) break
        if (n > 0) onSound(ShortArray(n) { decodeULaw(b.u8(it)) }) else if (ch.isClosedForRead) break
    }
}
