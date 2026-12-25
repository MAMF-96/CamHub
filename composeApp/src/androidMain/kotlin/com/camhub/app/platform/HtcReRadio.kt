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
import android.os.Looper
import com.camhub.app.CamHubApplication
import com.camhub.app.integration.camera.CameraHttpException
import com.camhub.app.integration.camera.HtcReBluetooth
import com.camhub.app.integration.camera.HtcReLink
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.integration.camera.LoginRefusedException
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private fun failed(why: String): Nothing = throw CameraHttpException(why)

/** Wakes an HTC RE over Bluetooth and brings it onto a Wi-Fi Direct group of this phone (see [HtcReBluetooth]). */
@SuppressLint("MissingPermission") // allowed()
class HtcReRadio(private val app: CamHubApplication) : HtcReLinks {
    private val opening = Mutex()

    private val permissions = buildList {
        if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
        // Older systems want the location for Bluetooth searches and Wi-Fi Direct.
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES) else { add(Manifest.permission.ACCESS_FINE_LOCATION); add(Manifest.permission.ACCESS_COARSE_LOCATION) }
    }

    override suspend fun allowed(ask: Boolean): Boolean {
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

    override suspend fun open(password: String): HtcReLink = opening.withLock {
        val device = find(12_000) ?: failed("No HTC RE near. Switch it on (hold it in the hand) and bring it close")
        val gatt = ReGatt(app, device)
        var group: DirectGroup? = null
        try {
            gatt.connect()
            gatt.logIn(password)
            val old = gatt.listen()
            var host: String? = null
            var why: CameraHttpException? = null
            repeat(2) {
                if (host != null || !gatt.connected) return@repeat
                group?.close()
                val g = DirectGroup.open(app, gone = group?.ssid).also { group = it }
                gatt.boot(old)
                try { host = gatt.join(g.ssid, g.passphrase) } catch (e: CameraHttpException) { why = e }
            }
            val ip = host ?: throw why ?: CameraHttpException("The camera did not join the phone's Wi-Fi")
            val g = group!!
            object : HtcReLink {
                override val host = ip
                override val alive get() = gatt.connected && g.open
                override fun close() { gatt.close(); g.close() }
            }
        } catch (e: Throwable) {
            gatt.close(); group?.close()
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
        val status = run("write ${n.toString(16)}") { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = value; it.writeCharacteristic(c) }.first
        // 11 ("not long"): seen on real cameras for writes that worked.
        if (status != 0 && status != 11) failed("Bluetooth refused (write ${n.toString(16)}: $status)")
        if (pause) delay(PAUSE)
    }

    private suspend fun subscribe(n: Int): Boolean {
        val c = char(n)
        val d = c.getDescriptor(uuid(0x2902)) ?: return false
        gatt?.setCharacteristicNotification(c, true)
        val status = run("notify ${n.toString(16)}") { d.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE; it.writeDescriptor(d) }.first
        delay(PAUSE)
        return status == 0 || status == 11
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
        if (!subscribe(0xA106)) failed("Bluetooth refused (password)")
        if (isPassword(password)) return
        // Fresh from the factory: it gets the password the user chose.
        if (password == HtcReLinks.FACTORY_PASSWORD || password.length !in 8..15 || !isPassword(HtcReLinks.FACTORY_PASSWORD)) throw LoginRefusedException("The camera wants another password")
        write(0xA105, HtcReBluetooth.newPassword(password))
        if (!isPassword(password)) throw LoginRefusedException("The camera did not take the new password")
    }

    /** What the camera has to say comes bundled on two characteristics. True = old Bluetooth firmware. */
    suspend fun listen(): Boolean {
        gatt?.setCharacteristicNotification(char(0xA304), true)
        for (n in listOf(0xAE01, 0xAE02)) {
            var left = 10
            while (!subscribe(n)) { if (--left == 0) failed("Bluetooth refused (events)"); delay(500) }
        }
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
        }
        failed("The camera does not wake up")
    }

    /** Returns its address: it says it over Bluetooth or, on some, by a packet to port 7777. */
    suspend fun join(ssid: String, passphrase: String): String = coroutineScope {
        write(0xA201, HtcReBluetooth.country(country()))
        HtcReBluetooth.pieces(ssid.encodeToByteArray()).forEach { write(0xA301, it) }
        HtcReBluetooth.pieces(passphrase.encodeToByteArray()).forEach { write(0xA302, it) }
        forget(0xA304)
        val packet = async(Dispatchers.IO) {
            DatagramSocket(null).use { s ->
                s.reuseAddress = true; s.soTimeout = 500; s.bind(InetSocketAddress(7777))
                val p = DatagramPacket(ByteArray(512), 512)
                var from: String? = null
                while (from == null) {
                    ensureActive()
                    try { s.receive(p); from = p.address?.hostAddress?.takeIf { ip -> HtcReLinks.network?.let { ip.startsWith(it) } != false } } catch (_: SocketTimeoutException) { }
                }
                from
            }
        }
        val said = async { told.first { m -> m[0xA304]?.let { HtcReBluetooth.joined(it) }.orEmpty().isNotEmpty() }.getValue(0xA304).let { HtcReBluetooth.joined(it)!! } }
        val lost = async { link.first { it == BluetoothProfile.STATE_DISCONNECTED }; failed("Bluetooth connection lost") }
        write(0xA303, HtcReBluetooth.join(SecureRandom().nextInt()), pause = false)
        try {
            withTimeoutOrNull(60_000) { select { packet.onAwait { it }; said.onAwait { it }; lost.onAwait { it } } } ?: failed("The camera did not join the phone's Wi-Fi")
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    private fun country(): String = Locale.getDefault().country

    fun close() {
        link.value = BluetoothProfile.STATE_DISCONNECTED
        gatt?.let { g -> runCatching { g.disconnect() }; runCatching { g.close() } }
        gatt = null
    }

    private companion object { const val PAUSE = 1_500L }
}

/** A Wi-Fi of this phone for the camera, on 2.4 GHz: it knows no other. */
@SuppressLint("MissingPermission")
private class DirectGroup(private val manager: WifiP2pManager, private val channel: WifiP2pManager.Channel, group: WifiP2pGroup) {
    val ssid: String = group.networkName
    val passphrase: String = group.passphrase
    @Volatile var open = true
        private set

    init {
        HtcReLinks.network = networkOf(group.`interface`)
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
        private fun networkOf(name: String?): String = runCatching {
            NetworkInterface.getByName(name).inetAddresses.toList().firstOrNull { it is Inet4Address }?.hostAddress?.substringBeforeLast('.')?.plus(".")
        }.getOrNull() ?: "192.168.49."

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
            var made = false
            try {
                // One left over from last time is as good. A group of somebody else, this phone a guest in it, stays as it is.
                if (gone != null) withTimeoutOrNull(6_000) { while (info()?.networkName == gone) delay(500) }
                info()?.let { old ->
                    if (!old.isGroupOwner) failed("Wi-Fi Direct is in use by another app")
                    if (old.ready && old.fits) return DirectGroup(manager, channel, old)
                    act { manager.removeGroup(channel, it) }
                    delay(1_000)
                }
                made = true
                val refused = act { l ->
                    if (Build.VERSION.SDK_INT >= 29) manager.createGroup(
                        channel,
                        WifiP2pConfig.Builder().setNetworkName("DIRECT-${random(2)}-CamHub").setPassphrase(random(16)).setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ).build(),
                        l,
                    ) else manager.createGroup(channel, l)
                }
                if (refused != null) { made = false; failed("The phone could not open a Wi-Fi for the camera ($refused)") }
                repeat(12) {
                    delay(750)
                    info()?.takeIf { it.ready }?.let { g ->
                        if (!g.fits) failed("The phone's Wi-Fi Direct is on 5 GHz; the camera needs 2.4 GHz")
                        return DirectGroup(manager, channel, g)
                    }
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
