package com.sidemediapill

import android.content.Context
import android.widget.FrameLayout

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
