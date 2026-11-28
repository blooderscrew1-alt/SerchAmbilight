package com.serch.ambilight

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Vista esquemática de la TV con los LEDs del perímetro. Se usa como vista
 * previa en la pantalla principal y como guía en la calibración.
 */
class AmbilightPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var slots: List<LedSlot> = emptyList()
    private var colors: IntArray? = null
    private var highlight = -1

    var showIndices: Boolean = false
    var accent: Int = Palette.ACCENT

    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1.5f).toFloat()
        color = 0xFF243247.toInt()
    }
    private val screenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB9C9DE.toInt()
        textSize = context.dp(8.5f).toFloat()
        textAlign = Paint.Align.CENTER
        isSubpixelText = true
    }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2f).toFloat()
        color = Color.WHITE
    }

    private val screenRect = RectF()

    fun setSlots(newSlots: List<LedSlot>) {
        slots = newSlots
        invalidate()
    }

    fun setColors(newColors: IntArray?) {
        colors = newColors
        invalidate()
    }

    fun setHighlight(index: Int) {
        highlight = index
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val pad = dp(20f).toFloat()
        val availableW = width - pad * 2
        val availableH = height - pad * 2
        if (availableW <= 0f || availableH <= 0f) return

        // Mantiene la relación de aspecto real de la pantalla del equipo.
        val dm = resources.displayMetrics
        val target = if (dm.heightPixels > 0) {
            dm.widthPixels.toFloat() / dm.heightPixels.toFloat()
        } else {
            16f / 9f
        }
        var w = availableW
        var h = w / target
        if (h > availableH) {
            h = availableH
            w = h * target
        }
        val left = pad + (availableW - w) / 2f
        val top = pad + (availableH - h) / 2f
        screenRect.set(left, top, left + w, top + h)

        // Fondo de la pantalla.
        screenPaint.shader = LinearGradient(
            0f, screenRect.top, 0f, screenRect.bottom,
            intArrayOf(0xFF101B2E.toInt(), 0xFF070B14.toInt()),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawRoundRect(screenRect, dp(10f).toFloat(), dp(10f).toFloat(), screenPaint)
        screenPaint.shader = null
        canvas.drawRoundRect(screenRect, dp(10f).toFloat(), dp(10f).toFloat(), framePaint)

        // Retícula tenue.
        val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x14FFFFFF
            strokeWidth = 1f
        }
        for (i in 1..3) {
            val x = screenRect.left + screenRect.width() * i / 4f
            canvas.drawLine(x, screenRect.top + 2f, x, screenRect.bottom - 2f, gridPaint)
            val y = screenRect.top + screenRect.height() * i / 4f
            canvas.drawLine(screenRect.left + 2f, y, screenRect.right - 2f, y, gridPaint)
        }

        val n = slots.size
        if (n == 0) {
            drawEmpty(canvas)
            return
        }

        val frame = colors
        val spacing = (screenRect.width() + screenRect.height()) * 2f / n
        val radius = min(dp(5.2f).toFloat(), spacing * 0.42f).coerceAtLeast(dp(1.6f).toFloat())
        val glow = radius * 2.2f
        val drawGlow = n <= 220
        val labelEvery = if (showIndices) maxOf(1, n / 14) else Int.MAX_VALUE

        for (i in 0 until n) {
            val slot = slots[i]
            val x = screenRect.left + slot.x * screenRect.width()
            val y = screenRect.top + slot.y * screenRect.height()
            val c = when {
                frame == null || frame.isEmpty() -> 0xFF1B2A3E.toInt()
                i < frame.size -> frame[i]
                else -> 0xFF1B2A3E.toInt()
            }
            if (drawGlow && c != 0) {
                glowPaint.color = (c and 0x00FFFFFF) or 0x33000000
                canvas.drawCircle(x, y, glow, glowPaint)
            }
            dotPaint.color = c
            canvas.drawCircle(x, y, radius, dotPaint)

            if (showIndices && (i % labelEvery == 0)) {
                val lx = if (slot.edge == LedEdge.LEFT) x + radius + dp(10f) else x
                val ly = if (slot.edge == LedEdge.TOP) y + radius + dp(9f) else y - radius - dp(4f)
                canvas.drawText(i.toString(), lx, ly, textPaint)
            }
        }

        if (highlight in 0 until n) {
            val slot = slots[highlight]
            val x = screenRect.left + slot.x * screenRect.width()
            val y = screenRect.top + slot.y * screenRect.height()
            ringPaint.color = Color.WHITE
            canvas.drawCircle(x, y, radius + dp(4f), ringPaint)
            ringPaint.color = accent
            canvas.drawCircle(x, y, radius + dp(7f), ringPaint)
        }
    }

    private fun drawEmpty(canvas: Canvas) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Palette.DIM
            textSize = dp(12f).toFloat()
            textAlign = Paint.Align.CENTER
        }
        canvas.drawText(
            "Configura los LEDs para ver la vista previa",
            screenRect.centerX(),
            screenRect.centerY(),
            paint
        )
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
