package com.serch.ambilight

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService
/**
 * Calibración en vivo: muestra el perímetro, permite probar cada LED y ajustar
 * contadores, esquina, sentido y orden de color con la tira encendida.
 */
class CalibrationActivity : Activity() {

    private lateinit var store: ConfigStore
    private var config = AmbilightConfig()
    private val main = Handler(Looper.getMainLooper())
    private val controller = LedController()
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private var preview: AmbilightPreviewView? = null
    private var totalText: TextView? = null
    private var cornerButton: TextView? = null
    private var orderButton: TextView? = null
    private var directionButton: TextView? = null
    private var installSummary: TextView? = null
    private var singleSlider: SliderRow? = null
    private var singleValue: TextView? = null

    private var singleIndex = 0
    private var lastFrame: IntArray? = null
    private var activePattern: String? = null
    private var patternTick = 0
    private var slotsKey = ""
    private var pausedService = false
    private var powerBefore = true
    private var handledExit = false

    private var lastDrawnHighlight = -2
    private var lastDrawnFrame: IntArray? = null
    private var uiStarted = false

    private val tick = object : Runnable {
        override fun run() {
            if (!uiStarted) return
            val p = preview
            if (p != null && p.parent != null) {
                val key = "${config.ledTop},${config.ledRight},${config.ledBottom}," +
                    "${config.ledLeft},${config.band},${config.startCorner},${config.clockwise}"
                if (key != slotsKey) {
                    slotsKey = key
                    p.setSlots(LedMapper(config).slots)
                    updateSingleRange()
                }
                if (lastDrawnHighlight != singleIndex) {
                    lastDrawnHighlight = singleIndex
                    p.setHighlight(singleIndex)
                }
                if (lastDrawnFrame !== lastFrame) {
                    lastDrawnFrame = lastFrame
                    p.setColors(lastFrame)
                }
            }
            // El firmware apaga la tira si pasan 3 s sin tramas: se reenvía
            // el patrón activo para que la calibración no se quede a oscuras.
            patternTick++
            if (patternTick % 14 == 0) {
                activePattern?.let { sendPattern(it, quiet = true) }
            }
            main.postDelayed(this, 80L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConfigStore(this)
        config = store.load()
        // Recupera la IP desde varias fuentes por si el descubrimiento se hizo
        // en la actividad principal y este Activity leyó un prefs desactualizado.
        if (config.deviceIp.isBlank()) {
            val busIp = ConfigBus.config.deviceIp
            if (busIp.isNotBlank()) config = config.copy(deviceIp = busIp)
        }
        if (config.deviceIp.isBlank() && RuntimeState.deviceIp.isNotBlank()) {
            config = config.copy(deviceIp = RuntimeState.deviceIp)
        }
        powerBefore = RuntimeState.power
        if (RuntimeState.serviceRunning) {
            AmbilightService.setPaused(this, true)
            pausedService = true
        }
        controller.configure(config)
        enterImmersive()
        setContentView(buildRoot())
        installBackHandler()
        // Muestra el patrón de instalación desde el principio: el LED 0 en
        // blanco y el degradado permiten ver el inicio y el sentido reales sin
        // que el usuario tenga que buscar el botón.
        sendPattern("INSTALL", quiet = true)
    }

    override fun onStart() {
        super.onStart()
        uiStarted = true
        main.removeCallbacks(tick)
        main.post(tick)
    }

    override fun onStop() {
        uiStarted = false
        main.removeCallbacks(tick)
        super.onStop()
    }

    override fun onDestroy() {
        uiStarted = false
        main.removeCallbacks(tick)
        // Los patrones de prueba encienden la tira: si antes estaba apagada
        // (o no hay servicio que la controle) se devuelve a negro al salir.
        if (!powerBefore || !pausedService) {
            controller.sendCommand("SET_POWER false")
        }
        io.shutdownNow()
        controller.close()
        if (pausedService && !handledExit && RuntimeState.serviceRunning) {
            AmbilightService.setPaused(this, false)
        }
        super.onDestroy()
    }

    @Deprecated("Usa OnBackInvokedDispatcher en API 33+")
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        finishAndApply()
    }

    private fun installBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { finishAndApply() }
        }
    }

    // ------------------------------------------------------------------ UI

    private fun buildRoot(): View {
        val root = FrameLayout(this)
        root.setBackgroundColor(Palette.BG)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(12), dp(22), dp(8))
        }
        header.addView(ghostButton("‹ VOLVER", { finishAndApply() }))
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        titles.addView(labelText("Calibración de LEDs", 22f, Palette.TEXT, true))
        titles.addView(
            labelText(
                "Comprueba la posición física, la esquina inicial y el orden de color.",
                12f, Palette.MUTED, false
            )
        )
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        totalText = labelText("", 13f, Palette.ACCENT, true)
        header.addView(totalText)
        column.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), 0, dp(18), dp(14))
        }
        val previewBox = FrameLayout(this).apply {
            setPadding(dp(18), dp(8), dp(10), dp(18))
            background = rounded(Palette.CARD, dp(20), Palette.STROKE, dp(1))
        }
        val pv = AmbilightPreviewView(this).apply {
            showIndices = true
            showStartMarker = true
        }
        preview = pv
        previewBox.addView(
            pv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        body.addView(
            previewBox,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                rightMargin = dp(12)
            }
        )
        body.addView(buildPanel(), LinearLayout.LayoutParams(dp(410), ViewGroup.LayoutParams.MATCH_PARENT))
        column.addView(
            body,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(column)
        refreshLabels()
        return root
    }

    private fun buildPanel(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(col, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        col.addCard(testCard(), 0)
        col.addCard(singleCard(), 10)
        col.addCard(installCard(), 10)
        col.addCard(exitCard(), 10)
        return scroll
    }

    private fun testCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Prueba de hardware"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        row.addView(ghostButton("Instalación", { sendPattern("INSTALL") }), weight(1f, 3))
        row.addView(ghostButton("Blanco", { sendPattern("WHITE") }), weight(1f, 3))
        card.addView(row)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row2.addView(ghostButton("Rojo", { sendPattern("RED") }), weight(1f, 3))
        row2.addView(ghostButton("Verde", { sendPattern("GREEN") }), weight(1f, 3))
        row2.addView(ghostButton("Azul", { sendPattern("BLUE") }), weight(1f, 3))
        card.addView(row2)
        card.addView(
            labelText(
                "Instalación enciende rojo a la izquierda, verde arriba/abajo y azul a la derecha.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(0, dp(10), 0, 0) }
        )
        return card
    }

    private fun singleCard(): View {
        val card = card(14)
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(sectionTitle("LED individual"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        singleValue = labelText("0", 14f, Palette.ACCENT, true)
        head.addView(singleValue)
        card.addView(head)

        val row = sliderRow("Posición", 0, (config.totalLeds - 1).coerceAtLeast(0), 0) { value ->
            singleIndex = value
            singleValue?.text = value.toString()
            preview?.setHighlight(value)
        }
        singleSlider = row
        card.addView(row.root)
        card.addView(
            ghostButton("Encender este LED", { sendPattern("SINGLE") }),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        card.addView(
            labelText(
                "Si el LED que se enciende no coincide con el punto blanco, ajusta la esquina inicial o el sentido.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(0, dp(10), 0, 0) }
        )
        return card
    }

    private fun installCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Instalación"))
        card.addView(edgeSlider("Arriba", 0, config.ledTop))
        card.addView(edgeSlider("Derecha", 1, config.ledRight))
        card.addView(edgeSlider("Abajo", 2, config.ledBottom))
        card.addView(edgeSlider("Izquierda", 3, config.ledLeft))

        card.addView(sliderRow(
            "Grosor de banda", 2, 14, (config.band * 100).toInt(), suffix = "%"
        ) { value ->
            config = config.copy(band = value / 100f)
            refreshLabels()
        }.root)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        cornerButton = ghostButton("Inicio: ${Labels.corners[config.startCorner]}", {
            config = config.copy(startCorner = (config.startCorner + 1) % 4)
            refreshLabels()
        })
        orderButton = ghostButton("Corrección color: ${config.colorOrder}", {
            val idx = ConfigStore.COLOR_ORDERS.indexOf(config.colorOrder)
            config = config.copy(
                colorOrder = ConfigStore.COLOR_ORDERS[(idx + 1) % ConfigStore.COLOR_ORDERS.size]
            )
            refreshLabels()
        })
        row.addView(cornerButton, weight(1f, 3))
        row.addView(orderButton, weight(1f, 3))
        card.addView(row)

        directionButton = ghostButton(
            "Dirección: ${Labels.directionFor(config.startCorner, config.clockwise)}",
            {
                config = config.copy(clockwise = !config.clockwise)
                refreshLabels()
            }
        )
        card.addView(directionButton, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        installSummary = labelText("", 12f, Palette.ACCENT, true)
        card.addView(installSummary, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })
        card.addView(
            labelText(
                "Ajusta 'Inicio' y 'Dirección' hasta que el LED 0 (blanco) quede en el " +
                    "extremo real de la tira (visto desde el frente) y el degradado avance " +
                    "hacia el otro extremo.",
                10f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(6), dp(2), 0) }
        )

        card.addView(
            ghostButton("Aplicar instalación a la tira", { sendPattern("INSTALL") }),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        card.addView(
            labelText(
                "INSTALACIÓN marca el LED 0 en blanco y degradúa el resto en el " +
                    "orden físico: al cambiar esquina o sentido verás moverse el " +
                    "blanco. El patrón se reenvía cada segundo para que el ESP32 " +
                    "no lo apague.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(0, dp(8), 0, 0) }
        )
        return card
    }

    private fun exitCard(): View {
        val card = card(14)
        card.addView(
            primaryButton("GUARDAR Y VOLVER", { finishAndApply() }),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        card.addView(
            ghostButton("Salir sin guardar", { finishWithoutSaving() }),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        card.addView(
            labelText(
                "La sincronización queda en pausa mientras calibras para que la prueba no se mezcle con la TV.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(0, dp(10), 0, 0) }
        )
        return card
    }

    private fun edgeSlider(label: String, edge: Int, value: Int): View {
        lateinit var row: SliderRow
        row = sliderRow(label, 0, 600, value) { newValue ->
            val current = when (edge) {
                0 -> config.ledTop
                1 -> config.ledRight
                2 -> config.ledBottom
                else -> config.ledLeft
            }
            val others = config.ledTop + config.ledRight + config.ledBottom + config.ledLeft - current
            val max = (1500 - others).coerceIn(0, 600)
            val actual = newValue.coerceIn(0, max)
            if (actual != newValue) {
                // Reposiciona el control al máximo permitido; al coincidir ya
                // no se repite el callback de forma infinita.
                row.bar.progress = actual
                return@sliderRow
            }
            config = when (edge) {
                0 -> config.copy(ledTop = actual)
                1 -> config.copy(ledRight = actual)
                2 -> config.copy(ledBottom = actual)
                else -> config.copy(ledLeft = actual)
            }
            refreshLabels()
        }
        return row.root
    }

    // ------------------------------------------------------------- acciones

    private fun sendPattern(kind: String, quiet: Boolean = false) {
        // Reintenta recuperar la IP si el controlador no está listo.
        if (!controller.isReady()) {
            if (config.deviceIp.isBlank()) {
                val ip = when {
                    ConfigBus.config.deviceIp.isNotBlank() -> ConfigBus.config.deviceIp
                    RuntimeState.deviceIp.isNotBlank() -> RuntimeState.deviceIp
                    else -> ""
                }
                if (ip.isNotBlank()) {
                    config = config.copy(deviceIp = ip)
                }
            }
        }
        controller.configure(config)
        if (!controller.isReady()) {
            if (!quiet) toast("Sin conexión con el ESP32: configura la IP en la pestaña principal")
            return
        }
        val cfg = config
        val mapper = LedMapper(cfg)
        val n = cfg.totalLeds.coerceIn(1, 1500)
        val out = IntArray(n)
        when (kind) {
            "RED" -> java.util.Arrays.fill(out, 0xFFFF0000.toInt())
            "GREEN" -> java.util.Arrays.fill(out, 0xFF00FF00.toInt())
            "BLUE" -> java.util.Arrays.fill(out, 0xFF0000FF.toInt())
            "WHITE" -> java.util.Arrays.fill(out, 0xFFFFFFFF.toInt())
            "SINGLE" -> {
                java.util.Arrays.fill(out, 0xFF000000.toInt())
                val i = singleIndex.coerceIn(0, n - 1)
                out[i] = 0xFFFFFFFF.toInt()
            }
            "INSTALL" -> {
                // Igual que en el motor: color por lado, degradado según el
                // orden físico y marcador blanco en el LED 0. Sin el degradado,
                // cambiar esquina o sentido no se veía en la tira.
                val last = (n - 1).coerceAtLeast(1)
                for (i in 0 until n) {
                    val edge = mapper.slots.getOrNull(i)?.edge ?: LedEdge.TOP
                    val base = when (edge) {
                        LedEdge.LEFT -> 0xFFFF0000.toInt()
                        LedEdge.RIGHT -> 0xFF0000FF.toInt()
                        LedEdge.TOP, LedEdge.BOTTOM -> 0xFF00FF00.toInt()
                    }
                    if (i == 0) {
                        out[i] = 0xFFFFFFFF.toInt()
                    } else {
                        val level = 0.20f + 0.80f * (i.toFloat() / last)
                        val r = (((base ushr 16) and 0xFF) * level).toInt()
                        val g = (((base ushr 8) and 0xFF) * level).toInt()
                        val b = ((base and 0xFF) * level).toInt()
                        out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        }
        lastFrame = out
        preview?.setColors(out)
        activePattern = kind
        // El envío UDP se hace fuera del hilo principal para evitar
        // NetworkOnMainThreadException y bloqueos en la UI del TV Box.
        io.execute {
            runCatching {
                controller.configure(cfg)
                controller.sendCommand("SET_POWER true")
                controller.sendCommand("SCREEN_START")
                controller.sendFrame(out)
            }
        }
        RuntimeState.publishFrame(out)
    }

    private fun refreshLabels() {
        totalText?.text = "Total: ${config.totalLeds} LEDs"
        cornerButton?.text = "Inicio: ${Labels.corners[config.startCorner]}"
        directionButton?.text =
            "Dirección: ${Labels.directionFor(config.startCorner, config.clockwise)}"
        installSummary?.text = "La tira empieza en ${Labels.corners[config.startCorner]}" +
            " y sigue ${Labels.directionFor(config.startCorner, config.clockwise)}"
        orderButton?.text = "Corrección color: ${config.colorOrder}"
        singleValue?.text = singleIndex.toString()
        slotsKey = ""
    }

    private fun updateSingleRange() {
        val row = singleSlider ?: return
        val n = (config.totalLeds - 1).coerceAtLeast(0)
        row.bar.max = n
        if (singleIndex > n) singleIndex = n
        row.bar.progress = singleIndex
        singleValue?.text = singleIndex.toString()
    }

    private fun finishAndApply() {
        if (handledExit) return
        handledExit = true
        config = store.save(config)
        if (RuntimeState.serviceRunning) {
            AmbilightService.reload(this)
            AmbilightService.setPaused(this, false)
        }
        finish()
    }

    private fun finishWithoutSaving() {
        if (handledExit) return
        handledExit = true
        if (pausedService && RuntimeState.serviceRunning) {
            AmbilightService.setPaused(this, false)
        }
        finish()
    }

    private fun weight(value: Float, margin: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, value).apply {
            leftMargin = dp(margin)
            rightMargin = dp(margin)
        }
    }

    private fun enterImmersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
