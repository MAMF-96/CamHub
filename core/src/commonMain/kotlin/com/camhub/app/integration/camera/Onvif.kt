package com.camhub.app.integration.camera

import io.ktor.http.decodeURLQueryComponent
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** One media profile of an ONVIF camera (`trt:GetProfiles`). */
data class OnvifProfile(
    val token: String,
    val name: String,
    val width: Int?,
    val height: Int?,
    val encoding: String?,
    val hasAudio: Boolean,
    val hasPtz: Boolean = false,
    /** Which camera it shows: recorders have several. */
    val source: String? = null,
)

/** A position saved on the camera (`tptz:GetPresets`). */
data class OnvifPreset(val token: String, val name: String)

/** One camera that answered a WS-Discovery probe. */
data class OnvifProbeMatch(val xaddrs: List<String>, val name: String?, val hardware: String?) {
    /** First IPv4 device-service address, e.g. `http://192.168.1.64:80/onvif/device_service`. */
    val serviceUrl: String? get() = xaddrs.firstOrNull { Regex("""//\d+\.\d+\.\d+\.\d+""").containsMatchIn(it) } ?: xaddrs.firstOrNull()
    val host: String? get() = serviceUrl?.let { hostPortOf(it)?.first }
    val port: Int? get() = serviceUrl?.let { hostPortOf(it)?.second }
    /** Path of the device service on that host, e.g. `/onvif/device_service` (vendors differ). */
    val path: String? get() = serviceUrl?.let { u ->
        Regex("""^\w+://[^/?#]*(/[^?#]*)?""").find(u)?.groupValues?.get(1)?.ifEmpty { null }
    }
}

/** Fault returned by an ONVIF service; [notAuthorized] means wrong credentials (or camera clock skew). */
class OnvifFault(message: String, val notAuthorized: Boolean) : Exception(message)

/**
 * Pure ONVIF SOAP builders + parsers. XML is matched by *local* element names with a forgiving
 * regex, because every vendor picks its own namespace prefixes (tt:, trt:, ns2:, none…).
 */
object Onvif {
    const val NS_DEVICE = "http://www.onvif.org/ver10/device/wsdl"
    const val NS_MEDIA = "http://www.onvif.org/ver10/media/wsdl"
    const val NS_PTZ = "http://www.onvif.org/ver20/ptz/wsdl"
    const val WS_DISCOVERY_ADDRESS = "239.255.255.250"
    const val WS_DISCOVERY_PORT = 3702

    // ------------------------------------------------------------------ requests

    fun envelope(body: String, security: String = ""): String =
        """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<s:Envelope xmlns:s="http://www.w3.org/2003/05/soap-envelope" xmlns:tds="$NS_DEVICE" xmlns:trt="$NS_MEDIA" xmlns:tptz="$NS_PTZ" xmlns:tt="http://www.onvif.org/ver10/schema">""" +
            (if (security.isNotEmpty()) "<s:Header>$security</s:Header>" else "") +
            "<s:Body>$body</s:Body></s:Envelope>"

    /** WS-Security UsernameToken header with a PasswordDigest. [created] is UTC ISO-8601 (`2026-01-01T00:00:00Z`). */
    @OptIn(ExperimentalEncodingApi::class)
    fun securityHeader(username: String, password: String, nonce: ByteArray, created: String): String =
        """<Security s:mustUnderstand="1" xmlns="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd">""" +
            "<UsernameToken><Username>${xmlEscape(username)}</Username>" +
            """<Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">${wsPasswordDigest(nonce, created, password)}</Password>""" +
            """<Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">${Base64.encode(nonce)}</Nonce>""" +
            """<Created xmlns="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd">$created</Created>""" +
            "</UsernameToken></Security>"

