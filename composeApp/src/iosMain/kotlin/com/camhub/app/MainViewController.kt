package com.camhub.app

import androidx.compose.ui.window.ComposeUIViewController
import com.camhub.app.di.AppContainer
import com.camhub.app.platform.IosHaptics
import com.camhub.app.ui.App
import platform.UIKit.UIViewController

private val container by lazy { AppContainer(IosHaptics()) }

/** Called from Swift (ContentView). */
fun MainViewController(): UIViewController = ComposeUIViewController { App(container) }
