package com.camhub.app.integration.camera.pv

import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.withoutRedirects
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * HiSilicon "hisnet" PV cameras (PV-WT20W, PW-350): CGI under `/cgi-bin/hisnet/` on the camera's gateway address
 * (`<phone subnet>.1`, default 192.168.0.1), replies `var key="value";\r\n` lines (`LuHisiStringParser`),
 * commands answer `Success` or `SvrFuncResult="<code>"` (`LuHisiHttpProxy.doForSuccess`). From `com.acs.com.net.hisi`.
 */
object Hisi {
    const val CGI = "/cgi-bin/hisnet"
    const val DEFAULT_HOST = "192.168.0.1"
    const val RTSP_PATH = "/livestream/1"
    val MODELS = listOf("PV-WT20W", "PW-350")
    /** `setcamparam MEDIAMODE` values, by resolution index (same order as [Nvt.RESOLUTIONS]). */
    val MEDIA_MODES = listOf("1080P30", "720P30", "WVGA")

    fun matchModel(firmware: String): String? = MODELS.firstOrNull { firmware.contains(it, ignoreCase = true) }

    /** `var a="1";\r\nvar b="x";` → `{a: 1, b: x}` (tolerates `\n` line ends and missing trailing newline). */
    fun parseVars(text: String): Map<String, String> =
        Regex("var\\s+([A-Za-z0-9_]+)\\s*=\\s*\"(.*?)\"\\s*;").findAll(text).associate { it.groupValues[1] to it.groupValues[2].trim() }

    /** `doForSuccess`: `Success` → OK; `SvrFuncResult="-222"` → that code; anything else is a failure. */
    fun resultCode(text: String): Int = when {
        text.contains("Success") -> 0
        text.contains("SvrFuncResult") -> Regex("SvrFuncResult\\s*=\\s*\"?\\s*(-?\\d+)").find(text)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        else -> -1
    }

    /** `getdirfilelist.cgi` body: `;`-separated paths (entries of 5 chars or less are dropped, as in the vendor app). */
    fun parseFileList(text: String): List<String> =
        text.split(';').map { it.trim() }.filter { it.length > 5 && !it.startsWith("var ") && Nvt.isSafePath(it) }

    /** Percent-encodes a query value; [keepSlash] leaves `/` as is (card paths, sent like the vendor app). */
    fun enc(value: String, keepSlash: Boolean = false): String = Nvt.percentEncode(value, if (keepSlash) "-_.~/" else "-_.~")

    /** [query] with the Wi-Fi key masked, for logs. */
    fun redact(query: String): String = query.replace(Regex("(-wifikey=)[^&]*"), "$1***")

    /** `getfileinfo.cgi` (create, size, u8Flag) for one path → file entry. */
    fun file(path: String, info: Map<String, String>): PvFile = PvFile(
        name = path.substringAfterLast('/'),
        path = path,
        size = info["size"]?.toLongOrNull() ?: 0,
        time = info["create"] ?: "",
        attr = if (info["u8Flag"] == "1") 1 else 0,
    )

    /** `XXX.MP4` → `XXX.THM` (`getThumbUrlFromFileName`). */
    fun thumbPath(path: String): String = path.substringBeforeLast('.') + ".THM"
}

/** `getsdstatus.cgi`: 0 none, 1 normal, 5 full, 2/3/4 error; spaces in MB. */
data class HisiSd(val present: Boolean, val error: Boolean, val full: Boolean, val freeBytes: Long?, val totalBytes: Long?) {
    companion object {
        fun from(m: Map<String, String>): HisiSd {
            val st = m["sdstatus"]
            val mb = 1024L * 1024
            return HisiSd(
                present = st != null && st != "0", error = st in setOf("2", "3", "4"), full = st == "5",
                freeBytes = m["sdfreespace"]?.toLongOrNull()?.times(mb), totalBytes = m["sdtotalspace"]?.toLongOrNull()?.times(mb),
            )
        }
    }
}

