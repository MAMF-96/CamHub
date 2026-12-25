package com.camhub.app.integration.camera

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.PollingIntegration
import com.camhub.app.integration.deviceId
import com.camhub.app.integration.str
import com.camhub.app.media.WebRtcCall
import com.camhub.app.media.WebRtcEvents
import com.camhub.app.media.webRtcCall
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.DeviceCommand
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import com.camhub.app.platform.currentTimeMillis
import com.camhub.app.platform.secureRandomBytes
import com.camhub.app.storage.PreferencesStorage
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.Parameters
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.formUrlEncode
import io.ktor.http.isSuccess
import io.ktor.util.Digest
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/*
 * Ring cameras only talk to Ring's servers. This speaks to those like Ring's own app does, as worked out by the
 * open-source ring-client-api (github.com/dgreif/ring, MIT). Ring supports none of it and may change it any day.
 */
private const val CLIENT = "ring_official_android"
private const val AGENT = "android:com.ringapp"
private const val OAUTH = "https://oauth.ring.com"
private const val CLIENTS = "https://api.ring.com/clients_api/"
private const val CALLBACK = "https://ring.com/signin/callback"
private const val MODEL = "Cam Hub"

/** One use of a token at a time, also when the account was just started anew: the second would be refused. */
private val tokenTurn = Mutex()

/** An answer that comes too late would hold the only token that still works. */
private fun HttpRequestBuilder.patient() = timeout { requestTimeoutMillis = 60_000; connectTimeoutMillis = 15_000; socketTimeoutMillis = 60_000 }

private val ringJson = Json { ignoreUnknownKeys = true }
private fun parsed(text: String): JsonElement? = runCatching { ringJson.parseToJsonElement(text) }.getOrNull()
private fun JsonElement?.obj(key: String) = (this as? JsonObject)?.get(key) as? JsonObject
private fun JsonElement?.list(key: String) = ((this as? JsonObject)?.get(key) as? JsonArray).orEmpty()
private fun uuid(): String = secureRandomBytes(16).also { it[6] = (it[6].toInt() and 0x0F or 0x40).toByte(); it[8] = (it[8].toInt() and 0x3F or 0x80).toByte() }.toHex()
    .let { listOf(it.take(8), it.substring(8, 12), it.substring(12, 16), it.substring(16, 20), it.drop(20)).joinToString("-") }

/**
 * One sign-in on Ring's own page, shown in a browser view: the password never comes to this app, only a code at the end.
 * [phone] is what Ring calls this app from then on.
 */
@OptIn(ExperimentalEncodingApi::class)
class RingSignIn(val phone: String = uuid()) {
    private fun random(n: Int) = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(secureRandomBytes(n))
    private val verifier = random(32)
    private val state = random(16)

    /** The page to show. */
    suspend fun page(): String {
        val challenge = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(Digest("SHA-256").let { it += verifier.encodeToByteArray(); it.build() })
        return "$OAUTH/oauth/v2/authorize?" + Parameters.build {
            append("client_id", CLIENT); append("response_type", "code"); append("scope", "client"); append("redirect_uri", CALLBACK); append("state", state); append("prompt", "login")
            append("code_challenge", challenge); append("code_challenge_method", "S256"); append("hardware_id", phone); append("app_brand", "ring"); append("device_model", MODEL)
        }.formUrlEncode()
    }

    /** True for the address the page ends at, which must not be opened. */
    fun isEnd(url: String) = url.startsWith("$CALLBACK?") || url == CALLBACK

