package com.camhub.app.integration.camera.pv

import com.camhub.app.integration.camera.runCatchingCancellable
import kotlinx.coroutines.flow.Flow

/** Camera families of the PV Cam Viewer app this integration speaks. iCatch and the legacy "ac10" P2P family are native-only. */
enum class PvFamily(val label: String) { NOVATEK("Novatek"), HISILICON("HiSilicon") }

/** What the model / family offers; the UI hides the rest. */
data class PvCapabilities(
    val mic: Boolean = true,
    val datestamp: Boolean = true,
    val motion: Boolean = true,
    val resolutions: List<String> = Nvt.RESOLUTIONS,
    val led: Boolean = false,
    /** Pushed events (Novatek :3333). Without them, recording / SD state comes from polling. */
    val events: Boolean = true,
    val formatSd: Boolean = true,
    private val fpsFor: (Int?) -> List<String> = { emptyList() },
) {
    /** Frame-rate choices for the current resolution index (empty = no choice). */
    fun fpsOptions(resolution: Int?): List<String> = fpsFor(resolution)

    companion object {
        /** Vendor `RtspAppSettingActivity`: 1080P → 30/25 fps, other sizes 60/30/25; PV-PB30W and PC-700W lack 25 fps. */
        fun novatek(model: String?): PvCapabilities {
            val no25 = model == "PV-PB30W" || model == "PC-700W"
            return PvCapabilities(fpsFor = { res ->
                when {
                    res == null -> emptyList()
                    res == 0 -> if (no25) listOf("30FPS") else listOf("30FPS", "25FPS")
                    else -> if (no25) listOf("60FPS", "30FPS") else listOf("60FPS", "30FPS", "25FPS")
                }
            })
        }

        /** HiSilicon: no motion detection API; LED switch; 1080P at 30/25 fps (`MEDIAMODE` 1080P30 / 1080P25). */
        fun hisilicon(): PvCapabilities = PvCapabilities(motion = false, led = true, events = false, fpsFor = { res -> if (res == 0) listOf("30FPS", "25FPS") else emptyList() })
    }
}

/** One camera family's wire protocol behind [PvIntegration]. */
internal interface PvBackend {
    val family: PvFamily
    val host: String
    val rtspUrl: String
    fun capabilities(model: String?): PvCapabilities
    /** Firmware string + matched model; throws when the camera is not of this family. */
    suspend fun identify(): Pair<String, String?>
    suspend fun connected(phoneIp: String?) {}
    suspend fun disconnecting(phoneIp: String?) {}
    suspend fun heartbeat()
    /** Battery, recording, SD; [full] also reads settings and card space. */
    suspend fun status(prev: PvState, full: Boolean): PvState
    suspend fun setRecording(on: Boolean)
    suspend fun takePhoto()
    suspend fun setMic(on: Boolean)
    suspend fun setResolution(index: Int)
    suspend fun setFps(index: Int, resolution: Int?)
    suspend fun setDatestamp(on: Boolean)
    suspend fun setMotion(on: Boolean)
    suspend fun setLed(on: Boolean)
    suspend fun setTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int)
    suspend fun formatSd()
    suspend fun isRecording(): Boolean
    suspend fun listFiles(): List<PvFile>
    suspend fun deleteFile(file: PvFile)
    fun download(file: PvFile): Flow<PvTransfer>
    suspend fun thumbnail(file: PvFile): ByteArray?
    fun events(onConnected: (Boolean) -> Unit): Flow<NvtEvent>?
}

internal class NovatekBackend(private val c: NovatekClient, private val eventPort: Int, private val dial: NvtDialer) : PvBackend {
    override val family = PvFamily.NOVATEK
    override val host = c.host
    override val rtspUrl = "rtsp://${c.host}/xxxx.mov"
    override fun capabilities(model: String?) = PvCapabilities.novatek(model)
    override suspend fun identify(): Pair<String, String?> {
        val r = Nvt.parseReply(c.raw(Nvt.CMD_FIRMWARE))
        val fw = r.string ?: throw NvtException("No firmware string")
        return fw to Nvt.matchModel(fw)
    }
    /** `3016` is the usual Novatek heartbeat; firmwares without it get `3012`. */
    override suspend fun heartbeat() { try { c.heartbeat() } catch (e: NvtException) { c.firmware() } }
    override suspend fun status(prev: PvState, full: Boolean): PvState {
        val battery = runCatchingCancellable { c.battery() }.getOrNull()
        val rec = runCatchingCancellable { c.recording() }.getOrNull()
        val secs = if (rec == true) runCatchingCancellable { c.recordSeconds() }.getOrNull() else null
        val sdFull = runCatchingCancellable { c.sdFull() }.getOrNull()
        var s = prev.copy(
            batteryLevel = battery ?: prev.batteryLevel, batteryPercent = Nvt.batteryPercent(battery ?: prev.batteryLevel),
            charging = (battery ?: prev.batteryLevel)?.let { it == 4 },
            recording = rec ?: prev.recording, sdFull = sdFull ?: prev.sdFull,
            recordSeconds = if (rec == false) null else secs ?: prev.recordSeconds,
        )
        if (full) {
            val settings = runCatchingCancellable { c.settings() }.getOrNull()
            s = s.copy(
                settings = settings?.let(PvSettings::from) ?: s.settings,
                freeBytes = runCatchingCancellable { c.freeSpace() }.getOrNull() ?: s.freeBytes,
                totalBytes = runCatchingCancellable { c.totalSpace() }.getOrNull() ?: s.totalBytes,
            )
        }
        return s
    }
    override suspend fun setRecording(on: Boolean) = c.setRecording(on)
    override suspend fun takePhoto() = c.takePhoto()
    override suspend fun setMic(on: Boolean) = c.setMic(on)
    override suspend fun setResolution(index: Int) = c.setResolution(index)
    override suspend fun setFps(index: Int, resolution: Int?) = c.setFps(index)
    override suspend fun setDatestamp(on: Boolean) = c.setDatestamp(on)
    override suspend fun setMotion(on: Boolean) = c.setMotion(on)
    override suspend fun setLed(on: Boolean) = throw UnsupportedOperationException("No LED switch on this camera")
    override suspend fun setTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) = c.setDateTime(year, month, day, hour, minute, second)
    override suspend fun formatSd() = c.formatSd()
    override suspend fun isRecording() = c.recording()
    override suspend fun listFiles() = c.listFiles()
    override suspend fun deleteFile(file: PvFile) = c.deleteFile(file)
    override fun download(file: PvFile) = c.download(file)
    override suspend fun thumbnail(file: PvFile) = c.thumbnail(file)
    override fun events(onConnected: (Boolean) -> Unit): Flow<NvtEvent> = c.events(eventPort, dial, onConnected)
}

