package com.camhub.app.discovery

import com.camhub.app.integration.LanScanner
import com.camhub.app.integration.camera.CameraPaths
import com.camhub.app.integration.camera.ZiotCameraProbe
import com.camhub.app.integration.camera.RawCameraProbe
import com.camhub.app.integration.camera.discoverOnvifCameras
import com.camhub.app.integration.camera.FIXED_ADDRESSES
import com.camhub.app.integration.camera.findAtFixedAddress
import com.camhub.app.integration.camera.findGoPro
import com.camhub.app.integration.camera.findPpppCameras
import com.camhub.app.integration.camera.fetchSnapshot
import com.camhub.app.integration.camera.looksLikeMjpeg
import com.camhub.app.integration.camera.runCatchingCancellable
import com.camhub.app.integration.camera.pv.Hisi
import com.camhub.app.integration.camera.pv.HisiClient
import com.camhub.app.integration.camera.pv.NovatekClient
import com.camhub.app.integration.camera.pv.Nvt
import com.camhub.app.integration.camera.v720.V720
import com.camhub.app.integration.camera.v720.V720Messages
import com.camhub.app.integration.camera.v720.V720StreamDecoder
import com.camhub.app.integration.net.TcpConnector
import com.camhub.app.model.IntegrationKind
import com.camhub.app.platform.localIpv4
import com.camhub.app.platform.wifiIpv4s
import io.ktor.client.HttpClient
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** Raw probe results (possibly several per camera: [mergeFoundCameras] collapses them). */
fun interface CameraDetector {
    fun detect(): Flow<FoundCamera>
}

/** One place where a camera of one [kind] is asked for. */
data class FixedAddress(val kind: FoundCameraKind, val host: String, val port: Int)

/** Where and what to probe. Defaults suit a real LAN; tests inject loopback targets. */
data class CameraProbeOptions(
    /** Probe every host of the phone's /24 (and of the configured integrations' subnets). */
    val scanSubnets: Boolean = true,
    /** Hosts probed in addition to the subnet (tests: 127.0.0.1). */
    val extraHosts: List<String> = emptyList(),
    /** HTTP ports probed for MJPEG / snapshot paths. */
    val httpPorts: List<Int> = listOf(80, 8080),
    val rtspPort: Int = CameraPaths.RTSP_PORT,
    val v720Port: Int = V720.PORT,
    /** V720 cameras in AP mode always live here; probed even when it is not on the phone's subnet. Null = skip. */
    val v720Gateway: String? = V720.DEFAULT_HOST,
    /** HTTP port of LawMate PV / Novatek cameras (`/?custom=1&cmd=3012`). */
    val pvPort: Int = Nvt.HTTP_PORT,
    /** PV cameras in AP mode live here (Novatek 192.168.1.254, HiSilicon 192.168.0.1); probed even off the phone's subnet. */
    val pvGateways: List<String> = listOf(Nvt.DEFAULT_HOST, Hisi.DEFAULT_HOST),
    /** RTSP port of Z-IoT cameras on their hotspot (192.168.1.1, always on the phone's subnet then). */
    val ziotPort: Int = IntegrationKind.ZIOT.defaultPort,
    val dvripPort: Int = IntegrationKind.DVRIP.defaultPort,
    val reolinkPort: Int = IntegrationKind.REOLINK.defaultPort,
    val jieliPort: Int = IntegrationKind.JIELI.defaultPort,
    /** UDP: asked all at once. 0 = skip. */
    val ppppPort: Int = IntegrationKind.PPPP.defaultPort,
    val goProPort: Int = IntegrationKind.GOPRO.defaultPort,
    /** GoPros only ever have this address, on their own Wi-Fi. */
    val goProHost: String? = IntegrationKind.GOPRO.defaultHost,
    /** HTTP port asked for DoorBird and EseeCloud. */
    val webPort: Int = 80,
    /** Only asked where the phone is on that network. */
    val fixed: List<FixedAddress> = FIXED_ADDRESSES,
    val onvif: Boolean = true,
    val onvifTimeoutMs: Long = 3_000,
    val tcpTimeoutMs: Long = 700,
    val httpTimeoutMs: Long = 1_500,
    val concurrency: Int = 48,
)

/** Hook for vendor-specific protocols that are not ONVIF / RTSP / HTTP. */
fun interface VendorCameraProbe {
    suspend fun probe(host: String, selector: TcpConnector): FoundCamera?
}