    /** Turns the [end] address into the token that keeps this phone signed in. */
    suspend fun finish(http: HttpClient, end: String): String {
        val q = Url(end).parameters
        val code = q["code"]
        if (code == null || q["state"] != state) throw CameraHttpException("Ring did not let us in" + (q["error"]?.let { ": $it" } ?: ""))
        val r = http.withoutRedirects().request("$OAUTH/oauth/token") {
            method = HttpMethod.Post
            patient()
            header("User-Agent", AGENT); header("Accept", "application/json"); header("hardware_id", phone)
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(Parameters.build { append("client_id", CLIENT); append("grant_type", "authorization_code"); append("code", code); append("code_verifier", verifier); append("redirect_uri", CALLBACK) }.formUrlEncode())
        }
        return (if (r.status.isSuccess()) parsed(r.bodyAsText()).str("refresh_token") else null)?.ifEmpty { null } ?: throw CameraHttpException("Ring did not let us in (HTTP ${r.status.value})")
    }
}

/** A signed-in phone. [read] and [save] keep the token, which Ring replaces with every use. */
internal class RingAccount(http: HttpClient, private val phone: String, private val read: () -> String?, private val save: (String) -> Unit) {
    private val http = http.withoutRedirects()
    val sockets by lazy { http.config { install(WebSockets) } }
    private var access = ""
    private var until = 0L
    /** Ring wants to be left alone until then. */
    private var pause = 0L
    private class Still { val turn = Mutex(); var got: Result<ByteArray>? = null; var at = 0L }
    private val stills = MutableStateFlow(emptyMap<String, Still>())

    private suspend fun login(refused: String? = null): String = tokenTurn.withLock {
        if (access.isNotEmpty() && access != refused && currentTimeMillis() < until) return access
        // Stopped between Ring's answer and saving it, the phone would be signed out.
        withContext(NonCancellable) { renew() }
    }

    private suspend fun renew(): String {
        val token = read()?.ifEmpty { null } ?: throw LoginRefusedException("Sign in to Ring")
        val r = http.request("$OAUTH/oauth/token") {
            method = HttpMethod.Post
            patient()
            header("User-Agent", AGENT); header("Accept", "application/json"); header("hardware_id", phone); header("2fa-support", "true"); header("2fa-code", "")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("client_id", CLIENT); put("scope", "client"); put("grant_type", "refresh_token"); put("refresh_token", token) }.toString())
        }
        val said = parsed(r.bodyAsText())
        if (!r.status.isSuccess()) throw if (r.status.value == 401 || r.status.value == 400 && said.str("error") == "invalid_grant") LoginRefusedException("Sign in to Ring again") else HttpStatusException(r.status.value)
        // Kept before anything else: the old one is worth nothing now.
        val next = said.str("refresh_token")?.ifEmpty { null } ?: throw CameraHttpException("Unexpected answer from Ring")
        // Another one there: the account was removed or signed in again meanwhile.
        if (read() == token) save(next)
        until = currentTimeMillis() + ((said.str("expires_in")?.toLongOrNull() ?: 3_600) - 60) * 1_000
        access = said.str("access_token") ?: throw CameraHttpException("Unexpected answer from Ring")
        return access
    }

    private suspend fun ask(url: String, post: String? = null, accept: String = "application/json", waitMs: Long = 20_000): HttpResponse {
        var refused: String? = null
        while (true) {
            if (currentTimeMillis() < pause) throw CameraHttpException("Ring asks us to wait a little")
            val key = login(refused)
            val r = http.request(url) {
                method = if (post == null) HttpMethod.Get else HttpMethod.Post
                timeout { requestTimeoutMillis = waitMs; socketTimeoutMillis = waitMs; connectTimeoutMillis = 8_000 }
                header("Authorization", "Bearer $key"); header("hardware_id", phone); header("User-Agent", AGENT); header("Accept", accept)
                if (post != null) { contentType(ContentType.Application.Json); setBody(post) }
            }
            if (r.status.value == 401) { if (refused != null) throw LoginRefusedException("Sign in to Ring again"); refused = key; continue }
            if (r.status.value == 429) pause = currentTimeMillis() + (r.headers["Retry-After"]?.toLongOrNull() ?: 200).coerceIn(10, 3_600) * 1_000
            if (!r.status.isSuccess()) throw HttpStatusException(r.status.value)
            return r
        }
    }

    /** Tells Ring which phone this is; it is listed there under that name and can be thrown out. */
    suspend fun hello() {
        ask(CLIENTS + "session", buildJsonObject { putJsonObject("device") { put("hardware_id", phone); put("os", "android"); putJsonObject("metadata") { put("api_version", 11); put("device_model", MODEL) } } }.toString())
    }

    suspend fun cameras(): List<RingCamera> = ringCameras(ask(CLIENTS + "ring_devices").bodyAsText())
    suspend fun events(c: RingCamera): List<RingEvent> = ringEvents(ask(CLIENTS + "locations/${c.location}/devices/${c.id}/events?limit=5").bodyAsText())
    suspend fun ticket(): String = parsed(ask("https://prd-api-us.prd.rings.solutions/api/v1/clap/ticket/request/signalsocket", "").bodyAsText()).str("ticket") ?: throw CameraHttpException("Unexpected answer from Ring")

    /** The newest still. The camera is not woken for it, and Ring not asked more often than every ten seconds. */
    suspend fun still(id: String): ByteArray {
        val s = stills.updateAndGet { if (id in it) it else it + (id to Still()) }.getValue(id)
        return s.turn.withLock {
            val before = s.got
            if (before != null && currentTimeMillis() - s.at < 10_000) before
            else runCatchingCancellable { fetch(id) }.also { s.got = it; s.at = currentTimeMillis() }
        }.getOrThrow()
    }

    private suspend fun fetch(id: String): ByteArray {
        val jpeg = ask("https://app-snaps.ring.com/snapshots/next/$id", accept = "image/jpeg").readRawBytes()
        if (jpeg.size < 4 || jpeg[0] != 0xFF.toByte() || jpeg[1] != 0xD8.toByte()) throw CameraHttpException("No picture yet")
        return jpeg
    }
}

