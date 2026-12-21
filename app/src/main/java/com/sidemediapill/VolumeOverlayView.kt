package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import kotlin.math.roundToInt

/**
 * Sleek frosted vertical volume level pill overlay rendered during right-half vertical drags.
 */
internal class VolumeOverlayView(context: Context) : View(context) {

    var volumeFraction: Float = 0.5f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xD412141C.toInt()
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x55FFFFFF
    }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x33FFFFFF
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val corner = w * 0.5f
        val strokeW = dpF(1f).coerceAtLeast(1f)
        borderPaint.strokeWidth = strokeW

        rect.set(strokeW * 0.5f, strokeW * 0.5f, w - strokeW * 0.5f, h - strokeW * 0.5f)
        canvas.drawRoundRect(rect, corner, corner, bgPaint)
        canvas.drawRoundRect(rect, corner, corner, borderPaint)

        // Percentage label at bottom
        val pct = (volumeFraction * 100f).roundToInt().coerceIn(0, 100)
        textPaint.textSize = dpF(9.5f)
        val labelY = h - dpF(9f)
        canvas.drawText("$pct%", w * 0.5f, labelY, textPaint)

        // Vertical bar track
        val trackW = dpF(8f)
        val trackLeft = (w - trackW) * 0.5f
        val trackTop = dpF(12f)
        val trackBottom = (h - dpF(24f)).coerceAtLeast(trackTop + dpF(16f))
        val trackRadius = trackW * 0.5f

        rect.set(trackLeft, trackTop, trackLeft + trackW, trackBottom)
        canvas.drawRoundRect(rect, trackRadius, trackRadius, trackPaint)

        val fillH = (trackBottom - trackTop) * volumeFraction
        if (fillH > 0.5f) {
            fillPaint.color = accentColor
            rect.set(
                trackLeft,
                (trackBottom - fillH).coerceAtLeast(trackTop),
                trackLeft + trackW,
                trackBottom
            )
            canvas.drawRoundRect(rect, trackRadius, trackRadius, fillPaint)
        }
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