/**
 * LawMate PV cameras (PV Cam Viewer), detected the way the vendor app does:
 *  - Novatek: `GET /?custom=1&cmd=3012` answers `<Function><Cmd>3012</Cmd><Status>0</Status><String>firmware</String>…`,
 *    the firmware string names the model (`PV-CC10W`…);
 *  - HiSilicon: `GET /cgi-bin/hisnet/getdeviceattr.cgi?` answers `var softversion="…PV-WT20W…";`.
 * A reply of either family without a known model is still reported.
 */
class PvCameraProbe(private val http: HttpClient, private val port: Int = Nvt.HTTP_PORT, private val timeoutMs: Long = 2_500) : VendorCameraProbe {
    override suspend fun probe(host: String, selector: TcpConnector): FoundCamera? = withTimeoutOrNull(2 * timeoutMs + 1_000) {
        val open = withTimeoutOrNull(minOf(timeoutMs, 1_000)) { runCatchingCancellable { selector.connect(host, port).close(); true }.getOrDefault(false) } ?: false
        if (!open) return@withTimeoutOrNull null
        novatek(host) ?: hisi(host)
    }

    private suspend fun novatek(host: String): FoundCamera? = runCatchingCancellable {
        val reply = Nvt.parseReply(NovatekClient(http, host, port, timeoutMs).raw(Nvt.CMD_FIRMWARE))
        if (reply.cmd != Nvt.CMD_FIRMWARE || !reply.ok) return@runCatchingCancellable null
        val model = reply.string?.let(Nvt::matchModel)
        FoundCamera.of(FoundCameraKind.PV, host, port, label = model ?: "PV camera", detail = listOfNotNull("PV/LawMate Novatek", reply.string).joinToString(" · "))
    }.getOrNull()

    private suspend fun hisi(host: String): FoundCamera? = runCatchingCancellable {
        val a = HisiClient(http, host, port, timeoutMs).deviceAttr()
        val fw = a["softversion"] ?: a["model"] ?: ""
        val model = Hisi.matchModel(fw) ?: a["model"]?.let(Hisi::matchModel)
        FoundCamera.of(FoundCameraKind.PV, host, port, label = model ?: "PV camera", detail = listOfNotNull("PV/LawMate HiSilicon", fw.ifBlank { null }).joinToString(" · "))
    }.getOrNull()
}

