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
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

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
    /** Marca el LED 0 y dibuja una flecha con el sentido de recorrido. */
    var showStartMarker: Boolean = false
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
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2f).toFloat()
        strokeCap = Paint.Cap.ROUND
        color = Palette.ACCENT
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x14FFFFFF
        strokeWidth = 1f
    }
    private val emptyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Palette.DIM
        textSize = context.dp(12f).toFloat()
        textAlign = Paint.Align.CENTER
    }

    private val screenRect = RectF()
    private var cachedShader: LinearGradient? = null
    private var cachedShaderTop = Float.NaN
    private var cachedShaderBottom = Float.NaN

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
        if (cachedShader == null || cachedShaderTop != screenRect.top || cachedShaderBottom != screenRect.bottom) {
            cachedShaderTop = screenRect.top
            cachedShaderBottom = screenRect.bottom
            cachedShader = LinearGradient(
                0f, screenRect.top, 0f, screenRect.bottom,
                intArrayOf(0xFF101B2E.toInt(), 0xFF070B14.toInt()),
                null,
                Shader.TileMode.CLAMP
            )
        }
        screenPaint.shader = cachedShader
        canvas.drawRoundRect(screenRect, dp(10f).toFloat(), dp(10f).toFloat(), screenPaint)
        canvas.drawRoundRect(screenRect, dp(10f).toFloat(), dp(10f).toFloat(), framePaint)

        // Retícula tenue.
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

        // LED 0 y flecha de recorrido: sin esto, cambiar de esquina o de
        // sentido sólo se notaba en la tira física y era fácil equivocarse.
        if (showStartMarker) {
            val first = slots[0]
            val fx = screenRect.left + first.x * screenRect.width()
            val fy = screenRect.top + first.y * screenRect.height()
            ringPaint.color = Color.WHITE
            canvas.drawCircle(fx, fy, radius + dp(5f), ringPaint)
            ringPaint.color = accent
            canvas.drawCircle(fx, fy, radius + dp(8f), ringPaint)
            if (n > 1) {
                val ahead = slots[minOf(n - 1, maxOf(1, n / 24))]
                val tx = screenRect.left + ahead.x * screenRect.width()
                val ty = screenRect.top + ahead.y * screenRect.height()
                arrowPaint.color = accent
                canvas.drawLine(fx, fy, tx, ty, arrowPaint)
                val angle = atan2(ty - fy, tx - fx)
                val head = dp(6f)
                canvas.drawLine(
                    tx, ty,
                    tx - head * cos(angle - 0.6f), ty - head * sin(angle - 0.6f),
                    arrowPaint
                )
                canvas.drawLine(
                    tx, ty,
                    tx - head * cos(angle + 0.6f), ty - head * sin(angle + 0.6f),
                    arrowPaint
                )
            }
        }
    }

    private fun drawEmpty(canvas: Canvas) {
        canvas.drawText(
            "Configura los LEDs para ver la vista previa",
            screenRect.centerX(),
            screenRect.centerY(),
            emptyPaint
        )
    }

    private fun dp(value: Float): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
