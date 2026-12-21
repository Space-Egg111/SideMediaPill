package com.sidemediapill

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * Interactive Material 3 discrete brightness slider for multi-level camera torches.
 */
internal class TorchBrightnessSlider(context: Context) : View(context) {
    var maxLevel: Int = 1
        set(value) {
            val clamped = value.coerceAtLeast(1)
            if (field == clamped) return
            field = clamped
            level = level.coerceIn(1, field)
            invalidate()
        }

    var level: Int = 1
        set(value) {
            val clamped = value.coerceIn(1, maxLevel)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    var accentColor: Int = 0xFFFFB74D.toInt()
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var isDragging: Boolean = false
        private set

    var onLevelChangedListener: ((Int) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (maxLevel <= 1) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isDragging = true
                updateLevelFromX(event.x, initialDown = true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging) {
                    updateLevelFromX(event.x, initialDown = false)
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isDragging) {
                    updateLevelFromX(event.x, initialDown = false)
                    isDragging = false
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    private fun updateLevelFromX(rawX: Float, initialDown: Boolean) {
        val pad = dpF(8f)
        val usableW = (width - pad * 2f).coerceAtLeast(1f)
        val fraction = ((rawX - pad) / usableW).coerceIn(0f, 1f)
        val nextLevel = (1 + (fraction * (maxLevel - 1)).roundToInt()).coerceIn(1, maxLevel)
        if (nextLevel != level) {
            level = nextLevel
            HapticHelper.clockTick(this)
            onLevelChangedListener?.invoke(nextLevel)
        } else if (initialDown) {
            HapticHelper.clockTick(this)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val pad = dpF(8f)
        val trackH = dpF(8f)
        val cy = h * 0.5f
        val left = pad
        val right = (w - pad).coerceAtLeast(left + 1f)
        val radius = trackH * 0.5f

        rect.set(left, cy - trackH * 0.5f, right, cy + trackH * 0.5f)
        trackPaint.color = 0x38FFFFFF
        canvas.drawRoundRect(rect, radius, radius, trackPaint)

        val denom = (maxLevel - 1).coerceAtLeast(1).toFloat()
        val fraction = ((level - 1) / denom).coerceIn(0f, 1f)
        val activeX = left + (right - left) * fraction

        if (activeX > left) {
            rect.set(left, cy - trackH * 0.5f, activeX, cy + trackH * 0.5f)
            trackPaint.color = accentColor
            canvas.drawRoundRect(rect, radius, radius, trackPaint)
        }

        // Subtle step tick dots for discrete strength levels
        if (maxLevel in 2..12) {
            val dotR = dpF(1.4f)
            for (step in 1..maxLevel) {
                val stepFrac = (step - 1) / denom
                val dx = left + (right - left) * stepFrac
                thumbPaint.color = if (step <= level) 0x8018181B.toInt() else 0x55FFFFFF
                canvas.drawCircle(dx, cy, dotR, thumbPaint)
            }
        }

        val thumbR = if (isDragging) dpF(9f) else dpF(7.5f)
        thumbPaint.color = ColorExtractor.withAlpha(accentColor, 95)
        canvas.drawCircle(activeX, cy, thumbR + dpF(2.5f), thumbPaint)
        thumbPaint.color = Color.WHITE
        canvas.drawCircle(activeX, cy, thumbR, thumbPaint)
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