    const val GET_SYSTEM_DATE_AND_TIME = "<tds:GetSystemDateAndTime/>"
    const val GET_CAPABILITIES = "<tds:GetCapabilities><tds:Category>All</tds:Category></tds:GetCapabilities>"
    const val GET_PROFILES = "<trt:GetProfiles/>"
    private const val EVENTS = "http://www.onvif.org/ver10/events/wsdl"
    const val GET_EVENT_PROPERTIES = """<tev:GetEventProperties xmlns:tev="$EVENTS"/>"""
    const val SUBSCRIBE = """<tev:CreatePullPointSubscription xmlns:tev="$EVENTS"><tev:InitialTerminationTime>PT600S</tev:InitialTerminationTime></tev:CreatePullPointSubscription>"""
    const val PULL = """<tev:PullMessages xmlns:tev="$EVENTS"><tev:Timeout>PT10S</tev:Timeout><tev:MessageLimit>20</tev:MessageLimit></tev:PullMessages>"""
    const val UNSUBSCRIBE = """<wsnt:Unsubscribe xmlns:wsnt="http://docs.oasis-open.org/wsn/b-2"/>"""

    /** Some answer only what is addressed like this. */
    fun addressed(to: String, action: String) =
        """<wsa:Action xmlns:wsa="http://www.w3.org/2005/08/addressing">$action</wsa:Action><wsa:To xmlns:wsa="http://www.w3.org/2005/08/addressing">${xmlEscape(to)}</wsa:To>"""

    fun getStreamUri(profileToken: String) =
        "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream><tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport>" +
            "</trt:StreamSetup><trt:ProfileToken>${xmlEscape(profileToken)}</trt:ProfileToken></trt:GetStreamUri>"

    fun getSnapshotUri(profileToken: String) =
        "<trt:GetSnapshotUri><trt:ProfileToken>${xmlEscape(profileToken)}</trt:ProfileToken></trt:GetSnapshotUri>"

    private fun ptz(op: String, profileToken: String, args: String = "") =
        "<tptz:$op><tptz:ProfileToken>${xmlEscape(profileToken)}</tptz:ProfileToken>$args</tptz:$op>"

    /**
     * Speeds are -1..1; an axis left at 0 is omitted, so a camera without zoom isn't sent one. The timeout makes the camera
     * stop by itself if our Stop never arrives (app killed, Wi-Fi gone).
     */
    fun continuousMove(profileToken: String, pan: Float, tilt: Float, zoom: Float): String {
        fun v(f: Float) = if (f.isNaN()) 0f else f.coerceIn(-1f, 1f)
        val (x, y, z) = Triple(v(pan), v(tilt), v(zoom))
        val velocity = (if (x != 0f || y != 0f) """<tt:PanTilt x="$x" y="$y"/>""" else "") + (if (z != 0f) """<tt:Zoom x="$z"/>""" else "")
        return ptz("ContinuousMove", profileToken, "<tptz:Velocity>$velocity</tptz:Velocity><tptz:Timeout>PT30S</tptz:Timeout>")
    }

    fun ptzStop(profileToken: String) = ptz("Stop", profileToken, "<tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom>")
    fun getPresets(profileToken: String) = ptz("GetPresets", profileToken)
    fun gotoPreset(profileToken: String, preset: String) = ptz("GotoPreset", profileToken, "<tptz:PresetToken>${xmlEscape(preset)}</tptz:PresetToken>")
    fun setPreset(profileToken: String, name: String) = ptz("SetPreset", profileToken, "<tptz:PresetName>${xmlEscape(name)}</tptz:PresetName>")
    fun removePreset(profileToken: String, preset: String) = ptz("RemovePreset", profileToken, "<tptz:PresetToken>${xmlEscape(preset)}</tptz:PresetToken>")

    fun probeMessage(messageId: String) =
        """<?xml version="1.0" encoding="UTF-8"?>""" +
            """<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope" xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing" """ +
            """xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery" xmlns:dn="http://www.onvif.org/ver10/network/wsdl">""" +
            "<e:Header><w:MessageID>uuid:$messageId</w:MessageID>" +
            """<w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>""" +
            """<w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action></e:Header>""" +
            "<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body></e:Envelope>"

    // ------------------------------------------------------------------ parsers

