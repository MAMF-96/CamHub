package com.camhub.app

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.window.ComposeViewport
import com.camhub.app.di.AppContainer
import com.camhub.app.ui.App
import kotlinx.browser.document

@OptIn(ExperimentalComposeUiApi::class)
fun main() {
    val container = AppContainer()
    document.getElementById("loading")?.remove()
    ComposeViewport(document.body!!) { App(container) }
}
