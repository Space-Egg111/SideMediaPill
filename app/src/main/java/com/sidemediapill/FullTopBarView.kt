package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Full-width status bar capsule background supporting animated fill, gradient accent border,
 * and a seamless bottom progress line clipped to the rounded capsule contour (including
 * Android 16/17 `ProgressStyle` multi-color segments). Zero allocations in [draw].
 */
internal class FullBarCapsuleDrawable(
    private val strokeWidthPx: Float,
    private val progressHeightPx: Float
) : Drawable() {

    private var fillColor: Int = 0xEB101218.toInt()
    private var borderAccentColor: Int = 0x55FFFFFF
    private var progressAccentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var progressFraction: Float = 0f
    private var showProgress: Boolean = false
    private var segments: List<LiveActivityManager.ProgressSegment> = emptyList()
    private var isIdle: Boolean = true

    private var lastBoundsW = -1
    private var lastBoundsH = -1
    private var shaderDirty = true

    private val rect = RectF()
    private val segRect = RectF()
    private val clipPath = Path()
    private val shimmerMatrix = Matrix()
    private var shimmerPhase = 0f
    private var shimmerActive = false
    private var shimmerShader: LinearGradient? = null

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val shimmerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx * 1.4f
    }
    private val progressTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x26FFFFFF
    }
    private val progressFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    fun setColors(fill: Int, borderAccent: Int, progressAccent: Int, idle: Boolean) {
        var changed = false
        if (fillColor != fill) {
            fillColor = fill
            changed = true
        }
        if (borderAccentColor != borderAccent || isIdle != idle) {
            borderAccentColor = borderAccent
            isIdle = idle
            shaderDirty = true
            changed = true
        }
        if (progressAccentColor != progressAccent) {
            progressAccentColor = progressAccent
            changed = true
        }
        if (changed) invalidateSelf()
    }

    fun setShimmer(active: Boolean, phase: Float) {
        val wrapped = ((phase % 1f) + 1f) % 1f
        if (shimmerActive == active && shimmerPhase == wrapped) return
        shimmerActive = active
        shimmerPhase = wrapped
        invalidateSelf()
    }

    fun setProgress(
        visible: Boolean,
        fraction: Float,
        progressSegments: List<LiveActivityManager.ProgressSegment> = emptyList()
    ) {
        val clamped = fraction.coerceIn(0f, 1f)
        if (showProgress == visible &&
            progressFraction == clamped &&
            segments == progressSegments
        ) {
            return
        }
        showProgress = visible
        progressFraction = clamped
        segments = progressSegments
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val halfStroke = strokeWidthPx * 0.5f
        rect.set(
            b.left + halfStroke,
            b.top + halfStroke,
            b.right - halfStroke,
            b.bottom - halfStroke
        )
        val cornerRadius = rect.height() * 0.5f

        if (b.width() != lastBoundsW || b.height() != lastBoundsH || shaderDirty) {
            lastBoundsW = b.width()
            lastBoundsH = b.height()
            shaderDirty = false
            clipPath.reset()
            clipPath.addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW)
            val startAlpha = if (isIdle) 90 else 190
            val midAlpha = if (isIdle) 32 else 65
            val endAlpha = if (isIdle) 72 else 155
            strokePaint.shader = LinearGradient(
                rect.left,
                rect.top,
                rect.right,
                rect.bottom,
                intArrayOf(
                    ColorExtractor.withAlpha(borderAccentColor, startAlpha),
                    ColorExtractor.withAlpha(borderAccentColor, midAlpha),
                    ColorExtractor.withAlpha(borderAccentColor, endAlpha)
                ),
                SHADER_STOPS,
                Shader.TileMode.CLAMP
            )
            val span = (rect.width() * 0.28f).coerceAtLeast(32f)
            shimmerShader = LinearGradient(
                0f,
                0f,
                span,
                0f,
                intArrayOf(
                    Color.TRANSPARENT,
                    ColorExtractor.withAlpha(borderAccentColor, 220),
                    ColorExtractor.withAlpha(Color.WHITE, 190),
                    ColorExtractor.withAlpha(borderAccentColor, 220),
                    Color.TRANSPARENT
                ),
                SHIMMER_STOPS,
                Shader.TileMode.CLAMP
            )
        }

        fillPaint.color = fillColor
        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, fillPaint)

        if (showProgress) {
            val barTop = rect.bottom - progressHeightPx
            val saveCount = canvas.save()
            canvas.clipPath(clipPath)
            if (segments.isEmpty()) {
                canvas.drawRect(rect.left, barTop, rect.right, rect.bottom, progressTrackPaint)
                val fillRight = rect.left + rect.width() * progressFraction
                if (fillRight > rect.left + 0.5f) {
                    progressFillPaint.color = progressAccentColor
                    canvas.drawRect(rect.left, barTop, fillRight, rect.bottom, progressFillPaint)
                }
            } else {
                var totalLen = 0f
                for (i in segments.indices) {
                    totalLen += segments[i].length.coerceAtLeast(1)
                }
                totalLen = totalLen.coerceAtLeast(1f)
                val gapPx = strokeWidthPx * 2f
                val usableW = (rect.width() - gapPx * (segments.size - 1)).coerceAtLeast(1f)
                val targetLen = progressFraction * totalLen
                var curX = rect.left
                var consumed = 0f

                for (i in segments.indices) {
                    val seg = segments[i]
                    val segLen = seg.length.coerceAtLeast(1).toFloat()
                    val segW = usableW * (segLen / totalLen)
                    val segColor = if (seg.color != 0) seg.color else progressAccentColor

                    progressFillPaint.color = ColorExtractor.withAlpha(segColor, 72)
                    segRect.set(curX, barTop, curX + segW, rect.bottom)
                    canvas.drawRect(segRect, progressFillPaint)

                    val segFillFrac = ((targetLen - consumed) / segLen).coerceIn(0f, 1f)
                    if (segFillFrac > 0f) {
                        progressFillPaint.color = segColor
                        segRect.set(curX, barTop, curX + segW * segFillFrac, rect.bottom)
                        canvas.drawRect(segRect, progressFillPaint)
                    }
                    consumed += segLen
                    curX += segW + gapPx
                }
            }
            canvas.restoreToCount(saveCount)
        }

        canvas.drawRoundRect(rect, cornerRadius, cornerRadius, strokePaint)
        if (shimmerActive) {
            val sShader = shimmerShader
            if (sShader != null) {
                val span = (rect.width() * 0.28f).coerceAtLeast(32f)
                val tx = rect.left - span + (rect.width() + span * 2f) * shimmerPhase
                shimmerMatrix.setTranslate(tx, 0f)
                sShader.setLocalMatrix(shimmerMatrix)
                shimmerPaint.shader = sShader
                canvas.drawRoundRect(rect, cornerRadius, cornerRadius, shimmerPaint)
                shimmerPaint.shader = null
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        shimmerPaint.alpha = alpha
        progressTrackPaint.alpha = alpha
        progressFillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        shimmerPaint.colorFilter = colorFilter
        progressTrackPaint.colorFilter = colorFilter
        progressFillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    private companion object {
        val SHADER_STOPS = floatArrayOf(0f, 0.5f, 1f)
        val SHIMMER_STOPS = floatArrayOf(0f, 0.3f, 0.5f, 0.7f, 1f)
    }
}

/**
 * Compact interactive pill dots + optional overflow badge for switching between multiple
 * stacked live activities directly from the full top bar.
 */
internal class StackDotsView(context: Context) : View(context) {

    var count: Int = 0
        set(value) {
            val normalized = value.coerceAtLeast(0)
            if (field == normalized) return
            field = normalized
            requestLayout()
            invalidate()
        }

    var selectedIndex: Int = 0
        set(value) {
            val normalized = value.coerceAtLeast(0)
            if (field == normalized) return
            field = normalized
            invalidate()
        }

    var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (count <= 1) {
            setMeasuredDimension(0, 0)
            return
        }
        val dotSize = dpF(3.8f)
        val activeW = dpF(9.5f)
        val gap = dpF(3f)
        val visibleDots = count.coerceAtMost(MAX_VISIBLE_DOTS)
        val overflow = (count - MAX_VISIBLE_DOTS).coerceAtLeast(0)
        var totalW = activeW + (visibleDots - 1) * (dotSize + gap) + dpF(4f)
        if (overflow > 0) {
            textPaint.textSize = dpF(8.5f)
            totalW += gap + textPaint.measureText("+$overflow")
        }
        val h = dpF(16f).roundToInt()
        setMeasuredDimension(
            resolveSize(totalW.roundToInt(), widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (count <= 1) return

        val dotSize = dpF(3.8f)
        val activeW = dpF(9.5f)
        val gap = dpF(3f)
        val visibleDots = count.coerceAtMost(MAX_VISIBLE_DOTS)
        val overflow = (count - MAX_VISIBLE_DOTS).coerceAtLeast(0)
        val activeDot = selectedIndex.coerceIn(0, visibleDots - 1)

        var x = dpF(2f)
        val cy = height * 0.5f
        val r = dotSize * 0.5f
        for (i in 0 until visibleDots) {
            val w = if (i == activeDot) activeW else dotSize
            paint.color = if (i == activeDot) accentColor else 0x66FFFFFF
            rect.set(x, cy - r, x + w, cy + r)
            canvas.drawRoundRect(rect, r, r, paint)
            x += w + gap
        }

        if (overflow > 0) {
            textPaint.textSize = dpF(8.5f)
            val baseline = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText("+$overflow", x, baseline, textPaint)
        }
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private companion object {
        const val MAX_VISIBLE_DOTS = 4
    }
}

/**
 * Computes safe left/right wing bounds and capsule vertical alignment inside `PhoneStatusBarView`
 * so the Full Top-Bar capsule never renders text behind a selfie camera punch-hole cutout.
 */
internal object FullBarCutoutHelper {

    data class CutoutMetrics(
        val gapLeftPx: Int,
        val gapRightPx: Int,
        val cutoutCenterYPx: Int?
    )

    fun resolveTopCutoutMetrics(statusBarView: View, minGapPx: Int, extraPaddingPx: Int): CutoutMetrics {
        val barWidth = statusBarView.width
        if (barWidth <= 0) {
            return CutoutMetrics(0, 0, null)
        }

        val windowCutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            statusBarView.rootWindowInsets?.displayCutout
        } else {
            null
        }
        val useWindowCoords = windowCutout != null
        val cutout = windowCutout ?: if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            statusBarView.display?.cutout
        } else {
            null
        }

        val rects = if (cutout != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            cutout.boundingRects
        } else {
            emptyList()
        }

        val loc = IntArray(2)
        if (useWindowCoords) {
            statusBarView.getLocationInWindow(loc)
        } else {
            statusBarView.getLocationOnScreen(loc)
        }
        val barLeft = loc[0]
        val barTop = loc[1]
        val barHeight = statusBarView.height
        val barBottom = barTop + barHeight

        // Pick the cutout rect that intersects the status bar vertically and lies closest to center
        val topRect = rects
            .filter { !it.isEmpty && it.bottom > barTop && it.top < barBottom }
            .minByOrNull { r ->
                val center = (r.left + r.right) / 2
                abs(center - (barLeft + barWidth / 2))
            }

        if (topRect == null) {
            val mid = barWidth / 2
            val half = minGapPx / 2
            return CutoutMetrics(mid - half, mid + half, null)
        }

        val localLeft = (topRect.left - barLeft - extraPaddingPx).coerceIn(0, barWidth)
        val localRight = (topRect.right - barLeft + extraPaddingPx).coerceIn(localLeft, barWidth)

        // DisplayCutout.boundingRects anchors top cutouts to y=0, which biases rect.centerY()
        // upward for floating punch-hole cameras. Use cutoutPath contour bounds on API 31+ when
        // available and detached from the top bezel; otherwise fall back to status-bar center.
        var localCenterY: Int? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cutout != null) {
            val path = cutout.cutoutPath
            if (path != null && !path.isEmpty) {
                val expandedTop = RectF(
                    topRect.left - 2f,
                    topRect.top - 2f,
                    topRect.right + 2f,
                    topRect.bottom + 2f
                )
                val pm = PathMeasure(path, false)
                val tmpPath = Path()
                val tmpRect = RectF()
                var bestDist = Float.MAX_VALUE
                var bestArea = -1f
                var bestRect: RectF? = null
                do {
                    val len = pm.length
                    if (len > 0f) {
                        tmpPath.reset()
                        if (pm.getSegment(0f, len, tmpPath, true)) {
                            tmpPath.computeBounds(tmpRect, true)
                            if (!tmpRect.isEmpty && RectF.intersects(tmpRect, expandedTop)) {
                                val dist = abs(tmpRect.centerX() - topRect.centerX())
                                val area = tmpRect.width() * tmpRect.height()
                                if (dist < bestDist || (dist == bestDist && area > bestArea)) {
                                    bestDist = dist
                                    bestArea = area
                                    bestRect = RectF(tmpRect)
                                }
                            }
                        }
                    }
                } while (pm.nextContour())

                if (bestRect != null && bestRect.top > 1f) {
                    localCenterY = (bestRect.centerY() - barTop).roundToInt().coerceIn(0, barHeight)
                }
            }
        }
        return CutoutMetrics(localLeft, localRight, localCenterY)
    }
}
