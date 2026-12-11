package com.serch.ambilight

import kotlin.math.abs
import kotlin.math.sin

/**
 * Renderizador local de efectos. Se usa para la vista previa de la UI y para
 * el efecto audio-reactivo (el resto de efectos los dibuja el ESP32).
 */
class EffectRenderer {

    private var heat = ByteArray(0)
    private var lastFireMs = 0L
    private var flashOn = false
    private var lastFlashMs = 0L
    private val random = java.util.Random()
    private val fallbackLevels = FloatArray(8)

    fun render(
        effect: String,
        color: Int,
        speed: Int,
        count: Int,
        timeMs: Long,
        levels: FloatArray?,
        out: IntArray
    ) {
        if (count <= 0) return
        val n = minOf(count, out.size)
        val sp = speed.coerceIn(1, 100) / 100f
        when (effect) {
            Effects.STATIC_COLOR -> {
                java.util.Arrays.fill(out, 0, n, color)
            }

            Effects.RAINBOW -> {
                val base = (timeMs * (20f + 140f * sp) / 1000f) % 360f
                for (i in 0 until n) {
                    val hue = (base + i * 360f / n) % 360f
                    out[i] = hsv(hue, 0.92f, 1f)
                }
            }

            Effects.FIRE -> renderFire(n, timeMs, sp, out)

            Effects.OCEAN -> {
                val t = timeMs / 1000f * (0.8f + 2.2f * sp)
                for (i in 0 until n) {
                    val wave = (sin(t + i * 0.24f) * 0.5f + 0.5f)
                    val v = 0.25f + 0.75f * wave
                    out[i] = rgb((30 * v).toInt(), (110 * v).toInt(), (255 * v).toInt())
                }
            }

            Effects.AURORA -> {
                val t = timeMs / 1000f * (0.5f + 1.6f * sp)
                for (i in 0 until n) {
                    val wave = sin(t + i * 0.18f) * 0.5f + 0.5f
                    val hue = 95f + 70f * wave
                    val v = 0.18f + 0.82f * (sin(t * 0.7f + i * 0.05f) * 0.5f + 0.5f)
                    out[i] = hsv(hue, 0.85f, v)
                }
            }

            Effects.BREATHING -> {
                val t = timeMs / 1000f * (0.4f + 2.4f * sp)
                val v = 0.08f + 0.92f * (sin(t) * 0.5f + 0.5f)
                val c = scale(color, v)
                java.util.Arrays.fill(out, 0, n, c)
            }

            Effects.GRADIENT -> {
                val base = (timeMs * (10f + 90f * sp) / 1000f) % 360f
                for (i in 0 until n) {
                    out[i] = hsv((base + i * 360f / n) % 360f, 1f, 1f)
                }
            }

            Effects.FLASH -> {
                val period = (620f - 590f * sp).toLong().coerceAtLeast(24L)
                if (timeMs - lastFlashMs >= period) {
                    lastFlashMs = timeMs
                    flashOn = !flashOn
                }
                java.util.Arrays.fill(out, 0, n, if (flashOn) color else 0)
            }

            Effects.AUDIO_REACTIVE -> renderAudio(n, timeMs, color, levels, out)

            else -> java.util.Arrays.fill(out, 0, n, 0)
        }
    }

    private fun renderFire(n: Int, timeMs: Long, sp: Float, out: IntArray) {
        if (heat.size != n) {
            heat = ByteArray(n)
            lastFireMs = 0L
        }
        val interval = (70f - 45f * sp).toLong().coerceAtLeast(16L)
        if (timeMs - lastFireMs >= interval) {
            lastFireMs = timeMs
            val decay = (2 + 6 / (1 + n / 120)).toInt()
            for (i in 0 until n) {
                heat[i] = ((heat[i].toInt() and 0xFF) - random.nextInt(decay + 1)).coerceAtLeast(0).toByte()
            }
            for (k in n - 1 downTo 2) {
                heat[k] = (((heat[k - 1].toInt() and 0xFF) +
                    (heat[k - 2].toInt() and 0xFF) * 2) / 3).toByte()
            }
            val sparks = (1 + (n / 60)).coerceAtMost(8)
            repeat(sparks) {
                if (random.nextFloat() < 0.45f + 0.5f * sp) {
                    val y = random.nextInt(minOf(6, n))
                    heat[y] = (230 + random.nextInt(25)).toByte()
                }
            }
        }
        for (i in 0 until n) {
            out[i] = heatColor(heat[i].toInt() and 0xFF)
        }
    }

