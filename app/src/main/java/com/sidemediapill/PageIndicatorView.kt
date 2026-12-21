package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.TypedValue
import android.view.View

/**
 * Compact pill-shaped page indicator dots shown at the bottom of stacked cards.
 */
internal class PageIndicatorView(context: Context) : View(context) {
    var pageCount: Int = 1
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    var currentPage: Int = 0
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var activeColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rect = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val dotSize = dpF(4.5f)
        val activeW = dpF(13f)
        val gap = dpF(5f)
        val totalW = if (pageCount <= 1) {
            0
        } else {
            (activeW + (pageCount - 1) * dotSize + (pageCount - 1) * gap).toInt() + dpF(4f).toInt()
        }
        setMeasuredDimension(resolveSize(totalW, widthMeasureSpec), resolveSize(dpF(8f).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (pageCount <= 1) return

        val dotSize = dpF(4.5f)
        val activeW = dpF(13f)
        val gap = dpF(5f)
        val totalW = activeW + (pageCount - 1) * dotSize + (pageCount - 1) * gap
        var x = (width - totalW) / 2f
        val cy = height / 2f
        val r = dotSize / 2f

        for (i in 0 until pageCount) {
            val w = if (i == currentPage) activeW else dotSize
            paint.color = if (i == currentPage) activeColor else 0x55FFFFFF
            rect.set(x, cy - r, x + w, cy + r)
            canvas.drawRoundRect(rect, r, r, paint)
            x += w + gap
        }
    }

    private fun dpF(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
}
