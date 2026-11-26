package com.sidemediapill

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Centralized SystemUI haptic feedback helper gated by the `haptic_feedback` preference.
 */
object HapticHelper {

    fun clockTick(view: View?) {
        if (!PillPreferences.current.hapticFeedback || view == null) return
        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    fun contextClick(view: View?) {
        if (!PillPreferences.current.hapticFeedback || view == null) return
        view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
    }

    fun toggle(view: View?, isOn: Boolean) {
        if (!PillPreferences.current.hapticFeedback || view == null) return
        val constant = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (isOn) HapticFeedbackConstants.TOGGLE_ON else HapticFeedbackConstants.TOGGLE_OFF
        } else {
            HapticFeedbackConstants.CONTEXT_CLICK
        }
        view.performHapticFeedback(constant)
    }
}
