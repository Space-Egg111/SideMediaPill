package com.sidemediapill

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF

/**
 * Vector-drawn circular icon bitmaps for hardware Live Activities (flashlight, Bluetooth,
 * charging, and hotspot).
 */
internal object HardwareIcons {

    fun createFlashlightIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF4A3108.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val amber = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFB74D.toInt()
            style = Paint.Style.STROKE
            strokeWidth = size * 0.065f
            strokeCap = Paint.Cap.ROUND
        }
        // Light beam rays
        canvas.drawLine(size * 0.50f, size * 0.16f, size * 0.50f, size * 0.25f, amber)
        canvas.drawLine(size * 0.31f, size * 0.21f, size * 0.37f, size * 0.28f, amber)
        canvas.drawLine(size * 0.69f, size * 0.21f, size * 0.63f, size * 0.28f, amber)

        // Torch head & handle
        val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        val head = Path().apply {
            moveTo(size * 0.34f, size * 0.34f)
            lineTo(size * 0.66f, size * 0.34f)
            lineTo(size * 0.58f, size * 0.50f)
            lineTo(size * 0.42f, size * 0.50f)
            close()
        }
        canvas.drawPath(head, white)
        val handle = RectF(size * 0.42f, size * 0.49f, size * 0.58f, size * 0.80f)
        canvas.drawRoundRect(handle, size * 0.05f, size * 0.05f, white)
        return bmp
    }

    fun createBluetoothIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF1A2E4C.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = size * 0.075f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }
        val path = Path().apply {
            moveTo(size * 0.34f, size * 0.35f)
            lineTo(size * 0.66f, size * 0.63f)
            lineTo(size * 0.50f, size * 0.78f)
            lineTo(size * 0.50f, size * 0.22f)
            lineTo(size * 0.66f, size * 0.37f)
            lineTo(size * 0.34f, size * 0.65f)
        }
        canvas.drawPath(path, stroke)
        return bmp
    }

    fun createChargingIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0A3D28.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val bolt = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF34D399.toInt()
            style = Paint.Style.FILL
        }
        val path = Path().apply {
            moveTo(size * 0.56f, size * 0.16f)
            lineTo(size * 0.28f, size * 0.54f)
            lineTo(size * 0.48f, size * 0.54f)
            lineTo(size * 0.44f, size * 0.84f)
            lineTo(size * 0.72f, size * 0.46f)
            lineTo(size * 0.52f, size * 0.46f)
            close()
        }
        canvas.drawPath(path, bolt)
        return bmp
    }

    fun createHotspotIconBitmap(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF0E3A4D.toInt() }
        canvas.drawCircle(size / 2f, size / 2f, size / 2f, bg)

        val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = size * 0.068f
            strokeCap = Paint.Cap.ROUND
        }
        val cx = size * 0.5f
        val cy = size * 0.56f
        val outerR = size * 0.31f
        val innerR = size * 0.19f
        canvas.drawArc(
            RectF(cx - outerR, cy - outerR, cx + outerR, cy + outerR),
            145f,
            250f,
            false,
            arcPaint
        )
        canvas.drawArc(
            RectF(cx - innerR, cy - innerR, cx + innerR, cy + innerR),
            145f,
            250f,
            false,
            arcPaint
        )
        val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF38BDF8.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawCircle(cx, cy, size * 0.08f, dot)
        return bmp
    }
}
