package com.sidemediapill

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.Log
import android.view.View
import android.view.WindowManager
import java.lang.reflect.Method
import java.util.function.Consumer

/**
 * Shared frosted-glass blur engine for SideMediaPill.
 *
 * Centralizes the private-API reflection plumbing that used to be duplicated between
 * [ExpandedMediaCard] and [LockscreenNowBarController]:
 *
 *  - platform path: `ViewRootImpl.createBackgroundBlurDrawable()` plus
 *    `BlurDrawable.setBlurRadius` / `setColor` / `setCornerRadius` reflection
 *  - fallback path: `GradientDrawable` glass plus `View.setBackgroundBlurRadius`
 *  - cross-window blur enabled state and listener registration
 *
 * Callers keep ownership of their radius/color policy (media-visibility scaling on the
 * expanded card, the >= 60px floor on the lockscreen pill) and pass resolved values in;
 * the engine owns the mechanism and all per-target blur state.
 */
class GlassBlurEngine(
    private val context: Context,
    private val windowManager: WindowManager,
    private val scene: String
) {
    private var blurDrawable: Drawable? = null

    /** Gradient glass fallback. Writable so callers can prime a pre-attach backing drawable. */
    var fallbackDrawable: GradientDrawable? = null

    private var blurSetRadiusMethod: Method? = null
    private var blurSetColorMethod: Method? = null
    private var viewSetBackgroundBlurRadiusMethod: Method? = null
    private var usingPlatformBlurDrawable = false

    private var crossWindowBlurEnabled = false
    private var blurEnabledListener: Consumer<Boolean>? = null
    private var lastAppliedBlurRadius = -1
    private var lastAppliedFrostColor = 0

    /** Re-reads `WindowManager.isCrossWindowBlurEnabled` (false below Android 12 or on error). */
    fun refreshCrossWindowBlurEnabled() {
        crossWindowBlurEnabled = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            false
        } else {
            try {
                windowManager.isCrossWindowBlurEnabled
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** True when system blur is supported, currently enabled, and the caller wants a nonzero radius. */
    fun isBlurActive(configuredRadiusPx: Int): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            crossWindowBlurEnabled &&
            configuredRadiusPx > 0
    }

    /**
     * Attaches glass blur to [target]: the platform `BackgroundBlurDrawable` when the private
     * API is available, otherwise a [GradientDrawable] backing plus `View.setBackgroundBlurRadius`.
     *
     * @return true when the platform blur drawable was attached.
     */
    fun setup(
        target: View,
        blurRadiusPx: Int,
        frostColor: Int,
        cornerRadiusPx: Float
    ): Boolean {
        target.clipToOutline = true

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val viewRootImpl = View::class.java.getMethod("getViewRootImpl").invoke(target)
                if (viewRootImpl == null) {
                    Log.w(ModuleMain.TAG, "$scene: viewRootImpl was null; using gradient glass fallback")
                } else {
                    val createMethod = viewRootImpl.javaClass.getMethod("createBackgroundBlurDrawable")
                    val blur = createMethod.invoke(viewRootImpl) as? Drawable
                    if (blur == null) {
                        Log.w(ModuleMain.TAG, "$scene: createBackgroundBlurDrawable() returned null; using gradient glass fallback")
                    } else {
                        val setBlurRadius = blur.javaClass.getMethod("setBlurRadius", Int::class.javaPrimitiveType)
                        val setColor = blur.javaClass.getMethod("setColor", Int::class.javaPrimitiveType)
                        setBlurRadius.invoke(blur, blurRadiusPx)
                        invokeBlurCornerRadius(blur, cornerRadiusPx)
                        setColor.invoke(blur, frostColor)

                        blurDrawable = blur
                        fallbackDrawable = null
                        blurSetRadiusMethod = setBlurRadius
                        blurSetColorMethod = setColor
                        usingPlatformBlurDrawable = true
                        lastAppliedBlurRadius = blurRadiusPx
                        lastAppliedFrostColor = frostColor

                        target.background = blur
                        target.invalidate()
                        return true
                    }
                }
            } catch (t: Throwable) {
                Log.w(ModuleMain.TAG, "$scene: BackgroundBlurDrawable unavailable: ${t.message}")
            }
        }

        // Fallback when createBackgroundBlurDrawable() is unavailable
        usingPlatformBlurDrawable = false
        blurDrawable = null
        blurSetRadiusMethod = null
        blurSetColorMethod = null

        val fallback = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = cornerRadiusPx
            setColor(frostColor)
        }
        fallbackDrawable = fallback
        target.background = fallback

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val setBgBlurMethod = View::class.java.getMethod(
                    "setBackgroundBlurRadius",
                    Int::class.javaPrimitiveType
                )
                viewSetBackgroundBlurRadiusMethod = setBgBlurMethod
                setBgBlurMethod.invoke(target, blurRadiusPx)
            } catch (t: Throwable) {
                Log.w(ModuleMain.TAG, "$scene: setBackgroundBlurRadius fallback failed: ${t.message}")
            }
        }
        lastAppliedBlurRadius = blurRadiusPx
        lastAppliedFrostColor = frostColor
        return false
    }

    /**
     * Applies a new radius/frost color to the attached blur. No-op when nothing changed.
     */
    fun update(target: View, blurRadiusPx: Int, frostColor: Int) {
        val clamped = blurRadiusPx.coerceAtLeast(0)
        val radiusChanged = clamped != lastAppliedBlurRadius
        val colorChanged = frostColor != lastAppliedFrostColor
        if (!radiusChanged && !colorChanged) return

        val blur = blurDrawable
        if (usingPlatformBlurDrawable && blur != null) {
            try {
                if (radiusChanged) blurSetRadiusMethod?.invoke(blur, clamped)
                if (colorChanged) blurSetColorMethod?.invoke(blur, frostColor)
                blur.invalidateSelf()
                target.invalidate()
            } catch (t: Throwable) {
                Log.w(ModuleMain.TAG, "$scene: failed to update BackgroundBlurDrawable: ${t.message}")
            }
        } else {
            if (colorChanged) fallbackDrawable?.setColor(frostColor)
            if (radiusChanged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && target.isAttachedToWindow) {
                try {
                    val method = viewSetBackgroundBlurRadiusMethod ?: View::class.java.getMethod(
                        "setBackgroundBlurRadius",
                        Int::class.javaPrimitiveType
                    ).also { viewSetBackgroundBlurRadiusMethod = it }
                    method.invoke(target, clamped)
                } catch (t: Throwable) {
                    Log.w(ModuleMain.TAG, "$scene: failed to update setBackgroundBlurRadius: ${t.message}")
                }
            }
            target.invalidate()
        }

        lastAppliedBlurRadius = clamped
        lastAppliedFrostColor = frostColor
    }

    /** Updates the corner radius on whichever drawable is currently attached. */
    fun updateCornerRadius(cornerRadiusPx: Float) {
        fallbackDrawable?.cornerRadius = cornerRadiusPx
        blurDrawable?.let { invokeBlurCornerRadius(it, cornerRadiusPx) }
    }

    /** Keeps the attached drawables' bounds in sync with the target view size. */
    fun syncDrawableBounds(widthPx: Int, heightPx: Int) {
        if (widthPx <= 0 || heightPx <= 0) return
        blurDrawable?.let { blur ->
            blur.setBounds(0, 0, widthPx, heightPx)
            blur.invalidateSelf()
        }
        fallbackDrawable?.let { fallback ->
            fallback.setBounds(0, 0, widthPx, heightPx)
            fallback.invalidateSelf()
        }
    }

    /** Registers the system cross-window-blend listener; [onChanged] receives the new enabled state. */
    fun registerBlurEnabledListener(onChanged: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || blurEnabledListener != null) return
        try {
            val listener = Consumer<Boolean> { enabled ->
                crossWindowBlurEnabled = enabled
                onChanged(enabled)
            }
            blurEnabledListener = listener
            windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, listener)
        } catch (_: Throwable) {
            blurEnabledListener = null
        }
    }

    fun unregisterBlurEnabledListener() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val listener = blurEnabledListener ?: return
        try {
            windowManager.removeCrossWindowBlurEnabledListener(listener)
        } catch (_: Throwable) {
        } finally {
            blurEnabledListener = null
        }
    }

    /** Resets all blur state (callers should also drop their own glass view references). */
    fun clear() {
        blurDrawable = null
        fallbackDrawable = null
        blurSetRadiusMethod = null
        blurSetColorMethod = null
        viewSetBackgroundBlurRadiusMethod = null
        usingPlatformBlurDrawable = false
        lastAppliedBlurRadius = -1
        lastAppliedFrostColor = 0
    }

    private fun invokeBlurCornerRadius(blurDrawable: Drawable, cornerRadiusPx: Float) {
        try {
            blurDrawable.javaClass
                .getMethod("setCornerRadius", Float::class.javaPrimitiveType)
                .invoke(blurDrawable, cornerRadiusPx)
        } catch (t: Throwable) {
            try {
                blurDrawable.javaClass.getMethod(
                    "setCornerRadius",
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType,
                    Float::class.javaPrimitiveType
                ).invoke(blurDrawable, cornerRadiusPx, cornerRadiusPx, cornerRadiusPx, cornerRadiusPx)
            } catch (t2: Throwable) {
                Log.w(ModuleMain.TAG, "$scene: failed to invoke setCornerRadius on BackgroundBlurDrawable: ${t2.message}")
            }
        }
    }
}