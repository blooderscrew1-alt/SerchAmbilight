package com.serch.ambilight

/**
 * Localiza la zona activa de imagen (la "ventana" de vídeo) dentro de la
 * pantalla.
 *
 * Muchos reproductores IPTV no llenan la pantalla: dibujan el vídeo en un
 * rectángulo con menús laterales y márgenes negros. Muestrear los bordes de la
 * pantalla en ese caso sólo lee negro (y en el mejor caso un lateral con menú),
 * así que la tira parece "muerta" o con un solo lado.
 *
 * El detector reduce la imagen a una rejilla, marca las celdas iluminadas y
 * busca el rectángulo sólido más grande. Ese rectángulo es la zona de vídeo en
 * la práctica totalidad de los casos: pantalla completa, letterbox 2.39:1,
 * pillarbox 4:3 o un reproductor con panel lateral.
 */
object ContentDetector {

    data class Rect(val l: Float, val t: Float, val r: Float, val b: Float) {
        /** Compara dos rectángulos con tolerancia (estabilidad entre fotogramas). */
        fun closeTo(other: Rect, tolerance: Float = 0.07f): Boolean =
            kotlin.math.abs(l - other.l) < tolerance &&
                kotlin.math.abs(t - other.t) < tolerance &&
                kotlin.math.abs(r - other.r) < tolerance &&
                kotlin.math.abs(b - other.b) < tolerance

        val widthRatio: Float get() = (r - l).coerceAtLeast(0f)
        val heightRatio: Float get() = (b - t).coerceAtLeast(0f)
        val areaRatio: Float get() = widthRatio * heightRatio
    }

    private val litGrid = BooleanArray(GRID_COLS * GRID_ROWS)
    private val rowMask = BooleanArray(GRID_COLS)

    /**
     * @param width ancho de la imagen analizada.
     * @param height alto de la imagen analizada.
     * @param lumAt luminancia (0..255) en coordenadas de la imagen.
     * @return rectángulo normalizado de la zona activa, o null si no hay una
     *         ventana clara (pantalla completa, escena oscura, etc.).
     */
    @Synchronized
    fun detect(width: Int, height: Int, lumAt: (Int, Int) -> Int): Rect? {
        if (width < 64 || height < 36) return null
        if (BuildConfig.DEBUG && System.currentTimeMillis() - lastEnterMs > 3_000L) {
            lastEnterMs = System.currentTimeMillis()
            android.util.Log.i("ContentDetector", "enter ${width}x$height")
        }
        val cols = GRID_COLS
        val rows = GRID_ROWS
        val total = cols * rows
        val lit = litGrid
        java.util.Arrays.fill(lit, false)
        var litCount = 0
        for (gy in 0 until rows) {
            val y0 = gy * height / rows
            val y1 = ((gy + 1) * height / rows).coerceAtMost(height)
            val yA = (y0 + (y1 - y0) / 3).coerceIn(0, height - 1)
            val yB = (y0 + (y1 - y0) * 2 / 3).coerceIn(0, height - 1)
            val rowOffset = gy * cols
            for (gx in 0 until cols) {
                val x0 = gx * width / cols
                val x1 = ((gx + 1) * width / cols).coerceAtMost(width)
                val xA = (x0 + (x1 - x0) / 3).coerceIn(0, width - 1)
                val xB = (x0 + (x1 - x0) * 2 / 3).coerceIn(0, width - 1)
                val sum = lumAt(xA, yA) + lumAt(xB, yA) + lumAt(xA, yB) + lumAt(xB, yB)
                if ((sum shr 2) > LIT_THRESHOLD) {
                    lit[rowOffset + gx] = true
                    litCount++
                }
            }
        }
        if (litCount < (total * 0.16f).toInt()) return null

        // Rectángulo sólido más grande (histograma por par de filas).
        var bestArea = 0
        var bestL = 0
        var bestT = 0
        var bestR = 0
        var bestB = 0
        val mask = rowMask
        for (top in 0 until rows) {
            java.util.Arrays.fill(mask, true)
            for (bot in top until rows) {
                val botOffset = bot * cols
                var any = false
                for (x in 0 until cols) {
                    if (mask[x] && !lit[botOffset + x]) mask[x] = false
                    if (mask[x]) any = true
                }
                if (!any) break
                var run = 0
                var start = 0
                var bestRun = 0
                var bestStart = 0
                for (x in 0 until cols) {
                    if (mask[x]) {
                        if (run == 0) start = x
                        run++
                        if (run > bestRun) {
                            bestRun = run
                            bestStart = start
                        }
                    } else {
                        run = 0
                    }
                }
                val area = bestRun * (bot - top + 1)
                if (area > bestArea) {
                    bestArea = area
                    bestL = bestStart
                    bestT = top
                    bestR = bestStart + bestRun - 1
                    bestB = bot
                }
            }
        }

        if (bestArea < (total * 0.14f).toInt()) return null
        val nw = (bestR - bestL + 1).toFloat() / cols
        val nh = (bestB - bestT + 1).toFloat() / rows
        if (BuildConfig.DEBUG && System.currentTimeMillis() - lastLogMs > 3_000L) {
            lastLogMs = System.currentTimeMillis()
            android.util.Log.i(
                "ContentDetector",
                "lit=$litCount/$total area=$bestArea rect=$bestL,$bestT..$bestR,$bestB " +
                    "nw=${"%.2f".format(nw)} nh=${"%.2f".format(nh)}"
            )
        }
        // Demasiado pequeña (un diálogo) o prácticamente toda la pantalla.
        if (nw < 0.35f || nh < 0.28f) return null
        if (nw > 0.92f && nh > 0.92f) return null
        if (nw * nh > 0.92f) return null
        return Rect(
            bestL.toFloat() / cols,
            bestT.toFloat() / rows,
            (bestR + 1).toFloat() / cols,
            (bestB + 1).toFloat() / rows
        )
    }

    /** Rejilla de análisis (48 x 27 celdas). */
    private const val GRID_COLS = 48
    private const val GRID_ROWS = 27

    /** Luminancia media mínima para considerar una celda "encendida". */
    private const val LIT_THRESHOLD = 16

    private var lastLogMs = 0L
    private var lastEnterMs = 0L
}
