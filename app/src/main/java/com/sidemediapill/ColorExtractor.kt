package com.sidemediapill

import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Color
import android.view.animation.AccelerateDecelerateInterpolator
import androidx.core.graphics.ColorUtils
import androidx.palette.graphics.Palette
import kotlin.math.max

/**
 * Extracts dynamic album-art swatches ([dominantColor], [vibrantAccent], and high-contrast
 * [onAccentColor]) using AndroidX Palette with lightness/contrast safeguards and caching.
 */
object ColorExtractor {

    data class ExtractedColors(
        val dominantColor: Int,
        val vibrantAccent: Int,
        val onAccentColor: Int
    )

    val DEFAULT_COLORS = ExtractedColors(
        dominantColor = 0xFF1F2433.toInt(),
        vibrantAccent = 0xFF9BB5FF.toInt(),
        onAccentColor = 0xFF0B1B3D.toInt()
    )

    private const val DARK_BASE_COLOR = 0xFF121216.toInt()
    private const val MAX_CACHE_ENTRIES = 12

    private val cache = object : LinkedHashMap<String, ExtractedColors>(MAX_CACHE_ENTRIES, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ExtractedColors>?): Boolean {
            return size > MAX_CACHE_ENTRIES
        }
    }

    fun extract(bitmap: Bitmap?, cacheHint: String? = null): ExtractedColors {
        if (bitmap == null || bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return DEFAULT_COLORS
        }

        val key = buildCacheKey(bitmap, cacheHint)
        synchronized(cache) {
            cache[key]?.let { return it }
        }

        val sampleBitmap = downscaleForPalette(bitmap)
        val palette = try {
            Palette.from(sampleBitmap)
                .maximumColorCount(16)
                .generate()
        } catch (_: Throwable) {
            null
        } finally {
            if (sampleBitmap !== bitmap) {
                sampleBitmap.recycle()
            }
        }

        if (palette == null) return DEFAULT_COLORS

        val rawDominant = palette.dominantSwatch?.rgb
            ?: palette.darkVibrantSwatch?.rgb
            ?: palette.darkMutedSwatch?.rgb
            ?: palette.mutedSwatch?.rgb
            ?: DEFAULT_COLORS.dominantColor

        val rawVibrant = palette.vibrantSwatch?.rgb
            ?: palette.lightVibrantSwatch?.rgb
            ?: palette.mutedSwatch?.rgb
            ?: palette.lightMutedSwatch?.rgb
            ?: palette.dominantSwatch?.rgb
            ?: DEFAULT_COLORS.vibrantAccent

        val dominant = normalizeDominant(rawDominant)
        val accent = ensureLegibleAccentOnDark(rawVibrant)
        val onAccent = pickHighContrastForeground(accent)

        val result = ExtractedColors(
            dominantColor = dominant,
            vibrantAccent = accent,
            onAccentColor = onAccent
        )
        synchronized(cache) {
            cache[key] = result
        }
        return result
    }

    fun fromAccentColor(rawAccent: Int): ExtractedColors {
        val dominant = normalizeDominant(rawAccent)
        val accent = ensureLegibleAccentOnDark(rawAccent)
        val onAccent = pickHighContrastForeground(accent)
        return ExtractedColors(
            dominantColor = dominant,
            vibrantAccent = accent,
            onAccentColor = onAccent
        )
    }

    fun blendOverDark(color: Int, ratio: Float, baseDark: Int = DARK_BASE_COLOR): Int {
        val opaqueSource = color or 0xFF000000.toInt()
        return ColorUtils.blendARGB(baseDark, opaqueSource, ratio.coerceIn(0f, 1f))
    }

    fun withAlpha(color: Int, alpha: Int): Int {
        return ColorUtils.setAlphaComponent(color, alpha.coerceIn(0, 255))
    }

    fun animateColor(
        fromColor: Int,
        toColor: Int,
        durationMs: Long = 350L,
        onUpdate: (Int) -> Unit
    ): ValueAnimator {
        return ValueAnimator.ofArgb(fromColor, toColor).apply {
            duration = durationMs
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                onUpdate(anim.animatedValue as Int)
            }
            start()
        }
    }

    private fun normalizeDominant(color: Int): Int {
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(color or 0xFF000000.toInt(), hsl)
        // Avoid overly washed-out white dominant colors overpowering dark surface blends
        if (hsl[2] > 0.65f) {
            hsl[2] = 0.50f
        }
        return ColorUtils.HSLToColor(hsl) or 0xFF000000.toInt()
    }

    private fun ensureLegibleAccentOnDark(color: Int): Int {
        val opaque = color or 0xFF000000.toInt()
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(opaque, hsl)

        // Ensure vibrant accent stands out cleanly against #121216 dark surfaces
        if (hsl[2] < 0.56f) {
            hsl[2] = if (hsl[1] < 0.12f) 0.78f else 0.60f
        } else if (hsl[2] > 0.84f && hsl[1] > 0.25f) {
            hsl[2] = 0.78f
        }
        if (hsl[1] in 0.12f..0.45f) {
            hsl[1] = max(hsl[1], 0.52f)
        }
        return ColorUtils.HSLToColor(hsl) or 0xFF000000.toInt()
    }

    private fun pickHighContrastForeground(backgroundColor: Int): Int {
        val darkInk = 0xFF101015.toInt()
        val lightInk = Color.WHITE
        val darkContrast = ColorUtils.calculateContrast(darkInk, backgroundColor)
        val lightContrast = ColorUtils.calculateContrast(lightInk, backgroundColor)
        return if (darkContrast >= lightContrast) darkInk else lightInk
    }

    private fun downscaleForPalette(bitmap: Bitmap): Bitmap {
        val maxDim = 64
        val w = bitmap.width
        val h = bitmap.height
        if (w <= maxDim && h <= maxDim) return bitmap
        val scale = maxDim.toFloat() / max(w, h).toFloat()
        val targetW = (w * scale).toInt().coerceAtLeast(1)
        val targetH = (h * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    private fun buildCacheKey(bitmap: Bitmap, hint: String?): String {
        val w = bitmap.width
        val h = bitmap.height
        var hash = w * 31 + h
        val stepX = max(1, w / 4)
        val stepY = max(1, h / 4)
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                hash = hash * 31 + bitmap.getPixel(x, y)
                x += stepX
            }
            y += stepY
        }
        return "${hint.orEmpty()}:$w:$h:$hash"
    }
}
