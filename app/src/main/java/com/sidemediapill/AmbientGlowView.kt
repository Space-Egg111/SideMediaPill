package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.max
import kotlin.math.sin

/**
 * Draws either a slow breathing radial color-glow (`AMBIENT_PULSE`) or a subtle
 * top-edge `vibrantAccent` glow (`SOLID_DARK_TOP_EDGE`).
 */
internal class AmbientGlowView(context: Context) : View(context) {

    enum class Mode {
        AMBIENT_PULSE,
        SOLID_DARK_TOP_EDGE
    }

    var mode: Mode = Mode.AMBIENT_PULSE
        set(value) {
            if (field == value) return
            field = value
            ensureLoop()
            invalidate()
        }

    var dominantColor: Int = ColorExtractor.DEFAULT_COLORS.dominantColor
        set(value) {
            if (field == value) return
            field = value
            dominantShader = null
            topEdgeShader = null
            invalidate()
        }

    var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            accentShader = null
            topEdgeShader = null
            invalidate()
        }

    var isPlaying: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            ensureLoop()
        }

    private var pulseTimeSec = 0f
    private var lastUptimeMs = 0L
    private var loopScheduled = false

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shaderMatrix = Matrix()
    private var dominantShader: RadialGradient? = null
    private var accentShader: RadialGradient? = null
    private var topEdgeShader: RadialGradient? = null
    private var topEdgeW = 0f
    private var topEdgeH = 0f

    private val frameRunnable = object : Runnable {
        override fun run() {
            loopScheduled = false
            if (!isAttachedToWindow) return

            val now = SystemClock.uptimeMillis()
            val dt = if (lastUptimeMs == 0L) 0.016f else ((now - lastUptimeMs).coerceIn(1L, 64L)) / 1000f
            lastUptimeMs = now

            if (isPlaying && mode == Mode.AMBIENT_PULSE) {
                pulseTimeSec = (pulseTimeSec + dt) % (2f * PI.toFloat() * 100f)
                invalidate()
                scheduleNext()
            } else {
                lastUptimeMs = 0L
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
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
        if (isPlaying && mode == Mode.AMBIENT_PULSE && visibility == VISIBLE && !loopScheduled) {
            if (lastUptimeMs == 0L) {
                lastUptimeMs = SystemClock.uptimeMillis()
            }
            scheduleNext()
        }
    }

    private fun scheduleNext() {
        if (loopScheduled) return
        loopScheduled = true
        postOnAnimation(frameRunnable)
    }

    private fun ensureTopEdgeShader(w: Float, h: Float): RadialGradient {
        val existing = topEdgeShader
        if (existing != null && topEdgeW == w && topEdgeH == h) return existing
        val radius = max(w, h) * 0.72f
        return RadialGradient(
            w * 0.5f,
            -h * 0.18f,
            radius,
            intArrayOf(
                ColorExtractor.withAlpha(accentColor, 62),
                ColorExtractor.withAlpha(dominantColor, 24),
                Color.TRANSPARENT
            ),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        ).also {
            topEdgeShader = it
            topEdgeW = w
            topEdgeH = h
        }
    }

    private fun ensureDominantShader(): RadialGradient =
        dominantShader ?: RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(ColorExtractor.withAlpha(dominantColor, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        ).also { dominantShader = it }

    private fun ensureAccentShader(): RadialGradient =
        accentShader ?: RadialGradient(
            0f,
            0f,
            1f,
            intArrayOf(ColorExtractor.withAlpha(accentColor, 255), Color.TRANSPARENT),
            null,
            Shader.TileMode.CLAMP
        ).also { accentShader = it }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        if (mode == Mode.SOLID_DARK_TOP_EDGE) {
            glowPaint.alpha = 255
            glowPaint.shader = ensureTopEdgeShader(w, h)
            canvas.drawRect(0f, 0f, w, h, glowPaint)
            glowPaint.shader = null
            return
        }

        val domShader = ensureDominantShader()
        val accShader = ensureAccentShader()

        val breathA = (sin(pulseTimeSec * 1.15f) + 1f) * 0.5f
        val breathB = (sin(pulseTimeSec * 0.85f + 1.9f) + 1f) * 0.5f

        val domAlpha = (70 + (55 * breathA).toInt()).coerceIn(0, 255)
        val domRadius = max(w, h) * (0.62f + 0.14f * breathA)
        shaderMatrix.setScale(domRadius, domRadius)
        shaderMatrix.postTranslate(w * (0.24f + 0.08f * breathA), h * 0.35f)
        domShader.setLocalMatrix(shaderMatrix)
        glowPaint.alpha = domAlpha
        glowPaint.shader = domShader
        canvas.drawRect(0f, 0f, w, h, glowPaint)

        val accAlpha = (52 + (58 * breathB).toInt()).coerceIn(0, 255)
        val accRadius = max(w, h) * (0.52f + 0.15f * breathB)
        shaderMatrix.setScale(accRadius, accRadius)
        shaderMatrix.postTranslate(w * (0.78f - 0.08f * breathB), h * 0.65f)
        accShader.setLocalMatrix(shaderMatrix)
        glowPaint.alpha = accAlpha
        glowPaint.shader = accShader
        canvas.drawRect(0f, 0f, w, h, glowPaint)
        glowPaint.shader = null
        glowPaint.alpha = 255
    }
}
