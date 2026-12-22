package com.camhub.app.integration.camera.pv

import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.appendPathSegments

/**
 * LawMate "PV" Wi-Fi cameras (PV Cam Viewer, Novatek CarDV firmware): plain HTTP GET `/?custom=1&cmd=N[&par=|&str=]`
 * answering small XML documents, a TCP notification socket on :3333 and RTSP live view. See docs/protocols/pv-cam-novatek.md.
 * Everything here is pure (no I/O) so it can be unit-tested against the sample replies.
 */
object Nvt {
    const val DEFAULT_HOST = "192.168.1.254"
    const val HTTP_PORT = 80
    const val EVENT_PORT = 3333
    const val DEFAULT_WIFI_PASSWORD = "88888888"

    // ---- command numbers (HttpUtils in cam.ac.com)
    const val CMD_CAPTURE = 1001
    const val CMD_RECORD = 2001
    const val CMD_RESOLUTION = 2002
    const val CMD_MOTION_MODE = 2006
    const val CMD_MIC = 2007
    const val CMD_DATESTAMP = 2008
    const val CMD_SD_FULL = 2009
    const val CMD_LIVE_VIEW = 2015
    const val CMD_RECORD_TIME = 2016
    const val CMD_FPS = 2019
    const val CMD_MOTION = 2020
    const val CMD_RECORD_STATE = 2024
    const val CMD_MODE = 3001
    const val CMD_WIFI_PASSWORD = 3004
    const val CMD_SET_DATE = 3005
    const val CMD_SET_TIME = 3006
    const val CMD_FORMAT = 3010
    const val CMD_FIRMWARE = 3012
    const val CMD_ALL_SETTINGS = 3014
    const val CMD_FILE_LIST = 3015
    const val CMD_HEARTBEAT = 3016
    const val CMD_FREE_SPACE = 3017
    const val CMD_WIFI_RESTART = 3018
    const val CMD_BATTERY = 3019
    const val CMD_TOTAL_SPACE = 3028
    const val CMD_MOTION_TIME = 3029
    const val CMD_MOTION_LEVEL = 3031
    const val CMD_THUMBNAIL = 4001
    const val CMD_DELETE = 4003

    const val MODE_PHOTO = 0
    const val MODE_MOVIE = 1
    /** `cmd=2024` value while the camera records. */
    const val RECORD_STATE_RECORDING = 2

    /** `cmd=2002` index → label, as in the vendor app's NVT settings screen. */
    val RESOLUTIONS = listOf("1080P", "720P", "WVGA")

    /** Models the vendor app treats as Novatek (StartupActivity, `strArr`). The coffee-cup camera is `PV-CC10W`. */
    val MODELS = listOf(
        "PV-RC200HDW", "PV-50HD2", "PV-500HDW Pro", "PV-500HDW", "PV-500Neo Pro", "PV-500Neo", "PV-IP6HDW",
        "PV-IP7HDW", "PV-IP7W", "PV-PH10W", "PV-NB10W", "PV-CC10W", "PV-EP10W", "PV-KJB2", "PV-900EVO3", "TP-LINK-107", "GS7",
        "PMC-5S", "PMC-5", "PMC-7", "SPX-600W", "SPX-700W", "NB-200W", "PC-550W", "HP-200W", "PV-1300W", "PC-300W", "GD10",
        "SPX-1000W", "PV-DY30W", "PV-PB30W", "PC-700W", "SPX-300W",
    )
    private val modelsLongestFirst = MODELS.sortedByDescending { it.length }

    /** The model named in a firmware string (`cmd=3012`), longest match first (`PV-500HDW Pro` before `PV-500HDW`). */
    fun matchModel(firmware: String): String? = modelsLongestFirst.firstOrNull { firmware.contains(it, ignoreCase = true) }

    /** `/?custom=1&cmd=N[&par=P][&str=S]`. [str] is sent raw like the vendor app (FPATH backslashes included); spaces are escaped. */
    fun query(cmd: Int, par: Int? = null, str: String? = null): String = buildString {
        append("/?custom=1&cmd=").append(cmd)
        if (par != null) append("&par=").append(par)
        if (str != null) append("&str=").append(encodeStr(str))
    }

    private fun encodeStr(s: String): String = percentEncode(s, keep = "-_.~:\\/")

    /** Percent-encodes [s] (UTF-8), leaving ASCII letters/digits and the characters in [keep] as they are. */
    internal fun percentEncode(s: String, keep: String = "-_.~"): String = buildString {
        for (c in s) when {
            c.isLetterOrDigit() && c.code < 128 -> append(c)
            c in keep -> append(c)
            else -> c.toString().encodeToByteArray().forEach { b -> append('%').append(HEX[(b.toInt() shr 4) and 0xF]).append(HEX[b.toInt() and 0xF]) }
        }
    }
    private const val HEX = "0123456789ABCDEF"