/** HTTP client for one HiSilicon PV camera; one request at a time, [timeoutMs] each (file lists get 10 s like the vendor app). */
class HisiClient(
    private val http: HttpClient,
    val host: String,
    val port: Int = 80,
    private val timeoutMs: Long = 3_000,
    private val onExchange: (String, String) -> Unit = { _, _ -> },
) {
    private val mutex = Mutex()
    val baseUrl: String = "http://$host" + if (port == 80) "" else ":$port"

    suspend fun get(cgi: String, query: String = "", timeout: Long = timeoutMs): String = mutex.withLock {
        val path = "${Hisi.CGI}/$cgi?$query"
        // withTimeoutOrNull: a TimeoutCancellationException escaping here would look like cancellation to callers.
        val body = withTimeoutOrNull(timeout + 500) {
            val r = http.withoutRedirects().get(baseUrl + path) {
                timeout { requestTimeoutMillis = timeout; connectTimeoutMillis = timeoutMs; socketTimeoutMillis = timeout }
            }
            if (!r.status.isSuccess()) throw NvtException("Camera answered HTTP ${r.status.value} to $cgi")
            r.readRawBytes().decodeToString()
        } ?: throw NvtException("Camera did not answer $cgi (timeout)")
        onExchange(Hisi.redact(path), body)
        body
    }

    suspend fun vars(cgi: String, query: String = ""): Map<String, String> = Hisi.parseVars(get(cgi, query))

    suspend fun command(cgi: String, query: String = "") {
        val code = Hisi.resultCode(get(cgi, query))
        if (code != 0) throw NvtException("Camera refused $cgi (result $code)", code)
    }

    private suspend fun value(cgi: String, query: String): String? = vars(cgi, query)["value"]

    /** `getdeviceattr.cgi`: model, type, softversion (the firmware string the vendor app matches models against). */
    suspend fun deviceAttr(): Map<String, String> = vars("getdeviceattr.cgi").also {
        if (it["softversion"] == null && it["model"] == null) throw NvtException("Not a HiSilicon camera")
    }
    suspend fun register(phoneIp: String) = command("client.cgi", "&-operation=register&-ip=${Hisi.enc(phoneIp)}")
    suspend fun unregister(phoneIp: String) = command("client.cgi", "&-operation=unregister&-ip=${Hisi.enc(phoneIp)}")
    /** capacity 0–100, charge, ac. */
    suspend fun battery(): Map<String, String> = vars("getbatterycapacity.cgi")
    suspend fun sd(): HisiSd = HisiSd.from(vars("getsdstatus.cgi"))
    suspend fun recording(): Boolean = vars("getworkstate.cgi").let { it["workmode"] == "NORM_REC" && it["running"] == "true" }
    suspend fun recordSeconds(): Long? = vars("getrectime.cgi")["rectime"]?.toLongOrNull()
    suspend fun setRecording(on: Boolean) = command("workmodecmd.cgi", "&-cmd=${if (on) "start" else "stop"}")
    suspend fun capture() = command("workmodecmd.cgi", "&-act=set&-cmd=trigger")
    suspend fun mic(): Boolean? = value("getcommparam.cgi", "&-type=AUDIO")?.let { it == "1" || it == "ON" }
    suspend fun setMic(on: Boolean) = command("setcommparam.cgi", "&-type=AUDIO&-value=${if (on) 1 else 0}")
    suspend fun mediaMode(): String? = value("getcamparam.cgi", "&-workmode=NORM_REC&-type=MEDIAMODE")
    suspend fun setMediaMode(mode: String) = command("setcamparam.cgi", "&-workmode=NORM_REC&-type=MEDIAMODE&-value=${Hisi.enc(mode)}")
    suspend fun datestamp(): Boolean? = value("getcamparam.cgi", "&-workmode=NORM_REC&-type=OSD")?.let { it == "1" || it == "ON" }
    suspend fun setDatestamp(on: Boolean) = command("setcamparam.cgi", "&-workmode=NORM_REC&-type=OSD&-value=${if (on) 1 else 0}")
    suspend fun led(): Boolean? = vars("getled.cgi")["ledCtrol"]?.let { it == "1" || it == "ON" }
    suspend fun setLed(on: Boolean) = command("setled.cgi", "&-value=${if (on) 1 else 0}")
    suspend fun setTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) {
        fun p(v: Int) = v.toString().padStart(2, '0')
        command("setsystime.cgi", "&-time=${year.toString().padStart(4, '0')}${p(month)}${p(day)}${p(hour)}${p(minute)}${p(second)}")
    }
    suspend fun formatSd() = command("sdcommand.cgi", "-partition=1")
    suspend fun setWifiPassword(password: String) {
        require(password.length >= 8) { "Wi-Fi password needs at least 8 characters" }
        command("setwifi.cgi", "&-wifikey=${Hisi.enc(password)}")
    }

    /** VIDEO then PHOTO directories (count → list → per-file info), newest first. */
    suspend fun listFiles(): List<PvFile> {
        val out = mutableListOf<PvFile>()
        for (dir in listOf("VIDEO", "PHOTO")) {
            val count = vars("getdirfilecount.cgi", "&-dir=$dir")["count"]?.toIntOrNull() ?: 0
            if (count <= 0) continue
            val paths = Hisi.parseFileList(get("getdirfilelist.cgi", "&-dir=$dir&-start=0&-end=$count", timeout = 10_000))
            for (p in paths) out += Hisi.file(p, runCatchingCancellable { vars("getfileinfo.cgi", "-name=${Hisi.enc(p, keepSlash = true)}") }.getOrDefault(emptyMap()))
        }
        return out.sortedWith(compareByDescending<PvFile> { it.time }.thenByDescending { it.name })
    }

    suspend fun deleteFile(file: PvFile) {
        if (!Nvt.isSafePath(file.path)) throw NvtException("Unsafe camera file path")
        command("deletefile.cgi", "-name=${Hisi.enc(file.path, keepSlash = true)}")
    }

    /** URL of a card file (path segments encoded); throws [NvtException] for an unsafe path. */
    fun fileUrl(file: PvFile): String = Nvt.fileUrl(host, port, file.path)
    /** Holds the request lock for the whole transfer (one request at a time, like commands). */
    fun download(file: PvFile): Flow<PvTransfer> = pvHttpDownload(http, fileUrl(file), file, timeoutMs, mutex)

    /** The camera's `.THM` sidecar JPEG for a recording, when present (≤ 2 MB, under the request lock). */
    suspend fun thumbnail(file: PvFile): ByteArray? = runCatchingCancellable {
        val url = Nvt.fileUrl(host, port, Hisi.thumbPath(file.path))
        mutex.withLock { pvFetchJpeg(http, url, timeoutMs) }
    }.getOrNull()
}
