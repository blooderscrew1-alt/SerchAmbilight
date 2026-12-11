package com.serch.ambilight

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlin.math.abs

/**
 * Captura alternativa basada en [android.accessibilityservice.AccessibilityService.takeScreenshot].
 *
 * ¿Por qué existe? MediaProjection compone únicamente las capas que
 * SurfaceFlinger conoce. Muchos TV Box reproducen IPTV con el decodificador
 * hardware en un plano de vídeo propio (o "tunneled playback") que no forma
 * parte de esa composición: la proyección entrega la pantalla en negro aunque
 * la app no use DRM. La captura del servicio de accesibilidad usa otro camino
 * del sistema (captura del display) que en esos equipos sí incluye el vídeo.
 *
 * El sistema limita esta API a una captura cada ~333 ms (≈3 FPS), suficiente
 * para iluminación ambiental y sin necesidad del diálogo de MediaProjection.
 *
 * Igual que la captura por proyección, detecta la zona de vídeo activa
 * ([ContentDetector]) para no muestrear los márgenes negros de los
 * reproductores con menús laterales.
 */
class ScreenshotSampler(
    initialSlots: List<LedSlot>,
    private val quality: Int,
    private val detectBars: Boolean,
    private val onFrame: (IntArray) -> Unit,
    private val onStatus: (String) -> Unit
) {

    private val thread = HandlerThread("serch-shot").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var running = false

    @Volatile
    private var active = true

    @Volatile
    private var inFlight = false

    /** false cuando el servicio de accesibilidad dejó de entregar capturas. */
    @Volatile
    var healthy: Boolean = true
        private set

    /**
     * Marca temporal de la petición en curso. El sistema puede descartar una
     * captura sin invocar nunca el callback (`onSuccess`/`onFailure`); sin este
     * límite, `inFlight` se quedaba en true para siempre y la captura se
     * congelaba en silencio mientras el servicio seguía vivo y `healthy`
     * continuaba en true.
     */
    @Volatile
    private var inFlightSince = 0L
    /** Última captura válida entregada. Sirve para detectar un sampler mudo. */
    @Volatile
    private var lastFrameAt = 0L
    @Volatile
    private var startedAt = 0L

    private var failures = 0
    private var announced = false
    private var lastDebugMs = 0L

    private var contentL = 0f
    private var contentT = 0f
    private var contentR = 1f
    private var contentB = 1f
    private var contentInitialized = false

    private var pixels = IntArray(0)
    private var pixelsW = 0
    private var pixelsH = 0
    private var hasPixels = false
    private val probePrev = IntArray(PROBE_COUNT)
    private var probeValid = false

    private var windowRect: ContentDetector.Rect? = null
    private var windowCandidate: ContentDetector.Rect? = null
    private var windowHits = 0
    private var windowHoldUntil = 0L

    @Volatile
    private var slots: List<LedSlot> = initialSlots

    private var out = IntArray(initialSlots.size)
    private val sideColor = IntArray(4)
    private val sideCount = IntArray(4)
    private val sumR = LongArray(4)
    private val sumG = LongArray(4)
    private val sumB = LongArray(4)

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            if (inFlight && inFlightSince != 0L && now - inFlightSince > CAPTURE_TIMEOUT_MS) {
                inFlight = false
                inFlightSince = 0L
                failures += 3
                val stalled = (if (lastFrameAt != 0L) lastFrameAt else startedAt)
                if (failures >= FAILURE_LIMIT && stalled != 0L && now - stalled > STALE_MS) {
                    healthy = false
                    onStatus("Captura por accesibilidad sin respuesta · reintentando")
                }
            }
            if (lastFrameAt != 0L && now - lastFrameAt > STALE_MS) {
                healthy = false
            }
            if (active && !inFlight) capture()
            handler.postDelayed(this, INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        startedAt = SystemClock.elapsedRealtime()
        lastFrameAt = 0L
        inFlight = false
        inFlightSince = 0L
        failures = 0
        healthy = true
        announced = false
        hasPixels = false
        probeValid = false
        contentInitialized = false
        handler.post(loop)
    }

    fun isRunning(): Boolean = running

    fun isStale(): Boolean {
        if (!running) return true
        if (!healthy) return true
        if (!active) return false
        val now = SystemClock.elapsedRealtime()
        val reference = if (lastFrameAt != 0L) lastFrameAt else startedAt
        return reference != 0L && now - reference > STALE_MS
    }

    fun setActive(value: Boolean) {
        active = value
        if (value) requestRefresh()
    }

    fun update(newSlots: List<LedSlot>) {
        if (out.size != newSlots.size) out = IntArray(newSlots.size)
        slots = newSlots
        requestRefresh()
    }

    /** Re-muestrea inmediatamente la última captura si la pantalla está estática. */
    fun requestRefresh() {
        handler.post {
            if (!running || !active || !hasPixels) return@post
            samplePixels(pixels, pixelsW, pixelsH, isStatic = true)
            onFrame(out)
        }
    }

    fun stop() {
        running = false
        hasPixels = false
        probeValid = false
        pixels = IntArray(0)
        pixelsW = 0
        pixelsH = 0
        out = IntArray(0)
        handler.removeCallbacksAndMessages(null)
        handler.post { thread.quitSafely() }
    }

    private fun capture() {
        inFlight = true
        inFlightSince = SystemClock.elapsedRealtime()
        val sent = CaptureAccessibilityService.screenshot { bitmap ->
            if (bitmap == null) {
                inFlight = false
                inFlightSince = 0L
                if (running) {
                    failures++
                    val now = SystemClock.elapsedRealtime()
                    val ref = if (lastFrameAt != 0L) lastFrameAt else startedAt
                    if (failures >= FAILURE_LIMIT && ref != 0L && now - ref > STALE_MS) {
                        healthy = false
                        onStatus("Captura por accesibilidad no disponible · revisa el permiso")
                    } else if (hasPixels && active) {
                        // En pantallas estáticas algunos equipos rechazan capturas seguidas:
                        // se mantiene vivo el último fotograma sin cortar la tira.
                        handler.post {
                            if (running && active && hasPixels) {
                                samplePixels(pixels, pixelsW, pixelsH, isStatic = true)
                                onFrame(out)
                            }
                        }
                    }
                }
                return@screenshot
            }
            handler.post {
                inFlight = false
                inFlightSince = 0L
                if (!running) {
                    bitmap.recycle()
                    return@post
                }
                failures = 0
                healthy = true
                try {
                    sample(bitmap)
                    bitmap.recycle()
                    lastFrameAt = SystemClock.elapsedRealtime()
                    if (!announced) {
                        announced = true
                        onStatus("Capturando por accesibilidad · ~3 FPS")
                    }
                    onFrame(out)
                } catch (t: Throwable) {
                    runCatching { bitmap.recycle() }
                    failures++
                    if (failures >= FAILURE_LIMIT) healthy = false
                    if (failures == FAILURE_LIMIT) {
                        onStatus("Error leyendo la captura: ${t.message}")
                    }
                }
            }
        }
        if (!sent) {
            inFlight = false
            inFlightSince = 0L
            if (running) {
                failures++
                if (failures >= FAILURE_LIMIT) healthy = false
                if (failures == 3) {
                    onStatus("Activa el servicio de accesibilidad para la captura compat")
                }
            }
        }
    }

    /** Reduce la imagen y calcula el color de cada LED en su borde. */
    private fun sample(bitmap: Bitmap) {
        val maxWidth = when (quality) {
            0 -> 320
            1 -> 480
            else -> 640
        }
        val small = if (bitmap.width > maxWidth) {
            Bitmap.createScaledBitmap(
                bitmap,
                maxWidth,
                (bitmap.height.toLong() * maxWidth / bitmap.width).toInt().coerceAtLeast(2),
                true
            )
        } else {
            null
        }
        val source = small ?: bitmap
        val w = source.width.coerceAtLeast(2)
        val h = source.height.coerceAtLeast(2)
        val needed = w * h
        if (pixels.size < needed) pixels = IntArray(needed)
        source.getPixels(pixels, 0, w, 0, 0, w, h)
        pixelsW = w
        pixelsH = h
        hasPixels = true
        if (small != null) runCatching { small.recycle() }

        val isStatic = checkStaticAndUpdateProbe(pixels, w, h)
        samplePixels(pixels, w, h, isStatic)
    }

    private fun checkStaticAndUpdateProbe(buf: IntArray, w: Int, h: Int): Boolean {
        var staticFrame = probeValid
        var pIdx = 0
        for (ry in 0 until PROBE_ROWS) {
            val y = ((ry + 0.5f) * h / PROBE_ROWS).toInt().coerceIn(0, h - 1)
            val rowOff = y * w
            for (rx in 0 until PROBE_COLS) {
                val x = ((rx + 0.5f) * w / PROBE_COLS).toInt().coerceIn(0, w - 1)
                val c = buf[rowOff + x]
                if (staticFrame) {
                    val prev = probePrev[pIdx]
                    val dr = abs(((c ushr 16) and 0xFF) - ((prev ushr 16) and 0xFF))
                    val dg = abs(((c ushr 8) and 0xFF) - ((prev ushr 8) and 0xFF))
                    val db = abs((c and 0xFF) - (prev and 0xFF))
                    if (dr > 2 || dg > 2 || db > 2) staticFrame = false
                }
                if (!staticFrame || !probeValid) probePrev[pIdx] = c
                pIdx++
            }
        }
        probeValid = true
        return staticFrame
    }

    private fun samplePixels(buf: IntArray, w: Int, h: Int, isStatic: Boolean) {
        if (!isStatic || !contentInitialized) {
            updateContent(buf, w, h)
            contentInitialized = true
        } else if (windowRect != null) {
            windowHoldUntil = SystemClock.elapsedRealtime() + WINDOW_HOLD_MS
        }

        if (BuildConfig.DEBUG && SystemClock.elapsedRealtime() - lastDebugMs > 3_000L) {
            lastDebugMs = SystemClock.elapsedRealtime()
            var sum = 0L
            val total = w * h
            for (i in 0 until total) {
                val c = buf[i]
                sum += ((c ushr 16) and 0xFF) + ((c ushr 8) and 0xFF) + (c and 0xFF)
            }
            android.util.Log.i(
                "ScreenshotSampler",
                "frame ${w}x${h} avg=${sum / 3 / total} " +
                    "content=${"%.2f".format(contentL)},${"%.2f".format(contentT)}.." +
                    "${"%.2f".format(contentR)},${"%.2f".format(contentB)}"
            )
        }

        val areaL = (contentL * w).toInt().coerceIn(0, w - 1)
        val areaT = (contentT * h).toInt().coerceIn(0, h - 1)
        val areaR = ((contentR * w).toInt().coerceIn(areaL + 1, w)) - 1
        val areaB = ((contentB * h).toInt().coerceIn(areaT + 1, h)) - 1

        val currentSlots = slots
        val n = minOf(currentSlots.size, out.size)
        val maxAlong = if (quality >= 2) 24 else 12
        val maxDepth = if (quality >= 2) 8 else 5

        if (quality == 0) {
            java.util.Arrays.fill(sideColor, 0)
            java.util.Arrays.fill(sideCount, 0)
            java.util.Arrays.fill(sumR, 0L)
            java.util.Arrays.fill(sumG, 0L)
            java.util.Arrays.fill(sumB, 0L)
            for (i in 0 until n) {
                val c = sampleSlotDense(buf, w, areaL, areaT, areaR, areaB, currentSlots[i], 12, 5)
                val e = currentSlots[i].edge.ordinal
                sumR[e] += (c ushr 16) and 0xFF
                sumG[e] += (c ushr 8) and 0xFF
                sumB[e] += c and 0xFF
                sideCount[e]++
                sideColor[e] = c
            }
            for (e in 0 until 4) {
                val cnt = sideCount[e]
                if (cnt > 0) {
                    sideColor[e] = (0xFF shl 24) or
                        (((sumR[e] / cnt).toInt()) shl 16) or
                        (((sumG[e] / cnt).toInt()) shl 8) or
                        ((sumB[e] / cnt).toInt())
                }
            }
            for (i in 0 until n) out[i] = sideColor[currentSlots[i].edge.ordinal]
        } else {
            for (i in 0 until n) {
                out[i] = sampleSlotDense(buf, w, areaL, areaT, areaR, areaB, currentSlots[i], maxAlong, maxDepth)
            }
        }
    }

    private fun updateContent(pixels: IntArray, w: Int, h: Int) {
        if (!detectBars) {
            contentL = 0f
            contentT = 0f
            contentR = 1f
            contentB = 1f
            windowRect = null
            windowCandidate = null
            windowHits = 0
            windowHoldUntil = 0L
            return
        }
        val window = ContentDetector.detect(w, h) { x, y ->
            val c = pixels[y.coerceIn(0, h - 1) * w + x.coerceIn(0, w - 1)]
            (((c ushr 16) and 0xFF) * 77 +
                ((c ushr 8) and 0xFF) * 151 +
                (c and 0xFF) * 28) shr 8
        }
        val now = SystemClock.elapsedRealtime()
        if (window != null) {
            val candidate = windowCandidate
            if (candidate != null && candidate.closeTo(window)) {
                windowHits++
            } else {
                windowCandidate = window
                windowHits = 1
            }
            if (windowHits >= 3) {
                val current = windowRect
                val contained = current != null &&
                    window.l >= current.l - 0.02f &&
                    window.t >= current.t - 0.02f &&
                    window.r <= current.r + 0.02f &&
                    window.b <= current.b + 0.02f
                val sameEnough = current != null && current.closeTo(window, 0.03f)
                if (!sameEnough && !(current != null && contained && now < windowHoldUntil)) {
                    windowRect = window
                }
                windowHoldUntil = now + WINDOW_HOLD_MS
            }
        } else {
            windowCandidate = null
            windowHits = 0
        }
        if (windowRect != null && now > windowHoldUntil) {
            windowRect = null
        }

        val wr = windowRect
        val targetL = wr?.l ?: 0f
        val targetT = wr?.t ?: 0f
        val targetR = wr?.r ?: 1f
        val targetB = wr?.b ?: 1f
        if (!contentInitialized) {
            contentL = targetL
            contentT = targetT
            contentR = targetR
            contentB = targetB
        } else {
            contentL = approach(contentL, targetL)
            contentT = approach(contentT, targetT)
            contentR = approach(contentR, targetR)
            contentB = approach(contentB, targetB)
        }
    }

    private fun sampleSlotDense(
        pixels: IntArray,
        w: Int,
        areaL: Int,
        areaT: Int,
        areaR: Int,
        areaB: Int,
        slot: LedSlot,
        maxAlong: Int,
        maxDepth: Int
    ): Int {
        val aw = (areaR - areaL + 1).coerceAtLeast(1)
        val ah = (areaB - areaT + 1).coerceAtLeast(1)
        val horizontal = slot.edge == LedEdge.TOP || slot.edge == LedEdge.BOTTOM
        val bandY = (slot.ry * 2f * ah).toInt().coerceIn(1, (ah / 2).coerceAtLeast(1))
        val bandX = (slot.rx * 2f * aw).toInt().coerceIn(1, (aw / 2).coerceAtLeast(1))

        var x0: Int
        var x1: Int
        var y0: Int
        var y1: Int
        if (horizontal) {
            val cx = areaL + slot.x * aw
            val hx = slot.rx * aw
            x0 = (cx - hx).toInt().coerceIn(areaL, areaR)
            x1 = (cx + hx).toInt().coerceIn(areaL, areaR)
            if (slot.edge == LedEdge.TOP) {
                y0 = areaT
                y1 = (areaT + bandY - 1).coerceIn(areaT, areaB)
            } else {
                y0 = (areaB - bandY + 1).coerceIn(areaT, areaB)
                y1 = areaB
            }
        } else {
            val cy = areaT + slot.y * ah
            val hy = slot.ry * ah
            y0 = (cy - hy).toInt().coerceIn(areaT, areaB)
            y1 = (cy + hy).toInt().coerceIn(areaT, areaB)
            if (slot.edge == LedEdge.LEFT) {
                x0 = areaL
                x1 = (areaL + bandX - 1).coerceIn(areaL, areaR)
            } else {
                x0 = (areaR - bandX + 1).coerceIn(areaL, areaR)
                x1 = areaR
            }
        }
        if (x1 < x0) { val tmp = x0; x0 = x1; x1 = tmp }
        if (y1 < y0) { val tmp = y0; y0 = y1; y1 = tmp }

        val spanX = x1 - x0 + 1
        val spanY = y1 - y0 + 1
        val stepX = if (horizontal) (spanX / maxAlong).coerceAtLeast(1) else (spanX / maxDepth).coerceAtLeast(1)
        val stepY = if (horizontal) (spanY / maxDepth).coerceAtLeast(1) else (spanY / maxAlong).coerceAtLeast(1)

        var rAcc = 0L
        var gAcc = 0L
        var bAcc = 0L
        var wAcc = 0L

        var py = y0
        while (py <= y1) {
            val rowOff = py * w
            val wy = when (slot.edge) {
                LedEdge.TOP -> (y1 - py) + 2
                LedEdge.BOTTOM -> (py - y0) + 2
                else -> 1
            }
            var px = x0
            while (px <= x1) {
                val weight = when (slot.edge) {
                    LedEdge.LEFT -> (x1 - px) + 2
                    LedEdge.RIGHT -> (px - x0) + 2
                    else -> wy
                }
                val c = pixels[rowOff + px]
                rAcc += ((c ushr 16) and 0xFF) * weight
                gAcc += ((c ushr 8) and 0xFF) * weight
                bAcc += (c and 0xFF) * weight
                wAcc += weight
                px += stepX
            }
            py += stepY
        }
        return if (wAcc > 0L) {
            val r = ((rAcc + wAcc / 2) / wAcc).toInt().coerceIn(0, 255)
            val g = ((gAcc + wAcc / 2) / wAcc).toInt().coerceIn(0, 255)
            val b = ((bAcc + wAcc / 2) / wAcc).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        } else {
            0xFF000000.toInt()
        }
    }

    private fun approach(current: Float, target: Float): Float {
        val delta = target - current
        if (delta > -0.004f && delta < 0.004f) return target
        return current + delta * 0.45f
    }

    companion object {
        private const val INTERVAL_MS = 360L
        private const val CAPTURE_TIMEOUT_MS = 2_500L
        private const val STALE_MS = 10_000L
        private const val FAILURE_LIMIT = 12
        private const val WINDOW_HOLD_MS = 15_000L
        private const val PROBE_COLS = 12
        private const val PROBE_ROWS = 8
        private const val PROBE_COUNT = PROBE_COLS * PROBE_ROWS
    }
}
