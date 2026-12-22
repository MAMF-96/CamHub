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

class MainActivity : ComponentActivity() {
    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as CamHubApplication
        app.micPermissionRequester = { micPermission.launch(Manifest.permission.RECORD_AUDIO) }
        app.notificationPermissionRequester = {
            if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        applyBars(app.container.preferences.isDarkTheme.value)
        setContent {
            // The bar icons follow the app's own theme setting, not the system's.
            val dark by app.container.preferences.isDarkTheme.collectAsState()
            LaunchedEffect(dark) { applyBars(dark) }
            App(app.container)
        }
    }

    private fun applyBars(dark: Boolean) {
        val style = if (dark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        enableEdgeToEdge(style, style)
    }

    override fun onDestroy() {
        (application as CamHubApplication).micPermissionRequester = null
        (application as CamHubApplication).notificationPermissionRequester = null
        super.onDestroy()
    }
}
