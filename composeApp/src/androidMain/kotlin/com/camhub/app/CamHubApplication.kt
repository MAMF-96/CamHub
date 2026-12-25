package com.camhub.app

import android.app.Application
import com.camhub.app.di.AppContainer
import com.camhub.app.integration.camera.HtcReLinks
import com.camhub.app.platform.AndroidHaptics
import com.camhub.app.platform.ApkInstaller
import com.camhub.app.platform.HtcReRadio
import com.camhub.app.platform.LanNetworkBinder

class CamHubApplication : Application() {
    /** Activity registers itself here so talk-back can ask for RECORD_AUDIO. */
    var micPermissionRequester: (() -> Unit)? = null

    /** Same for POST_NOTIFICATIONS (Android 13+), used by the camera-discovery notifier. */
    var notificationPermissionRequester: (() -> Unit)? = null

    /** Asks for these permissions and returns once the user answered. */
    var permissionRequester: (suspend (Array<String>) -> Unit)? = null

    val updateInstaller by lazy { ApkInstaller(this) }

    val container: AppContainer by lazy { AppContainer(AndroidHaptics(this), updateInstaller = updateInstaller) }

    override fun onCreate() {
        super.onCreate()
        com.camhub.app.media.AndroidAppContext.context = applicationContext
        LanNetworkBinder.start(this)
        HtcReLinks.phone = HtcReRadio(this)
    }
}
