package com.camhub.app

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.window.ComposeUIViewController
import com.camhub.app.di.AppContainer
import com.camhub.app.platform.IosHaptics
import com.camhub.app.ui.App
import platform.UIKit.UIApplication
import platform.UIKit.UIUserInterfaceStyle
import platform.UIKit.UIViewController

private val container by lazy { AppContainer(IosHaptics()) }

/** Called from Swift (ContentView). */
fun MainViewController(): UIViewController = ComposeUIViewController {
    val dark by container.preferences.isDarkTheme.collectAsState()
    // Status bar text follows the app's theme, not the system's.
    LaunchedEffect(dark) {
        UIApplication.sharedApplication.keyWindow?.overrideUserInterfaceStyle =
            if (dark) UIUserInterfaceStyle.UIUserInterfaceStyleDark else UIUserInterfaceStyle.UIUserInterfaceStyleLight
    }
    App(container)
}
