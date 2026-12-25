package com.camhub.app.platform

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.camhub.app.CamHubApplication
import com.camhub.app.integration.camera.CameraHttpException
import com.camhub.app.integration.camera.HtcReBluetooth
import com.camhub.app.integration.camera.HtcReLink
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.integration.camera.HtcReWifiException
import com.camhub.app.integration.camera.LoginRefusedException
import com.camhub.app.integration.camera.runCatchingCancellable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** No Wi-Fi will help. */
private class AsleepException(why: String) : CameraHttpException(why)

private fun failed(why: String): Nothing = throw CameraHttpException(why)

/** Wakes an HTC RE over Bluetooth and brings phone and camera onto one Wi-Fi (see [HtcReBluetooth]). */
@SuppressLint("MissingPermission") // allowed()
class HtcReRadio(private val app: CamHubApplication) : HtcReLinks {
    private val opening = Mutex()

    private val permissions = buildList {
        if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
        // Older systems want the location for Bluetooth searches and Wi-Fi Direct.
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES) else { add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION) }
    }

    /** The user did not let the phone join: not asked again on its own, only when they tap "Connect". */
    @Volatile private var declined = false

    override suspend fun allowed(ask: Boolean): Boolean {
        if (ask) declined = false
        fun ok() = permissions.all { it == Manifest.permission.ACCESS_COARSE_LOCATION || app.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
        if (!ok() && ask) app.permissionRequester?.invoke(permissions.toTypedArray())
        return ok()
    }

    override suspend fun near(): Boolean = find(6_000) != null

    private suspend fun find(ms: Long): BluetoothDevice? {
        val adapter = app.getSystemService(BluetoothManager::class.java)?.adapter ?: failed("This phone has no Bluetooth")
        val scanner = adapter.takeIf { it.isEnabled }?.bluetoothLeScanner ?: failed("Switch on Bluetooth in the phone")
        if (Build.VERSION.SDK_INT in 28..30 && app.getSystemService(LocationManager::class.java)?.isLocationEnabled == false) failed("Switch on Location in the phone")
        val found = CompletableDeferred<BluetoothDevice?>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                if (HtcReBluetooth.isRe(r.scanRecord?.deviceName, r.scanRecord?.bytes)) found.complete(r.device)
            }
            override fun onScanFailed(code: Int) { found.complete(null) }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        // Throws when Bluetooth was switched off meanwhile.
        try { return withTimeoutOrNull(ms) { found.await() } } finally { runCatching { scanner.stopScan(callback) } }
    }

    private val memory = app.getSharedPreferences("htc_re", Context.MODE_PRIVATE)
    override var own: Boolean
        get() = memory.getBoolean("own", false)
        set(v) = memory.edit().putBoolean("own", v).apply()

    override suspend fun open(password: String, own: Boolean): HtcReLink = opening.withLock {
        if (own && declined) throw HtcReWifiException("The phone was not allowed to join it. Tap Connect to try again")
        // Its own, left a moment ago, may still be there.
        if (withTimeoutOrNull(3_000) { CameraHotspot.state.first { it != HotspotState.JOINED && it != HotspotState.JOINING } } == null) failed("The phone is on another camera's Wi-Fi; leave that first")
        var why: CameraHttpException? = null
        // Bluetooth connections fail now and then for no reason; a new one often works.
        repeat(3) { i ->
            if (i > 0) delay(2_000)
            val gatt = ReGatt(app, find(12_000) ?: throw why ?: CameraHttpException("No HTC RE near. Switch it on (hold it in the hand) and bring it close"))
            var ready = false
            try {
                val old = try {
                    gatt.connect()
                    gatt.logIn(password)
                    gatt.listen()
                } catch (e: LoginRefusedException) {
                    throw e
                } catch (e: CameraHttpException) {
                    why = e
                    return@repeat
                }
                return@withLock try { if (own) ownWifi(gatt, old) else direct(gatt, old) } catch (e: AsleepException) { throw e } catch (e: CameraHttpException) { throw HtcReWifiException(e.message.orEmpty()) }
                    .also { ready = true; gatt.whisper() }.let(::awake)
            } finally {
                if (!ready) gatt.close()
            }
        }
        throw why!!
    }

    /** Without it the phone's Wi-Fi naps between packets, and the picture stutters. */
    @Suppress("DEPRECATION")
    private fun awake(link: HtcReLink): HtcReLink {
        val lock = app.getSystemService(WifiManager::class.java)?.createWifiLock(if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CamHub:re")
            ?.apply { setReferenceCounted(false); acquire() }
        return object : HtcReLink by link {
            override fun close() { lock?.release(); link.close() }
        }
    }

    /** The camera opens a Wi-Fi and the phone joins it; the system asks the user, at least the first time. */
    private suspend fun ownWifi(gatt: ReGatt, old: Boolean): HtcReLink {
        if (!CameraHotspot.supported) failed("Joining it needs Android 10")
        gatt.boot(old)
        val (ssid, passphrase) = gatt.openWifi()
        var joined = false
        try {
            withContext(Dispatchers.Main) { CameraHotspot.join(ssid, passphrase, exact = true) }
            val state = withTimeoutOrNull(60_000) { CameraHotspot.state.first { it != HotspotState.JOINING } }
            val network = LanNetworkBinder.hotspotNetwork
            if (state != HotspotState.JOINED || network == null) { declined = true; failed("The phone did not join $ssid. Allow it when the phone asks") }
            joined = true
            return object : HtcReLink {
                private var subnet: String? = null
                private fun gateway() = LanNetworkBinder.gateway(network)?.also { subnet = it.substringBeforeLast('.') + "."; HtcReLinks.network = subnet }
                init { gateway() }
                override fun hosts() = listOfNotNull(gateway())
                override fun story() = "on $ssid, camera ${gateway()}"
                override val alive get() = LanNetworkBinder.hotspotNetwork == network
                override fun close() {
                    gatt.close()
                    if (HtcReLinks.network == subnet) HtcReLinks.network = null
                    if (alive) leave()
                }
            }
        } finally {
            if (!joined) leave()
        }
    }

    private fun leave() { Handler(Looper.getMainLooper()).post { CameraHotspot.leave() } }

    /** The camera joins a Wi-Fi Direct group of the phone, which stays on its own Wi-Fi beside it. */
    private suspend fun direct(gatt: ReGatt, old: Boolean): HtcReLink {
        var group: DirectGroup? = null
        try {
            var joined = false
            var why: CameraHttpException? = null
            repeat(2) {
                if (joined || !gatt.connected) return@repeat
                group?.close()
                val g = DirectGroup.open(app, gone = group?.ssid).also { group = it }
                gatt.boot(old)
                try { gatt.join(g.ssid, g.passphrase); joined = true } catch (e: CameraHttpException) { why = e }
            }
            if (!joined) throw why ?: CameraHttpException("The camera did not join")
            val g = group!!
            return object : HtcReLink {
                override fun hosts(): List<String> { g.look(); return (listOfNotNull(gatt.said, gatt.packet) + g.guests).distinct() }
                override fun story() = "said ${gatt.said}, packet ${gatt.packet}, guests ${g.count} ${g.guests}, phone ${g.address}, ${g.mhz} MHz"
                override val alive get() = g.open
                override fun close() { gatt.close(); g.close() }
            }
        } catch (e: Throwable) {
            group?.close()
            throw e
        }
    }
}

