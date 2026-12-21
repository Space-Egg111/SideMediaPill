package com.sidemediapill

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Central animation budget gate. Infinite ambient animations (card glow / aurora drift,
 * equalizer bars, wave seekbar, top-bar shimmer, vinyl spin) pause while the device is in
 * power-save mode or the battery is low and not charging, then resume automatically.
 *
 * [install] must be called once with a SystemUI context; animated views register a
 * listener while attached so they restart their loops when the budget reopens.
 */
object AnimationPolicy {

    private const val BATTERY_LOW_THRESHOLD = 15

    private val installed = AtomicBoolean(false)
    private val listeners = CopyOnWriteArrayList<(Boolean) -> Unit>()

    @Volatile
    var animationsEnabled: Boolean = true
        private set

    fun install(context: Context) {
        if (!installed.compareAndSet(false, true)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val ctx = context ?: return
                refresh(ctx)
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
        } catch (t: Throwable) {
            Reflect.warnOnce("animationPolicy.install", "Battery receiver registration failed: ${t.message}")
        }
        refresh(context)
    }

    fun register(listener: (Boolean) -> Unit) {
        listeners.add(listener)
    }

    fun unregister(listener: (Boolean) -> Unit) {
        listeners.remove(listener)
    }

    fun refresh(context: Context) {
        val enabled = computeEnabled(context)
        if (enabled == animationsEnabled) return
        animationsEnabled = enabled
        for (listener in listeners) {
            try {
                listener(enabled)
            } catch (_: Throwable) {
            }
        }
    }

    private fun computeEnabled(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (powerManager?.isPowerSaveMode == true) return false

        val sticky = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Throwable) {
            null
        } ?: return true
        val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0) return true
        val percent = level * 100 / scale
        if (percent > BATTERY_LOW_THRESHOLD) return true
        val status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        return status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
    }
}