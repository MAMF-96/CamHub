package com.camhub.app.platform

import android.graphics.BitmapFactory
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

private const val NOTIFICATION_ID = 7201

private class AndroidSystemNotifier : SystemNotifier {
    private val ctx: Context get() = AndroidAppContext.context

    private fun granted(): Boolean =
        Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission") // checked in granted()
    override fun notify(title: String, body: String, tag: String, image: ByteArray?) {
        runCatching {
            if (!granted()) return
            val c = ctx
            val ring = tag.startsWith("ring:")
            val motion = tag.startsWith("motion:")
            val channel = if (ring) "camera_ring" else if (motion) "camera_motion" else "camera_discovery"
            c.getSystemService(NotificationManager::class.java).createNotificationChannel(
                if (ring) NotificationChannel(channel, c.getString(R.string.camera_ring), NotificationManager.IMPORTANCE_HIGH)
                else if (motion) NotificationChannel(channel, c.getString(R.string.camera_motion), NotificationManager.IMPORTANCE_HIGH)
                else NotificationChannel(channel, c.getString(R.string.camera_discovery), NotificationManager.IMPORTANCE_DEFAULT),
            )
            val picture = image?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
            val open = c.packageManager.getLaunchIntentForPackage(c.packageName)?.let {
                PendingIntent.getActivity(c, 0, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val n = NotificationCompat.Builder(c, channel)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle(title)
                .setContentText(body)
                .setLargeIcon(picture)
                .setStyle(if (picture != null) NotificationCompat.BigPictureStyle().bigPicture(picture) else NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(open)
                .setAutoCancel(true)
                // The picture comes a moment after the ring.
                .setSilent(ring && picture != null)
                .setPriority(if (motion || ring) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
                .build()
            NotificationManagerCompat.from(c).notify(tag, NOTIFICATION_ID, n)
        }
    }

    override fun requestPermission() {
        if (granted()) return
        (ctx as? CamHubApplication)?.notificationPermissionRequester?.invoke()
    }
}

actual fun createSystemNotifier(): SystemNotifier = AndroidSystemNotifier()
