package com.serch.ambilight

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.view.WindowManager
import java.nio.ByteBuffer

/**
 * Captura la pantalla con MediaProjection a baja resolución y muestrea la
 * banda perimetral. Cada LED recibe el color medio de su zona.
 *
 * Reglas importantes para que funcione en cualquier app:
 *  - Se usan SIEMPRE las dimensiones reales del búfer (image.width/height).
 *    No se suma image.cropRect al índice: en algunos equipos el búfer ya
 *    empieza en el origen del recorte y sumarlo desplazaba el muestreo,
 *    dejando bordes enteros sin leer.
 *  - Cada borde se muestrea pegado a su borde físico. Si un borde sale
 *    oscuro (barra negra, panel lateral de una app, recorte equivocado) se
 *    reintenta un poco más adentro, con un máximo del 18 %: el centro de la
 *    pantalla no se toca nunca.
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

    // Zona activa de vídeo cuando no ocupa toda la pantalla (IPTV con menús).
    private var windowRect: ContentDetector.Rect? = null
    private var windowCandidate: ContentDetector.Rect? = null
    private var windowHits = 0
    private var windowHoldUntil = 0L

    /**
     * Recorte de rescate por borde (0 = sin rescate). Se guarda para que la
     * decisión se mantenga estable entre fotogramas: antes se recalculaba cada
     * frame y un cambio de 4 niveles movía la zona de muestreo, haciendo que
     * los LEDs "buscaran" color incluso con una imagen quieta.
     *
     * Para imagen estática, aumenta la histéresis: se requiere más confirmaciones
     * para activar o retirar el rescate y el umbral de movimiento es más exigente.
     */
    private val rescueFrac = FloatArray(4)
    /**
     * Histéresis para rescate:
     * - requiere 5 evaluaciones en lugar de 2 para activar (evita resplandores)
     * - requiere 5 confirmaciones en lugar de 3 para desactivar
     * - cambia sólo cuando se detecta un aumento significativo de brillo
     */
    private val rescueDarkHits = IntArray(4)
    private val rescueLiveHits = IntArray(4)

    var captureWidth: Int = 0
        private set
    var captureHeight: Int = 0
        private set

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
            1 -> 640
            else -> 960
        }
        val scale = minOf(1f, maxWidth.toFloat() / dm.widthPixels.coerceAtLeast(1))
        captureWidth = ((dm.widthPixels * scale).toInt().coerceAtLeast(64)) and 0x7FFFFFFE
        captureHeight = ((dm.heightPixels * scale).toInt().coerceAtLeast(64)) and 0x7FFFFFFE

        try {
            val ir = ImageReader.newInstance(captureWidth, captureHeight, PixelFormat.RGBA_8888, 3)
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
        // La banda y el número de muestras cambian con la calidad: el rescate
        // anterior ya no es válido.
        if (newQuality != quality) java.util.Arrays.fill(rescueFrac, 0f)
        slots = newSlots
        quality = newQuality
        detectBars = bars
        targetFps = fps.coerceIn(15, 60)
        if (out.size != newSlots.size) out = IntArray(newSlots.size)
        if (!bars) resetContentRect()
    }

    private fun resetContentRect() {
        contentLeft = 0f
        contentTop = 0f
        contentRight = 1f
        contentBottom = 1f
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
        releaseInternal()
    }

    /** Pausa/reactiva la entrega de fotogramas sin liberar el VirtualDisplay. */
    fun setActive(value: Boolean) {
        active = value
    }

    fun release() {
        stop()
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
    }

    private fun releaseInternal() {
        frameCallback = null
        runCatching { reader?.setOnImageAvailableListener(null, null) }
        runCatching { display?.release() }
        runCatching { reader?.close() }
        display = null
        reader = null
    }

    private fun handleImage(ir: ImageReader) {
        if (!running) return
        if (!active) {
            // Hay que seguir drenando la cola aunque no se use el fotograma,
            // o el productor del VirtualDisplay se bloquea.
            runCatching { ir.acquireLatestImage()?.close() }
            return
        }
        val now = System.nanoTime()
        val minInterval = 1_000_000_000L / targetFps.coerceIn(15, 60)
        if (lastFrameNs != 0L && now - lastFrameNs < (minInterval * 0.86f).toLong()) {
            runCatching { ir.acquireLatestImage()?.close() }
            return
        }
        val image = runCatching { ir.acquireLatestImage() }.getOrNull() ?: return
        lastFrameNs = now
        try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            // Dimensiones reales del búfer. No se usa cropRect como origen:
            // el plano de ImageReader ya describe la imagen completa y sumar
            // un origen de recorte desplazaba el muestreo en algunos equipos.
            val w = image.width.coerceAtLeast(1)
            val h = image.height.coerceAtLeast(1)
            if (detectBars && frameIndex % 8 == 0) {
                detectContent(buffer, rowStride, pixelStride, w, h)
            }
            frameIndex++
            val colors = out
            if (colors.isEmpty()) return
            sample(buffer, rowStride, pixelStride, w, h, colors)
            frameCallback?.invoke(colors)
        } catch (t: Throwable) {
            onError(t.message ?: "Error leyendo la pantalla")
        } finally {
            runCatching { image.close() }
        }
    }

    private data class RectI(val l: Int, val r: Int, val t: Int, val b: Int) {
        val w: Int get() = (r - l + 1).coerceAtLeast(1)
        val h: Int get() = (b - t + 1).coerceAtLeast(1)
    }

    /**
     * Muestreo exclusivo del perímetro.
     *
     * Cada LED lee únicamente la banda pegada a su borde. El centro de la
     * pantalla no se toca nunca: no aporta nada al ambilight y sólo añadiría
     * trabajo y colores mezclados de la escena.
     *
     * Primero se muestrea el rectángulo de contenido (recortando barras
     * negras si las hay). Después, si un borde entero queda casi negro
     * mientras los demás tienen color, se reintenta ese borde un poco más
     * adentro (6 %, 12 % y 18 % como máximo). Así un panel lateral oscuro,
     * una barra negra mal detectada o una app con contenido desplazado nunca
     * dejan un lado muerto.
     */
    private fun sample(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int,
        colors: IntArray
    ) {
        val list = slots
        val n = minOf(list.size, colors.size)
        if (n == 0) return
        val taps = when (quality) {
            0 -> 1
            1 -> 5
            else -> 9
        }
        val limit = buf.limit()
        val full = RectI(0, w - 1, 0, h - 1)
        val content = RectI(
            (contentLeft * w).toInt().coerceIn(0, w - 1),
            ((contentRight * w).toInt().coerceIn(1, w)) - 1,
            (contentTop * h).toInt().coerceIn(0, h - 1),
            ((contentBottom * h).toInt().coerceIn(1, h)) - 1
        )
        val base = if (detectBars) content else full

        // MODO BAJO: un único color por lado (color predominante de toda la banda).
        // Todos los LEDs de un mismo borde reciben el mismo color, lo que da una
        // iluminación uniforme, suave y de bajo consumo.
        if (quality == 0) {
            val sideColor = IntArray(4)
            for (e in LedEdge.values()) {
                sideColor[e.ordinal] = sampleSideAverage(base, e, buf, rowStride, pixelStride, limit)
            }
            for (i in 0 until n) colors[i] = sideColor[list[i].edge.ordinal]
            return
        }

        fun sampleRect(area: RectI, slot: LedSlot): Int {
            val cw = area.w
            val ch = area.h
            // Grosor de la banda en píxeles. Nunca pasa de la mitad del lado,
            // así el muestreo no puede alcanzar el centro de la pantalla.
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
                    y1 = area.t + bandY
                } else {
                    y0 = area.b - bandY
                    y1 = area.b
                }
            } else {
                val cy = area.t + slot.y * ch
                val hy = slot.ry * ch
                y0 = (cy - hy).toInt()
                y1 = (cy + hy).toInt()
                if (slot.edge == LedEdge.LEFT) {
                    x0 = area.l
                    x1 = area.l + bandX
                } else {
                    x0 = area.r - bandX
                    x1 = area.r
                }
            }
            if (x1 < x0) { val tmp = x0; x0 = x1; x1 = tmp }
            if (y1 < y0) { val tmp = y0; y0 = y1; y1 = tmp }
            x0 = x0.coerceIn(area.l, area.r)
            x1 = x1.coerceIn(area.l, area.r)
            y0 = y0.coerceIn(area.t, area.b)
            y1 = y1.coerceIn(area.t, area.b)

            var rAcc = 0
            var gAcc = 0
            var bAcc = 0
            var count = 0
            // Profundidad de la banda: 3 muestras para Medio, 5 para Alto.
            val depths = if (quality >= 2) 5 else 3
            val outerIndex = if (slot.edge == LedEdge.TOP || slot.edge == LedEdge.LEFT) 0 else depths - 1
            // Cada punto no lee un único píxel: promedio de un bloque 2x2 hacia
            // el interior. A calidad Media/Alta se captura a más resolución y
            // el ruido de compresión de un píxel aislado hacía parpadear cada
            // LED por separado.
            val box = 2
            for (tap in 0 until taps) {
                val f = if (taps == 1) 0.5f else tap.toFloat() / (taps - 1)
                for (k in 0 until depths) {
                    val fracK = if (depths == 1) 0.5f else k.toFloat() / (depths - 1)
                    // El extremo exterior pesa más para que un borde negro
                    // residual no apague el LED.
                    val dist = kotlin.math.abs(k - outerIndex)
                    val weight = (depths - dist).coerceAtLeast(1) + (if (dist == 0) 2 else 0)
                    val px = if (horizontal) {
                        (x0 + ((x1 - x0) * f).toInt()).coerceIn(area.l, area.r)
                    } else {
                        (x0 + ((x1 - x0) * fracK).toInt()).coerceIn(area.l, area.r)
                    }
                    val py = if (horizontal) {
                        (y0 + ((y1 - y0) * fracK).toInt()).coerceIn(area.t, area.b)
                    } else {
                        (y0 + ((y1 - y0) * f).toInt()).coerceIn(area.t, area.b)
                    }
                    // El bloque crece hacia dentro (nunca hacia fuera del área).
                    val bx0 = if (slot.edge == LedEdge.RIGHT) px - box + 1 else px
                    val by0 = if (slot.edge == LedEdge.BOTTOM) py - box + 1 else py
                    for (yy in by0 until by0 + box) {
                        val sy = yy.coerceIn(area.t, area.b)
                        for (xx in bx0 until bx0 + box) {
                            val sx = xx.coerceIn(area.l, area.r)
                            val idx = sy * rowStride + sx * pixelStride
                            if (idx >= 0 && idx + 2 < limit) {
                                rAcc += (buf.get(idx).toInt() and 0xFF) * weight
                                gAcc += (buf.get(idx + 1).toInt() and 0xFF) * weight
                                bAcc += (buf.get(idx + 2).toInt() and 0xFF) * weight
                                count += weight
                            }
                        }
                    }
                }
            }
            return if (count > 0) {
                (0xFF shl 24) or ((rAcc / count) shl 16) or ((gAcc / count) shl 8) or (bAcc / count)
            } else {
                0
            }
        }

        fun lumOf(area: RectI, edge: LedEdge): Int {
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
                    val r = buf.get(idx).toInt() and 0xFF
                    val g = buf.get(idx + 1).toInt() and 0xFF
                    val b = buf.get(idx + 2).toInt() and 0xFF
                    sum += ((r * 77 + g * 151 + b * 28) shr 8).toLong()
                    count++
                }
            }
            return if (count > 0) (sum / count).toInt() else 0
        }

        // Red de seguridad con histéresis: si un borde sale casi negro y los
        // demás tienen color, se muestrea un poco más adentro (máx. 18 %). Se
        // evalúa sólo cada 12 fotogramas y el recorte elegido se conserva; así
        // una imagen estática no cambia de zona ni de color cada pocos frames.
        if (frameIndex % 12 == 0) {
            val baseLum = FloatArray(4)
            var bestBase = 0f
            for (e in LedEdge.values()) {
                val l = lumOf(base, e).toFloat()
                baseLum[e.ordinal] = l
                if (l > bestBase) bestBase = l
            }
            for (e in LedEdge.values()) {
                val idx = e.ordinal
                // Retirar el rescate exige 5 confirmaciones: con 3 bastaba y el ruido
                // de una escena oscura alternaba el recorte, haciendo que los LEDs
                // parpadearan con imagen estática.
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
                // Activar el rescate exige 5 confirmaciones: con 2 bastaba y el ruido
                // de una escena oscura alternaba el recorte, haciendo que los LEDs
                // parpadearan con imagen estática.
                rescueDarkHits[idx]++
                if (rescueDarkHits[idx] < 5) continue
                var pickFrac = 0f
                var pickLum = baseLum[idx]
                for (frac in floatArrayOf(0.06f, 0.12f, 0.18f)) {
                    val l = lumOf(inset(full, e, frac), e).toFloat()
                    // Umbral alto: antes bastaban 4 niveles y el ruido movía
                    // el muestreo de un borde entero.
                    if (l > pickLum + 12f) {
                        pickLum = l
                        pickFrac = frac
                    }
                }
                rescueFrac[idx] = pickFrac
                rescueDarkHits[idx] = 0
            }
        }

        // Rectángulo que se usa para cada borde: el contenido o, si ese borde
        // necesitó rescate, el recorte interior ya fijado.
        val rects = HashMap<LedEdge, RectI>(4)
        for (e in LedEdge.values()) {
            val frac = rescueFrac[e.ordinal]
            rects[e] = if (frac > 0f) inset(full, e, frac) else base
        }

        for (i in 0 until n) {
            colors[i] = sampleRect(rects[list[i].edge] ?: base, list[i])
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

    /** Reduce el rectángulo desde el borde indicado, sin llegar al centro. */
    private fun inset(full: RectI, edge: LedEdge, frac: Float): RectI {
        val dx = (full.w * frac).toInt().coerceAtLeast(0)
        val dy = (full.h * frac).toInt().coerceAtLeast(0)
        return when (edge) {
            LedEdge.TOP -> RectI(full.l, full.r, (full.t + dy).coerceAtMost(full.b - 1), full.b)
            LedEdge.BOTTOM -> RectI(full.l, full.r, full.t, (full.b - dy).coerceAtLeast(full.t + 1))
            LedEdge.LEFT -> RectI((full.l + dx).coerceAtMost(full.r - 1), full.r, full.t, full.b)
            LedEdge.RIGHT -> RectI(full.l, (full.r - dx).coerceAtLeast(full.l + 1), full.t, full.b)
        }
    }

    private fun luminance(color: Int): Int {
        val r = (color ushr 16) and 0xFF
        val g = (color ushr 8) and 0xFF
        val b = color and 0xFF
        return (r * 77 + g * 151 + b * 28) shr 8
    }

    /**
     * Color predominante de toda la banda de un borde (modo Bajo).
     * Se muestrea una rejilla sobre la tira pegada al borde, dando más peso a
     * las filas/columnas más externas (las que están justo al borde), que son
     * las que mejor representan el color que verán los LEDs.
     */
    private fun sampleSideAverage(
        area: RectI,
        edge: LedEdge,
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        limit: Int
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
                val (px, py) = when (edge) {
                    LedEdge.TOP -> Pair((area.l + ((area.w - 1) * f).toInt()).coerceIn(area.l, area.r),
                        (area.t + d).coerceIn(area.t, area.b))
                    LedEdge.BOTTOM -> Pair((area.l + ((area.w - 1) * f).toInt()).coerceIn(area.l, area.r),
                        (area.b - d).coerceIn(area.t, area.b))
                    LedEdge.LEFT -> Pair((area.l + d).coerceIn(area.l, area.r),
                        (area.t + ((area.h - 1) * f).toInt()).coerceIn(area.t, area.b))
                    LedEdge.RIGHT -> Pair((area.r - d).coerceIn(area.l, area.r),
                        (area.t + ((area.h - 1) * f).toInt()).coerceIn(area.t, area.b))
                }
                val idx = py * rowStride + px * pixelStride
                if (idx >= 0 && idx + 2 < limit) {
                    rAcc += (buf.get(idx).toInt() and 0xFF) * weight
                    gAcc += (buf.get(idx + 1).toInt() and 0xFF) * weight
                    bAcc += (buf.get(idx + 2).toInt() and 0xFF) * weight
                    wAcc += weight
                }
            }
        }
        return if (wAcc > 0) {
            (0xFF shl 24) or (((rAcc / wAcc).toInt() and 0xFF) shl 16) or
                (((gAcc / wAcc).toInt() and 0xFF) shl 8) or ((bAcc / wAcc).toInt() and 0xFF)
        } else 0
    }

    /**
     * Detecta barras negras (letterbox / pillarbox) y ajusta la zona útil.
     *
     * La detección es simétrica a propósito: sólo se recorta en horizontal si
     * hay barras a ambos lados y en vertical si las hay arriba y abajo. Así un
     * panel lateral oscuro de una app (menú, carátula, fondo negro) no
     * desplaza el muestreo de todos los LEDs hacia el lado contrario. Tampoco
     * se acepta un recorte que deje menos del 30 % de la pantalla.
     */
    private fun detectContent(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        w: Int,
        h: Int
    ) {
        val stepX = (w / 64).coerceAtLeast(1)
        val stepY = (h / 64).coerceAtLeast(1)
        val limit = buf.limit()

        fun lumAt(x: Int, y: Int): Int {
            val idx = y * rowStride + x * pixelStride
            if (idx < 0 || idx + 2 >= limit) return 0
            val r = buf.get(idx).toInt() and 0xFF
            val g = buf.get(idx + 1).toInt() and 0xFF
            val b = buf.get(idx + 2).toInt() and 0xFF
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

        // Se reduce el máximo de recorte al 15 % para evitar que una UI oscura
        // (menú lateral, panel, etc.) se confunda con una barra negra y recorte
        // la zona útil de forma exagerada. El umbral de "oscuro" sube a 10 y
        // el de "contenido" a 30 para ser más exigente.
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

        // Barra mínima del 3 % para evitar falsos positivos con UI oscura.
        val minY = (h * 0.03f).toInt().coerceAtLeast(2)
        val minX = (w * 0.03f).toInt().coerceAtLeast(2)

        // Sólo se recorta cuando la banda es realmente negra y el contenido
        // que empieza justo después es claramente visible. Una escena oscura
        // no debe confundirse con letterbox y "acercar" el muestreo.
        val topDark = top >= minY && top < maxY && rowLum(top) >= content
        val bottomDark = bottom <= h - 1 - minY && bottom > h - 1 - maxY &&
            bottom < h - 1 && rowLum(bottom) >= content
        val leftDark = left >= minX && left < maxX && colLum(left) >= content
        val rightDark = right <= w - 1 - minX && right > w - 1 - maxX &&
            right < w - 1 && colLum(right) >= content

        // Recorte simétrico: las dos barras opuestas o ninguna.
        val vertical = topDark && bottomDark &&
            (bottom - top + 1) >= (h * 0.70f).toInt().coerceAtLeast(1)
        val horizontal = leftDark && rightDark &&
            (right - left + 1) >= (w * 0.70f).toInt().coerceAtLeast(1)

        val targetTop = if (vertical) top.toFloat() / h else 0f
        val targetBottom = if (vertical) (bottom + 1).toFloat() / h else 1f
        val targetLeft = if (horizontal) left.toFloat() / w else 0f
        val targetRight = if (horizontal) (right + 1).toFloat() / w else 1f

        if (BuildConfig.DEBUG) {
            android.util.Log.i(
                "ScreenSampler",
                "bars t=$top b=$bottom l=$left r=$right v=$vertical h=$horizontal " +
                    "rowT=${rowLum(top)} rowB=${rowLum(bottom)} " +
                    "colL=${colLum(left)} colR=${colLum(right)} " +
                    "-> T=${"%.3f".format(targetTop)} B=${"%.3f".format(targetBottom)} " +
                    "L=${"%.3f".format(targetLeft)} R=${"%.3f".format(targetRight)}"
            )
        }

        if (BuildConfig.DEBUG) {
            android.util.Log.i(
                "ScreenSampler",
                "bars top=$top bottom=$bottom left=$left right=$right " +
                    "v=$vertical h=$horizontal -> " +
                    "t=${"%.3f".format(targetTop)} b=${"%.3f".format(targetBottom)} " +
                    "l=${"%.3f".format(targetLeft)} r=${"%.3f".format(targetRight)}"
            )
        }

        // Muchos reproductores IPTV (Xuper, etc.) no llenan la pantalla: el
        // vídeo es un rectángulo dentro de la app con menús laterales y
        // márgenes negros. Con las barras simétricas no se detecta y el
        // muestreo se queda en los bordes negros (por eso "sólo leía un lado").
        // Se busca el bloque iluminado más grande y, si es claramente menor que
        // la pantalla, se usa como zona activa.
        val window = ContentDetector.detect(w, h) { x, y -> lumAt(x, y) }
        val now = System.currentTimeMillis()
        if (window != null) {
            val candidate = windowCandidate
            if (candidate != null && candidate.closeTo(window)) {
                windowHits++
            } else {
                windowCandidate = window
                windowHits = 1
            }
            // Tres detecciones seguidas, no dos: con dos, una escena oscura
            // podía alternar la ventana entre fotogramas y mover todo el
            // muestreo (los LEDs parecían "buscar" color).
            if (windowHits >= 3) {
                val current = windowRect
                // Una caja contenida en la actual suele ser la misma ventana
                // con una escena oscura: se conserva la grande.
                val contained = current != null &&
                    window.l >= current.l - 0.02f &&
                    window.t >= current.t - 0.02f &&
                    window.r <= current.r + 0.02f &&
                    window.b <= current.b + 0.02f
                // Zona muerta: si la nueva caja es casi la misma, no se toca.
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
            // No se encontró nada estable: volver a la pantalla completa.
            windowRect = null
        }

        val wr = windowRect
        val targetT = wr?.t ?: targetTop
        val targetB = wr?.b ?: targetBottom
        val targetL = wr?.l ?: targetLeft
        val targetR = wr?.r ?: targetRight

        if (BuildConfig.DEBUG && wr != null) {
            android.util.Log.i(
                "ScreenSampler",
                "ventana activa l=${"%.3f".format(wr.l)} t=${"%.3f".format(wr.t)} " +
                    "r=${"%.3f".format(wr.r)} b=${"%.3f".format(wr.b)}"
            )
        }

        contentTop = approach(contentTop, targetT)
        contentBottom = approach(contentBottom, targetB)
        contentLeft = approach(contentLeft, targetL)
        contentRight = approach(contentRight, targetR)
    }

    /** Cambio suave del recorte para que las barras no parpadeen LED a LED. */
    private fun approach(current: Float, target: Float): Float {
        val delta = target - current
        if (delta > -0.004f && delta < 0.004f) return target
        // Paso más corto: un salto grande de la ventana detectada ya no
        // arrastra el color de todos los LEDs en un par de fotogramas.
        return current + delta * 0.25f
    }

    companion object {
        /** Luminancia media por debajo de la cual un borde se considera muerto. */
        private const val DARK_EDGE = 10f

        /** Luminancia que deben tener los otros bordes para activar el rescate. */
        private const val BRIGHT_EDGE = 28f

        /** Tiempo que se mantiene la ventana detectada ante escenas oscuras. */
        private const val WINDOW_HOLD_MS = 15_000L
    }
}
