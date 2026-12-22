package com.camhub.app.ui.camera

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.ColorMatrix

/** True while the pictures below are brightened. Only what is shown changes, not what is saved. */
val LocalNightBoost = compositionLocalOf { false }

/** Lifts dark parts a lot; bright parts clip, which is fine in a night picture. */
internal val NightBoostMatrix = ColorMatrix(floatArrayOf(
    2.4f, 0f, 0f, 0f, 14f,
    0f, 2.4f, 0f, 0f, 14f,
    0f, 0f, 2.4f, 0f, 14f,
    0f, 0f, 0f, 1f, 0f,
))
