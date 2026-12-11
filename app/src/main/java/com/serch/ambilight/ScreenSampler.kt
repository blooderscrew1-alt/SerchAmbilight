package com.serch.ambilight

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import kotlin.math.abs

/**
 * Captura la pantalla con MediaProjection a baja resolución y muestrea la
 * banda perimetral. Cada LED recibe el color medio exacto de su zona.
 *
 * Optimizaciones clave:
 *  - Copia en bloque el ByteBuffer nativo a un ByteArray reutilizable y libera
 *    el Image de inmediato para evitar atascos en SurfaceFlinger y eliminar
 *    miles de llamadas JNI por fotograma.
 *  - Muestreo denso por área sobre el ByteArray para obtener precisión exacta
 *    sin parpadeos de subpíxel ni saltos por compresión.
 *  - Detección de escena estática: congela el recorte de barras negras y la
 *    red de rescate cuando la imagen no cambia, y mantiene un latido periódico
 *    para que los LEDs converjan al color exacto y no se pierda la captura ni
 *    el keep-alive en escenas quietas.
 */
class ScreenSampler(
    private val context: Context,
    private val projection: MediaProjection,
    private val onError: (String) -> Unit
) {

    private val thread = HandlerThread("serch-capture").apply { start() }
    private val handler = Handler(thread.looper)

    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null

    @Volatile private var running = false
    @Volatile private var active = true
    @Volatile private var slots: List<LedSlot> = emptyList()
    @Volatile private var quality: Int = 1
    @Volatile private var detectBars: Boolean = true
    @Volatile private var targetFps: Int = 30
    @Volatile private var compat: Boolean = false
    @Volatile private var frameCallback: ((IntArray) -> Unit)? = null

    private var out: IntArray = IntArray(0)
    private var frameIndex = 0
    private var lastFrameNs = 0L
    private var contentLeft = 0f
    private var contentTop = 0f
    private var contentRight = 1f
    private var contentBottom = 1f
    private var contentInitialized = false

    // Último búfer capturado para re-muestrear en imágenes estáticas o al cambiar ajustes.
    private var frameBytes = ByteArray(0)
    private var frameBytesLen = 0
    private var frameW = 0
    private var frameH = 0
    private var frameRowStride = 0
    private var framePixelStride = 4
    private var hasFrame = false

    // Rejilla de 12x8 puntos RGB para detectar rápidamente si la pantalla está quieta.
    private val probePrev = ByteArray(PROBE_COUNT * 3)
    private var probeValid = false
    private var staticSettleLeft = 0

    // Zona activa de vídeo cuando no ocupa toda la pantalla (IPTV con menús).
    private var windowRect: ContentDetector.Rect? = null
    private var windowCandidate: ContentDetector.Rect? = null
    private var windowHits = 0
    private var windowHoldUntil = 0L

    // Recorte de rescate por borde (0 = sin rescate), con histéresis para evitar saltos.
    private val rescueFrac = FloatArray(4)
    private val rescueDarkHits = IntArray(4)
    private val rescueLiveHits = IntArray(4)

    // Rectángulos reutilizables por borde para evitar asignaciones por fotograma.
    private val edgeAreas = Array(4) { RectI(0, 0, 0, 0) }
    private val baseRect = RectI(0, 0, 0, 0)
    private val probeRect = RectI(0, 0, 0, 0)
    private val sideColor = IntArray(4)
    private val baseLum = FloatArray(4)

    var captureWidth: Int = 0
        private set
    var captureHeight: Int = 0
        private set

    private val staticRefreshTask = Runnable {
        if (!running || !active) return@Runnable
        val ir = reader
        if (ir != null) {
            val pending = runCatching { ir.acquireLatestImage() }.getOrNull()
            if (pending != null) {
                consumeImage(pending)
                return@Runnable
            }
        }
        if (!hasFrame || staticSettleLeft <= 0) return@Runnable
        staticSettleLeft--
        processCurrentFrame(isStatic = true)
        if (staticSettleLeft > 0) {
            handler.postDelayed(staticRefreshTaskRef, STATIC_SETTLE_MS)
        }
    }
    private val staticRefreshTaskRef: Runnable = staticRefreshTask

    fun start(
        initialSlots: List<LedSlot>,
        initialQuality: Int,
        bars: Boolean,
        fps: Int,
        compatMode: Boolean,
        onFrame: (IntArray) -> Unit
    ) {
        if (running) {
            update(initialSlots, initialQuality, bars, fps)
            frameCallback = onFrame
            active = true
            requestRefresh()
            return
        }
        slots = initialSlots
        quality = initialQuality
        detectBars = bars
        targetFps = fps.coerceIn(15, 60)
        compat = compatMode
        frameCallback = onFrame
        active = true
        out = IntArray(initialSlots.size)

        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager)
            .defaultDisplay.getRealMetrics(dm)

        val maxWidth = when (quality) {
            0 -> 320
            1 -> 480
            else -> 640
        }
        val scale = minOf(1f, maxWidth.toFloat() / dm.widthPixels.coerceAtLeast(1))
        captureWidth = ((dm.widthPixels * scale).toInt().coerceAtLeast(64)) and 0x7FFFFFFE
        captureHeight = ((dm.heightPixels * scale).toInt().coerceAtLeast(64)) and 0x7FFFFFFE

        try {
            val ir = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 2)
            reader = ir
            ir.setOnImageAvailableListener({ r -> handleImage(r) }, handler)
            val flags = if (compat) {
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
            } else {
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
            }
            display = projection.createVirtualDisplay(
                "SerchAmbilight",
                captureWidth,
                captureHeight,
                dm.densityDpi.coerceAtLeast(120),
                flags,
                ir.surface,
                null,
                handler
            )
            running = true
        } catch (t: Throwable) {
            running = false
            onError(t.message ?: "No se pudo iniciar la captura")
            releaseInternal()
        }
    }

    fun update(newSlots: List<LedSlot>, newQuality: Int, bars: Boolean, fps: Int) {
        if (newQuality != quality) java.util.Arrays.fill(rescueFrac, 0f)
        slots = newSlots
        quality = newQuality
        detectBars = bars
        targetFps = fps.coerceIn(15, 60)
        if (out.size != newSlots.size) out = IntArray(newSlots.size)
        if (!bars) resetContentRect()
        requestRefresh()
    }

    /** Re-muestrea inmediatamente el último fotograma si la pantalla está estática. */
    fun requestRefresh() {
        handler.post {
            if (!running || !active || !hasFrame) return@post
            processCurrentFrame(isStatic = true)
            staticSettleLeft = 4
            handler.removeCallbacks(staticRefreshTask)
            handler.postDelayed(staticRefreshTask, STATIC_SETTLE_MS)
        }
    }

    private fun resetContentRect() {
        contentLeft = 0f
        contentTop = 0f
        contentRight = 1f
        contentBottom = 1f
        contentInitialized = false
        windowRect = null
        windowCandidate = null
        windowHits = 0
        windowHoldUntil = 0L
        java.util.Arrays.fill(rescueFrac, 0f)
        java.util.Arrays.fill(rescueDarkHits, 0)
        java.util.Arrays.fill(rescueLiveHits, 0)
    }

    fun isRunning(): Boolean = running

    /** ¿El VirtualDisplay sigue vivo y válido? */
    fun isDisplayAlive(): Boolean = running && display != null

    fun stop() {
        running = false
        active = false
        handler.removeCallbacks(staticRefreshTask)
        releaseInternal()
    }

    /** Pausa/reactiva la entrega de fotogramas sin liberar el VirtualDisplay. */
    fun setActive(value: Boolean) {
        active = value
        if (value) {
            requestRefresh()
        } else {
            handler.removeCallbacks(staticRefreshTask)
        }
    }

    fun release() {
        stop()
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    private fun releaseInternal() {
        frameCallback = null
        hasFrame = false
        probeValid = false
        contentInitialized = false
        staticSettleLeft = 0
        handler.removeCallbacks(staticRefreshTask)
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { display?.release() }
        runCatching { reader?.close() }
        display = null
        reader = null
        frameBytes = ByteArray(0)
        frameBytesLen = 0
        out = IntArray(0)
    }

    private fun handleImage(ir: ImageReader) {
        if (!running) return
        if (!active) {
            // Hay que seguir drenando la cola aunque no se use el fotograma,
            // o el productor del VirtualDisplay se bloquea.
            runCatching { ir.acquireLatestImage()?.close() }
            return
        }
        val fps = targetFps.coerceIn(15, 60)
        val now = System.nanoTime()
        if (fps < 58 && lastFrameNs != 0L) {
            val minInterval = 1_000_000_000L / fps
            if (now - lastFrameNs < (minInterval * 0.72f).toLong()) {
                runCatching { ir.acquireLatestImage()?.close() }
                return
            }
        }
        val image = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return
        lastFrameNs = now
        consumeImage(image)
    }

    private fun consumeImage(image: android.media.Image) {
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val w = image.width.coerceAtLeast(1)
            val h = image.height.coerceAtLeast(1)
            buffer.position(0)
            val len = buffer.remaining()
            if (len <= 0) return
            if (frameBytes.size < len) frameBytes = ByteArray(len)
            buffer.get(frameBytes, 0, len)
            frameBytesLen = len
            frameW = w
            frameH = h
            frameRowStride = rowStride
            framePixelStride = pixelStride
            hasFrame = true
        } catch (t: Throwable) {
            onError(t.message ?: "Error leyendo la pantalla")
            return
        } finally {
            // Liberar el Image inmediatamente antes de procesar para que
            // SurfaceFlinger no se bloquee esperando un búfer libre.
            runCatching { image.close() }
        }

        val isStatic = checkStaticAndUpdateProbe(frameBytes, frameBytesLen, frameRowStride, framePixelStride, frameW, frameH)
        processCurrentFrame(isStatic = isStatic)

        // Tras cualquier fotograma real se programan unos ciclos cortos para que
        // el suavizado converja exacto si la pantalla queda quieta justo después;
        // al llegar a 0 el muestreo descansa al 0 % de CPU mientras el keep-alive
        // del motor mantiene viva la tira sin re-muestrear.
        staticSettleLeft = if (isStatic) 2 else 6
        handler.removeCallbacks(staticRefreshTask)
        handler.postDelayed(staticRefreshTask, STATIC_SETTLE_MS)
    }

    private fun processCurrentFrame(isStatic: Boolean) {
        if (!running || !active || !hasFrame) return
        val buf = frameBytes
        val limit = frameBytesLen
        val w = frameW
        val h = frameH
        val rowStride = frameRowStride
        val pixelStride = framePixelStride

        if (detectBars) {
            if (!isStatic && (frameIndex % 8 == 0 || !contentInitialized)) {
                detectContent(buf, limit, rowStride, pixelStride, w, h)
                contentInitialized = true
            } else if (isStatic && windowRect != null) {
                // En una imagen estática oscura no caduca la ventana activa.
                windowHoldUntil = SystemClock.elapsedRealtime() + WINDOW_HOLD_MS
            }
        }
        frameIndex++
        val colors = out
        if (colors.isEmpty()) return
        sample(buf, limit, rowStride, pixelStride, w, h, colors, isStatic)
        frameCallback?.invoke(colors)
    }

    /** Comprueba 96 puntos repartidos para detectar escenas estáticas sin coste perceptible. */
    private fun checkStaticAndUpdateProbe(
        buf: ByteArray,
        limit: Int,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int
    ): Boolean {
        var staticFrame = probeValid
        var pIdx = 0
        for (ry in 0 until PROBE_ROWS) {
            val y = ((ry + 0.5f) * h / PROBE_ROWS).toInt().coerceIn(0, h - 1)
            val rowOff = y * rowStride
            for (rx in 0 until PROBE_COLS) {
                val x = ((rx + 0.5f) * w / PROBE_COLS).toInt().coerceIn(0, w - 1)
                val idx = rowOff + x * pixelStride
                if (idx >= 0 && idx + 2 < limit) {
                    val r = buf[idx].toInt() and 0xFF
                    val g = buf[idx + 1].toInt() and 0xFF
                    val b = buf[idx + 2].toInt() and 0xFF
                    if (staticFrame) {
                        val pr = probePrev[pIdx].toInt() and 0xFF
                        val pg = probePrev[pIdx + 1].toInt() and 0xFF
                        val pb = probePrev[pIdx + 2].toInt() and 0xFF
                        if (abs(r - pr) > 2 || abs(g - pg) > 2 || abs(b - pb) > 2) {
                            staticFrame = false
                        }
                    }
                    if (!staticFrame || !probeValid) {
                        probePrev[pIdx] = r.toByte()
                        probePrev[pIdx + 1] = g.toByte()
                        probePrev[pIdx + 2] = b.toByte()
                    }
                }
                pIdx += 3
            }
        }
        probeValid = true
        return staticFrame
    }

    private class RectI(var l: Int, var r: Int, var t: Int, var b: Int) {
        val w: Int get() = (r - l + 1).coerceAtLeast(1)
        val h: Int get() = (b - t + 1).coerceAtLeast(1)
        fun set(nl: Int, nr: Int, nt: Int, nb: Int) {
            l = nl; r = nr; t = nt; b = nb
        }
    }

    /**
     * Muestreo denso exclusivo del perímetro sobre ByteArray en memoria.
     */
    private fun sample(
        buf: ByteArray,
        limit: Int,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int,
        colors: IntArray,
        isStatic: Boolean
    ) {
        val list = slots
        val n = minOf(list.size, colors.size)
        if (n == 0) return

        val baseL = if (detectBars) (contentLeft * w).toInt().coerceIn(0, w - 1) else 0
        val baseR = if (detectBars) ((contentRight * w).toInt().coerceIn(1, w)) - 1 else w - 1
        val baseT = if (detectBars) (contentTop * h).toInt().coerceIn(0, h - 1) else 0
        val baseB = if (detectBars) ((contentBottom * h).toInt().coerceIn(1, h)) - 1 else h - 1
        val base = baseRect
        base.set(baseL, maxOf(baseL, baseR), baseT, maxOf(baseT, baseB))

        if (quality == 0) {
            for (e in EDGES) {
                sideColor[e.ordinal] = sampleSideAverage(base, e, buf, limit, rowStride, pixelStride)
            }
            for (i in 0 until n) colors[i] = sideColor[list[i].edge.ordinal]
            return
        }

        // Sólo reevaluar rescate de bordes oscuros cuando hay movimiento en pantalla:
        // en una imagen estática el recorte permanece completamente congelado.
        if (!isStatic && frameIndex % 12 == 0) {
            var bestBase = 0f
            for (e in EDGES) {
                val l = lumOf(base, e, list, buf, limit, rowStride, pixelStride).toFloat()
                baseLum[e.ordinal] = l
                if (l > bestBase) bestBase = l
            }
            for (e in EDGES) {
                val idx = e.ordinal
                if (rescueFrac[idx] > 0f) {
                    if (baseLum[idx] >= DARK_EDGE + 8f) {
                        rescueLiveHits[idx]++
                        if (rescueLiveHits[idx] >= 5) {
                            rescueFrac[idx] = 0f
                            rescueLiveHits[idx] = 0
                            rescueDarkHits[idx] = 0
                        }
                    } else {
                        rescueLiveHits[idx] = 0
                    }
                }
                if (rescueFrac[idx] > 0f) continue
                if (bestBase < BRIGHT_EDGE) {
                    rescueDarkHits[idx] = 0
                    continue
                }
                if (baseLum[idx] >= DARK_EDGE) {
                    rescueDarkHits[idx] = 0
                    continue
                }
                rescueDarkHits[idx]++
                if (rescueDarkHits[idx] < 5) continue
                var pickFrac = 0f
                var pickLum = baseLum[idx]
                for (frac in RESCUE_FRACS) {
                    setInset(probeRect, 0, w - 1, 0, h - 1, e, frac)
                    val l = lumOf(probeRect, e, list, buf, limit, rowStride, pixelStride).toFloat()
                    if (l > pickLum + 12f) {
                        pickLum = l
                        pickFrac = frac
                    }
                }
                rescueFrac[idx] = pickFrac
                rescueDarkHits[idx] = 0
            }
        }

        for (e in EDGES) {
            val idx = e.ordinal
            val frac = rescueFrac[idx]
            val targetArea = edgeAreas[idx]
            if (frac > 0f) {
                setInset(targetArea, 0, w - 1, 0, h - 1, e, frac)
            } else {
                targetArea.set(base.l, base.r, base.t, base.b)
            }
        }

        val maxGridAlong = if (quality >= 2) 24 else 12
        val maxGridDepth = if (quality >= 2) 8 else 5

        for (i in 0 until n) {
            val slot = list[i]
            val area = edgeAreas[slot.edge.ordinal]
            colors[i] = sampleRectDense(area, slot, buf, limit, rowStride, pixelStride, maxGridAlong, maxGridDepth)
        }

        if (BuildConfig.DEBUG && frameIndex % 60 == 0) {
            val edgeAvg = FloatArray(4)
            val edgeCount = IntArray(4)
            for (i in 0 until n) {
                val e = list[i].edge.ordinal
                edgeAvg[e] += luminance(colors[i]).toFloat()
                edgeCount[e]++
            }
            fun f(e: Int): String =
                if (edgeCount[e] > 0) "%.0f".format(edgeAvg[e] / edgeCount[e]) else "-"
            android.util.Log.i(
                "ScreenSampler",
                "edges T=${f(0)} R=${f(1)} B=${f(2)} L=${f(3)} " +
                    "content=${"%.2f".format(contentLeft)},${"%.2f".format(contentTop)}.." +
                    "${"%.2f".format(contentRight)},${"%.2f".format(contentBottom)} " +
                    "size=${w}x$h"
            )
        }
    }

    /**
     * Muestrea densamente todos los píxeles (o paso acotado para tiras muy anchas)
     * dentro de la zona exacta del LED, dando mayor peso al borde exterior.
     */
    private fun sampleRectDense(
        area: RectI,
        slot: LedSlot,
        buf: ByteArray,
        limit: Int,
        rowStride: Int,
        pixelStride: Int,
        maxGridAlong: Int,
        maxGridDepth: Int
    ): Int {
        val cw = area.w
        val ch = area.h
        val bandX = (slot.rx * 2f * cw).toInt().coerceIn(1, (cw / 2).coerceAtLeast(1))
        val bandY = (slot.ry * 2f * ch).toInt().coerceIn(1, (ch / 2).coerceAtLeast(1))
        val horizontal = slot.edge == LedEdge.TOP || slot.edge == LedEdge.BOTTOM

        var x0: Int
        var x1: Int
        var y0: Int
        var y1: Int
        if (horizontal) {
            val cx = area.l + slot.x * cw
            val hx = slot.rx * cw
            x0 = (cx - hx).toInt()
            x1 = (cx + hx).toInt()
            if (slot.edge == LedEdge.TOP) {
                y0 = area.t
                y1 = area.t + bandY - 1
            } else {
                y0 = area.b - bandY + 1
                y1 = area.b
            }
        } else {
            val cy = area.t + slot.y * ch
            val hy = slot.ry * ch
            y0 = (cy - hy).toInt()
            y1 = (cy + hy).toInt()
            if (slot.edge == LedEdge.LEFT) {
                x0 = area.l
                x1 = area.l + bandX - 1
            } else {
                x0 = area.r - bandX + 1
                x1 = area.r
            }
        }
        if (x1 < x0) { val tmp = x0; x0 = x1; x1 = tmp }
        if (y1 < y0) { val tmp = y0; y0 = y1; y1 = tmp }
        x0 = x0.coerceIn(area.l, area.r)
        x1 = x1.coerceIn(area.l, area.r)
        y0 = y0.coerceIn(area.t, area.b)
        y1 = y1.coerceIn(area.t, area.b)

        val spanX = x1 - x0 + 1
        val spanY = y1 - y0 + 1
        val stepX = if (horizontal) (spanX / maxGridAlong).coerceAtLeast(1) else (spanX / maxGridDepth).coerceAtLeast(1)
        val stepY = if (horizontal) (spanY / maxGridDepth).coerceAtLeast(1) else (spanY / maxGridAlong).coerceAtLeast(1)

        var rAcc = 0L
        var gAcc = 0L
        var bAcc = 0L
        var wAcc = 0L

        var py = y0
        while (py <= y1) {
            val rowOff = py * rowStride
            val wy = when (slot.edge) {
                LedEdge.TOP -> (y1 - py) + 2
                LedEdge.BOTTOM -> (py - y0) + 2
                else -> 1
            }
            var px = x0
            while (px <= x1) {
                val idx = rowOff + px * pixelStride
                if (idx >= 0 && idx + 2 < limit) {
                    val weight = when (slot.edge) {
                        LedEdge.LEFT -> (x1 - px) + 2
                        LedEdge.RIGHT -> (px - x0) + 2
                        else -> wy
                    }
                    rAcc += (buf[idx].toInt() and 0xFF) * weight
                    gAcc += (buf[idx + 1].toInt() and 0xFF) * weight
                    bAcc += (buf[idx + 2].toInt() and 0xFF) * weight
                    wAcc += weight
                }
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
            0
        }
    }

    private fun lumOf(
        area: RectI,
        edge: LedEdge,
        list: List<LedSlot>,
        buf: ByteArray,
        limit: Int,
        rowStride: Int,
        pixelStride: Int
    ): Int {
        val probe = list.firstOrNull { it.edge == edge } ?: return 0
        val horizontal = edge == LedEdge.TOP || edge == LedEdge.BOTTOM
        val band = if (horizontal) {
            (probe.ry * 2f * area.h).toInt().coerceAtLeast(1)
        } else {
            (probe.rx * 2f * area.w).toInt().coerceAtLeast(1)
        }
        val steps = 12
        var sum = 0L
        var count = 0
        for (i in 0 until steps) {
            val f = (i + 0.5f) / steps
            val px: Int
            val py: Int
            when (edge) {
                LedEdge.TOP -> { px = (area.l + (area.w - 1) * f).toInt(); py = area.t + band / 2 }
                LedEdge.BOTTOM -> { px = (area.l + (area.w - 1) * f).toInt(); py = area.b - band / 2 }
                LedEdge.LEFT -> { px = area.l + band / 2; py = (area.t + (area.h - 1) * f).toInt() }
                LedEdge.RIGHT -> { px = area.r - band / 2; py = (area.t + (area.h - 1) * f).toInt() }
            }
            val idx = py.coerceIn(area.t, area.b) * rowStride +
                px.coerceIn(area.l, area.r) * pixelStride
            if (idx >= 0 && idx + 2 < limit) {
                val r = buf[idx].toInt() and 0xFF
                val g = buf[idx + 1].toInt() and 0xFF
                val b = buf[idx + 2].toInt() and 0xFF
                sum += ((r * 77 + g * 151 + b * 28) shr 8).toLong()
                count++
            }
        }
        return if (count > 0) (sum / count).toInt() else 0
    }

    private fun setInset(out: RectI, l: Int, r: Int, t: Int, b: Int, edge: LedEdge, frac: Float) {
        val fw = (r - l + 1).coerceAtLeast(1)
        val fh = (b - t + 1).coerceAtLeast(1)
        val dx = (fw * frac).toInt().coerceAtLeast(0)
        val dy = (fh * frac).toInt().coerceAtLeast(0)
        when (edge) {
            LedEdge.TOP -> out.set(l, r, (t + dy).coerceAtMost(b - 1), b)
            LedEdge.BOTTOM -> out.set(l, r, t, (b - dy).coerceAtLeast(t + 1))
            LedEdge.LEFT -> out.set((l + dx).coerceAtMost(r - 1), r, t, b)
            LedEdge.RIGHT -> out.set(l, (r - dx).coerceAtLeast(l + 1), t, b)
        }
    }

    private fun luminance(color: Int): Int {
        val r = (color ushr 16) and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = color and 0xFF
        return (r * 77 + g * 151 + b * 28) shr 8
    }

    /** Color predominante de toda la banda de un borde (modo Bajo). */
    private fun sampleSideAverage(
        area: RectI,
        edge: LedEdge,
        buf: ByteArray,
        limit: Int,
        rowStride: Int,
        pixelStride: Int
    ): Int {
        val horizontal = edge == LedEdge.TOP || edge == LedEdge.BOTTOM
        val depth = if (horizontal) {
            (area.h * 0.10f).toInt().coerceIn(2, (area.h / 2).coerceAtLeast(2))
        } else {
            (area.w * 0.10f).toInt().coerceIn(2, (area.w / 2).coerceAtLeast(2))
        }
        val along = 48
        var rAcc = 0L
        var gAcc = 0L
        var bAcc = 0L
        var wAcc = 0L
        for (i in 0 until along) {
            val f = (i + 0.5f) / along
            for (d in 0 until depth) {
                val weight = (depth - d).coerceAtLeast(1).toLong()
                val px: Int
                val py: Int
                when (edge) {
                    LedEdge.TOP -> {
                        px = (area.l + ((area.w - 1) * f).toInt()).coerceIn(area.l, area.r)
                        py = (area.t + d).coerceIn(area.t, area.b)
                    }
                    LedEdge.BOTTOM -> {
                        px = (area.l + ((area.w - 1) * f).toInt()).coerceIn(area.l, area.r)
                        py = (area.b - d).coerceIn(area.t, area.b)
                    }
                    LedEdge.LEFT -> {
                        px = (area.l + d).coerceIn(area.l, area.r)
                        py = (area.t + ((area.h - 1) * f).toInt()).coerceIn(area.t, area.b)
                    }
                    LedEdge.RIGHT -> {
                        px = (area.r - d).coerceIn(area.l, area.r)
                        py = (area.t + ((area.h - 1) * f).toInt()).coerceIn(area.t, area.b)
                    }
                }
                val idx = py * rowStride + px * pixelStride
                if (idx >= 0 && idx + 2 < limit) {
                    rAcc += (buf[idx].toInt() and 0xFF) * weight
                    gAcc += (buf[idx + 1].toInt() and 0xFF) * weight
                    bAcc += (buf[idx + 2].toInt() and 0xFF) * weight
                    wAcc += weight
                }
            }
        }
        return if (wAcc > 0) {
            (0xFF shl 24) or ((((rAcc + wAcc / 2) / wAcc).toInt() and 0xFF) shl 16) or
                ((((gAcc + wAcc / 2) / wAcc).toInt() and 0xFF) shl 8) or
                (((bAcc + wAcc / 2) / wAcc).toInt() and 0xFF)
        } else 0
    }

    /** Detecta barras negras (letterbox / pillarbox) y ajusta la zona útil. */
    private fun detectContent(
        buf: ByteArray,
        limit: Int,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int
    ) {
        val stepX = (w / 64).coerceAtLeast(1)
        val stepY = (h / 64).coerceAtLeast(1)

        fun lumAt(x: Int, y: Int): Int {
            val idx = y * rowStride + x * pixelStride
            if (idx < 0 || idx + 2 >= limit) return 0
            val r = buf[idx].toInt() and 0xFF
            val g = buf[idx + 1].toInt() and 0xFF
            val b = buf[idx + 2].toInt() and 0xFF
            return (r * 77 + g * 151 + b * 28) shr 8
        }

        fun rowLum(y: Int): Int {
            var sum = 0
            var count = 0
            var x = 0
            while (x < w) {
                sum += lumAt(x, y)
                count++
                x += stepX
            }
            return if (count > 0) sum / count else 0
        }

        fun colLum(x: Int): Int {
            var sum = 0
            var count = 0
            var y = 0
            while (y < h) {
                sum += lumAt(x, y)
                count++
                y += stepY
            }
            return if (count > 0) sum / count else 0
        }

        val maxY = (h * 0.15f).toInt().coerceAtLeast(1)
        val maxX = (w * 0.15f).toInt().coerceAtLeast(1)
        val dark = 10
        val content = 30

        var top = 0
        while (top < maxY && rowLum(top) < dark) top++
        var bottom = h - 1
        while (bottom > h - 1 - maxY && rowLum(bottom) < dark) bottom--
        var left = 0
        while (left < maxX && colLum(left) < dark) left++
        var right = w - 1
        while (right > w - 1 - maxX && colLum(right) < dark) right--

        val minY = (h * 0.03f).toInt().coerceAtLeast(2)
        val minX = (w * 0.03f).toInt().coerceAtLeast(2)

        val topDark = top >= minY && top < maxY && rowLum(top) >= content
        val bottomDark = bottom <= h - 1 - minY && bottom > h - 1 - maxY &&
            bottom < h - 1 && rowLum(bottom) >= content
        val leftDark = left >= minX && left < maxX && colLum(left) >= content
        val rightDark = right <= w - 1 - minX && right > w - 1 - maxX &&
            right < w - 1 && colLum(right) >= content

        val vertical = topDark && bottomDark &&
            (bottom - top + 1) >= (h * 0.70f).toInt().coerceAtLeast(1)
        val horizontal = leftDark && rightDark &&
            (right - left + 1) >= (w * 0.70f).toInt().coerceAtLeast(1)

        val targetTop = if (vertical) top.toFloat() / h else 0f
        val targetBottom = if (vertical) (bottom + 1).toFloat() / h else 1f
        val targetLeft = if (horizontal) left.toFloat() / w else 0f
        val targetRight = if (horizontal) (right + 1).toFloat() / w else 1f

        val window = ContentDetector.detect(w, h) { x, y -> lumAt(x, y) }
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
        val targetT = wr?.t ?: targetTop
        val targetB = wr?.b ?: targetBottom
        val targetL = wr?.l ?: targetLeft
        val targetR = wr?.r ?: targetRight

        if (!contentInitialized) {
            contentTop = targetT
            contentBottom = targetB
            contentLeft = targetL
            contentRight = targetR
        } else {
            contentTop = approach(contentTop, targetT)
            contentBottom = approach(contentBottom, targetB)
            contentLeft = approach(contentLeft, targetL)
            contentRight = approach(contentRight, targetR)
        }
    }

    private fun approach(current: Float, target: Float): Float {
        val delta = target - current
        if (delta > -0.004f && delta < 0.004f) return target
        return current + delta * 0.45f
    }

    companion object {
        private const val DARK_EDGE = 10f
        private const val BRIGHT_EDGE = 28f
        private const val WINDOW_HOLD_MS = 15_000L

        private const val PROBE_COLS = 12
        private const val PROBE_ROWS = 8
        private const val PROBE_COUNT = PROBE_COLS * PROBE_ROWS

        /** Retardo corto tras cada fotograma para que el suavizado converja exacto. */
        private const val STATIC_SETTLE_MS = 55L

        private val EDGES = LedEdge.values()
        private val RESCUE_FRACS = floatArrayOf(0.06f, 0.12f, 0.18f)
    }
}

