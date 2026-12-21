package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.widget.LinearLayout

/**
 * Rounded pill background supporting animated dynamic fill, a 1dp gradient border
 * tinted with `vibrantAccent`, and a subtle stacked card rim when 2+ activities are active.
 */
internal class PillBackgroundDrawable(
    private var cornerRadiusPx: Float,
    private val strokeWidthPx: Float
) : Drawable() {

    private var fillColor: Int = 0xEA161820.toInt()
    private var borderAccentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
    private var stackFillColor: Int = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)
    private var stackCount: Int = 1
    private var lastBoundsW = -1
    private var lastBoundsH = -1
    private var shaderDirty = true

    private val rect = RectF()
    private val stackRect = RectF()
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }
    private val stackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val stackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
    }

    fun setCornerRadius(radiusPx: Float) {
        if (cornerRadiusPx == radiusPx) return
        cornerRadiusPx = radiusPx
        invalidateSelf()
    }

    fun setStackCount(count: Int) {
        val normalized = count.coerceAtLeast(1)
        if (stackCount == normalized) return
        stackCount = normalized
        shaderDirty = true
        invalidateSelf()
    }

    fun setColors(
        fill: Int,
        borderAccent: Int,
        stackFill: Int = ColorExtractor.withAlpha(0xFF101016.toInt(), 185)
    ) {
        var changed = false
        if (fillColor != fill) {
            fillColor = fill
            changed = true
        }
        if (borderAccentColor != borderAccent) {
            borderAccentColor = borderAccent
            shaderDirty = true
            changed = true
        }
        if (stackFillColor != stackFill) {
            stackFillColor = stackFill
            changed = true
        }
        if (changed) invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return

        val stackOffset = if (stackCount >= 2) strokeWidthPx * 3.2f else 0f
        val frontRight = (b.right - stackOffset - strokeWidthPx * 0.5f).coerceAtLeast(b.left + 4f)

        if (b.width() != lastBoundsW || b.height() != lastBoundsH || shaderDirty) {
            lastBoundsW = b.width()
            lastBoundsH = b.height()
            shaderDirty = false
            strokePaint.shader = LinearGradient(
                b.left.toFloat(),
                b.top.toFloat(),
                frontRight,
                b.bottom.toFloat(),
                intArrayOf(
                    ColorExtractor.withAlpha(borderAccentColor, 185),
                    ColorExtractor.withAlpha(borderAccentColor, 55),
                    ColorExtractor.withAlpha(borderAccentColor, 145)
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        if (stackCount >= 2) {
            val halfStroke = strokeWidthPx * 0.5f
            val insetY = strokeWidthPx * 1.4f
            stackRect.set(
                b.left + stackOffset * 1.2f,
                b.top + insetY,
                b.right - halfStroke,
                b.bottom - insetY
            )
            stackFillPaint.color = stackFillColor
            stackStrokePaint.color = ColorExtractor.withAlpha(borderAccentColor, 115)
            canvas.drawRoundRect(stackRect, cornerRadiusPx, cornerRadiusPx, stackFillPaint)
            canvas.drawRoundRect(stackRect, cornerRadiusPx, cornerRadiusPx, stackStrokePaint)
        }

        val halfStroke = strokeWidthPx * 0.5f
        rect.set(
            b.left + halfStroke,
            b.top + halfStroke,
            frontRight,
            b.bottom - halfStroke
        )

        fillPaint.color = fillColor
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, fillPaint)
        canvas.drawRoundRect(rect, cornerRadiusPx, cornerRadiusPx, strokePaint)
    }

    override fun setAlpha(alpha: Int) {
        fillPaint.alpha = alpha
        strokePaint.alpha = alpha
        stackFillPaint.alpha = alpha
        stackStrokePaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        strokePaint.colorFilter = colorFilter
        stackFillPaint.colorFilter = colorFilter
        stackStrokePaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

internal class MaxWidthLinearLayout(context: Context) : LinearLayout(context) {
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
