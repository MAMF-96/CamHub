package com.camhub.app.platform

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.camhub.app.CamHubApplication
import com.camhub.app.R
import com.camhub.app.media.AndroidAppContext

/** Only keeps the process, the Wi-Fi and the CPU awake while cameras are watched; the watching itself is [com.camhub.app.guard.CameraGuard]. */
class WatchService : Service() {
    private var cpu: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout") // held exactly as long as the user keeps watching on
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(this, 7202, notification(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0)
        } catch (e: Exception) { // restarted at a moment when Android does not allow it
            stopSelf()
            return START_NOT_STICKY
        }
        if (!(application as CamHubApplication).container.guard.active.value) { stopSelf(); return START_NOT_STICKY }
        if (cpu == null) cpu = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamHub:watch").apply { acquire() }
        @Suppress("DEPRECATION") // its successor only works while the screen is on
        if (wifi == null) wifi = applicationContext.getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "CamHub:watch").apply { acquire() }
        return START_STICKY
    }

    override fun onDestroy() {
        cpu?.release(); wifi?.release()
        super.onDestroy()
    }

    private fun notification() = run {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.camera_watch), NotificationManager.IMPORTANCE_LOW))
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.camera_watch_on))
            .setContentText(getString(R.string.camera_watch_hint))
            .setContentIntent(packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) })
            .setOngoing(true)
            .build()
    }

    private companion object { const val CHANNEL = "camera_watch" }
}

/** Watching goes on after the phone restarts or the app is updated. */
class WatchRestarter : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if ((context.applicationContext as CamHubApplication).container.guard.active.value)
            runCatching { ContextCompat.startForegroundService(context, Intent(context, WatchService::class.java)) }
    }
}

actual val backgroundWatchSupported = true

actual fun setBackgroundWatch(on: Boolean) {
    val c = AndroidAppContext.context
    val i = Intent(c, WatchService::class.java)
    // Switched on from the screen, so a plain start is allowed; unlike startForegroundService it may be stopped again at once.
    runCatching { if (on) c.startService(i) else c.stopService(i) }
}
