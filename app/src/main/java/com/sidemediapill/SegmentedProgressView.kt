package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View

/**
 * Renders either Android 16/17 `Notification.ProgressStyle` multi-color segments or
 * a standard smooth Material 3 determinate progress bar.
 */
internal class SegmentedProgressView(context: Context) : View(context) {
    var progress: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var progressMax: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var segments: List<LiveActivityManager.ProgressSegment> = emptyList()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barH = dpF(5f).coerceAtMost(h)
        val top = (h - barH) * 0.5f
        val bottom = top + barH
        val radius = barH * 0.5f
        val maxVal = progressMax.coerceAtLeast(1)
        val fraction = (progress.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)

        if (segments.isEmpty()) {
            paint.color = 0x38FFFFFF
            rect.set(0f, top, w, bottom)
            canvas.drawRoundRect(rect, radius, radius, paint)

            val fillW = (w * fraction).coerceAtLeast(if (fraction > 0f) barH else 0f)
            if (fillW > 0f) {
                paint.color = accentColor
                rect.set(0f, top, fillW, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)
            }
        } else {
            val totalLen = segments.sumOf { it.length.coerceAtLeast(1) }.toFloat().coerceAtLeast(1f)
            val gap = dpF(2.5f)
            val usableW = (w - gap * (segments.size - 1)).coerceAtLeast(1f)
            var curX = 0f
            var consumed = 0f
            val targetProgressLen = fraction * totalLen

            for (seg in segments) {
                val segLen = seg.length.coerceAtLeast(1).toFloat()
                val segW = usableW * (segLen / totalLen)
                val segColor = if (seg.color != 0) seg.color else accentColor

                // Unfilled track for this segment
                paint.color = ColorExtractor.withAlpha(segColor, 65)
                rect.set(curX, top, curX + segW, bottom)
                canvas.drawRoundRect(rect, radius, radius, paint)

                // Filled portion of this segment
                val segFillFrac = ((targetProgressLen - consumed) / segLen).coerceIn(0f, 1f)
                if (segFillFrac > 0f) {
                    paint.color = segColor
                    rect.set(curX, top, curX + segW * segFillFrac, bottom)
                    canvas.drawRoundRect(rect, radius, radius, paint)
                }
                consumed += segLen
                curX += segW + gap
            }
        }

        // Tracker dot
        val dotR = dpF(4.2f).coerceAtMost(h * 0.5f)
        val dotX = (w * fraction).coerceIn(dotR, (w - dotR).coerceAtLeast(dotR))
        thumbPaint.color = Color.WHITE
        canvas.drawCircle(dotX, h * 0.5f, dotR, thumbPaint)
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
