package com.camhub.app

import android.Manifest
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.camhub.app.ui.App
import kotlinx.coroutines.CompletableDeferred

class MainActivity : ComponentActivity() {
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private var permissionAnswer: CompletableDeferred<Unit>? = null
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionAnswer?.complete(Unit) }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as CamHubApplication
        app.micPermissionRequester = { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
        app.notificationPermissionRequester = {
            if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        app.permissionRequester = { wanted ->
            permissionAnswer?.complete(Unit)
            val answer = CompletableDeferred<Unit>().also { permissionAnswer = it }
            permissions.launch(wanted)
            answer.await()
        }
        applyBars(app.container.preferences.isDarkTheme.value)
        setContent {
            // The bar icons follow the app's own theme setting, not the system's.
            val dark by app.container.preferences.isDarkTheme.collectAsState()
            // The camera page is black in both themes.
            val cameraOpen by app.container.cameraPageOpen.collectAsState()
            LaunchedEffect(dark, cameraOpen) { applyBars(dark || cameraOpen) }
            App(app.container)
        }
    }

    private fun applyBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(style, style)
    }

    override fun onResume() { super.onResume(); (application as CamHubApplication).updateInstaller.onScreen = true }
    override fun onPause() { (application as CamHubApplication).updateInstaller.onScreen = false; super.onPause() }

    override fun onDestroy() {
        (application as CamHubApplication).micPermissionRequester = null
        (application as CamHubApplication).notificationPermissionRequester = null
        (application as CamHubApplication).permissionRequester = null
        permissionAnswer?.complete(Unit)
        super.onDestroy()
    }
}