class LanCameraDetector(
    private val http: HttpClient,
    private val options: CameraProbeOptions = CameraProbeOptions(),
    private val localIp: () -> String? = ::localIpv4,
    private val wifiIps: () -> List<String> = ::wifiIpv4s,
    private val configuredHosts: () -> Collection<String> = { emptyList() },
    private val vendorProbes: List<VendorCameraProbe> = listOf(
        PvCameraProbe(http, options.pvPort, options.httpTimeoutMs.coerceAtLeast(2_000)), ZiotCameraProbe(options.ziotPort, options.tcpTimeoutMs),
        RawCameraProbe(options),
    ),
) : CameraDetector {

    override fun detect(): Flow<FoundCamera> = channelFlow {
        val selector = TcpConnector()
        val gate = Semaphore(options.concurrency)
        try {
            coroutineScope {
                if (options.onvif) launch { onvif() }
                val hosts = hostsToProbe()
                hosts.forEach { ip -> launch { gate.withPermit { probeHost(ip, selector) } } }
                if (options.ppppPort != 0) launch { findPpppCameras(hosts, options.ppppPort).forEach { send(it) } }
                options.goProHost?.let { h -> launch { findGoPro(http, h, options.goProPort)?.let { send(it) } } }
                options.fixed.filter { it.host in hosts }.forEach { a -> launch { findAtFixedAddress(http, a)?.let { send(it) } } }
                options.v720Gateway?.takeIf { it !in hosts }?.let { gw ->
                    launch { gate.withPermit { v720(gw, selector)?.let { send(it) } } }
                }
                options.pvGateways.filter { it !in hosts }.forEach { gw ->
                    launch { gate.withPermit { vendorProbes.forEach { v -> v.probe(gw, selector)?.let { send(it) } } } }
                }
            }
        } finally {
            selector.close()
        }
    }

    private fun hostsToProbe(): List<String> {
        val subnets = if (options.scanSubnets) (listOfNotNull(localIp()) + wifiIps() + configuredHosts()).mapNotNull { LanScanner.subnetOf(it) }.toSet() else emptySet()
        return (subnets.flatMap { s -> (1..254).map { "$s.$it" } } + options.extraHosts).distinct()
    }

    private suspend fun ProducerScope<FoundCamera>.onvif() {
        discoverOnvifCameras(options.onvifTimeoutMs).forEach { m ->
            val ip = m.host ?: return@forEach
            val label = listOfNotNull(m.name, m.hardware).distinct().joinToString(" ").ifBlank { "ONVIF camera" }
            send(FoundCamera.of(FoundCameraKind.ONVIF, ip, m.port ?: 80, label, path = m.path?.takeIf { it != com.camhub.app.model.DEFAULT_ONVIF_PATH }))
        }
    }

    private suspend fun ProducerScope<FoundCamera>.probeHost(ip: String, selector: TcpConnector) = coroutineScope {
        val rtspOpen = async { tcpOpen(ip, options.rtspPort, selector) }
        val vendor = vendorProbes.map { v -> async { v.probe(ip, selector) } }
        val v720Open = async { tcpOpen(ip, options.v720Port, selector) }
        val httpOpen = options.httpPorts.map { p -> p to async { tcpOpen(ip, p, selector) } }
        if (rtspOpen.await() && rtspOptions(ip, options.rtspPort, selector))
            send(FoundCamera.of(FoundCameraKind.RTSP, ip, options.rtspPort, "Camera $ip", "RTSP"))
        if (v720Open.await()) v720(ip, selector)?.let { send(it) }
        httpOpen.filter { it.second.await() }.forEach { (port, _) -> httpCamera(ip, port)?.let { send(it) } }
        vendor.awaitAll().filterNotNull().forEach { send(it) }
    }

    /** MJPEG stream first (best), else a still-image path. Both answer without credentials only on open cameras. */
    private suspend fun httpCamera(ip: String, port: Int): FoundCamera? {
        val base = "http://$ip:$port"
        CameraPaths.mjpeg.firstOrNull { looksLikeMjpeg(http, base + it, options.httpTimeoutMs) }?.let {
            return FoundCamera.of(FoundCameraKind.MJPEG, ip, port, "Camera $ip", "MJPEG $it")
        }
        CameraPaths.snapshot.firstOrNull { runCatchingCancellable { fetchSnapshot(http, base + it, options.httpTimeoutMs); true }.getOrDefault(false) }?.let {
            return FoundCamera.of(FoundCameraKind.SNAPSHOT, ip, port, "Camera $ip", "Snapshot $it")
        }
        return null
    }

    private suspend fun tcpOpen(ip: String, port: Int, selector: TcpConnector): Boolean =
        withTimeoutOrNull(options.tcpTimeoutMs) {
            runCatchingCancellable { selector.connect(ip, port).close(); true }.getOrDefault(false)
        } ?: false

    /** An open 554 alone proves little (NVRs, printers…): a real RTSP server answers `OPTIONS` with an `RTSP/1.x` status line. */
    private suspend fun rtspOptions(ip: String, port: Int, selector: TcpConnector): Boolean = withTimeoutOrNull(options.httpTimeoutMs) {
        runCatchingCancellable {
            val c = selector.connect(ip, port)
            try {
                c.output.writeByteArray("OPTIONS rtsp://$ip:$port/ RTSP/1.0\r\nCSeq: 1\r\nUser-Agent: CamHub\r\n\r\n".encodeToByteArray())
                c.output.flush()
                val buf = ByteArray(64)
                val n = c.input.readAvailable(buf, 0, buf.size)
                n > 0 && buf.decodeToString(0, n).startsWith("RTSP/1.")
            } finally {
                c.close()
            }
        }.getOrDefault(false)
    } ?: false

    /** V720 / Naxclow AP-mode camera: `cmd 114` on 6123 answers `{"devId", "devName", …}`. */
    private suspend fun v720(ip: String, selector: TcpConnector): FoundCamera? = withTimeoutOrNull(2_500) {
        runCatchingCancellable {
            val c = selector.connect(ip, options.v720Port)
            try {
                c.output.writeByteArray(V720Messages.directMotion().encode()); c.output.flush()
                val dec = V720StreamDecoder()
                val buf = ByteArray(2048)
                var info: JsonObject? = null
                while (info == null) {
                    val n = c.input.readAvailable(buf, 0, buf.size)
                    if (n < 0) break
                    info = dec.feed(buf, n).firstOrNull { it.cmd == V720.CMD_DIRECT_MOTION }?.json()
                }
                info?.let {
                    val id = (it["devId"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                    val model = (it["devModel"] as? JsonPrimitive)?.contentOrNull?.takeIf(String::isNotBlank)
                    FoundCamera.of(FoundCameraKind.V720, ip, options.v720Port, label = id?.let { d -> "Nax_$d" } ?: "V720 camera", detail = listOfNotNull("V720", model).joinToString(" · "))
                }
            } finally {
                c.close()
            }
        }.getOrNull()
    }
}