internal data class RingCamera(val id: String, val name: String, val location: String, val model: String?, val online: Boolean, val battery: Int?, val bell: Boolean)
/** [alarm] = null: neither a ring nor motion. */
internal data class RingEvent(val id: String, val alarm: CameraAlarm?)

internal fun ringCameras(text: String): List<RingCamera> {
    val all = parsed(text) as? JsonObject ?: throw CameraHttpException("Unexpected answer from Ring")
    fun read(key: String, bell: Boolean) = all.list(key).mapNotNull { d ->
        RingCamera(
            d.str("id") ?: return@mapNotNull null, d.str("description")?.ifBlank { null } ?: "Ring", d.str("location_id").orEmpty(), d.str("kind"),
            online = d.obj("alerts").str("connection") != "offline",
            // "4003" would be millivolts.
            battery = (d.obj("health").str("battery_percentage") ?: d.str("battery_life"))?.toFloatOrNull()?.toInt()?.takeIf { it in 0..100 }, bell = bell,
        )
    }
    return (read("doorbots", true) + read("authorized_doorbots", true) + read("stickup_cams", false)).distinctBy { it.id }
}

internal fun ringEvents(text: String): List<RingEvent> = parsed(text).list("events").mapNotNull { e ->
    RingEvent(e.str("ding_id_str") ?: e.str("ding_id") ?: return@mapNotNull null, when (e.str("kind")) { "ding" -> CameraAlarm.RING; "motion" -> CameraAlarm.MOTION; else -> null })
}

/** The accounts behind addresses like `ring://<phone>/<camera>`. */
internal object RingAccounts {
    private val all = MutableStateFlow(emptyMap<String, RingAccount>())
    fun put(phone: String, a: RingAccount) = all.update { it + (phone to a) }
    fun remove(phone: String, a: RingAccount) = all.update { if (it[phone] === a) it - phone else it }
    private fun of(url: String) = all.value[url.substringAfter("://").substringBefore('/')] ?: throw CameraHttpException("Ring is not connected")
    suspend fun still(url: String) = of(url).still(url.substringAfterLast('/'))

