package com.camhub.app.platform

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.camhub.app.CamHubApplication
import com.camhub.app.R
import com.camhub.app.media.AndroidAppContext

private const val CHANNEL_ID = "camera_discovery"
private const val NOTIFICATION_ID = 7201

private class AndroidSystemNotifier : SystemNotifier {
    private val ctx: Context get() = AndroidAppContext.context

    private fun granted(): Boolean =
        Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // checked in granted()
    override fun notify(title: String, body: String) {
        runCatching {
            if (!granted()) return
            val c = ctx
            if (Build.VERSION.SDK_INT >= 26) {
                c.getSystemService(NotificationManager::class.java)
                    .createNotificationChannel(NotificationChannel(CHANNEL_ID, c.getString(R.string.camera_discovery), NotificationManager.IMPORTANCE_DEFAULT))
            }
            val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                PendingIntent.getActivity(c, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val n = NotificationCompat.Builder(c, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            NotificationManagerCompat.from(c).notify(NOTIFICATION_ID, n)
        }
    }

    override fun requestPermission() {
        if (granted()) return
        (ctx as? CamHubApplication)?.notificationPermissionRequester?.invoke()
    }
}

actual fun createSystemNotifier(): SystemNotifier = AndroidSystemNotifier()
