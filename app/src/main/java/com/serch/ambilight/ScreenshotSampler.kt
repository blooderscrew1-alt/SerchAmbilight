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
    private var lastFrameNs = 0L
    private var lastDebugMs = 0L

    private var contentL = 0f
    private var contentT = 0f
    private var contentR = 1f
    private var contentB = 1f

    private var windowRect: ContentDetector.Rect? = null
    private var windowCandidate: ContentDetector.Rect? = null
    private var windowHits = 0
    private var windowHoldUntil = 0L

    /**
     * Instalación de LEDs activa. Se puede cambiar en caliente (sin reiniciar
     * la captura) cuando el usuario modifica los contadores de LEDs.
     */
    @Volatile
    private var slots: List<LedSlot> = initialSlots

    private var out = IntArray(initialSlots.size)

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.elapsedRealtime()
            // Petición que nunca obtuvo respuesta: se descarta y se reintenta.
            // Si además se repite, el sampler queda marcado como no sano y el
            // servicio lo reconstruye.
            if (inFlight && inFlightSince != 0L && now - inFlightSince > CAPTURE_TIMEOUT_MS) {
                inFlight = false
                inFlightSince = 0L
                failures += 3
                if (failures >= FAILURE_LIMIT) healthy = false
                if (failures == FAILURE_LIMIT) {
                    onStatus("Captura por accesibilidad sin respuesta · reintentando")
                }
            }
            // Sin ninguna captura válida durante este tiempo: el sampler se marca
            // como no fiable para que AmbilightEngine lo reconstruya.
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
        handler.post(loop)
    }

    fun isRunning(): Boolean = running

    /**
     * ¿La captura dejó de ser fiable? A diferencia de una imagen estática en
     * MediaProjection (que puede no generar fotogramas nuevos), aquí cada
     * petición debería responder siempre; un sampler mudo es un fallo real.
     */
    fun isStale(): Boolean {
        if (!running) return true
        if (!healthy) return true
        if (!active) return false
        val now = SystemClock.elapsedRealtime()
        val reference = if (lastFrameAt != 0L) lastFrameAt else startedAt
        return reference != 0L && now - reference > STALE_MS
    }

    /** Pausa/reactiva las capturas sin liberar el servicio de accesibilidad. */
    fun setActive(value: Boolean) {
        active = value
    }

    /**
     * Aplica una instalación nueva sin reiniciar el hilo de captura.
     *
     * Antes los contadores sólo se leían al construir el sampler, así que al
     * subir el número de LEDs la captura por accesibilidad seguía enviando el
     * total antiguo y las últimas LEDs de la tira nunca se encendían.
     */
    fun update(newSlots: List<LedSlot>) {
        if (out.size != newSlots.size) out = IntArray(newSlots.size)
        slots = newSlots
    }

    fun stop() {
        running = false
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
                    if (failures >= FAILURE_LIMIT) healthy = false
                    // El primer fallo suele ser el límite de 333 ms; se avisa
                    // sólo si persiste.
                    if (failures == FAILURE_LIMIT) {
                        onStatus("Captura por accesibilidad no disponible · revisa el permiso")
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
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        updateContent(pixels, w, h)
        if (BuildConfig.DEBUG && SystemClock.elapsedRealtime() - lastDebugMs > 3_000L) {
            lastDebugMs = SystemClock.elapsedRealtime()
            var sum = 0L
            for (c in pixels) {
                sum += ((c ushr 16) and 0xFF) + ((c ushr 8) and 0xFF) + (c and 0xFF)
            }
            android.util.Log.i(
                "ScreenshotSampler",
                "frame ${w}x${h} avg=${sum / 3 / pixels.size} " +
                    "content=${"%.2f".format(contentL)},${"%.2f".format(contentT)}.." +
                    "${"%.2f".format(contentR)},${"%.2f".format(contentB)}"
            )
        }
        val areaL = (contentL * w).toInt().coerceIn(0, w - 1)
        val areaT = (contentT * h).toInt().coerceIn(0, h - 1)
        val areaR = ((contentR * w).toInt().coerceIn(areaL + 1, w)) - 1
        val areaB = ((contentB * h).toInt().coerceIn(areaT + 1, h)) - 1

        val taps = when (quality) {
            0 -> 1
            1 -> 5
            else -> 9
        }
        val depths = if (quality >= 2) 5 else 3

        if (quality == 0) {
            // Un color predominante por lado.
            val side = IntArray(4)
            val count = IntArray(4)
            val sumR = LongArray(4)
            val sumG = LongArray(4)
            val sumB = LongArray(4)
            for (i in slots.indices) {
                val c = sampleSlot(pixels, w, h, areaL, areaT, areaR, areaB, slots[i], taps, depths)
                val e = slots[i].edge.ordinal
                sumR[e] += (c ushr 16) and 0xFF
                sumG[e] += (c ushr 8) and 0xFF
                sumB[e] += c and 0xFF
                count[e]++
                side[e] = c
            }
            for (e in 0 until 4) {
                if (count[e] > 0) {
                    side[e] = (0xFF shl 24) or
                        (((sumR[e] / count[e]).toInt()) shl 16) or
                        (((sumG[e] / count[e]).toInt()) shl 8) or
                        ((sumB[e] / count[e]).toInt())
                }
            }
            for (i in slots.indices) out[i] = side[slots[i].edge.ordinal]
        } else {
            for (i in slots.indices) {
                out[i] = sampleSlot(pixels, w, h, areaL, areaT, areaR, areaB, slots[i], taps, depths)
            }
        }

        if (small != null) runCatching { small.recycle() }
    }

    /**
     * Detecta la ventana de vídeo activa. Se mantiene unos segundos ante
     * escenas oscuras para que el recorte no baile.
     */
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
            // Tres detecciones seguidas para aceptar un cambio de ventana.
            if (windowHits >= 3) {
                val current = windowRect
                // Si la nueva caja está contenida en la actual, probablemente
                // sea la misma ventana con una escena oscura: se conserva la
                // grande para no encoger el muestreo.
                val contained = current != null &&
                    window.l >= current.l - 0.02f &&
                    window.t >= current.t - 0.02f &&
                    window.r <= current.r + 0.02f &&
                    window.b <= current.b + 0.02f
                // Zona muerta: cambios mínimos no mueven el muestreo.
                val sameEnough = current != null && current.closeTo(window, 0.03f)
                if (!sameEnough && !(current != null && contained && now < windowHoldUntil)) {
                    val changed = current == null || !current.closeTo(window, 0.02f)
                    windowRect = window
                    if (changed && BuildConfig.DEBUG) {
                        android.util.Log.i(
                            "ScreenshotSampler",
                            "ventana activa l=${"%.3f".format(window.l)} " +
                                "t=${"%.3f".format(window.t)} r=${"%.3f".format(window.r)} " +
                                "b=${"%.3f".format(window.b)}"
                        )
                    }
                }
                windowHoldUntil = now + WINDOW_HOLD_MS
            }
        } else {
            windowCandidate = null
            windowHits = 0
        }
        if (windowRect != null && now > windowHoldUntil) {
            windowRect = null
            if (BuildConfig.DEBUG) {
                android.util.Log.i("ScreenshotSampler", "sin ventana · pantalla completa")
            }
        }

        val target = windowRect
        contentL = approach(contentL, target?.l ?: 0f)
        contentT = approach(contentT, target?.t ?: 0f)
        contentR = approach(contentR, target?.r ?: 1f)
        contentB = approach(contentB, target?.b ?: 1f)
    }

    private fun sampleSlot(
        pixels: IntArray,
        w: Int,
        h: Int,
        areaL: Int,
        areaT: Int,
        areaR: Int,
        areaB: Int,
        slot: LedSlot,
        taps: Int,
        depths: Int
    ): Int {
        val aw = (areaR - areaL + 1).coerceAtLeast(1)
        val ah = (areaB - areaT + 1).coerceAtLeast(1)
        val horizontal = slot.edge == LedEdge.TOP || slot.edge == LedEdge.BOTTOM
        val bandY = (slot.ry * 2f * ah).toInt().coerceIn(1, (ah / 2).coerceAtLeast(1))
        val bandX = (slot.rx * 2f * aw).toInt().coerceIn(1, (aw / 2).coerceAtLeast(1))

        val x0: Int
        val x1: Int
        val y0: Int
        val y1: Int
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

        val outer = if (slot.edge == LedEdge.TOP || slot.edge == LedEdge.LEFT) 0 else depths - 1
        var rAcc = 0
        var gAcc = 0
        var bAcc = 0
        var count = 0
        // Bloque 2x2 hacia el interior por cada punto: a Media/Alta el ruido de
        // compresión de un píxel aislado hacía fluctuar el color de cada LED.
        val box = 2
        for (tap in 0 until taps) {
            val f = if (taps == 1) 0.5f else tap.toFloat() / (taps - 1)
            for (k in 0 until depths) {
                val frac = if (depths == 1) 0.5f else k.toFloat() / (depths - 1)
                val px = if (horizontal) {
                    (x0 + ((x1 - x0) * f).toInt()).coerceIn(0, w - 1)
                } else {
                    (x0 + ((x1 - x0) * frac).toInt()).coerceIn(0, w - 1)
                }
                val py = if (horizontal) {
                    (y0 + ((y1 - y0) * frac).toInt()).coerceIn(0, h - 1)
                } else {
                    (y0 + ((y1 - y0) * f).toInt()).coerceIn(0, h - 1)
                }
                val weight = (depths - abs(k - outer)).coerceAtLeast(1) + (if (k == outer) 2 else 0)
                val bx0 = if (slot.edge == LedEdge.RIGHT) px - box + 1 else px
                val by0 = if (slot.edge == LedEdge.BOTTOM) py - box + 1 else py
                for (yy in by0 until by0 + box) {
                    val sy = yy.coerceIn(areaT, areaB)
                    for (xx in bx0 until bx0 + box) {
                        val sx = xx.coerceIn(areaL, areaR)
                        val c = pixels[sy * w + sx]
                        rAcc += ((c ushr 16) and 0xFF) * weight
                        gAcc += ((c ushr 8) and 0xFF) * weight
                        bAcc += (c and 0xFF) * weight
                        count += weight
                    }
                }
            }
        }
        return if (count > 0) {
            (0xFF shl 24) or ((rAcc / count) shl 16) or ((gAcc / count) shl 8) or (bAcc / count)
        } else {
            0xFF000000.toInt()
        }
    }

    /** Cambio suave del recorte para que la zona no parpadee LED a LED. */
    private fun approach(current: Float, target: Float): Float {
        val delta = target - current
        if (delta > -0.004f && delta < 0.004f) return target
        return current + delta * 0.25f
    }

    companion object {
        /** Límite del sistema: una captura cada ~333 ms. Se usa un poco más. */
        private const val INTERVAL_MS = 360L

        /** Petición sin callback tras este tiempo: se descarta y se reintenta. */
        private const val CAPTURE_TIMEOUT_MS = 2_500L

        /** Sin ninguna captura válida durante este tiempo: sampler no fiable. */
        private const val STALE_MS = 8_000L

        private const val FAILURE_LIMIT = 6

        /** Tiempo que se mantiene la ventana detectada ante escenas oscuras. */
        private const val WINDOW_HOLD_MS = 15_000L
    }
}
