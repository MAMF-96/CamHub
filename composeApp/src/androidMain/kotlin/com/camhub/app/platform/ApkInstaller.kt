package com.camhub.app.platform

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.camhub.app.update.AppRelease
import com.camhub.app.update.UpdateInstaller
import com.camhub.app.update.UpdateRefused
import com.camhub.app.update.UpdateRefused.Why
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Android itself checks that the update is signed with the same key as the installed app, and asks the user. */
class ApkInstaller(private val context: Context) : UpdateInstaller {
    /** The system's question, until it is shown: Android lets an app open nothing while it is not on screen itself. */
    private var question: Intent? = null
    var onScreen = false
        set(on) { field = on; ask() }

    private fun ask() {
        if (!onScreen) return
        question?.let { question = null; context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    override suspend fun install(release: AppRelease, progress: (Float) -> Unit) {
        val apk = withContext(Dispatchers.IO) { fetch(release, progress) }
        progress(1f)
        try { hand(apk) } catch (e: IOException) { throw UpdateRefused(if (context.cacheDir.usableSpace < apk.length()) Why.NO_SPACE else Why.FAILED) }
    }

    private suspend fun fetch(r: AppRelease, progress: (Float) -> Unit): File {
        val file = File(context.cacheDir, "update.apk")
        // Still there from last time, when the user said no or missed the question.
        if (r.sha256.isNotEmpty() && file.length() == r.size && sha256(file) == r.sha256) return file
        file.delete()
        val c = URL(r.url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        try {
            if (c.responseCode != 200) error("HTTP ${c.responseCode}")
            val size = if (r.size > 0) r.size else c.contentLengthLong
            // Twice: the file, and the system's copy of it.
            if (context.cacheDir.usableSpace < size * 2) throw UpdateRefused(Why.NO_SPACE)
            c.inputStream.use { from -> file.outputStream().use { to ->
                val buffer = ByteArray(64 * 1024)
                var done = 0L; var told = 0f
                while (true) {
                    coroutineContext().ensureActive()
                    val n = from.read(buffer)
                    if (n < 0) break
                    to.write(buffer, 0, n); done += n
                    val part = if (size > 0) (done.toFloat() / size).coerceAtMost(0.99f) else 0f
                    if (part - told >= 0.01f) { told = part; progress(part) }
                }
            } }
        } finally { c.disconnect() }
        if (r.size > 0 && file.length() != r.size || r.sha256.isNotEmpty() && sha256(file) != r.sha256) { file.delete(); throw UpdateRefused(Why.DAMAGED) }
        return file
    }

    private suspend fun coroutineContext() = kotlin.coroutines.coroutineContext

    private fun sha256(f: File): String {
        val d = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s -> val b = ByteArray(64 * 1024); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
        return d.digest().joinToString("") { "%02x".format(it) }
    }

    /** Returns only when it did not come to an update: a successful one ends this process. */
    private suspend fun hand(apk: File) {
        val packages = context.packageManager.packageInstaller
        packages.mySessions.forEach { runCatching { packages.abandonSession(it.sessionId) } } // of earlier tries
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(context.packageName); setSize(apk.length()) }
        val id = packages.createSession(params)
        val action = "${context.packageName}.UPDATE_$id"
        val result = CompletableDeferred<Unit>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (val status = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                    PackageInstaller.STATUS_PENDING_USER_ACTION ->
                        { question = IntentCompat.getParcelableExtra(i, Intent.EXTRA_INTENT, Intent::class.java); ask() }
                    PackageInstaller.STATUS_SUCCESS -> result.complete(Unit)
                    else -> result.completeExceptionally(UpdateRefused(when (status) {
                        PackageInstaller.STATUS_FAILURE_ABORTED -> Why.CANCELLED
                        PackageInstaller.STATUS_FAILURE_CONFLICT -> Why.OTHER_KEY
                        PackageInstaller.STATUS_FAILURE_STORAGE -> Why.NO_SPACE
                        PackageInstaller.STATUS_FAILURE_INVALID -> Why.DAMAGED
                        else -> Why.FAILED
                    }))
                }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            withContext(Dispatchers.IO) {
                packages.openSession(id).use { s ->
                    s.openWrite("app", 0, apk.length()).use { to -> apk.inputStream().use { it.copyTo(to) }; s.fsync(to) }
                    // The system fills the answer in, so it has to be mutable; it can only come back to this app.
                    val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    s.commit(PendingIntent.getBroadcast(context, id, Intent(action).setPackage(context.packageName), flags).intentSender)
                }
            }
            result.await()
        } finally { question = null; context.unregisterReceiver(receiver) }
    }
}
