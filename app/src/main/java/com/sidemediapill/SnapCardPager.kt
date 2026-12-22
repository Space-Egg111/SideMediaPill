package com.sidemediapill

import android.annotation.SuppressLint
import android.content.Context
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Horizontal snap pager constrained to `fixedHeightPx`, arbitrating smoothly between
 * child horizontal scrubbers (`requestDisallowInterceptTouchEvent`), vertical dismiss drags,
 * and page swipes.
 */
internal class SnapCardPager(
    context: Context,
    var fixedHeightPx: Int
) : ViewGroup(context) {

    var onPageSelectedListener: ((Int) -> Unit)? = null
    var onScrollFractionListener: ((Float) -> Unit)? = null

    var currentPage: Int = 0
        private set

    var isDragging: Boolean = false
        private set

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minFlingVel = ViewConfiguration.get(context).scaledMinimumFlingVelocity
    private val scroller = OverScroller(context)
    private var settling = false
    private var velocityTracker: VelocityTracker? = null
    private var lastX = 0f
    private var downX = 0f
    private var downY = 0f

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val childWSpec = MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY)
        val childHSpec = MeasureSpec.makeMeasureSpec(fixedHeightPx, MeasureSpec.EXACTLY)
        for (i in 0 until childCount) {
            getChildAt(i)?.measure(childWSpec, childHSpec)
        }
        setMeasuredDimension(w, fixedHeightPx)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val pageW = r - l
        val pageH = b - t
        for (i in 0 until childCount) {
            val child = getChildAt(i) ?: continue
            child.layout(i * pageW, 0, (i + 1) * pageW, pageH)
        }
        val targetX = currentPage * pageW
        if (scrollX != targetX && !isDragging && scroller.isFinished) {
            scrollTo(targetX, 0)
        }
    }

    fun setCurrentPage(index: Int, smooth: Boolean) {
        val clamped = index.coerceIn(0, (childCount - 1).coerceAtLeast(0))
        currentPage = clamped
        if (width <= 0) return
        val targetX = clamped * width
        if (smooth) {
            scroller.abortAnimation()
            val dx = targetX - scrollX
            settling = dx != 0
            scroller.startScroll(scrollX, 0, dx, 0, 260)
            postInvalidateOnAnimation()
        } else {
            scroller.abortAnimation()
            settling = false
            scrollTo(targetX, 0)
            onScrollFractionListener?.invoke(clamped.toFloat())
        }
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX, 0)
            if (width > 0) {
                onScrollFractionListener?.invoke(scrollX / width.toFloat())
            }
            postInvalidateOnAnimation()
        } else if (settling) {
            // Settle finished: snap to the exact page boundary and hand the pager
            // back full brightness (a mid-scroll parallax fade can otherwise stick).
            settling = false
            scrollTo(currentPage * width, 0)
            onScrollFractionListener?.invoke(currentPage.toFloat())
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (childCount <= 1) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.rawX
                downY = ev.rawY
                lastX = ev.rawX
                isDragging = false
                if (!scroller.isFinished) {
                    scroller.abortAnimation()
                }
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().apply { addMovement(ev) }
            }

            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(ev)
                val dx = ev.rawX - downX
                val dy = ev.rawY - downY
                if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
                    isDragging = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                velocityTracker?.recycle()
                velocityTracker = null
            }
        }
        return false
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (childCount <= 1 || width <= 0) return false
        velocityTracker = velocityTracker ?: VelocityTracker.obtain()
        velocityTracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                lastX = event.rawX
                settling = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val deltaX = lastX - event.rawX
                lastX = event.rawX
                val maxScroll = ((childCount - 1) * width).toFloat()
                val nextScroll = (scrollX + deltaX).coerceIn(0f, maxScroll)
                scrollTo(nextScroll.roundToInt(), 0)
                onScrollFractionListener?.invoke(nextScroll / width.toFloat())
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.computeCurrentVelocity(1000)
                val vx = velocityTracker?.xVelocity ?: 0f
                velocityTracker?.recycle()
                velocityTracker = null
                isDragging = false

                val prevPage = currentPage
                val targetPage = when {
                    vx < -minFlingVel * 2 -> (currentPage + 1).coerceAtMost(childCount - 1)
                    vx > minFlingVel * 2 -> (currentPage - 1).coerceAtLeast(0)
                    else -> ((scrollX + width * 0.5f) / width).toInt().coerceIn(0, childCount - 1)
                }
                if (targetPage != prevPage) {
                    HapticHelper.clockTick(this)
                }
                setCurrentPage(targetPage, smooth = true)
                onPageSelectedListener?.invoke(targetPage)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
