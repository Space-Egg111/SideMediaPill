package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.os.Build
import androidx.core.graphics.ColorUtils
import kotlin.math.roundToInt

/**
 * Resolves live Material 3 dynamic system colors directly from `android.R.color.system_*`
 * via [Context.getColor] so wallpaper palette updates take effect without restarting SystemUI,
 * and renders the 3-layer frosted glass surface (base frost + M3 tint + specular bevel rim).
 */
object Material3ThemeHelper {

    data class Material3Palette(
        val accent1_100: Int,
        val accent1_200: Int,
        val accent1_300: Int,
        val accent1_400: Int,
        val neutral1_900: Int,
        val neutral2_800: Int
    )

    private val FALLBACK_PALETTE = Material3Palette(
        accent1_100 = 0xFFDCE2FF.toInt(),
        accent1_200 = 0xFFB8C4FF.toInt(),
        accent1_300 = 0xFF8FA4FF.toInt(),
        accent1_400 = 0xFF5D76D6.toInt(),
        neutral1_900 = 0xFF1B1B1F.toInt(),
        neutral2_800 = 0xFF2F3036.toInt()
    )

    /**
     * Reads the live system Material 3 palette from [context].
     */
    fun getPalette(context: Context): Material3Palette {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return FALLBACK_PALETTE
        }
        return Material3Palette(
            accent1_100 = resolveSystemColor(
                context,
                android.R.color.system_accent1_100,
                FALLBACK_PALETTE.accent1_100
            ),
            accent1_200 = resolveSystemColor(
                context,
                android.R.color.system_accent1_200,
                FALLBACK_PALETTE.accent1_200
            ),
            accent1_300 = resolveSystemColor(
                context,
                android.R.color.system_accent1_300,
                FALLBACK_PALETTE.accent1_300
            ),
            accent1_400 = resolveSystemColor(
                context,
                android.R.color.system_accent1_400,
                FALLBACK_PALETTE.accent1_400
            ),
            neutral1_900 = resolveSystemColor(
                context,
                android.R.color.system_neutral1_900,
                FALLBACK_PALETTE.neutral1_900
            ),
            neutral2_800 = resolveSystemColor(
                context,
                android.R.color.system_neutral2_800,
                FALLBACK_PALETTE.neutral2_800
            )
        )
    }

    private fun resolveSystemColor(context: Context, resId: Int, fallback: Int): Int {
        return try {
            context.getColor(resId) or 0xFF000000.toInt()
        } catch (_: Throwable) {
            fallback
        }
    }

    /**
     * Computes a single-color frosted Material 3 glass fill (used by the collapsed status bar pill)
     * by compositing `system_neutral1_900` (~48% alpha) with `system_accent1_300`/`400` at
     * [tintStrengthPercent] (`14%–45%`). Falls back to `82%` opacity when cross-window blur is off.
     */
    fun computeGlassFill(
        palette: Material3Palette,
        tintStrengthPercent: Int,
        blurActive: Boolean,
        extraTintColor: Int? = null,
        extraTintRatio: Float = 0f
    ): Int {
        val clampedTint = tintStrengthPercent.coerceIn(
            PillPreferences.MIN_M3_TINT_STRENGTH,
            PillPreferences.MAX_M3_TINT_STRENGTH
        )
        val tintFraction = clampedTint / 100f

        val baseSurface = if (blurActive) {
            palette.neutral1_900
        } else {
            ColorUtils.blendARGB(palette.neutral1_900, palette.neutral2_800, 0.30f)
        }

        val baseAlpha = if (blurActive) 0.48f else 0.82f
        val accentColor = ColorUtils.blendARGB(palette.accent1_300, palette.accent1_400, 0.5f)

        val neutralLayer = ColorUtils.setAlphaComponent(baseSurface, (baseAlpha * 255f).roundToInt())
        val accentLayer = ColorUtils.setAlphaComponent(accentColor, (tintFraction * 255f).roundToInt())
        var composited = ColorUtils.compositeColors(accentLayer, neutralLayer)

        if (extraTintColor != null && extraTintRatio > 0.001f) {
            val existingAlpha = Color.alpha(composited)
            val tintedRgb = ColorUtils.blendARGB(
                composited or 0xFF000000.toInt(),
                extraTintColor or 0xFF000000.toInt(),
                extraTintRatio.coerceIn(0f, 1f)
            )
            composited = ColorUtils.setAlphaComponent(tintedRgb, existingAlpha)
        }

        return composited
    }

    /**
     * Computes the contrast backing color for the expanded card's `BackgroundBlurDrawable`:
     * blends `system_neutral1_900` (~46% alpha when blur is active, 82% fallback otherwise)
     * with `system_accent1_400` at [tintStrengthPercent] (`14%–45%`) so white text remains
     * crisp over bright screens.
     */
    fun computeExpandedGlassBaseColor(
        palette: Material3Palette,
        tintStrengthPercent: Int,
        blurActive: Boolean,
        extraTintColor: Int? = null,
        extraTintRatio: Float = 0f
    ): Int {
        val clampedTint = tintStrengthPercent.coerceIn(
            PillPreferences.MIN_M3_TINT_STRENGTH,
            PillPreferences.MAX_M3_TINT_STRENGTH
        )
        val tintFraction = clampedTint / 100f

        val baseSurface = if (blurActive) {
            palette.neutral1_900
        } else {
            ColorUtils.blendARGB(palette.neutral1_900, palette.neutral2_800, 0.30f)
        }
        val baseAlpha = if (blurActive) 0.46f else 0.82f

        val neutralLayer = ColorUtils.setAlphaComponent(baseSurface, (baseAlpha * 255f).roundToInt())
        val accentLayer = ColorUtils.setAlphaComponent(palette.accent1_400, (tintFraction * 255f).roundToInt())
        var composited = ColorUtils.compositeColors(accentLayer, neutralLayer)

        if (extraTintColor != null && extraTintRatio > 0.001f) {
            val existingAlpha = Color.alpha(composited)
            val tintedRgb = ColorUtils.blendARGB(
                composited or 0xFF000000.toInt(),
                extraTintColor or 0xFF000000.toInt(),
                extraTintRatio.coerceIn(0f, 1f)
            )
            composited = ColorUtils.setAlphaComponent(tintedRgb, existingAlpha)
        }

        return composited
    }

    /**
     * Computes the secondary action pill background color using `system_neutral2_800`
     * and `system_accent1_200` while maintaining high contrast for `system_neutral1_900` text.
     */
    fun secondaryActionFill(palette: Material3Palette): Int {
        return ColorUtils.blendARGB(palette.neutral2_800, palette.accent1_200, 0.80f)
    }

    /**
     * 3-layer frosted glass surface for the expanded card:
     * 1. Base Frost Layer: `system_neutral1_900` (~42% alpha when cross-window blur is enabled,
     *    or 82% fallback when disabled) + vertical light-scattering frost sheen (`#26FFFFFF` -> `#0DFFFFFF`).
     * 2. Material 3 Color Tint Layer: `system_accent1_300`/`400` at the configured tint strength (`14%–45%`),
     *    with optional subtle album-art blend and smooth interpolation to opaque dark when glass on media is off.
     */
    class FrostedGlassBackgroundDrawable(
        private val cornerRadiusPx: Float
    ) : Drawable() {

        private var baseScrimColor: Int = 0x6B1B1B1F
        private var tintOverlayColor: Int = 0x385D76D6
        private var frostSheenStrength: Float = 1f
        private var opaqueOverrideStrength: Float = 0f
        private var opaqueOverrideColor: Int = 0xFF14141A.toInt()
        private var lastHeight = -1
        private var shaderDirty = true

        private val rect = RectF()
        private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val opaquePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

        fun configure(
            palette: Material3Palette,
            tintStrengthPercent: Int,
            crossWindowBlurEnabled: Boolean,
            extraTintColor: Int? = null,
            extraTintRatio: Float = 0f,
            opaqueBlendFraction: Float = 0f,
            opaqueColor: Int = 0xFF14141A.toInt()
        ) {
            val clampedTint = tintStrengthPercent.coerceIn(
                PillPreferences.MIN_M3_TINT_STRENGTH,
                PillPreferences.MAX_M3_TINT_STRENGTH
            )
            val tintFraction = clampedTint / 100f

            // Layer 1: Base Frost (~42% neutral1_900 with live blur, 82% fallback if blur disabled)
            val baseAlpha = if (crossWindowBlurEnabled) 0x6B else 0xD1 // 42% vs 82%
            val baseRgb = if (crossWindowBlurEnabled) {
                palette.neutral1_900
            } else {
                ColorUtils.blendARGB(palette.neutral1_900, palette.neutral2_800, 0.25f)
            }
            baseScrimColor = ColorUtils.setAlphaComponent(baseRgb, baseAlpha)

            // Layer 2: Material 3 Color Tint (system_accent1_300 / system_accent1_400 at 14%–45%)
            var accentRgb = ColorUtils.blendARGB(palette.accent1_300, palette.accent1_400, 0.5f)
            if (extraTintColor != null && extraTintRatio > 0.001f) {
                accentRgb = ColorUtils.blendARGB(
                    accentRgb,
                    extraTintColor or 0xFF000000.toInt(),
                    extraTintRatio.coerceIn(0f, 1f)
                )
            }
            tintOverlayColor = ColorUtils.setAlphaComponent(accentRgb, (tintFraction * 255f).roundToInt())

            frostSheenStrength = (1f - opaqueBlendFraction.coerceIn(0f, 1f)) *
                if (crossWindowBlurEnabled) 1f else 0.45f
            opaqueOverrideStrength = opaqueBlendFraction.coerceIn(0f, 1f)
            opaqueOverrideColor = opaqueColor
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return

            rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())

            if (opaqueOverrideStrength < 0.999f) {
                // 1a. Neutral dark base scrim
                basePaint.color = baseScrimColor
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, basePaint)

                // 1b. Light-scattering frost gradient (#26FFFFFF top -> #0DFFFFFF bottom)
                if (frostSheenStrength > 0.01f) {
                    if (b.height() != lastHeight || shaderDirty) {
                        lastHeight = b.height()
                        shaderDirty = false
                        sheenPaint.shader = LinearGradient(
                            0f,
                            b.top.toFloat(),
                            0f,
                            b.bottom.toFloat(),
                            0x26FFFFFF,
                            0x0DFFFFFF,
                            Shader.TileMode.CLAMP
                        )
                    }
                    sheenPaint.alpha = (frostSheenStrength * 255f).roundToInt().coerceIn(0, 255)
                    canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, sheenPaint)
                }

                // 2. Material 3 accent tint overlay
                tintPaint.color = tintOverlayColor
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, tintPaint)
            }

            // Optional opaque override when "Frosted Glass on Media Card" is turned off
            if (opaqueOverrideStrength > 0.001f) {
                opaquePaint.color = ColorUtils.setAlphaComponent(
                    opaqueOverrideColor or 0xFF000000.toInt(),
                    (opaqueOverrideStrength * 255f).roundToInt().coerceIn(0, 255)
                )
                canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, opaquePaint)
            }
        }

        override fun setAlpha(alpha: Int) {
            basePaint.alpha = alpha
            tintPaint.alpha = alpha
            opaquePaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            basePaint.colorFilter = colorFilter
            sheenPaint.colorFilter = colorFilter
            tintPaint.colorFilter = colorFilter
            opaquePaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /**
     * Layer 3 (Beveled Glass Rim): 1.2dp vertical gradient stroke blending `#80FFFFFF` with
     * `system_accent1_100` at the top edge, fading to `#1FFFFFFF` at the bottom edge.
     */
    class SpecularGlassBorderDrawable(
        private var cornerRadiusPx: Float,
        private val strokeWidthPx: Float,
        accentColor: Int
    ) : Drawable() {

        private var accentColor: Int = accentColor or 0xFF000000.toInt()
        private var lastHeight = -1
        private var shaderDirty = true

        private val rect = RectF()
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokeWidthPx
        }

        fun setCornerRadius(radiusPx: Float) {
            if (cornerRadiusPx == radiusPx) return
            cornerRadiusPx = radiusPx
            invalidateSelf()
        }

        fun setAccentColor(color: Int) {
            val normalized = color or 0xFF000000.toInt()
            if (accentColor == normalized) return
            accentColor = normalized
            shaderDirty = true
            invalidateSelf()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return

            if (b.height() != lastHeight || shaderDirty) {
                lastHeight = b.height()
                shaderDirty = false
                val topAccent = ColorUtils.setAlphaComponent(accentColor, 0x80)
                val topColor = ColorUtils.blendARGB(0x80FFFFFF.toInt(), topAccent, 0.50f)
                val bottomColor = 0x1FFFFFFF
                strokePaint.shader = LinearGradient(
                    0f,
                    b.top.toFloat(),
                    0f,
                    b.bottom.toFloat(),
                    topColor,
                    bottomColor,
                    Shader.TileMode.CLAMP
                )
            }

            val halfStroke = strokeWidthPx * 0.5f
            rect.set(
                b.left + halfStroke,
                b.top + halfStroke,
                b.right - halfStroke,
                b.bottom - halfStroke
            )
            canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
        }

        override fun setAlpha(alpha: Int) {
            strokePaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            strokePaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
