package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * Subtle vinyl record groove & spindle overlay rendered over the circular cover art in `vinyl_art` mode.
 */
internal class VinylOverlayView(context: Context) : View(context) {
    private val groovePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x3AFFFFFF
    }
    private val spindleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCCFFFFFF.toInt()
    }
    private val spindleHolePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xE6121216.toInt()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy)
        if (r <= 0f) return

        groovePaint.strokeWidth = r * 0.03f
        canvas.drawCircle(cx, cy, r * 0.84f, groovePaint)
        canvas.drawCircle(cx, cy, r * 0.66f, groovePaint)

        spindleRingPaint.strokeWidth = r * 0.055f
        canvas.drawCircle(cx, cy, r * 0.22f, spindleRingPaint)
        canvas.drawCircle(cx, cy, r * 0.15f, spindleHolePaint)
    }
}
