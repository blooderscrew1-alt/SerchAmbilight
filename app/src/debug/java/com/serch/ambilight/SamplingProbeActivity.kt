package com.serch.ambilight

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.view.WindowManager
import java.util.Locale

/**
 * Sonda de depuración: pinta un marco de colores conocidos (arriba rojo,
 * derecha verde, abajo azul, izquierda amarillo) y registra en logcat el color
 * medio que el muestreador lee en cada borde. Sirve para comprobar en un
 * emulador o TV Box que los cuatro lados se muestrean de verdad.
 *
 * Sólo existe en la variante debug; no se incluye en el APK de release.
 */
class SamplingProbeActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            report()
            handler.postDelayed(this, 1_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val mode = intent?.getIntExtra(EXTRA_MODE, 0) ?: 0
        setContentView(ProbeView(this, mode))
        handler.postDelayed(tick, 1_500L)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        super.onDestroy()
    }

    private fun report() {
        val frame = RuntimeState.lastFrame ?: return
        val slots = LedMapper(ConfigBus.config).slots
        val sums = LongArray(12)
        val counts = IntArray(4)
        for (i in slots.indices) {
            val c = frame.getOrNull(i) ?: continue
            val e = slots[i].edge.ordinal
            sums[e * 3] += ((c ushr 16) and 0xFF).toLong()
            sums[e * 3 + 1] += ((c ushr 8) and 0xFF).toLong()
            sums[e * 3 + 2] += (c and 0xFF).toLong()
            counts[e]++
        }
        fun avg(e: Int): String {
            val n = counts[e].coerceAtLeast(1)
            return String.format(
                Locale.US,
                "#%02X%02X%02X",
                sums[e * 3] / n,
                sums[e * 3 + 1] / n,
                sums[e * 3 + 2] / n
            )
        }
        Log.i(
            "SamplingProbe",
            "capturing=${RuntimeState.capturing} TOP=${avg(0)} RIGHT=${avg(1)} " +
                "BOTTOM=${avg(2)} LEFT=${avg(3)}"
        )
    }

    private class ProbeView(context: Context, private val mode: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (mode == 1) {
                drawLetterbox(canvas, w, h)
            } else if (mode == 2) {
                drawPillarbox(canvas, w, h)
            } else {
                drawFullBorder(canvas, w, h)
            }
        }

        /** Marco completo: los cuatro bordes físicos tienen color. */
        private fun drawFullBorder(canvas: Canvas, w: Float, h: Float) {
            val bandX = w * 0.12f
            val bandY = h * 0.12f
            canvas.drawColor(Color.rgb(32, 32, 32))
            paint.color = Color.RED
            canvas.drawRect(0f, 0f, w, bandY, paint)
            paint.color = Color.GREEN
            canvas.drawRect(w - bandX, 0f, w, h, paint)
            paint.color = Color.BLUE
            canvas.drawRect(0f, h - bandY, w, h, paint)
            paint.color = Color.YELLOW
            canvas.drawRect(0f, 0f, bandX, h, paint)
        }

        /** Barras negras arriba/abajo: el muestreo debe saltarlas. */
        private fun drawLetterbox(canvas: Canvas, w: Float, h: Float) {
            val bar = h * 0.12f
            val top = bar
            val bottom = h - bar
            val bandX = w * 0.10f
            val bandY = (bottom - top) * 0.10f
            canvas.drawColor(Color.BLACK)
            paint.color = Color.RED
            canvas.drawRect(0f, top, w, top + bandY, paint)
            paint.color = Color.BLUE
            canvas.drawRect(0f, bottom - bandY, w, bottom, paint)
            paint.color = Color.YELLOW
            canvas.drawRect(0f, top, bandX, bottom, paint)
            paint.color = Color.GREEN
            canvas.drawRect(w - bandX, top, w, bottom, paint)
            paint.color = Color.rgb(32, 32, 32)
            canvas.drawRect(bandX, top + bandY, w - bandX, bottom - bandY, paint)
        }

        /** Barras negras a izquierda/derecha: el muestreo debe saltarlas. */
        private fun drawPillarbox(canvas: Canvas, w: Float, h: Float) {
            val bar = w * 0.12f
            val left = bar
            val right = w - bar
            val bandX = (right - left) * 0.10f
            val bandY = h * 0.10f
            canvas.drawColor(Color.BLACK)
            paint.color = Color.RED
            canvas.drawRect(left, 0f, right, bandY, paint)
            paint.color = Color.BLUE
            canvas.drawRect(left, h - bandY, right, h, paint)
            paint.color = Color.YELLOW
            canvas.drawRect(left, 0f, left + bandX, h, paint)
            paint.color = Color.GREEN
            canvas.drawRect(right - bandX, 0f, right, h, paint)
            paint.color = Color.rgb(32, 32, 32)
            canvas.drawRect(left + bandX, bandY, right - bandX, h - bandY, paint)
        }
    }

    companion object {
        const val EXTRA_MODE = "mode"
    }
}