    fun frames(url: String): Flow<ByteArray> = channelFlow {
        val account = of(url)
        val ticket = account.ticket()
        val sounds = RtspSounds.of(url)
        var last = 0L
        // One with a battery has to wake up first.
        watchingPictures({ last }, firstMs = 30_000) {
            account.sockets.webSocket(
                "wss://api.prod.signalling.ring.devices.a2z.com:443/ws?api_version=4.0&auth_type=ring_solutions&client_id=ring_site-${uuid()}&token=${ticket.encodeURLParameter()}",
                { header("User-Agent", AGENT); timeout { connectTimeoutMillis = 15_000 } },
            ) {
                val texts = Channel<String>(Channel.UNLIMITED)
                val reader = launch { try { for (f in incoming) if (f is Frame.Text) texts.trySend(f.readText()) } finally { texts.close() } }
                try {
                    ringCall(url.substringAfterLast('/'), texts, { send(Frame.Text(it)) }, onPicture = { last = currentTimeMillis(); this@channelFlow.trySend(it) }, onSound = { sounds.tryEmit(it) })
                } finally { reader.cancel() }
            }
        }
    }
}

/** Asks for the live picture of [camera] and keeps it going, until Ring or the camera hangs up, which throws. */
internal suspend fun ringCall(
    camera: String, incoming: ReceiveChannel<String>, send: suspend (String) -> Unit, onPicture: (ByteArray) -> Unit, onSound: (ShortArray) -> Unit,
    open: (WebRtcEvents) -> WebRtcCall = ::webRtcCall,
): Unit = coroutineScope {
    val dialog = uuid()
    var session: String? = null
    val ours = Channel<Pair<String, Int>>(Channel.UNLIMITED)
    val failed = Channel<Unit>(Channel.CONFLATED)
    suspend fun say(method: String, body: JsonObjectBuilder.() -> Unit = {}) =
        send(buildJsonObject { put("method", method); put("dialog_id", dialog); putJsonObject("body") { put("doorbot_id", camera.toLongOrNull()); session?.let { put("session_id", it) }; body() } }.toString())
    val call = open(object : WebRtcEvents {
        override fun onCandidate(candidate: String, line: Int) { ours.trySend(candidate to line) }
        override fun onPicture(jpeg: ByteArray) = onPicture(jpeg)
        override fun onSound(samples: ShortArray) = onSound(samples)
        override fun onFailed() { failed.trySend(Unit) }
    })
    try {
        val sdp = call.offer()
        say("live_view") { putJsonObject("stream_options") { put("audio_enabled", true); put("video_enabled", true) }; put("sdp", sdp) }
        launch { for ((c, line) in ours) say("ice") { put("ice", c); put("mlineindex", line) } }
        launch { while (true) { delay(5_000); if (session != null) say("ping") } }
        launch { failed.receive(); throw CameraHttpException("The connection to the camera failed") }
        var answered = false
        val early = mutableListOf<Pair<String, Int>>()
        for (text in incoming) {
            val m = parsed(text); val body = m.obj("body")
            if (body.str("doorbot_id") != camera) continue
            val theirs = body.str("session_id")
            val method = m.str("method")
            if (session == null && (method == "session_created" || method == "session_started")) session = theirs
            if (theirs != null && theirs != session) continue
            when (method) {
                "sdp" -> {
                    call.answer(body.str("sdp") ?: continue)
                    answered = true
                    early.forEach { (c, line) -> call.candidate(c, line) }
                    // Without this it ends after 70 seconds.
                    say("activate_session")
                    say("stream_options") { put("audio_enabled", true); put("video_enabled", true) }
                }
                "ice" -> { val c = (body.str("ice") ?: continue) to (body.str("mlineindex")?.toIntOrNull() ?: 0); if (answered) call.candidate(c.first, c.second) else early += c }
                "ping" -> say("pong")
                "close" -> throw CameraHttpException("Ring ended it: " + (body.obj("reason").str("text")?.take(120) ?: "no reason given"))
            }
        }
        throw CameraHttpException("Ring hung up")
    } finally {
        // A camera with a battery should not wait for us.
        withContext(NonCancellable) { withTimeoutOrNull(1_000) { runCatching { say("close") { putJsonObject("reason") { put("code", 0); put("text", "") } } } } }
        call.close()
    }
}

