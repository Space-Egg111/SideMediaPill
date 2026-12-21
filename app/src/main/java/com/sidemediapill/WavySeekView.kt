package com.sidemediapill

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Interactive custom seekbar supporting touch scrubbing and five animated visual styles:
 * `squiggly_wave`, `double_wave`, `equalizer_bars`, `classic_pill`, and `comet_trail`.
 * Automatically flattens wave amplitude to 0 when playback pauses.
 */
class WavySeekView(context: Context) : View(context) {

    interface OnSeekListener {
        fun onStartTrackingTouch()
        fun onProgressChanged(positionMs: Long, fromUser: Boolean)
        fun onStopTrackingTouch(positionMs: Long)
    }

    var onSeekListener: OnSeekListener? = null

    var maxDurationMs: Long = 0L
        set(value) {
            field = value.coerceAtLeast(0L)
            if (field == 0L) {
                progressMs = 0L
                isInteractive = false
            } else {
                isInteractive = true
            }
            invalidate()
        }

    var progressMs: Long = 0L
        set(value) {
            field = if (maxDurationMs > 0L) value.coerceIn(0L, maxDurationMs) else 0L
            if (!isUserSeeking) {
                invalidate()
            }
        }

    var isPlaying: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            ensureAnimationLoop()
        }

    var accentColor: Int = ColorExtractor.DEFAULT_COLORS.vibrantAccent
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var progressStyle: String = PillPreferences.PROGRESS_SQUIGGLY_WAVE
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var waveSpeed: Float = PillPreferences.DEFAULT_WAVE_SPEED
        set(value) {
            val clamped = value.coerceIn(PillPreferences.MIN_WAVE_SPEED, PillPreferences.MAX_WAVE_SPEED)
            if (field == clamped) return
            field = clamped
            invalidate()
        }

    var isInteractive: Boolean = true

    private var isUserSeeking = false
    private var scrubPositionMs = 0L
    private var lastHapticStep = -1
    private var lastHapticTimeMs = 0L

    private var phaseRadians = 0f
    private var eqTimeSec = 0f
    private var amplitudeFactor = 0f
    private var lastFrameUptimeMs = 0L
    private var animScheduled = false

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }

    private val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val secondaryWavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val wavePath = Path()
    private val secondaryPath = Path()
    private val areaPath = Path()
    private val rectBuffer = RectF()

    // Cached shaders — rebuilt only when color or geometry changes, never per frame.
    private var fillShader: LinearGradient? = null
    private var fillShaderColor = 0
    private var fillShaderTop = 0f
    private var fillShaderBottom = 0f

    private var cometShader: LinearGradient? = null
    private var cometShaderColor = 0
    private var cometShaderLeft = 0f
    private var cometShaderRight = 0f

    private val frameRunnable = object : Runnable {
        override fun run() {
            animScheduled = false
            if (!isAttachedToWindow) return

            val now = SystemClock.uptimeMillis()
            val dtSec = if (lastFrameUptimeMs == 0L) {
                0.016f
            } else {
                ((now - lastFrameUptimeMs).coerceIn(1L, 64L)) / 1000f
            }
            lastFrameUptimeMs = now

            val targetAmplitude = if (isPlaying) 1f else 0f
            val deltaAmp = targetAmplitude - amplitudeFactor
            if (abs(deltaAmp) > 0.002f) {
                val step = dtSec / 0.28f
                amplitudeFactor = if (deltaAmp > 0f) {
                    (amplitudeFactor + step).coerceAtMost(1f)
                } else {
                    (amplitudeFactor - step).coerceAtLeast(0f)
                }
            } else {
                amplitudeFactor = targetAmplitude
            }

            if (amplitudeFactor > 0.001f) {
                val speedFactor = waveSpeed * (0.35f + 0.65f * amplitudeFactor)
                phaseRadians = (phaseRadians + dtSec * 4.2f * speedFactor) % (2f * PI.toFloat() * 100f)
                eqTimeSec += dtSec * speedFactor
            }

            invalidate()

            if (AnimationPolicy.animationsEnabled &&
                (isPlaying || abs(targetAmplitude - amplitudeFactor) > 0.002f)
            ) {
                scheduleNextFrame()
            } else {
                lastFrameUptimeMs = 0L
            }
        }
    }

    private val animationPolicyListener = { enabled: Boolean ->
        if (enabled) ensureAnimationLoop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        AnimationPolicy.register(animationPolicyListener)
        amplitudeFactor = if (isPlaying) 1f else 0f
        ensureAnimationLoop()
    }

    override fun onDetachedFromWindow() {
        AnimationPolicy.unregister(animationPolicyListener)
        removeCallbacks(frameRunnable)
        animScheduled = false
        lastFrameUptimeMs = 0L
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredHeight = dp(28) + paddingTop + paddingBottom
        val resolvedWidth = resolveSize(dp(240), widthMeasureSpec)
        val resolvedHeight = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(resolvedWidth, resolvedHeight)
    }

    private fun ensureAnimationLoop() {
        if (!isAttachedToWindow) return
        val target = if (isPlaying) 1f else 0f
        if (AnimationPolicy.animationsEnabled &&
            (isPlaying || abs(target - amplitudeFactor) > 0.002f) &&
            !animScheduled
        ) {
            if (lastFrameUptimeMs == 0L) {
                lastFrameUptimeMs = SystemClock.uptimeMillis()
            }
            scheduleNextFrame()
        }
    }

    private fun scheduleNextFrame() {
        if (animScheduled) return
        animScheduled = true
        postOnAnimation(frameRunnable)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isInteractive || maxDurationMs <= 0L) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                isUserSeeking = true
                scrubPositionMs = positionForX(event.x)
                lastHapticStep = ((scrubPositionMs.toFloat() / maxDurationMs.toFloat()) * 40f).toInt()
                lastHapticTimeMs = SystemClock.uptimeMillis()
                HapticHelper.clockTick(this)
                onSeekListener?.onStartTrackingTouch()
                onSeekListener?.onProgressChanged(scrubPositionMs, true)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (isUserSeeking) {
                    scrubPositionMs = positionForX(event.x)
                    val step = ((scrubPositionMs.toFloat() / maxDurationMs.toFloat()) * 40f).toInt()
                    val now = SystemClock.uptimeMillis()
                    if (step != lastHapticStep && now - lastHapticTimeMs >= 32L) {
                        lastHapticStep = step
                        lastHapticTimeMs = now
                        HapticHelper.clockTick(this)
                    }
                    onSeekListener?.onProgressChanged(scrubPositionMs, true)
                    invalidate()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (isUserSeeking) {
                    scrubPositionMs = positionForX(event.x)
                    progressMs = scrubPositionMs
                    isUserSeeking = false
                    onSeekListener?.onStopTrackingTouch(scrubPositionMs)
                    invalidate()
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val thumbHalfW = dpF(3f)
        val trackLeft = paddingLeft + thumbHalfW + dpF(4f)
        val trackRight = (width - paddingRight - thumbHalfW - dpF(4f)).coerceAtLeast(trackLeft + 1f)
        val trackWidth = trackRight - trackLeft
        val centerY = paddingTop + (height - paddingTop - paddingBottom) / 2f

        val displayedPos = if (isUserSeeking) scrubPositionMs else progressMs
        val fraction = if (maxDurationMs > 0L) {
            (displayedPos.toFloat() / maxDurationMs.toFloat()).coerceIn(0f, 1f)
        } else {
            0f
        }
        val activeX = trackLeft + trackWidth * fraction

        when (progressStyle) {
            PillPreferences.PROGRESS_DOUBLE_WAVE ->
                drawDoubleWave(canvas, trackLeft, trackRight, activeX, centerY)
            PillPreferences.PROGRESS_EQUALIZER_BARS ->
                drawEqualizerBars(canvas, trackLeft, trackRight, activeX, centerY)
            PillPreferences.PROGRESS_CLASSIC_PILL ->
                drawClassicPill(canvas, trackLeft, trackRight, activeX, centerY)
            PillPreferences.PROGRESS_COMET_TRAIL ->
                drawCometTrail(canvas, trackLeft, trackRight, activeX, centerY)
            else ->
                drawSquigglyWave(canvas, trackLeft, trackRight, activeX, centerY)
        }
    }

    private fun drawSquigglyWave(
        canvas: Canvas,
        trackLeft: Float,
        trackRight: Float,
        activeX: Float,
        centerY: Float
    ) {
        // Inactive remaining track
        if (activeX < trackRight) {
            trackPaint.color = 0x42FFFFFF
            trackPaint.strokeWidth = dpF(2.5f)
            canvas.drawLine(activeX, centerY, trackRight, centerY, trackPaint)
        }

        // Active wavy portion
        if (activeX > trackLeft + 1f) {
            val ampPx = dpF(3f) * amplitudeFactor
            val wavelengthPx = dpF(26f)
            buildSinePath(
                path = wavePath,
                startX = trackLeft,
                endX = activeX,
                centerY = centerY,
                amplitude = ampPx,
                wavelength = wavelengthPx,
                phase = phaseRadians
            )

            glowPaint.color = ColorExtractor.withAlpha(accentColor, 68)
            glowPaint.strokeWidth = dpF(6.5f)
            canvas.drawPath(wavePath, glowPaint)

            wavePaint.color = accentColor
            wavePaint.strokeWidth = dpF(2.8f)
            canvas.drawPath(wavePath, wavePaint)
        }

        drawGlowingPillThumb(canvas, activeX, centerY)
    }

    private fun drawDoubleWave(
        canvas: Canvas,
        trackLeft: Float,
        trackRight: Float,
        activeX: Float,
        centerY: Float
    ) {
        if (activeX < trackRight) {
            trackPaint.color = 0x3DFFFFFF
            trackPaint.strokeWidth = dpF(2.4f)
            canvas.drawLine(activeX, centerY, trackRight, centerY, trackPaint)
        }

        if (activeX > trackLeft + 1f) {
            val primaryAmp = dpF(3.2f) * amplitudeFactor
            val secondaryAmp = dpF(2.4f) * amplitudeFactor

            buildSinePath(
                path = wavePath,
                startX = trackLeft,
                endX = activeX,
                centerY = centerY,
                amplitude = primaryAmp,
                wavelength = dpF(28f),
                phase = phaseRadians
            )

            // Translucent gradient fill under primary wave
            areaPath.set(wavePath)
            val bottomY = centerY + dpF(8f)
            areaPath.lineTo(activeX, bottomY)
            areaPath.lineTo(trackLeft, bottomY)
            areaPath.close()

            fillPaint.shader = ensureDoubleWaveFillShader(centerY, bottomY)
            canvas.drawPath(areaPath, fillPaint)

            // Secondary phase-shifted wave
            buildSinePath(
                path = secondaryPath,
                startX = trackLeft,
                endX = activeX,
                centerY = centerY,
                amplitude = secondaryAmp,
                wavelength = dpF(21f),
                phase = -phaseRadians * 0.78f + 1.6f
            )
            secondaryWavePaint.color = ColorExtractor.withAlpha(accentColor, 125)
            secondaryWavePaint.strokeWidth = dpF(2.1f)
            canvas.drawPath(secondaryPath, secondaryWavePaint)

            // Primary wave + subtle glow
            glowPaint.color = ColorExtractor.withAlpha(accentColor, 60)
            glowPaint.strokeWidth = dpF(5.5f)
            canvas.drawPath(wavePath, glowPaint)

            wavePaint.color = accentColor
            wavePaint.strokeWidth = dpF(2.6f)
            canvas.drawPath(wavePath, wavePaint)
        }

        drawGlowingPillThumb(canvas, activeX, centerY)
    }

    private fun drawEqualizerBars(
        canvas: Canvas,
        trackLeft: Float,
        trackRight: Float,
        activeX: Float,
        centerY: Float
    ) {
        val barWidth = dpF(3f)
        val gap = dpF(3f)
        val step = barWidth + gap
        val count = ((trackRight - trackLeft) / step).toInt().coerceAtLeast(1)
        val actualStep = (trackRight - trackLeft) / count.toFloat()

        val minHalfH = dpF(2.2f)
        val maxHalfH = dpF(7.5f)
        val radius = barWidth / 2f

        for (i in 0 until count) {
            val cx = trackLeft + (i + 0.5f) * actualStep
            val isElapsed = cx <= activeX
            val nearCursor = abs(cx - activeX) < actualStep * 0.8f

            val waveA = sin(eqTimeSec * 4.5f + i * 0.65f)
            val waveB = cos(eqTimeSec * 2.9f - i * 0.42f)
            val normalizedRipple = ((waveA * 0.6f + waveB * 0.4f) + 1f) * 0.5f
            val baseHalf = minHalfH + (maxHalfH - minHalfH) * normalizedRipple * amplitudeFactor
            val halfH = if (isUserSeeking && nearCursor) {
                (baseHalf + dpF(3f)).coerceAtMost(dpF(10f))
            } else {
                baseHalf
            }

            rectBuffer.set(cx - radius, centerY - halfH, cx + radius, centerY + halfH)

            if (isElapsed) {
                if (nearCursor) {
                    thumbPaint.color = ColorExtractor.withAlpha(accentColor, 85)
                    canvas.drawRoundRect(
                        rectBuffer.left - dpF(1.5f),
                        rectBuffer.top - dpF(1.5f),
                        rectBuffer.right + dpF(1.5f),
                        rectBuffer.bottom + dpF(1.5f),
                        radius + dpF(1.5f),
                        radius + dpF(1.5f),
                        thumbPaint
                    )
                }
                thumbPaint.color = accentColor
            } else {
                thumbPaint.color = 0x45FFFFFF
            }
            canvas.drawRoundRect(rectBuffer, radius, radius, thumbPaint)
        }
    }

    private fun drawClassicPill(
        canvas: Canvas,
        trackLeft: Float,
        trackRight: Float,
        activeX: Float,
        centerY: Float
    ) {
        val barHeight = dpF(6.5f)
        val halfH = barHeight / 2f
        val radius = halfH

        // Full background capsule
        rectBuffer.set(trackLeft, centerY - halfH, trackRight, centerY + halfH)
        thumbPaint.color = 0x38FFFFFF
        canvas.drawRoundRect(rectBuffer, radius, radius, thumbPaint)

        // Active glowing pill
        if (activeX > trackLeft + 1f) {
            // Outer dynamic glow
            val glowPad = dpF(3f)
            rectBuffer.set(
                trackLeft - glowPad * 0.4f,
                centerY - halfH - glowPad,
                activeX + glowPad * 0.4f,
                centerY + halfH + glowPad
            )
            thumbPaint.color = ColorExtractor.withAlpha(accentColor, 62)
            canvas.drawRoundRect(rectBuffer, radius + glowPad, radius + glowPad, thumbPaint)

            rectBuffer.set(trackLeft, centerY - halfH, activeX, centerY + halfH)
            thumbPaint.color = accentColor
            canvas.drawRoundRect(rectBuffer, radius, radius, thumbPaint)
        }

        drawGlowingPillThumb(canvas, activeX, centerY)
    }

    /**
     * Comet trail: a faint guide wave spans the track while the played portion
     * glows as a gradient tail that brightens toward a pulsing comet head.
     */
    private fun drawCometTrail(
        canvas: Canvas,
        trackLeft: Float,
        trackRight: Float,
        activeX: Float,
        centerY: Float
    ) {
        val amp = dpF(3f) * amplitudeFactor
        val wavelength = dpF(24f)

        if (amp > 0.05f) {
            buildSinePath(
                path = wavePath,
                startX = trackLeft,
                endX = trackRight,
                centerY = centerY,
                amplitude = amp * 0.55f,
                wavelength = wavelength,
                phase = phaseRadians
            )
            glowPaint.color = ColorExtractor.withAlpha(accentColor, 34)
            glowPaint.strokeWidth = dpF(4.5f)
            canvas.drawPath(wavePath, glowPaint)
            trackPaint.color = 0x30FFFFFF
            trackPaint.strokeWidth = dpF(1.5f)
            canvas.drawPath(wavePath, trackPaint)
        } else {
            trackPaint.color = 0x42FFFFFF
            trackPaint.strokeWidth = dpF(2f)
            canvas.drawLine(trackLeft, centerY, trackRight, centerY, trackPaint)
        }

        if (activeX > trackLeft + 1f) {
            buildSinePath(
                path = wavePath,
                startX = trackLeft,
                endX = activeX,
                centerY = centerY,
                amplitude = amp,
                wavelength = wavelength,
                phase = phaseRadians
            )

            // Soft glow underlay beneath the tail
            glowPaint.color = ColorExtractor.withAlpha(accentColor, 55)
            glowPaint.strokeWidth = dpF(5.5f)
            canvas.drawPath(wavePath, glowPaint)

            // Gradient tail that brightens toward the comet head
            wavePaint.shader = ensureCometShader(trackLeft, activeX)
            wavePaint.strokeWidth = dpF(2.8f)
            canvas.drawPath(wavePath, wavePaint)
            wavePaint.shader = null

            // Glowing comet head with a subtle pulse while playing
            val pulse = if (isPlaying) 1f + 0.14f * sin(eqTimeSec * 5.2f) else 1f
            val headR = dpF(3.1f) * pulse
            thumbPaint.color = ColorExtractor.withAlpha(accentColor, 70)
            canvas.drawCircle(activeX, centerY, headR + dpF(2.6f), thumbPaint)
            thumbPaint.color = Color.WHITE
            canvas.drawCircle(activeX, centerY, headR * 0.55f, thumbPaint)
        } else {
            drawGlowingPillThumb(canvas, activeX, centerY)
        }
    }

    /** Cached vertical fill gradient for [drawDoubleWave]; rebuilt only on color/geometry change. */
    private fun ensureDoubleWaveFillShader(centerY: Float, bottomY: Float): LinearGradient {
        val topY = centerY - dpF(4f)
        val existing = fillShader
        if (existing != null &&
            fillShaderColor == accentColor &&
            fillShaderTop == topY &&
            fillShaderBottom == bottomY
        ) {
            return existing
        }
        val shader = LinearGradient(
            0f,
            topY,
            0f,
            bottomY,
            ColorExtractor.withAlpha(accentColor, 95),
            Color.TRANSPARENT,
            Shader.TileMode.CLAMP
        )
        fillShader = shader
        fillShaderColor = accentColor
        fillShaderTop = topY
        fillShaderBottom = bottomY
        return shader
    }

    /**
     * Cached horizontal tail gradient for [drawCometTrail]. Coordinates are
     * quantized to 2px so the shader survives small progress movements without
     * a visible color shift, rebuilding only on larger geometry or color changes.
     */
    private fun ensureCometShader(left: Float, right: Float): LinearGradient {
        val quantLeft = (left / 2f).toInt() * 2f
        val quantRight = (right / 2f).toInt() * 2f
        val existing = cometShader
        if (existing != null &&
            cometShaderColor == accentColor &&
            cometShaderLeft == quantLeft &&
            cometShaderRight == quantRight
        ) {
            return existing
        }
        val shader = LinearGradient(
            quantLeft,
            0f,
            quantRight,
            0f,
            intArrayOf(
                Color.TRANSPARENT,
                ColorExtractor.withAlpha(accentColor, 140),
                accentColor
            ),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )
        cometShader = shader
        cometShaderColor = accentColor
        cometShaderLeft = quantLeft
        cometShaderRight = quantRight
        return shader
    }

    private fun drawGlowingPillThumb(canvas: Canvas, x: Float, centerY: Float) {
        val halfW = if (isUserSeeking) dpF(3f) else dpF(2.2f)
        val halfH = if (isUserSeeking) dpF(9f) else dpF(7.5f)
        val glowExpand = dpF(2.5f)

        // Outer glow halo
        rectBuffer.set(
            x - halfW - glowExpand,
            centerY - halfH - glowExpand,
            x + halfW + glowExpand,
            centerY + halfH + glowExpand
        )
        thumbPaint.color = ColorExtractor.withAlpha(accentColor, 95)
        canvas.drawRoundRect(rectBuffer, halfW + glowExpand, halfW + glowExpand, thumbPaint)

        // Crisp pill thumb
        rectBuffer.set(x - halfW, centerY - halfH, x + halfW, centerY + halfH)
        thumbPaint.color = Color.WHITE
        canvas.drawRoundRect(rectBuffer, halfW, halfW, thumbPaint)
    }

    private fun buildSinePath(
        path: Path,
        startX: Float,
        endX: Float,
        centerY: Float,
        amplitude: Float,
        wavelength: Float,
        phase: Float
    ) {
        path.reset()
        val span = (endX - startX).coerceAtLeast(1f)
        val stepPx = dpF(2f).coerceAtLeast(2f)
        val fadeDist = dpF(6f)
        val twoPiOverWave = (2f * PI.toFloat()) / wavelength.coerceAtLeast(4f)

        var x = startX
        var first = true
        while (x <= endX) {
            val envelope = when {
                span < fadeDist * 2f -> sin(((x - startX) / span) * PI.toFloat())
                x - startX < fadeDist -> (x - startX) / fadeDist
                endX - x < fadeDist -> (endX - x) / fadeDist
                else -> 1f
            }.coerceIn(0f, 1f)

            val y = centerY + sin((x - startX) * twoPiOverWave - phase) * amplitude * envelope
            if (first) {
                path.moveTo(x, y)
                first = false
            } else {
                path.lineTo(x, y)
            }
            if (x == endX) break
            x = (x + stepPx).coerceAtMost(endX)
        }
    }

    private fun positionForX(rawX: Float): Long {
        if (maxDurationMs <= 0L) return 0L
        val thumbHalfW = dpF(3f)
        val trackLeft = paddingLeft + thumbHalfW + dpF(4f)
        val trackRight = (width - paddingRight - thumbHalfW - dpF(4f)).coerceAtLeast(trackLeft + 1f)
        val fraction = ((rawX - trackLeft) / (trackRight - trackLeft)).coerceIn(0f, 1f)
        return (fraction * maxDurationMs).toLong()
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value,
            resources.displayMetrics
        )
}