/** The camera takes one request at a time, and not too fast. */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION") // The calls with the value beside need Android 13.
private class ReGatt(private val app: Context, private val device: BluetoothDevice) {
    private val done = Channel<Pair<Int, ByteArray?>>(Channel.CONFLATED)
    /** Last thing told per characteristic (its 16-bit number). */
    private val told = MutableStateFlow<Map<Int, ByteArray>>(emptyMap())
    /** Name and password of its own Wi-Fi come in several. */
    private val pieces = MutableStateFlow<Map<Int, List<ByteArray>>>(emptyMap())
    private val link = MutableStateFlow(BluetoothProfile.STATE_CONNECTING)
    val connected get() = link.value == BluetoothProfile.STATE_CONNECTED
    private var gatt: BluetoothGatt? = null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) { link.value = state; if (state == BluetoothProfile.STATE_DISCONNECTED) done.trySend(-1 to null) }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { done.trySend(status to null) }
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { done.trySend(status to c.value) }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { done.trySend(status to null) }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { done.trySend(status to null) }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val (id, value) = HtcReBluetooth.event(c.uuid.number, c.value ?: return) ?: return
            told.update { it + (id to value) }
            if (id == 0xA202 || id == 0xA203) pieces.update { it + (id to it[id].orEmpty() + value) }
        }
    }

    private val UUID.number get() = (mostSignificantBits ushr 32).toInt() and 0xFFFF
    private fun uuid(n: Int) = UUID(n.toLong() shl 32 or 0x1000L, -0x7fffff7fa064cb05L)

    private suspend fun run(what: String, ms: Long = 20_000, start: (BluetoothGatt) -> Boolean): Pair<Int, ByteArray?> {
        val g = gatt ?: failed("Bluetooth connection lost")
        done.tryReceive()
        if (link.value == BluetoothProfile.STATE_DISCONNECTED) failed("Bluetooth connection lost")
        if (!start(g)) failed("Bluetooth refused ($what)")
        return withTimeoutOrNull(ms) { done.receive() }?.also { if (it.first == -1) failed("Bluetooth connection lost") } ?: failed("No answer over Bluetooth ($what)")
    }

    private fun char(n: Int, service: Int = 0xA000): BluetoothGattCharacteristic =
        gatt?.getService(uuid(service))?.getCharacteristic(uuid(n)) ?: failed("This HTC RE speaks another language (${n.toString(16)})")

    suspend fun connect() {
        gatt = device.connectGatt(app, false, callback, BluetoothDevice.TRANSPORT_LE) ?: failed("Bluetooth refused (connect)")
        val s = withTimeoutOrNull(20_000) { link.first { it == BluetoothProfile.STATE_CONNECTED || it == BluetoothProfile.STATE_DISCONNECTED } }
        if (s != BluetoothProfile.STATE_CONNECTED) failed("No Bluetooth connection to the camera")
        delay(3_000)
        repeat(2) { i ->
            if (i > 0) delay(1_500)
            run("services") { it.discoverServices() }
            if (gatt?.getService(uuid(0xA000)) != null) return
        }
        failed("This HTC RE speaks another language")
    }

    private suspend fun read(n: Int, service: Int = 0xA000): ByteArray? = run("read ${n.toString(16)}") { it.readCharacteristic(char(n, service)) }.let { (status, v) -> v.takeIf { status == 0 } }

    private suspend fun write(n: Int, value: ByteArray, pause: Boolean = true) {
        val c = char(n)
        var left = 5
        while (true) {
            val status = run("write ${n.toString(16)}") { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = value; it.writeCharacteristic(c) }.first
            // 11 ("not long"): seen on real cameras for writes that worked.
            if (status == 0 || status == 11) break
            if (--left == 0) failed("Bluetooth refused (write ${n.toString(16)}: $status)")
            delay(PAUSE)
        }
        if (pause) delay(PAUSE)
    }

    private suspend fun subscribe(n: Int, why: String) {
        var left = 10
        while (!subscribe(n)) { if (--left == 0) failed("Bluetooth refused ($why)"); delay(500) }
    }

    private suspend fun subscribe(n: Int): Boolean {
        val c = char(n)
        val d = c.getDescriptor(uuid(0x2902)) ?: return false
        gatt?.setCharacteristicNotification(c, true)
        val status = run("notify ${n.toString(16)}") { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; it.writeDescriptor(d) }.first
        delay(PAUSE)
        return status == 0 || status == 11
    }

    /** Where it is, in its own words (which may change) and by the sender of its packet. */
    val said: String? get() = told.value[0xA304]?.let { v -> runCatching { HtcReBluetooth.joined(v) }.getOrNull() }?.ifEmpty { null }
    @Volatile var packet: String? = null
        private set
    private val scope = CoroutineScope(Dispatchers.IO)

    /** Some tell their address by a packet to port 7777; until [close]. */
    private fun listenForPacket() {
        packet = null
        scope.coroutineContext.cancelChildren()
        scope.launch {
            runCatching {
                DatagramSocket(null).use { s ->
                    s.reuseAddress = true; s.soTimeout = 500; s.bind(InetSocketAddress(7777))
                    val p = DatagramPacket(ByteArray(512), 512)
                    while (true) {
                        ensureActive()
                        try { s.receive(p); p.address?.hostAddress?.takeIf { ip -> HtcReLinks.network?.let { ip.startsWith(it) } != false }?.let { packet = it } } catch (_: SocketTimeoutException) { }
                    }
                }
            }
        }
    }

    private fun forget(n: Int) = told.update { it - n }
    private suspend fun hear(n: Int, ms: Long): ByteArray? = withTimeoutOrNull(ms) { told.first { n in it }.getValue(n) }

    private suspend fun answer(form: ByteArray): ByteArray? { forget(0xA106); write(0xA105, form, pause = false); return hear(0xA106, 20_000).also { delay(PAUSE) } }

    /** True = right. */
    private suspend fun isPassword(p: String): Boolean {
        var heard = false
        for (form in HtcReBluetooth.passwordForms(p)) answer(form)?.let { heard = true; if (HtcReBluetooth.passwordRight(it)) return true }
        if (!heard) failed("No answer over Bluetooth (password)")
        return false
    }

    suspend fun logIn(password: String) {
        subscribe(0xA106, "password")
        if (isPassword(password)) return
        // Fresh from the factory: it gets the password the user chose.
        if (password == HtcReLinks.FACTORY_PASSWORD || password.length !in 8..15 || !isPassword(HtcReLinks.FACTORY_PASSWORD)) throw LoginRefusedException("The camera wants another password")
        write(0xA105, HtcReBluetooth.newPassword(password))
        if (!isPassword(password)) throw LoginRefusedException("The camera did not take the new password")
    }

    /** What the camera has to say comes bundled on two characteristics. True = old Bluetooth firmware. */
    suspend fun listen(): Boolean {
        gatt?.setCharacteristicNotification(char(0xA304), true)
        for (n in listOf(0xAE01, 0xAE02)) subscribe(n, "events")
        val firmware = read(0x2A26, service = 0x180A)?.decodeToString()?.filter { it in '0'..'9' }?.toIntOrNull()
        delay(PAUSE)
        return (firmware ?: 0) <= HtcReBluetooth.OLD_FIRMWARE
    }

    suspend fun boot(old: Boolean) {
        fun ByteArray?.awake() = this != null && isNotEmpty() && this[0].toInt() and 1 == 1
        repeat(5) {
            if (old && read(0xA101).awake()) return
            forget(0xA101)
            write(0xA107, byteArrayOf(1), pause = false)
            val echo = read(0xA107)
            if (hear(0xA101, if (old) 2_500 else 3_000).awake() && (old || echo?.firstOrNull()?.toInt() == 1)) { delay(PAUSE); return }
            delay(PAUSE)
            // Awake already, it may not mention it.
            if (read(0xA101).awake()) { delay(PAUSE); return }
        }
        throw AsleepException(HtcReBluetooth.asleep(runCatchingCancellable { read(0xA102) }.getOrNull()))
    }

    /** Bluetooth and Wi-Fi share the camera's 2.4 GHz antenna: from now on it only has to stay connected. */
    fun whisper() { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER) }

    /** Has the camera open a Wi-Fi; its name and password. */
    suspend fun openWifi(): Pair<String, String> {
        pieces.value = emptyMap(); forget(0xA204)
        write(0xA201, HtcReBluetooth.OWN_WIFI)
        repeat(240) {
            if (!connected) failed("Bluetooth connection lost")
            val (ssid, passphrase) = listOf(0xA202, 0xA203).map { HtcReBluetooth.whole(pieces.value[it].orEmpty()) }
            // A204 is told once it is up.
            if (ssid != null && passphrase != null) { hear(0xA204, 10_000); return ssid to passphrase }
            delay(250)
        }
        failed("The camera did not open its Wi-Fi (heard ${pieces.value.map { (id, l) -> "${id.toString(16)}: ${l.map { it.size }}" }})")
    }

    /** Returns once it is on it, see [said] and [packet]. */
    suspend fun join(ssid: String, passphrase: String) {
        write(0xA201, HtcReBluetooth.country(country()))
        HtcReBluetooth.pieces(ssid.encodeToByteArray()).forEach { write(0xA301, it) }
        HtcReBluetooth.pieces(passphrase.encodeToByteArray()).forEach { write(0xA302, it) }
        forget(0xA304)
        listenForPacket()
        write(0xA303, HtcReBluetooth.join(SecureRandom().nextInt()), pause = false)
        var quiet = 0
        repeat(240) {
            if (!connected) failed("Bluetooth connection lost")
            // Throws when it could not. Joined without an address: the packet may bring it, else it is searched for.
            val answer = told.value[0xA304]?.let { HtcReBluetooth.joined(it) }
            if (packet != null || !answer.isNullOrEmpty() || answer != null && ++quiet > 40) return
            delay(250)
        }
        failed("The camera did not join the phone's Wi-Fi")
    }

    private fun country(): String = Locale.getDefault().country

    fun close() {
        link.value = BluetoothProfile.STATE_DISCONNECTED
        scope.cancel()
        gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }
        gatt = null
    }

    private companion object { const val PAUSE = 1_500L }
}

