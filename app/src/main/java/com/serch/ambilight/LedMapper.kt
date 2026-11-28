package com.serch.ambilight

enum class LedEdge { TOP, RIGHT, BOTTOM, LEFT }

/**
 * Posición normalizada (0..1) de un LED sobre el perímetro de la pantalla.
 * x/y es el centro de la zona de muestreo; rx/ry son los semiejes de la zona.
 */
data class LedSlot(
    val edge: LedEdge,
    val index: Int,
    val t: Float,
    val x: Float,
    val y: Float,
    val rx: Float,
    val ry: Float
)

/**
 * Convierte los cuatro contadores de LEDs (arriba/derecha/abajo/izquierda),
 * la esquina inicial y el sentido en una lista ordenada físicamente.
 */
class LedMapper(config: AmbilightConfig) {

    val slots: List<LedSlot> = build(config)
    val total: Int get() = slots.size

    private fun build(cfg: AmbilightConfig): List<LedSlot> {
        val top = cfg.ledTop.coerceAtLeast(0)
        val right = cfg.ledRight.coerceAtLeast(0)
        val bottom = cfg.ledBottom.coerceAtLeast(0)
        val left = cfg.ledLeft.coerceAtLeast(0)
        val band = cfg.band.coerceIn(0.015f, 0.14f)

        val list = ArrayList<LedSlot>(top + right + bottom + left)

        // Recorrido canónico en sentido horario desde la esquina superior izquierda.
        for (i in 0 until top) {
            val t = (i + 0.5f) / top
            list += LedSlot(LedEdge.TOP, i, t, t, band / 2f, 0.5f / top, band / 2f)
        }
        for (i in 0 until right) {
            val t = (i + 0.5f) / right
            list += LedSlot(LedEdge.RIGHT, i, t, 1f - band / 2f, t, band / 2f, 0.5f / right)
        }
        for (i in 0 until bottom) {
            val t = (i + 0.5f) / bottom
            list += LedSlot(LedEdge.BOTTOM, i, t, 1f - t, 1f - band / 2f, 0.5f / bottom, band / 2f)
        }
        for (i in 0 until left) {
            val t = (i + 0.5f) / left
            list += LedSlot(LedEdge.LEFT, i, t, band / 2f, 1f - t, band / 2f, 0.5f / left)
        }

        if (list.isEmpty()) return list

        // Antihorario: se invierte el recorrido completo. El orden de lados
        // de la lista invertida es exactamente LEFT, BOTTOM, RIGHT, TOP.
        if (!cfg.clockwise) list.reverse()

        val order = if (cfg.clockwise) {
            listOf(LedEdge.TOP, LedEdge.RIGHT, LedEdge.BOTTOM, LedEdge.LEFT)
        } else {
            listOf(LedEdge.LEFT, LedEdge.BOTTOM, LedEdge.RIGHT, LedEdge.TOP)
        }
        val counts = if (cfg.clockwise) {
            listOf(top, right, bottom, left)
        } else {
            listOf(left, bottom, right, top)
        }

        // Índice del lado que empieza en la esquina elegida dentro del orden
        // de recorrido. En horario TL=0, TR=1, BR=2, BL=3. En antihorario
        // TL=0, BL=1, BR=2, TR=3.
        var side = if (cfg.clockwise) {
            cfg.startCorner.coerceIn(0, 3)
        } else {
            when (cfg.startCorner) {
                1 -> 3
                2 -> 2
                3 -> 1
                else -> 0
            }
        }

        // Una instalación puede ocupar sólo una orilla (o dos contiguas). Si
        // el lado que toca la esquina no tiene LEDs, avanzar por el recorrido
        // hasta el primero que sí los tiene. Sumar ciegamente los lados previos
        // y aplicar módulo hacía que todas las esquinas dieran el mismo LED 0
        // en ese caso: la corrección de posición parecía no hacer nada.
        var offset = 0
        for (step in 0 until 4) {
            if (counts[side] > 0) break
            offset += counts[side]
            side = (side + 1) % 4
        }

        val n = list.size
        val o = ((offset % n) + n) % n
        if (o == 0) return list
        return list.subList(o, n) + list.subList(0, o)
    }

    companion object {
        /** Grosor de la banda de muestreo junto al borde, en unidades normalizadas. */
        const val BAND = 0.055f
    }
}
