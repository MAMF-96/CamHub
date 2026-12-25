package com.camhub.app

import com.camhub.app.debug.DebugLogger
import com.camhub.app.integration.camera.CameraAlarm
import com.camhub.app.integration.camera.CameraAlarms
import com.camhub.app.integration.camera.RingIntegration
import com.camhub.app.model.IntegrationConfig
import com.camhub.app.model.IntegrationKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import com.camhub.app.integration.camera.CameraHttpException
import com.camhub.app.integration.camera.LoginRefusedException
import com.camhub.app.integration.camera.RingAccount
import com.camhub.app.integration.camera.RingSignIn
import com.camhub.app.integration.camera.ringCall
import com.camhub.app.integration.camera.ringCameras
import com.camhub.app.integration.camera.ringEvents
import com.camhub.app.integration.camera.liveIsCostly
import com.camhub.app.integration.camera.watchMode
import com.camhub.app.media.WebRtcCall
import com.camhub.app.media.WebRtcEvents
import com.camhub.app.model.CameraStreamKind
import com.camhub.app.model.RoomId
import com.camhub.app.model.SmartDevice
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RingTest {
    private suspend fun HttpRequestData.text() = body.toByteArray().decodeToString()
    private fun client(answer: suspend (HttpRequestData) -> Pair<Int, String>) = HttpClient(MockEngine { r -> answer(r).let { (s, t) -> respond(t, HttpStatusCode.fromValue(s)) } }) { install(HttpTimeout) }

    @Test
    fun signsInOnRingsOwnPage() = runTest {
        val s = RingSignIn("phone-1")
        val page = Url(s.page())
        assertEquals("oauth.ring.com", page.host)
        assertEquals("S256", page.parameters["code_challenge_method"])
        assertEquals(43, page.parameters["code_challenge"]!!.length)
        assertTrue(!s.isEnd(page.toString()) && !s.isEnd("https://ring.com/signin/callback.evil.example/?code=1"))
        val end = "https://ring.com/signin/callback?code=abc&state=${page.parameters["state"]}"
        assertTrue(s.isEnd(end))
        var asked = ""
        val http = client { asked = it.text(); 200 to """{"access_token":"a","refresh_token":"r1","expires_in":3600}""" }
        assertEquals("r1", s.finish(http, end))
        assertTrue("code=abc" in asked && "code_verifier=" in asked)
        // An answer to somebody else's question.
        asked = ""
        assertFailsWith<CameraHttpException> { s.finish(http, "https://ring.com/signin/callback?code=abc&state=other") }
        assertEquals("", asked)
    }

    @Test
    fun keepsEveryNewTokenAndAsksOnceMoreAfterARefusal() = runTest {
        var kept = "r1"
        val used = mutableListOf<String>()
        val account = RingAccount(client { r ->
            if (r.url.host == "oauth.ring.com") {
                val t = Json.parseToJsonElement(r.text()).jsonObject["refresh_token"]!!.jsonPrimitive.content
                used += t
                if (t == "r3") 401 to """{"error":"invalid_grant"}""" else 200 to """{"access_token":"a${used.size}","refresh_token":"r${used.size + 1}","expires_in":3600}"""
            } else if (r.headers["Authorization"] == "Bearer a1") 401 to "" else 200 to """{"doorbots":[]}"""
        }, "phone-1", { kept }, { kept = it })
        assertEquals(emptyList(), account.cameras())
        assertEquals(listOf("r1", "r2"), used)
        assertEquals("r3", kept)
        account.cameras()
        assertEquals(2, used.size)
        val signedOut = RingAccount(client { 401 to """{"error":"invalid_grant"}""" }, "phone-1", { "old" }, { })
        assertFailsWith<LoginRefusedException> { signedOut.cameras() }
        // Ring having trouble does not mean signed out.
        val trouble = RingAccount(client { 503 to "" }, "phone-1", { "old" }, { })
        assertTrue(assertFailsWith<CameraHttpException> { trouble.cameras() } !is LoginRefusedException)
    }

    /** Removed or signed in again while Ring was answering. */
    @Test
    fun doesNotBringBackATokenThatWasTakenOut() = runTest {
        var kept = "r1"
        val account = RingAccount(client { r -> if (r.url.host == "oauth.ring.com") { kept = ""; 200 to """{"access_token":"a","refresh_token":"r2"}""" } else 200 to """{"doorbots":[]}""" }, "phone-1", { kept }, { kept = it })
        account.cameras()
        assertEquals("", kept)
    }

    @Test
    fun leavesRingAloneWhenAskedTo() = runTest {
        var asked = 0
        val account = RingAccount(client { r -> if (r.url.host == "oauth.ring.com") 200 to """{"access_token":"a","refresh_token":"r2"}""" else { asked++; 429 to "" } }, "phone-1", { "r1" }, { })
        repeat(3) { assertFailsWith<CameraHttpException> { account.still("11") } }
        assertFailsWith<CameraHttpException> { account.still("12") }
        assertEquals(1, asked)
    }

    /** A ring while Ring could not be reached is told late, not never; what was there before alerts began is not. */
    @Test
    fun tellsOfARingItMissed() = runTest {
        val answers = Channel<Pair<Int, String>>(Channel.UNLIMITED)
        fun event(vararg ids: Int) = 200 to """{"events":[${ids.joinToString(",") { """{"ding_id_str":"$it","kind":"ding"}""" }}]}"""
        answers.trySend(event(1)); answers.trySend(503 to ""); answers.trySend(event(2, 1))
        val http = client { r ->
            when {
                r.url.host == "oauth.ring.com" -> 200 to """{"access_token":"a","refresh_token":"r2"}"""
                "/events" in r.url.encodedPath -> answers.tryReceive().getOrNull() ?: event(2, 1)
                else -> 200 to """{"doorbots":[{"id":11,"location_id":"l"}]}"""
            }
        }
        val c = IntegrationConfig("x", IntegrationKind.RING, "Ring", "ring.com", username = "phone-2")
        val storage = HubPrefs().apply { writeBlob(RingIntegration.tokenKey(c), "r1") }
        val ring = RingIntegration(c, DebugLogger(), http, storage)
        withContext(Dispatchers.Default) {
            ring.start(this)
            val d = withTimeout(5_000) { ring.devices.first { it.isNotEmpty() } }[0]
            assertEquals(CameraAlarm.RING, withTimeout(30_000) { CameraAlarms.observe(d.id).filterNotNull().first().alarms.first() })
            ring.stop()
        }
    }

    @Test
    fun readsCamerasAndEvents() {
        val all = ringCameras(
            """{"doorbots":[{"id":11,"description":"Front door","location_id":"loc","kind":"doorbell_v4","battery_life":"63","alerts":{"connection":"online"}}],
            "authorized_doorbots":[{"id":11,"description":"Front door"}],"stickup_cams":[{"id":12,"description":"Garden","battery_life":"4003","alerts":{"connection":"offline"}}],"chimes":[{"id":13}]}""",
        )
        assertEquals(listOf("Front door" to 63, "Garden" to null), all.map { it.name to it.battery })
        assertEquals(listOf(true, false), all.map { it.bell })
        assertEquals(listOf(true, false), all.map { it.online })
        assertEquals(
            listOf("7" to CameraAlarm.RING, "6" to CameraAlarm.MOTION, "5" to null),
            ringEvents("""{"events":[{"ding_id_str":"7","kind":"ding"},{"ding_id_str":"6","kind":"motion"},{"ding_id_str":"5","kind":"on_demand"}]}""").map { it.id to it.alarm },
        )
    }

    /** Watching unattended takes the stills: the live picture would empty the battery. */
    @Test
    fun watchesWithStills() {
        val d = SmartDevice(id = "x", name = "x", nameAr = "x", room = RoomId.OTHER, isOnline = true, ipAddress = "", streamUrl = "ring://p/1", streamKind = CameraStreamKind.MJPEG, snapshotUrl = "ring://p/1")
        assertTrue(d.liveIsCostly)
        assertEquals(CameraStreamKind.SNAPSHOT, d.watchMode())
    }

    @Test
    fun callsTheCamera() = runTest {
        val incoming = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<JsonObject>(Channel.UNLIMITED)
        val told = mutableListOf<String>()
        lateinit var events: WebRtcEvents
        val call = object : WebRtcCall {
            override suspend fun offer() = "our offer"
            override suspend fun answer(sdp: String) { told += sdp }
            override fun candidate(candidate: String, line: Int) { told += "$candidate/$line" }
            override fun close() { told += "closed" }
        }
        val pictures = mutableListOf<ByteArray>()
        val ended = async { runCatching { ringCall("11", incoming, { sent.send(Json.parseToJsonElement(it).jsonObject) }, { pictures += it }, { }) { events = it; call } } }
        suspend fun next(method: String): JsonObject { while (true) { val m = sent.receive(); if (m["method"]!!.jsonPrimitive.content == method) return m["body"]!!.jsonObject } }
        assertEquals("our offer", next("live_view")["sdp"]!!.jsonPrimitive.content)
        events.onCandidate("mine", 1)
        assertEquals("mine", next("ice")["ice"]!!.jsonPrimitive.content)
        fun say(method: String, body: String) = incoming.trySend("""{"method":"$method","body":{"doorbot_id":11,"session_id":"s1"$body}}""")
        say("session_created", "")
        // Comes before the answer, which WebRTC would not take.
        say("ice", ""","ice":"theirs","mlineindex":0""")
        incoming.trySend("""{"method":"sdp","body":{"doorbot_id":99,"session_id":"s1","sdp":"another camera"}}""")
        say("sdp", ""","sdp":"their answer"""")
        assertEquals("s1", next("activate_session")["session_id"]!!.jsonPrimitive.content)
        next("stream_options")
        assertEquals(listOf("their answer", "theirs/0"), told)
        say("ping", ""); next("pong")
        next("ping")
        events.onPicture(byteArrayOf(1))
        assertEquals(1, pictures.size)
        say("close", ""","reason":{"code":5,"text":"busy"}""")
        assertTrue("busy" in ended.await().exceptionOrNull()!!.message!!)
        next("close")
        assertEquals("closed", told.last())
    }
}