    /** Throws [OnvifFault] when [xml] is a SOAP Fault. */
    fun checkFault(xml: String) {
        if (elements(xml, "Fault").isEmpty()) return
        val reason = text(xml, "Text") ?: text(xml, "faultstring") ?: "SOAP fault"
        val auth = Regex("NotAuthorized|FailedAuthentication|Sender not Authorized|InvalidSecurity", RegexOption.IGNORE_CASE).containsMatchIn(xml)
        throw OnvifFault(if (auth) "Wrong username or password ($reason)" else reason, auth)
    }

    /** Media service address from `GetCapabilitiesResponse` (`Capabilities/Media/XAddr`). */
    fun parseMediaXAddr(xml: String): String? =
        elements(xml, "Media").firstNotNullOfOrNull { text(it.inner, "XAddr") }?.trim()

    fun parseEventsXAddr(xml: String): String? =
        elements(xml, "Events").firstNotNullOfOrNull { text(it.inner, "XAddr") }?.trim()?.ifEmpty { null }

    /** Where the events of a subscription are fetched. */
    fun parseSubscription(xml: String): String? =
        elements(xml, "SubscriptionReference").firstNotNullOfOrNull { text(it.inner, "Address") }?.trim()?.ifEmpty { null }

    /** Some cameras tell their subscriptions apart by this and want it back, word for word, in the header. */
    fun subscriptionReference(xml: String): String {
        val names = Regex("""xmlns:([\w-]+)\s*=\s*["']([^"']*)["']""").findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
        val own = elements(xml, "SubscriptionReference").firstNotNullOfOrNull { elements(it.inner, "ReferenceParameters").firstOrNull()?.inner }.orEmpty()
        // The prefixes were explained further up, which does not come along.
        return Regex("""<([\w-]+):[\w.-]+(?=[\s/>])""").replace(own) { m -> names[m.groupValues[1]]?.let { m.value + " xmlns:" + m.groupValues[1] + "=\"" + it + "\"" } ?: m.value }
    }

    /** PTZ service address (`Capabilities/PTZ/XAddr`), absent on cameras that can't move. */
    fun parsePtzXAddr(xml: String): String? =
        elements(xml, "PTZ").firstNotNullOfOrNull { text(it.inner, "XAddr") }?.trim()?.ifEmpty { null }

    /** `Preset` entries; unnamed ones (often self-closing) are shown by their token. */
    fun parsePresets(xml: String): List<OnvifPreset> =
        Regex("""<(?:[\w.-]+:)?Preset(?=[\s/>])([^>]*?)(?:/>|>([\s\S]*?)</(?:[\w.-]+:)?Preset\s*>)""").findAll(xml).mapNotNull { m ->
            val token = attr(m.groupValues[1], "token") ?: return@mapNotNull null
            OnvifPreset(token, text(m.groupValues[2], "Name")?.trim()?.ifEmpty { null } ?: token)
        }.toList()

    fun parsePresetToken(xml: String): String? = text(xml, "PresetToken")?.trim()?.ifEmpty { null }

    fun parseProfiles(xml: String): List<OnvifProfile> = elements(xml, "Profiles").mapNotNull { p ->
        val token = attr(p.attrs, "token") ?: return@mapNotNull null
        val video = elements(p.inner, "VideoEncoderConfiguration").firstOrNull()?.inner
        OnvifProfile(
            token = token,
            name = text(p.inner, "Name")?.trim() ?: token,
            width = video?.let { text(it, "Width")?.trim()?.toIntOrNull() },
            height = video?.let { text(it, "Height")?.trim()?.toIntOrNull() },
            encoding = video?.let { text(it, "Encoding")?.trim() },
            hasAudio = hasElement(p.inner, "AudioEncoderConfiguration") || hasElement(p.inner, "AudioSourceConfiguration"),
            hasPtz = hasElement(p.inner, "PTZConfiguration"),
            source = elements(p.inner, "VideoSourceConfiguration").firstNotNullOfOrNull { text(it.inner, "SourceToken") }?.trim(),
        )
    }