/** A Wi-Fi of this phone for the camera, on 2.4 GHz: it knows no other. */
@SuppressLint("MissingPermission")
private class DirectGroup(private val manager: WifiP2pManager, private val channel: WifiP2pManager.Channel, private val group: WifiP2pGroup) {
    val ssid: String = group.networkName
    val passphrase: String = group.passphrase
    @Volatile var open = true
        private set

    /** Who is on it, as far as the phone tells: how many, and (Android 15) where. */
    @Volatile var count = 0
        private set
    @Volatile var guests = emptyList<String>()
        private set
    @Volatile var mhz = 0
        private set
    var address: String? = null
        private set

    /** Refreshes the above; the guests come a moment later. The interface may get its address only after the group is there. */
    fun look() {
        if (!open) return
        address = addressOf(group.`interface`)
        HtcReLinks.network = address?.substringBeforeLast('.')?.plus(".") ?: "192.168.49."
        runCatching {
            manager.requestGroupInfo(channel) { g ->
                count = g?.clientList?.size ?: 0
                if (Build.VERSION.SDK_INT >= 29) mhz = g?.frequency ?: 0
                if (Build.VERSION.SDK_INT >= 35) guests = g?.clientList.orEmpty().mapNotNull { it.ipAddress?.hostAddress }
            }
        }
    }

