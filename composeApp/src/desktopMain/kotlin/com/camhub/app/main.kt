package com.camhub.app

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import com.camhub.app.di.AppContainer
import com.camhub.app.ui.App

fun main() {
    val container = AppContainer()
    application {
        Window(
            onCloseRequest = ::exitApplication,
            title = "CamHub",
            state = rememberWindowState(size = DpSize(1320.dp, 860.dp)),
        ) {
            window.minimumSize = java.awt.Dimension(420, 640)
            App(container)
        }
    }
}
