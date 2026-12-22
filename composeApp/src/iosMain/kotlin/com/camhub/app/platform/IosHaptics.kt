package com.camhub.app.platform

import platform.UIKit.UIImpactFeedbackGenerator
import platform.UIKit.UIImpactFeedbackStyle
import platform.UIKit.UINotificationFeedbackGenerator
import platform.UIKit.UINotificationFeedbackType

class IosHaptics : HapticFeedback {
    private val light = UIImpactFeedbackGenerator(UIImpactFeedbackStyle.UIImpactFeedbackStyleLight)
    private val notify = UINotificationFeedbackGenerator()
    override fun tick() { light.prepare(); light.impactOccurred() }
    override fun success() = notify.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeSuccess)
    override fun error() = notify.notificationOccurred(UINotificationFeedbackType.UINotificationFeedbackTypeError)
}
