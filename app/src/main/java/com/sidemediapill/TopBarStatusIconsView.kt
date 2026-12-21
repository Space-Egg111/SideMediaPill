package com.sidemediapill

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import kotlin.math.roundToInt

/**
 * Vector-drawn live system status icon cluster for the Full Top-Bar right wing.
 *
 * Replaces stock Wi-Fi, cellular/data (5G/LTE), VPN, Bluetooth, DND/silent, alarm, and battery
 * icons cleanly inside the top-bar capsule. Zero allocations in [onDraw].
 */
internal class TopBarStatusIconsView(context: Context) : View(context) {

    var snapshot: TopBarTelemetryMonitor.Snapshot = TopBarTelemetryMonitor.Snapshot()
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    var compact: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        fontFeatureSettings = "tnum"
        textAlign = Paint.Align.LEFT
    }
    private val rect = RectF()
    private val path = Path()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val snap = snapshot
        val gap = dpF(5f)
        val iconSize = dpF(12f)
        var w = 0f

        if (!compact && snap.alarmSet) w += dpF(8f) + gap
        if (snap.dndActive || snap.ringerState != TopBarTelemetryMonitor.RingerState.NORMAL) {
            w += iconSize * 0.85f + gap
        }
        if (snap.vpnActive) w += iconSize * 0.82f + gap
        if (!compact && snap.bluetoothConnected) w += iconSize * 0.72f + gap

        if (snap.airplaneMode) {
            w += iconSize + gap
        } else {
            if (snap.wifiEnabled) w += iconSize + gap
            if (!compact && (snap.cellConnected || snap.cellLevel > 0)) {
                w += dpF(10f) + gap
                if (snap.cellTypeLabel.isNotEmpty()) {
                    textPaint.textSize = dpF(8.2f)
                    w += textPaint.measureText(snap.cellTypeLabel) + dpF(2.5f)
                }
            }
        }

        if (snap.batteryPercent >= 0) {
            val pctStr = "${snap.batteryPercent}%"
            textPaint.textSize = dpF(10.5f)
            w += textPaint.measureText(pctStr)
            if (!compact) {
                w += dpF(3f) + dpF(18f) // compact battery capsule
            } else if (snap.isCharging) {
                w += dpF(7f) // tiny bolt
            }
        }

        val h = dpF(18f).roundToInt()
        setMeasuredDimension(
            resolveSize(w.roundToInt().coerceAtLeast(0), widthMeasureSpec),
            resolveSize(h, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val snap = snapshot
        val cy = h * 0.5f
        val gap = dpF(5f)
        val iconSize = dpF(12f)
        var x = 0f

        strokePaint.strokeWidth = dpF(1.35f)

        // Alarm indicator (subtle amber dot with clock arcs)
        if (!compact && snap.alarmSet) {
            fillPaint.color = 0xFFFBBF24.toInt()
            canvas.drawCircle(x + dpF(4f), cy, dpF(2.5f), fillPaint)
            x += dpF(8f) + gap
        }

        // DND / Silent / Vibrate
        if (snap.dndActive) {
            drawDndMoon(canvas, x, cy, iconSize * 0.85f)
            x += iconSize * 0.85f + gap
        } else if (snap.ringerState == TopBarTelemetryMonitor.RingerState.SILENT) {
            drawMutedBell(canvas, x, cy, iconSize * 0.85f)
            x += iconSize * 0.85f + gap
        } else if (snap.ringerState == TopBarTelemetryMonitor.RingerState.VIBRATE) {
            drawVibrateIcon(canvas, x, cy, iconSize * 0.85f)
            x += iconSize * 0.85f + gap
        }

        // VPN shield badge (glowing cyan)
        if (snap.vpnActive) {
            drawVpnShield(canvas, x, cy, iconSize * 0.82f)
            x += iconSize * 0.82f + gap
        }

        // Bluetooth connected glyph
        if (!compact && snap.bluetoothConnected) {
            drawBluetooth(canvas, x, cy, iconSize * 0.72f)
            x += iconSize * 0.72f + gap
        }

        // Airplane OR Wi-Fi + Cellular
        if (snap.airplaneMode) {
            drawAirplane(canvas, x, cy, iconSize)
            x += iconSize + gap
        } else {
            if (snap.wifiEnabled) {
                drawWifi(canvas, x, cy, iconSize, snap.wifiConnected, snap.wifiLevel)
                x += iconSize + gap
            }
            if (!compact && (snap.cellConnected || snap.cellLevel > 0)) {
                if (snap.cellTypeLabel.isNotEmpty()) {
                    textPaint.textSize = dpF(8.2f)
                    textPaint.color = 0xCCFFFFFF.toInt()
                    val baseline = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
                    canvas.drawText(snap.cellTypeLabel, x, baseline, textPaint)
                    x += textPaint.measureText(snap.cellTypeLabel) + dpF(2.5f)
                }
                drawCellBars(canvas, x, cy, dpF(10f), snap.cellLevel)
                x += dpF(10f) + gap
            }
        }

        // Battery capsule + %
        if (snap.batteryPercent >= 0) {
            val battColor = when {
                snap.isCharging -> 0xFF34D399.toInt()
                snap.batteryPercent <= 10 -> 0xFFF87171.toInt()
                snap.batteryPercent <= 20 -> 0xFFFBBF24.toInt()
                else -> 0xE6FFFFFF.toInt()
            }
            if (compact) {
                if (snap.isCharging) {
                    drawBolt(canvas, x, cy, dpF(6.5f), battColor)
                    x += dpF(7f)
                }
            } else {
                drawBatteryCapsule(canvas, x, cy, dpF(18f), dpF(10f), snap.batteryPercent, snap.isCharging, battColor)
                x += dpF(18f) + dpF(3f)
            }
            textPaint.textSize = dpF(10.5f)
            textPaint.color = battColor
            val baseline = cy - (textPaint.descent() + textPaint.ascent()) * 0.5f
            canvas.drawText("${snap.batteryPercent}%", x, baseline, textPaint)
        }
    }

    private fun drawWifi(canvas: Canvas, x: Float, cy: Float, size: Float, connected: Boolean, level: Int) {
        val cx = x + size * 0.5f
        val baseY = cy + size * 0.34f
        val activeColor = if (connected) Color.WHITE else 0x55FFFFFF
        val dimColor = 0x3AFFFFFF
        strokePaint.strokeWidth = dpF(1.3f)

        for (i in WIFI_RADIUS_FACTORS.indices) {
            val r = size * WIFI_RADIUS_FACTORS[i]
            strokePaint.color = if (connected && level >= WIFI_THRESHOLDS[i]) activeColor else dimColor
            rect.set(cx - r, baseY - r, cx + r, baseY + r)
            canvas.drawArc(rect, 225f, 90f, false, strokePaint)
        }
        fillPaint.color = if (connected) activeColor else dimColor
        canvas.drawCircle(cx, baseY - dpF(0.6f), dpF(1.35f), fillPaint)
    }

    private fun drawCellBars(canvas: Canvas, x: Float, cy: Float, width: Float, level: Int) {
        val barCount = 4
        val barW = dpF(1.7f)
        val gap = (width - barCount * barW) / (barCount - 1)
        val bottom = cy + dpF(4.6f)
        val maxH = dpF(9.2f)
        for (i in 0 until barCount) {
            val barH = maxH * ((i + 1) / barCount.toFloat())
            val left = x + i * (barW + gap)
            fillPaint.color = if (i < level) 0xEEFFFFFF.toInt() else 0x3AFFFFFF
            rect.set(left, bottom - barH, left + barW, bottom)
            canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, fillPaint)
        }
    }

    private fun drawVpnShield(canvas: Canvas, x: Float, cy: Float, size: Float) {
        val halfH = size * 0.56f
        val top = cy - halfH
        val cx = x + size * 0.5f
        path.reset()
        path.moveTo(cx, top)
        path.lineTo(x + size, top + size * 0.24f)
        path.lineTo(x + size * 0.88f, cy + halfH * 0.42f)
        path.lineTo(cx, cy + halfH)
        path.lineTo(x + size * 0.12f, cy + halfH * 0.42f)
        path.lineTo(x, top + size * 0.24f)
        path.close()
        fillPaint.color = 0xFF38BDF8.toInt()
        canvas.drawPath(path, fillPaint)
        // Small keyhole stripe
        fillPaint.color = 0xFF0A1929.toInt()
        canvas.drawCircle(cx, cy - dpF(0.4f), dpF(1.1f), fillPaint)
    }

    private fun drawBluetooth(canvas: Canvas, x: Float, cy: Float, size: Float) {
        val h = size * 1.15f
        val top = cy - h * 0.5f
        val bottom = cy + h * 0.5f
        val cx = x + size * 0.5f
        strokePaint.color = 0xFF93C5FD.toInt()
        strokePaint.strokeWidth = dpF(1.2f)
        path.reset()
        path.moveTo(x + size * 0.12f, top + h * 0.28f)
        path.lineTo(x + size * 0.88f, top + h * 0.72f)
        path.lineTo(cx, bottom)
        path.lineTo(cx, top)
        path.lineTo(x + size * 0.88f, top + h * 0.28f)
        path.lineTo(x + size * 0.12f, top + h * 0.72f)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawDndMoon(canvas: Canvas, x: Float, cy: Float, size: Float) {
        val cx = x + size * 0.5f
        val r = size * 0.45f
        fillPaint.color = 0xFFC4B5FD.toInt()
        canvas.drawCircle(cx, cy, r, fillPaint)
        fillPaint.color = 0xFF0E1016.toInt()
        canvas.drawCircle(cx + r * 0.42f, cy - r * 0.22f, r * 0.78f, fillPaint)
    }

    private fun drawMutedBell(canvas: Canvas, x: Float, cy: Float, size: Float) {
        val cx = x + size * 0.5f
        strokePaint.color = 0xD8FFFFFF.toInt()
        strokePaint.strokeWidth = dpF(1.2f)
        canvas.drawCircle(cx, cy - dpF(0.4f), size * 0.28f, strokePaint)
        canvas.drawLine(x + dpF(1f), cy - size * 0.38f, x + size - dpF(1f), cy + size * 0.38f, strokePaint)
    }

    private fun drawVibrateIcon(canvas: Canvas, x: Float, cy: Float, size: Float) {
        strokePaint.color = 0xD8FFFFFF.toInt()
        strokePaint.strokeWidth = dpF(1.2f)
        rect.set(x + size * 0.28f, cy - size * 0.40f, x + size * 0.72f, cy + size * 0.40f)
        canvas.drawRoundRect(rect, dpF(1.2f), dpF(1.2f), strokePaint)
        canvas.drawLine(x + size * 0.08f, cy - size * 0.22f, x + size * 0.08f, cy + size * 0.22f, strokePaint)
        canvas.drawLine(x + size * 0.92f, cy - size * 0.22f, x + size * 0.92f, cy + size * 0.22f, strokePaint)
    }

    private fun drawAirplane(canvas: Canvas, x: Float, cy: Float, size: Float) {
        strokePaint.color = 0xFFFBBF24.toInt()
        strokePaint.strokeWidth = dpF(1.4f)
        val cx = x + size * 0.5f
        canvas.drawLine(x + dpF(1f), cy, x + size - dpF(1f), cy, strokePaint)
        canvas.drawLine(cx - dpF(0.5f), cy - size * 0.36f, cx + dpF(1f), cy, strokePaint)
        canvas.drawLine(cx - dpF(0.5f), cy + size * 0.36f, cx + dpF(1f), cy, strokePaint)
    }

    private fun drawBatteryCapsule(
        canvas: Canvas,
        x: Float,
        cy: Float,
        w: Float,
        h: Float,
        pct: Int,
        charging: Boolean,
        color: Int
    ) {
        val bodyW = w - dpF(2.2f)
        val top = cy - h * 0.5f
        val bottom = cy + h * 0.5f
        val r = dpF(2.6f)

        strokePaint.color = 0x80FFFFFF.toInt()
        strokePaint.strokeWidth = dpF(1.05f)
        rect.set(x, top, x + bodyW, bottom)
        canvas.drawRoundRect(rect, r, r, strokePaint)

        // Terminal nub
        fillPaint.color = 0x80FFFFFF.toInt()
        rect.set(x + bodyW + dpF(0.6f), cy - h * 0.22f, x + w, cy + h * 0.22f)
        canvas.drawRoundRect(rect, dpF(1f), dpF(1f), fillPaint)

        // Fill level
        val pad = dpF(1.6f)
        val usableW = (bodyW - pad * 2f).coerceAtLeast(1f)
        val fillW = (usableW * (pct / 100f)).coerceAtLeast(if (pct > 0) dpF(1.5f) else 0f)
        fillPaint.color = color
        rect.set(x + pad, top + pad, x + pad + fillW, bottom - pad)
        canvas.drawRoundRect(rect, dpF(1.4f), dpF(1.4f), fillPaint)

        if (charging) {
            drawBolt(canvas, x + bodyW * 0.30f, cy, dpF(6f), 0xFF0A1F16.toInt())
        }
    }

    private fun drawBolt(canvas: Canvas, x: Float, cy: Float, size: Float, color: Int) {
        fillPaint.color = color
        path.reset()
        path.moveTo(x + size * 0.62f, cy - size * 0.5f)
        path.lineTo(x + size * 0.14f, cy + size * 0.05f)
        path.lineTo(x + size * 0.46f, cy + size * 0.05f)
        path.lineTo(x + size * 0.34f, cy + size * 0.5f)
        path.lineTo(x + size * 0.86f, cy - size * 0.06f)
        path.lineTo(x + size * 0.52f, cy - size * 0.06f)
        path.close()
        canvas.drawPath(path, fillPaint)
    }

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private companion object {
        val WIFI_RADIUS_FACTORS = floatArrayOf(0.68f, 0.45f)
        val WIFI_THRESHOLDS = intArrayOf(3, 2)
    }
}
