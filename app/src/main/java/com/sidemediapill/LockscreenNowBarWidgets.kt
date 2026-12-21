package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.TypedValue
import android.view.View
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.sin

internal class MaxWidthFrameLayout(context: Context) : FrameLayout(context) {
    var maxWidthPx: Int = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val cappedWidthSpec = if (maxWidthPx > 0) {
            val mode = MeasureSpec.getMode(widthMeasureSpec)
            val size = MeasureSpec.getSize(widthMeasureSpec)
            if (mode == MeasureSpec.UNSPECIFIED) {
                MeasureSpec.makeMeasureSpec(maxWidthPx, MeasureSpec.AT_MOST)
            } else {
                MeasureSpec.makeMeasureSpec(size.coerceAtMost(maxWidthPx), mode)
            }
        } else {
            widthMeasureSpec
        }
        super.onMeasure(cappedWidthSpec, heightMeasureSpec)
    }
}

internal class LockscreenEqualizerView(context: Context) : View(context) {

    var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var isPlaying: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            ensureLoop()
        }

    var waveSpeed: Float = PillPreferences.DEFAULT_WAVE_SPEED
        set(value) {
            field = value.coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
        }

    private var activeLevel = 0f
    private var timeSec = 0f
    private var lastUptimeMs = 0L
    private var loopScheduled = false

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val barRect = RectF()

    private val frameRunnable = object : Runnable {
        override fun run() {
            loopScheduled = false
            if (!isAttachedToWindow) return

            val now = SystemClock.uptimeMillis()
            val dtSec = if (lastUptimeMs == 0L) 0.016f else ((now - lastUptimeMs).coerceIn(1L, 64L)) / 1000f
            lastUptimeMs = now

            val target = if (isPlaying) 1f else 0f
            val diff = target - activeLevel
            if (abs(diff) > 0.005f) {
                val step = dtSec / 0.25f
                activeLevel = if (diff > 0f) (activeLevel + step).coerceAtMost(1f) else (activeLevel - step).coerceAtLeast(0f)
            } else {
                activeLevel = target
            }

            if (activeLevel > 0.005f) {
                timeSec += dtSec * waveSpeed * (0.4f + 0.6f * activeLevel)
            }
            invalidate()

            if (isPlaying || abs(target - activeLevel) > 0.005f) {
                scheduleNext()
            } else {
                lastUptimeMs = 0L
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        activeLevel = if (isPlaying) 1f else 0f
        ensureLoop()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(frameRunnable)
        loopScheduled = false
        lastUptimeMs = 0L
        super.onDetachedFromWindow()
    }

    private fun ensureLoop() {
        if (!isAttachedToWindow) return
        val target = if (isPlaying) 1f else 0f
        if ((isPlaying || abs(target - activeLevel) > 0.005f) && !loopScheduled) {
            if (lastUptimeMs == 0L) lastUptimeMs = SystemClock.uptimeMillis()
            scheduleNext()
        }
    }

    private fun scheduleNext() {
        if (loopScheduled) return
        loopScheduled = true
        postOnAnimation(frameRunnable)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val barCount = 3
        val barW = dpF(2.2f)
        val gap = ((w - barCount * barW) / (barCount - 1)).coerceAtLeast(dpF(1f))
        val radius = barW / 2f
        val minH = dpF(3f)
        val maxH = (h - dpF(1f)).coerceAtLeast(minH + 1f)

        val alpha = (170 + (85 * activeLevel).toInt()).coerceIn(0, 255)
        barPaint.color = ColorExtractor.withAlpha(accentColor, alpha)

        val phases = floatArrayOf(0f, 1.9f, 3.5f)
        val freqs = floatArrayOf(5.8f, 7.2f, 4.9f)
        val centerY = h / 2f

        for (i in 0 until barCount) {
            val left = i * (barW + gap)
            val norm = (sin(timeSec * freqs[i] + phases[i]) + 1f) * 0.5f
            val barH = minH + (maxH - minH) * norm * activeLevel
            barRect.set(left, centerY - barH / 2f, left + barW, centerY + barH / 2f)
            canvas.drawRoundRect(barRect, radius, radius, barPaint)
        }
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)
}