    /** Same as [query] with a secret `str=` (the Wi-Fi passphrase) masked, for logs. */
    fun redactedQuery(cmd: Int, par: Int? = null, str: String? = null): String =
        if (str != null && cmd == CMD_WIFI_PASSWORD) query(cmd, par) + "&str=***" else query(cmd, par, str)

    /** `YYYY-MM-DD` / `HH:MM:SS` for `cmd=3005` / `cmd=3006` (zero-padded: the Novatek default and accepted by the vendor's units). */
    fun dateStr(year: Int, month: Int, day: Int) = "$year-${pad(month)}-${pad(day)}"
    fun timeStr(hour: Int, minute: Int, second: Int) = "${pad(hour)}:${pad(minute)}:${pad(second)}"
    private fun pad(v: Int) = v.toString().padStart(2, '0')

    // ---- XML

    private fun tag(xml: String, name: String): String? =
        Regex("<$name>(.*?)</$name>", RegexOption.DOT_MATCHES_ALL).find(xml)?.groupValues?.get(1)?.trim()

    /** One `<Function>` reply. Throws when there is no `<Status>` (not a Novatek answer). */
    fun parseReply(xml: String): NvtReply {
        val status = tag(xml, "Status")?.toIntOrNull() ?: throw NvtException("Not a Novatek reply")
        return NvtReply(
            cmd = tag(xml, "Cmd")?.toIntOrNull(),
            status = status,
            value = tag(xml, "Value")?.toLongOrNull(),
            string = tag(xml, "String")?.let(::unescape),
        )
    }

    /** `cmd=3014`: repeated `<Cmd>N</Cmd><Status>V</Status>` pairs → `{N: V}` (the first `<Cmd>3014</Cmd>` header is skipped). */
    fun parseSettings(xml: String): Map<Int, Int> =
        Regex("<Cmd>\\s*(\\d+)\\s*</Cmd>\\s*<Status>\\s*(-?\\d+)\\s*</Status>").findAll(xml)
            .mapNotNull { m -> m.groupValues[1].toIntOrNull()?.let { k -> m.groupValues[2].toIntOrNull()?.let { k to it } } }
            .filter { it.first != CMD_ALL_SETTINGS }
            .toMap()

    /** `cmd=3015`: every `<File>` (NAME, FPATH, SIZE, TIME, ATTR), newest first. Works with or without the `<LIST><ALLFile>` wrapper. */
    fun parseFileList(xml: String): List<PvFile> =
        Regex("<File>(.*?)</File>", RegexOption.DOT_MATCHES_ALL).findAll(xml).mapNotNull { m ->
            val f = m.groupValues[1]
            val path = tag(f, "FPATH")?.let(::unescape)?.takeIf(::isSafePath) ?: return@mapNotNull null
            PvFile(
                name = tag(f, "NAME")?.let(::unescape) ?: path.substringAfterLast('\\').substringAfterLast('/'),
                path = path,
                size = tag(f, "SIZE")?.toLongOrNull() ?: 0,
                time = tag(f, "TIME")?.let(::unescape) ?: "",
                attr = tag(f, "ATTR")?.toIntOrNull() ?: 0,
            )
        }.toList().sortedWith(compareByDescending<PvFile> { it.time }.thenByDescending { it.name })

