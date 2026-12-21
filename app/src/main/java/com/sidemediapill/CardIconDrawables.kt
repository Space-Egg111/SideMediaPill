package com.sidemediapill

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * Crisp vector-style geometric media transport icon drawable with live tint support.
 */
internal class TransportIconDrawable(
    var kind: Kind,
    var tintColor: Int
) : Drawable() {

    enum class Kind {
        PLAY,
        PAUSE,
        PREV,
        NEXT
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val ox = b.left.toFloat()
        val oy = b.top.toFloat()
        paint.color = tintColor

        when (kind) {
            Kind.PLAY -> {
                path.reset()
                path.moveTo(ox + w * 0.28f, oy + h * 0.16f)
                path.lineTo(ox + w * 0.84f, oy + h * 0.50f)
                path.lineTo(ox + w * 0.28f, oy + h * 0.84f)
                path.close()
                canvas.drawPath(path, paint)
            }

            Kind.PAUSE -> {
                val barW = w * 0.20f
                val top = oy + h * 0.18f
                val bottom = oy + h * 0.82f
                val rad = barW * 0.35f
                canvas.drawRoundRect(ox + w * 0.24f, top, ox + w * 0.24f + barW, bottom, rad, rad, paint)
                canvas.drawRoundRect(ox + w * 0.56f, top, ox + w * 0.56f + barW, bottom, rad, rad, paint)
            }

            Kind.PREV -> {
                val barW = w * 0.12f
                canvas.drawRoundRect(
                    ox + w * 0.18f,
                    oy + h * 0.22f,
                    ox + w * 0.18f + barW,
                    oy + h * 0.78f,
                    barW * 0.4f,
                    barW * 0.4f,
                    paint
                )
                path.reset()
                path.moveTo(ox + w * 0.80f, oy + h * 0.20f)
                path.lineTo(ox + w * 0.36f, oy + h * 0.50f)
                path.lineTo(ox + w * 0.80f, oy + h * 0.80f)
                path.close()
                canvas.drawPath(path, paint)
            }

            Kind.NEXT -> {
                val barW = w * 0.12f
                canvas.drawRoundRect(
                    ox + w * 0.70f,
                    oy + h * 0.22f,
                    ox + w * 0.70f + barW,
                    oy + h * 0.78f,
                    barW * 0.4f,
                    barW * 0.4f,
                    paint
                )
                path.reset()
                path.moveTo(ox + w * 0.20f, oy + h * 0.20f)
                path.lineTo(ox + w * 0.64f, oy + h * 0.50f)
                path.lineTo(ox + w * 0.20f, oy + h * 0.80f)
                path.close()
                canvas.drawPath(path, paint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Crisp vector icon drawable for the active audio output route chip.
 */
internal class OutputRouteIconDrawable(
    var kind: RouteKind,
    private val tintColor: Int
) : Drawable() {

    enum class RouteKind {
        PHONE,
        BLUETOOTH,
        USB,
        WIRED,
        CAST
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = tintColor
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = tintColor
    }
    private val path = Path()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val w = b.width().toFloat()
        val h = b.height().toFloat()
        val ox = b.left.toFloat()
        val oy = b.top.toFloat()
        strokePaint.strokeWidth = (minOf(w, h) * 0.12f).coerceAtLeast(1.5f)

        when (kind) {
            RouteKind.BLUETOOTH -> {
                path.reset()
                path.moveTo(ox + w * 0.30f, oy + h * 0.30f)
                path.lineTo(ox + w * 0.72f, oy + h * 0.68f)
                path.lineTo(ox + w * 0.50f, oy + h * 0.86f)
                path.lineTo(ox + w * 0.50f, oy + h * 0.14f)
                path.lineTo(ox + w * 0.72f, oy + h * 0.32f)
                path.lineTo(ox + w * 0.30f, oy + h * 0.70f)
                canvas.drawPath(path, strokePaint)
            }

            RouteKind.USB -> {
                canvas.drawLine(ox + w * 0.50f, oy + h * 0.16f, ox + w * 0.50f, oy + h * 0.84f, strokePaint)
                canvas.drawLine(ox + w * 0.34f, oy + h * 0.30f, ox + w * 0.50f, oy + h * 0.14f, strokePaint)
                canvas.drawLine(ox + w * 0.66f, oy + h * 0.30f, ox + w * 0.50f, oy + h * 0.14f, strokePaint)
                canvas.drawCircle(ox + w * 0.50f, oy + h * 0.84f, w * 0.11f, fillPaint)
                canvas.drawLine(ox + w * 0.50f, oy + h * 0.58f, ox + w * 0.24f, oy + h * 0.42f, strokePaint)
                canvas.drawLine(ox + w * 0.50f, oy + h * 0.48f, ox + w * 0.76f, oy + h * 0.34f, strokePaint)
            }

            RouteKind.WIRED -> {
                val arcRect = RectF(ox + w * 0.16f, oy + h * 0.16f, ox + w * 0.84f, oy + h * 0.84f)
                canvas.drawArc(arcRect, 180f, 180f, false, strokePaint)
                canvas.drawRoundRect(
                    RectF(ox + w * 0.14f, oy + h * 0.50f, ox + w * 0.32f, oy + h * 0.82f),
                    w * 0.08f,
                    w * 0.08f,
                    fillPaint
                )
                canvas.drawRoundRect(
                    RectF(ox + w * 0.68f, oy + h * 0.50f, ox + w * 0.86f, oy + h * 0.82f),
                    w * 0.08f,
                    w * 0.08f,
                    fillPaint
                )
            }

            RouteKind.CAST -> {
                canvas.drawRoundRect(
                    RectF(ox + w * 0.14f, oy + h * 0.18f, ox + w * 0.86f, oy + h * 0.74f),
                    w * 0.10f,
                    w * 0.10f,
                    strokePaint
                )
                canvas.drawCircle(ox + w * 0.24f, oy + h * 0.80f, w * 0.08f, fillPaint)
            }

            RouteKind.PHONE -> {
                canvas.drawRoundRect(
                    RectF(ox + w * 0.28f, oy + h * 0.12f, ox + w * 0.72f, oy + h * 0.88f),
                    w * 0.10f,
                    w * 0.10f,
                    strokePaint
                )
                canvas.drawLine(ox + w * 0.43f, oy + h * 0.76f, ox + w * 0.57f, oy + h * 0.76f, strokePaint)
            }
        }
    }

    override fun setAlpha(alpha: Int) {
        strokePaint.alpha = alpha
        fillPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        strokePaint.colorFilter = colorFilter
        fillPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