class RingIntegration(config: IntegrationConfig, logger: DebugLogger, http: HttpClient, storage: PreferencesStorage) : PollingIntegration(config, logger, intervalMs = 60_000) {
    private val account = RingAccount(http, config.username, { storage.readBlob(tokenKey(config)) }, { storage.writeBlob(tokenKey(config), it) })
    private var greeted = false
    private var last = emptyList<RingCamera>()
    private var failures = 0
    private class Known(val at: Long, val ids: Set<String>)
    /** Events seen, by camera: what happens while Ring is out of reach is told afterwards. */
    private val known = MutableStateFlow(emptyMap<String, Known>())
    private val alarms = mutableMapOf<String, AlarmSource>()

    override suspend fun poll(): List<SmartDevice> {
        RingAccounts.put(config.username, account)
        val cameras = runCatchingCancellable {
            if (!greeted) { account.hello(); greeted = true }
            account.cameras()
        }.onSuccess { last = it; failures = 0 }.getOrElse { e ->
            // Ring forgets phones after a while.
            if ((e as? HttpStatusException)?.status == 404) greeted = false
            // "Offline" ends a live picture that may be fine.
            if (e is LoginRefusedException || last.isEmpty() || ++failures > 2) throw e
            last
        }
        return cameras.map { c ->
            val id = config.deviceId(c.id)
            if (id !in alarms) alarms[id] = AlarmLine { said -> listen(c) { said(0, it) } }.of(0, c.bell).also { CameraAlarms.register(id, it) }
            val url = "ring://${config.username}/${c.id}"
            SmartDevice(id = id, name = c.name, nameAr = c.name, room = RoomId.OTHER, isOnline = c.online, ipAddress = "ring.com", streamUrl = url, streamKind = CameraStreamKind.MJPEG, snapshotUrl = url, hasAudio = true, batteryPercent = c.battery, model = c.model)
        }
    }

    /** Ring's own app is told through Google's messages, which come only to that. Here its list is read again and again. */
    private suspend fun listen(c: RingCamera, said: (CameraAlarm) -> Unit) {
        while (true) {
            val now = account.events(c)
            // Older: alerts were off, and this is no news.
            val before = known.value[c.id]?.takeIf { currentTimeMillis() - it.at < 600_000 }
            if (before != null) now.filter { it.id !in before.ids }.mapNotNull { it.alarm }.distinct().forEach(said)
            // Ring sends the last five: older ones do not come back.
            known.update { it + (c.id to Known(currentTimeMillis(), now.map { e -> e.id }.toSet() + before?.ids.orEmpty().take(50))) }
            delay(8_000)
        }
    }

    override suspend fun stop() {
        super.stop()
        RingAccounts.remove(config.username, account)
        alarms.forEach { (id, a) -> CameraAlarms.unregister(id, a) }
        alarms.clear()
        greeted = false
    }

    override suspend fun send(device: SmartDevice, command: DeviceCommand): Result<Unit> = Result.failure(UnsupportedOperationException("Not supported"))
    override suspend fun ping(): Result<Long> = runCatchingCancellable { val t = currentTimeMillis(); account.cameras(); currentTimeMillis() - t }

    companion object { fun tokenKey(c: IntegrationConfig) = "ring_token_${c.username}" }
}