    private fun unescape(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private val SAFE_PATH = Regex("""^(?:[A-Za-z]:)?[\\/]?(?:[A-Za-z0-9._ -]+[\\/])*[A-Za-z0-9._ -]+$""")

    /**
     * True for a plain card path as the firmware reports it: optional drive letter, then `\`- or `/`-separated
     * segments of `[A-Za-z0-9._ -]` (so no `?`, `#`, `&`, `%`), none of them `.` / `..`. Anything else is dropped.
     */
    fun isSafePath(fpath: String): Boolean = fpath.length <= 512 && SAFE_PATH.matches(fpath) && rawSegments(fpath).none { seg -> seg.trim().all { it == '.' } }

    private fun rawSegments(fpath: String): List<String> {
        val noDrive = if (fpath.length >= 2 && fpath[1] == ':') fpath.substring(2) else fpath
        return noDrive.split('\\', '/').filter { it.isNotEmpty() }
    }

    /** `A:\CARDV\MOVIE\x.MOV` → `[CARDV, MOVIE, x.MOV]`; throws [NvtException] for a path failing [isSafePath]. */
    fun pathSegments(fpath: String): List<String> {
        if (!isSafePath(fpath)) throw NvtException("Unsafe camera file path")
        return rawSegments(fpath)
    }

    /** `A:\CARDV\MOVIE\x.MOV` → `/CARDV/MOVIE/x.MOV` (served by the camera's HTTP server; not URL-encoded). */
    fun httpPath(fpath: String): String = "/" + pathSegments(fpath).joinToString("/")

    /** `http://host[:port]/<encoded segments of fpath>[?query]`; throws [NvtException] for an unsafe path. */
    fun fileUrl(host: String, port: Int, fpath: String, query: List<Pair<String, String>> = emptyList()): String =
        URLBuilder(protocol = URLProtocol.HTTP, host = host, port = port).apply {
            appendPathSegments(pathSegments(fpath))
            query.forEach { (k, v) -> parameters.append(k, v) }
        }.buildString()

    /** `cmd=3019` value → rough percentage for the device card (0 full … 3 empty; 4 = charging, unknown level). */
    fun batteryPercent(level: Int?): Int? = when (level) { 0 -> 100; 1 -> 60; 2 -> 25; 3 -> 5; else -> null }
}

class NvtException(message: String, val status: Int? = null) : Exception(message)

data class NvtReply(val cmd: Int?, val status: Int, val value: Long?, val string: String?) {
    val ok: Boolean get() = status >= 0
}

data class PvFile(val name: String, val path: String, val size: Long, val time: String, val attr: Int) {
    val locked: Boolean get() = attr and 1 != 0
    val isVideo: Boolean get() = name.lowercase().let { it.endsWith(".mov") || it.endsWith(".mp4") || it.endsWith(".avi") }
    val isPhoto: Boolean get() = name.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") }
    val httpPath: String get() = Nvt.httpPath(path)
    val mime: String get() = name.lowercase().let {
        when {
            it.endsWith(".mp4") -> "video/mp4"
            it.endsWith(".avi") -> "video/x-msvideo"
            it.endsWith(".mov") -> "video/quicktime"
            it.endsWith(".png") -> "image/png"
            else -> "image/jpeg"
        }
    }
}

/** What the camera pushes on its :3333 socket (`RtspVideoActivity_new.CallbackFunForCmdRecData`). */
enum class NvtEventType { RECORD_STARTED, RECORD_STOPPED, DISCONNECT, BATTERY_LOW, SD_FULL, BATTERY_CHANGED, OTHER }

data class NvtEvent(val code: Int, val cmd: Int? = null) {
    val type: NvtEventType get() = when (code) {
        1 -> NvtEventType.RECORD_STARTED
        2 -> NvtEventType.RECORD_STOPPED
        3, 6 -> NvtEventType.DISCONNECT
        -10 -> NvtEventType.BATTERY_LOW
        -11 -> NvtEventType.SD_FULL
        -25 -> NvtEventType.BATTERY_CHANGED
        else -> NvtEventType.OTHER
    }
}

/**
 * Splits the notification byte stream into events. The exact framing is firmware-specific, so this accepts
 * concatenated `<?xml…?><Function><Cmd>3020</Cmd><Status>N</Status></Function>` documents, split anywhere,
 * and also bare `<Status>N</Status>` fragments without a `<Function>` wrapper. Garbage is skipped; the buffer is capped.
 */
class NvtEventDecoder(private val maxBuffer: Int = 8 * 1024) {
    private val buf = StringBuilder()
    private val function = Regex("<Function>(.*?)</Function>", RegexOption.DOT_MATCHES_ALL)
    private val bare = Regex("<(Status|Value)>\\s*(-?\\d+)\\s*</\\1>")

    fun feed(text: String): List<NvtEvent> {
        buf.append(text)
        val out = mutableListOf<NvtEvent>()
        var consumed = 0
        // Complete <Function> blocks.
        for (m in function.findAll(buf)) {
            parseBlock(m.groupValues[1])?.let(out::add)
            consumed = m.range.last + 1
        }
        var rest = buf.substring(consumed)
        // Bare fragments outside any (possibly still incomplete) <Function>.
        val openFn = rest.indexOf("<Function>")
        val scanUpTo = if (openFn >= 0) openFn else rest.length
        var bareEnd = 0
        for (m in bare.findAll(rest.substring(0, scanUpTo))) {
            m.groupValues[2].toIntOrNull()?.let { out += NvtEvent(it) }
            bareEnd = m.range.last + 1
        }
        rest = rest.substring(bareEnd)
        if (openFn < 0) {
            // Keep an unfinished `<Status>…` / `<Value>…`, or a possible partial tag at the end.
            val open = maxOf(rest.lastIndexOf("<Status>"), rest.lastIndexOf("<Value>"))
            val lt = rest.lastIndexOf('<')
            rest = when {
                open >= 0 -> rest.substring(open)
                lt >= 0 && rest.length - lt < 64 -> rest.substring(lt)
                else -> ""
            }
        }
        if (rest.length > maxBuffer) rest = rest.takeLast(maxBuffer / 2)
        buf.setLength(0); buf.append(rest)
        return out
    }

    private fun parseBlock(b: String): NvtEvent? {
        val cmd = Regex("<Cmd>\\s*(-?\\d+)\\s*</Cmd>").find(b)?.groupValues?.get(1)?.toIntOrNull()
        val code = (Regex("<Status>\\s*(-?\\d+)\\s*</Status>").find(b) ?: Regex("<Value>\\s*(-?\\d+)\\s*</Value>").find(b))
            ?.groupValues?.get(1)?.toIntOrNull() ?: return null
        return NvtEvent(code, cmd)
    }
}