    init {
        look()
        LanNetworkBinder.useDirect(true)
    }

    fun close() {
        if (!open) return
        open = false
        LanNetworkBinder.useDirect(false)
        HtcReLinks.network = null
        manager.removeGroup(channel, null)
        release(channel)
    }

    companion object {
        private fun release(c: WifiP2pManager.Channel) { if (Build.VERSION.SDK_INT >= 27) c.close() }
        private fun addressOf(name: String?): String? = runCatching { NetworkInterface.getByName(name).inetAddresses.toList().firstOrNull { it is Inet4Address }?.hostAddress }.getOrNull()

        private val WifiP2pGroup.fits get() = Build.VERSION.SDK_INT < 29 || frequency < 3_000
        private val WifiP2pGroup.ready get() = isGroupOwner && !networkName.isNullOrEmpty() && !passphrase.isNullOrEmpty()

        /** [gone]: a group just closed, which the phone may still report for a moment. */
        suspend fun open(app: Context, gone: String?): DirectGroup {
            var made: DirectGroup? = null
            // Cancelled on the way back, the caller would never see it.
            try { return withContext(Dispatchers.Main) { create(app, gone).also { made = it } } } catch (e: Throwable) { made?.close(); throw e }
        }

        private suspend fun create(app: Context, gone: String?): DirectGroup {
            if (app.getSystemService(WifiManager::class.java)?.isWifiEnabled != true) failed("Switch on Wi-Fi in the phone")
            if (Build.VERSION.SDK_INT in 28..32 && app.getSystemService(LocationManager::class.java)?.isLocationEnabled == false) failed("Switch on Location in the phone")
            val manager = app.getSystemService(WifiP2pManager::class.java) ?: failed("This phone has no Wi-Fi Direct")
            val channel = manager.initialize(app, Looper.getMainLooper(), null) ?: failed("This phone has no Wi-Fi Direct")
            suspend fun info() = suspendCancellableCoroutine<WifiP2pGroup?> { k -> manager.requestGroupInfo(channel) { if (k.isActive) k.resume(it) } }
            suspend fun act(what: (WifiP2pManager.ActionListener) -> Unit): Int? = suspendCancellableCoroutine { k ->
                what(object : WifiP2pManager.ActionListener {
                    override fun onSuccess() { if (k.isActive) k.resume(null) }
                    override fun onFailure(reason: Int) { if (k.isActive) k.resume(reason) }
                })
            }
            // On another channel than the home Wi-Fi the phone's radio jumps to and fro, and the picture halts each time. The camera only knows 2.4 GHz.
            @Suppress("DEPRECATION")
            val home = if (Build.VERSION.SDK_INT < 29) null else app.getSystemService(WifiManager::class.java)?.connectionInfo?.frequency?.takeIf { it in 2_412..2_462 }
            var made = false
            try {
                // One left over from last time is as good. A group of somebody else, this phone a guest in it, stays as it is.
                if (gone != null) withTimeoutOrNull(6_000) { while (info()?.networkName == gone) delay(500) }
                info()?.let { old ->
                    if (!old.isGroupOwner) failed("Wi-Fi Direct is in use by another app")
                    if (old.ready && old.fits && (home == null || Build.VERSION.SDK_INT < 29 || old.frequency == home)) return DirectGroup(manager, channel, old)
                    act { manager.removeGroup(channel, it) }
                    delay(1_000)
                }
                made = true
                for (mhz in listOf(home, null).distinct()) {
                    val refused = act { l ->
                        if (Build.VERSION.SDK_INT >= 29) manager.createGroup(
                            channel,
                            WifiP2pConfig.Builder().setNetworkName("DIRECT-${random(2)}-CamHub").setPassphrase(random(16))
                                .apply { if (mhz != null) setGroupOperatingFrequency(mhz) else setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ) }.build(),
                            l,
                        ) else manager.createGroup(channel, l)
                    }
                    if (refused != null) { if (mhz != null) continue; failed("The phone could not open a Wi-Fi for the camera ($refused)") }
                    repeat(12) {
                        delay(750)
                        info()?.takeIf { it.ready }?.let { g ->
                            if (!g.fits) failed("The phone's Wi-Fi Direct is on 5 GHz; the camera needs 2.4 GHz")
                            return DirectGroup(manager, channel, g)
                        }
                    }
                    if (mhz != null) { act { manager.removeGroup(channel, it) }; delay(1_000) }
                }
                failed("The phone could not open a Wi-Fi for the camera")
            } catch (e: Throwable) {
                if (made) manager.removeGroup(channel, null)
                release(channel)
                throw e
            }
        }

        private fun random(n: Int): String {
            val r = SecureRandom()
            return String(CharArray(n) { LETTERS[r.nextInt(LETTERS.length)] })
        }
        private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnpqrstuvwxyz23456789"
    }
}