internal class HisiBackend(private val c: HisiClient) : PvBackend {
    override val family = PvFamily.HISILICON
    override val host = c.host
    override val rtspUrl = "rtsp://${c.host}:554${Hisi.RTSP_PATH}"
    override fun capabilities(model: String?) = PvCapabilities.hisilicon()
    override suspend fun identify(): Pair<String, String?> {
        val a = c.deviceAttr()
        val fw = a["softversion"] ?: a["model"] ?: ""
        return fw to (Hisi.matchModel(fw) ?: a["model"]?.let(Hisi::matchModel))
    }
    /** The vendor app registers its IP so the camera may push to it (TCP 9002 on the phone, not used here: we poll). */
    override suspend fun connected(phoneIp: String?) { phoneIp?.let { runCatchingCancellable { c.register(it) } } }
    override suspend fun disconnecting(phoneIp: String?) { phoneIp?.let { runCatchingCancellable { c.unregister(it) } } }
    override suspend fun heartbeat() { c.deviceAttr() }
    override suspend fun status(prev: PvState, full: Boolean): PvState {
        val b = runCatchingCancellable { c.battery() }.getOrNull()
        val rec = runCatchingCancellable { c.recording() }.getOrNull()
        val secs = if (rec == true) runCatchingCancellable { c.recordSeconds() }.getOrNull() else null
        val sd = runCatchingCancellable { c.sd() }.getOrNull()
        var s = prev.copy(
            batteryPercent = b?.get("capacity")?.toIntOrNull()?.coerceIn(0, 100) ?: prev.batteryPercent,
            charging = b?.get("charge")?.let { it == "1" } ?: prev.charging,
            recording = rec ?: prev.recording, recordSeconds = if (rec == false) null else secs ?: prev.recordSeconds,
            sdFull = sd?.full ?: prev.sdFull, sdPresent = sd?.present ?: prev.sdPresent,
            freeBytes = sd?.freeBytes ?: prev.freeBytes, totalBytes = sd?.totalBytes ?: prev.totalBytes,
        )
        if (full) {
            val mode = runCatchingCancellable { c.mediaMode() }.getOrNull()
            val res = mode?.let { m -> when { m.startsWith("1080P") -> 0; m.startsWith("720P") -> 1; m.startsWith("WVGA") -> 2; else -> null } }
            s = s.copy(
                settings = s.settings.copy(
                    micOn = runCatchingCancellable { c.mic() }.getOrNull() ?: s.settings.micOn,
                    datestampOn = runCatchingCancellable { c.datestamp() }.getOrNull() ?: s.settings.datestampOn,
                    resolution = res ?: s.settings.resolution,
                    fps = if (res == 0) (if (mode == "1080P25") 1 else 0) else s.settings.fps,
                ),
                ledOn = runCatchingCancellable { c.led() }.getOrNull() ?: s.ledOn,
            )
        }
        return s
    }
    override suspend fun setRecording(on: Boolean) = c.setRecording(on)
    override suspend fun takePhoto() = c.capture()
    override suspend fun setMic(on: Boolean) = c.setMic(on)
    override suspend fun setResolution(index: Int) = c.setMediaMode(Hisi.MEDIA_MODES[index.coerceIn(0, Hisi.MEDIA_MODES.lastIndex)])
    override suspend fun setFps(index: Int, resolution: Int?) {
        if (resolution != 0) throw UnsupportedOperationException("Frame rate is fixed at this resolution")
        c.setMediaMode(if (index == 1) "1080P25" else "1080P30")
    }
    override suspend fun setDatestamp(on: Boolean) = c.setDatestamp(on)
    override suspend fun setMotion(on: Boolean) = throw UnsupportedOperationException("No motion detection on this camera")
    override suspend fun setLed(on: Boolean) = c.setLed(on)
    override suspend fun setTime(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int) = c.setTime(year, month, day, hour, minute, second)
    override suspend fun formatSd() = c.formatSd()
    override suspend fun isRecording() = c.recording()
    override suspend fun listFiles() = c.listFiles()
    override suspend fun deleteFile(file: PvFile) = c.deleteFile(file)
    override fun download(file: PvFile) = c.download(file)
    override suspend fun thumbnail(file: PvFile) = c.thumbnail(file)
    override fun events(onConnected: (Boolean) -> Unit): Flow<NvtEvent>? = null
}
