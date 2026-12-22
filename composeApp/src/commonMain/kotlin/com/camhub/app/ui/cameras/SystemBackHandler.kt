package com.camhub.app.ui.cameras

import androidx.compose.runtime.Composable

/** Hardware / gesture back (Android); a no-op elsewhere, where the screen has its own back arrow. */
@Composable
expect fun SystemBackHandler(onBack: () -> Unit)