    /** `MediaUri/Uri` from GetStreamUri / GetSnapshotUri responses. */
    fun parseUri(xml: String): String? =
        (elements(xml, "MediaUri").firstNotNullOfOrNull { text(it.inner, "Uri") } ?: text(xml, "Uri"))?.trim()?.ifEmpty { null }

    /** Camera's UTC clock (`GetSystemDateAndTimeResponse/.../UTCDateTime`) as `yyyy-MM-ddTHH:mm:ssZ`, or null. */
    fun parseUtcDateTime(xml: String): String? {
        val utc = elements(xml, "UTCDateTime").firstOrNull()?.inner ?: return null
        fun n(name: String, within: String) = text(within, name)?.trim()?.toIntOrNull()
        val date = elements(utc, "Date").firstOrNull()?.inner ?: return null
        val time = elements(utc, "Time").firstOrNull()?.inner ?: return null
        val y = n("Year", date) ?: return null
        val mo = n("Month", date) ?: return null
        val d = n("Day", date) ?: return null
        val h = n("Hour", time) ?: return null
        val mi = n("Minute", time) ?: return null
        val s = n("Second", time) ?: return null
        fun p2(v: Int) = v.toString().padStart(2, '0')
        return "${y.toString().padStart(4, '0')}-${p2(mo)}-${p2(d)}T${p2(h)}:${p2(mi)}:${p2(s)}Z"
    }

    /** Every `ProbeMatch` in a WS-Discovery reply. */
    fun parseProbeMatches(xml: String): List<OnvifProbeMatch> = elements(xml, "ProbeMatch").map { m ->
        val scopes = text(m.inner, "Scopes")?.split(Regex("\\s+")).orEmpty()
        fun scope(key: String) = scopes.firstOrNull { it.contains("onvif.org/$key/") }
            ?.substringAfter("onvif.org/$key/")?.let(::percentDecode)?.replace('_', ' ')?.trim()?.ifEmpty { null }
        OnvifProbeMatch(
            xaddrs = text(m.inner, "XAddrs")?.trim()?.split(Regex("\\s+"))?.filter { it.isNotBlank() }.orEmpty(),
            name = scope("name"),
            hardware = scope("hardware"),
        )
    }.filter { it.xaddrs.isNotEmpty() }

    // ------------------------------------------------------------------ tiny XML toolkit

    data class Element(val attrs: String, val inner: String)

    private fun open(name: String) = """<(?:[\w.-]+:)?$name(?=[\s/>])([^>]*)"""

    /** Non-self-closing elements with local name [name] (first level of nesting is enough for ONVIF). */
    fun elements(xml: String, name: String): List<Element> {
        val re = Regex(open(name) + """>([\s\S]*?)</(?:[\w.-]+:)?$name\s*>""")
        return re.findAll(xml).filterNot { it.groupValues[1].endsWith("/") }.map { Element(it.groupValues[1], it.groupValues[2]) }.toList()
    }

    fun hasElement(xml: String, name: String): Boolean = Regex(open(name)).containsMatchIn(xml)

    fun text(xml: String, name: String): String? = elements(xml, name).firstOrNull()?.inner?.let(::xmlUnescape)

    fun attr(attrs: String, name: String): String? =
        Regex("""(?:^|\s)(?:[\w.-]+:)?$name\s*=\s*["']([^"']*)["']""").find(attrs)?.groupValues?.get(1)?.let(::xmlUnescape)

    fun xmlEscape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
    fun xmlUnescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")
}

private fun percentDecode(s: String): String = runCatching { s.decodeURLQueryComponent() }.getOrDefault(s)

/** `http://1.2.3.4:8080/x` → ("1.2.3.4", 8080); default port from the scheme. */
fun hostPortOf(url: String): Pair<String, Int>? {
    val m = Regex("""^(\w+)://(?:[^@/]*@)?(\[[^\]]+]|[^:/?#]+)(?::(\d+))?""").find(url) ?: return null
    val scheme = m.groupValues[1].lowercase()
    val port = m.groupValues[3].toIntOrNull() ?: when (scheme) { "https" -> 443; "rtsp" -> 554; else -> 80 }
    return m.groupValues[2] to port
}