    private fun renderAudio(n: Int, timeMs: Long, color: Int, levels: FloatArray?, out: IntArray) {
        val lv = if (levels != null) {
            levels
        } else {
            for (b in 0 until fallbackLevels.size) {
                fallbackLevels[b] = (sin(timeMs / 220.0 + b * 0.9) * 0.5 + 0.5).toFloat() * 0.5f
            }
            fallbackLevels
        }
        val mid = n / 2
        java.util.Arrays.fill(out, 0, n, 0)
        val accent = hsv((timeMs / 18f) % 360f, 0.85f, 1f)
        for (i in 0 until mid) {
            val d = i.toFloat() / mid
            val band = (d * lv.size).toInt().coerceIn(0, lv.size - 1)
            val level = (lv[band] * (1f - 0.35f * d)).coerceIn(0f, 1f)
            if (level < 0.02f) continue
            val c = blend(color, accent, d)
            val v = (level * 255).toInt().coerceIn(0, 255)
            val scaled = rgb(
                ((c ushr 16 and 0xFF) * v) / 255,
                ((c ushr 8 and 0xFF) * v) / 255,
                ((c and 0xFF) * v) / 255
            )
            out[mid + i] = scaled
            val left = mid - i
            if (left in 0 until n) out[left] = scaled
        }
    }

    private fun heatColor(h: Int): Int {
        val r = (h * 3).coerceAtMost(255)
        val g = ((h - 80) * 3).coerceIn(0, 255)
        val b = ((h - 170) * 3).coerceIn(0, 255)
        return rgb(r, g, b)
    }

    fun blend(a: Int, b: Int, t: Float): Int {
        val f = t.coerceIn(0f, 1f)
        val ar = (a ushr 16) and 0xFF
        val ag = (a ushr 8) and 0xFF
        val ab = a and 0xFF
        val br = (b ushr 16) and 0xFF
        val bg = (b ushr 8) and 0xFF
        val bb = b and 0xFF
        return rgb(
            (ar + (br - ar) * f).toInt(),
            (ag + (bg - ag) * f).toInt(),
            (ab + (bb - ab) * f).toInt()
        )
    }

    private fun scale(c: Int, factor: Float): Int {
        val f = factor.coerceIn(0f, 1f)
        return rgb(
            (((c ushr 16) and 0xFF) * f).toInt(),
            (((c ushr 8) and 0xFF) * f).toInt(),
            ((c and 0xFF) * f).toInt()
        )
    }

    fun hsv(h: Float, s: Float, v: Float): Int {
        val sat = s.coerceIn(0f, 1f)
        val valr = v.coerceIn(0f, 1f)
        val hh = (((h % 360f) + 360f) % 360f) / 60f
        val c = valr * sat
        val x = c * (1f - abs(hh % 2f - 1f))
        val m = valr - c
        val r: Float
        val g: Float
        val b: Float
        when (hh.toInt()) {
            0 -> { r = c; g = x; b = 0f }
            1 -> { r = x; g = c; b = 0f }
            2 -> { r = 0f; g = c; b = x }
            3 -> { r = 0f; g = x; b = c }
            4 -> { r = x; g = 0f; b = c }
            else -> { r = c; g = 0f; b = x }
        }
        return rgb(((r + m) * 255).toInt(), ((g + m) * 255).toInt(), ((b + m) * 255).toInt())
    }

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
}
