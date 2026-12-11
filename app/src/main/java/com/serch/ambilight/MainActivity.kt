package com.serch.ambilight

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var store: ConfigStore
    private var config = AmbilightConfig()
    private val main = Handler(Looper.getMainLooper())

    private lateinit var content: FrameLayout
    private lateinit var statusPill: TextView
    private val tabButtons = ArrayList<TextView>()

    private var currentTab = 0
    private var autoCapture = false
    private var captureRequested = false
    private var setupPromptShown = false

    private var preview: AmbilightPreviewView? = null
    private var previewSlotsVersion = -1
    private var previewFrame = IntArray(0)
    private val previewRenderer = EffectRenderer()

    private var statDevice: TextView? = null
    private var statLeds: TextView? = null
    private var statFps: TextView? = null
    private var statMode: TextView? = null
    private var powerButton: TextView? = null
    private var syncButton: TextView? = null
    private var totalLedsText: TextView? = null
    private var cornerButton: TextView? = null
    private var orderButton: TextView? = null
    private var directionButton: TextView? = null
    private var installSummary: TextView? = null
    private val ledSliders = ArrayList<SliderRow>()
    private var syncingLeds = false
    private var effectsGrid: LinearLayout? = null
    private var colorRow: LinearLayout? = null
    private var qualityRow: LinearLayout? = null
    private var sourceRow: LinearLayout? = null
    private var deviceInfo: TextView? = null
    private var boundText: TextView? = null
    private var updateBanner: TextView? = null
    private var persistenceStatus: TextView? = null
    private var lastPersistenceMs = 0L
    private val effectViews = HashMap<String, LinearLayout>()

    private var lastPill = ""
    private var uiStarted = false
    private var lastPreviewSeq = -1L
    private var lastStaticColor = 0
    private var lastStaticLen = -1

    private val previewTick = object : Runnable {
        override fun run() {
            if (!uiStarted || currentTab != 0) return
            val cfg = ConfigBus.config
            val p = preview
            if (p != null && p.parent != null) {
                var needsDraw = false
                if (previewSlotsVersion != ConfigBus.version) {
                    previewSlotsVersion = ConfigBus.version
                    p.setSlots(LedMapper(cfg).slots)
                    lastPreviewSeq = -1L
                    needsDraw = true
                }
                val live = RuntimeState.lastFrame
                if (cfg.effect == Effects.SCREEN && RuntimeState.capturing && live != null && live.isNotEmpty()) {
                    val seq = RuntimeState.frameSeq
                    if (needsDraw || seq != lastPreviewSeq) {
                        lastPreviewSeq = seq
                        p.setColors(live)
                    }
                } else if (cfg.effect == Effects.STATIC_COLOR) {
                    if (needsDraw || lastPreviewSeq != -2L ||
                        lastStaticColor != cfg.effectColor || lastStaticLen != cfg.totalLeds
                    ) {
                        lastPreviewSeq = -2L
                        lastStaticColor = cfg.effectColor
                        lastStaticLen = cfg.totalLeds
                        if (previewFrame.size != cfg.totalLeds) previewFrame = IntArray(cfg.totalLeds)
                        java.util.Arrays.fill(previewFrame, cfg.effectColor)
                        p.setColors(previewFrame)
                    }
                } else {
                    lastPreviewSeq = -1L
                    if (previewFrame.size != cfg.totalLeds) previewFrame = IntArray(cfg.totalLeds)
                    previewRenderer.render(
                        cfg.effect,
                        cfg.effectColor,
                        cfg.effectSpeed,
                        cfg.totalLeds,
                        System.currentTimeMillis(),
                        RuntimeState.audioLevels,
                        previewFrame
                    )
                    p.setColors(previewFrame)
                }
            }
            main.postDelayed(this, 66L)
        }
    }

    private val statsTick = object : Runnable {
        override fun run() {
            if (!uiStarted) return
            refreshStats()
            main.postDelayed(this, 600L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConfigStore(this)
        config = store.load()
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        enterImmersive()
        setContentView(buildRoot())
        installBackHandler()
        requestNotificationPermission()
        autoCapture = intent?.getBooleanExtra(EXTRA_AUTO_CAPTURE, false) ?: false
        if (!RuntimeState.serviceRunning) {
            // Mantiene vivo el servicio (mando web y efectos) sin lanzar el
            // diálogo de captura al abrir la app; para eso está el botón.
            AmbilightService.standby(this)
        }
        // Abrir la app también debe reanudar la captura sola: si el sistema
        // cerró la proyección, el usuario no tiene que pulsar nada más.
        // Con la fuente de accesibilidad no hace falta el diálogo de permiso.
        if (!autoCapture && ConfigBus.config.autoStart &&
            ConfigBus.config.effect == Effects.SCREEN &&
            ConfigBus.config.captureSource == CaptureSource.PROJECTION
        ) {
            autoCapture = true
        }
        main.postDelayed({ maybeAutoCapture() }, 900L)
        main.postDelayed({ maybeShowBackgroundSetup() }, 2_000L)
    }

    override fun onStart() {
        super.onStart()
        uiStarted = true
        main.removeCallbacks(statsTick)
        main.post(statsTick)
        if (currentTab == 0) {
            lastPreviewSeq = -1L
            main.removeCallbacks(previewTick)
            main.post(previewTick)
        }
    }

    override fun onStop() {
        uiStarted = false
        main.removeCallbacks(previewTick)
        main.removeCallbacks(statsTick)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) setIntent(intent)
        if (intent?.getBooleanExtra(EXTRA_AUTO_CAPTURE, false) == true) {
            autoCapture = true
            maybeAutoCapture()
        }
    }

    override fun onResume() {
        super.onResume()
        config = ConfigBus.config
        // Al volver de la calibración la configuración puede haber cambiado:
        // refresca el resumen de inicio/dirección sin reconstruir la pestaña.
        refreshInstallLabels()
        UpdateChecker.maybeCheck(this)
        refreshStats()
    }

    override fun onDestroy() {
        uiStarted = false
        main.removeCallbacks(previewTick)
        main.removeCallbacks(statsTick)
        preview = null
        super.onDestroy()
    }

    @Deprecated("Usa OnBackInvokedDispatcher en API 33+")
    @SuppressLint("GestureBackNavigation")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        handleBack()
    }

    private fun installBackHandler() {
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { handleBack() }
        }
    }

    private fun handleBack() {
        if (currentTab != 0) {
            showTab(0)
        } else {
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        captureRequested = false
        if (resultCode == RESULT_OK && data != null) {
            AmbilightService.startWithProjection(this, resultCode, data)
            toast("Captura iniciada")
        } else {
            toast("Permiso de captura cancelado")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_AUDIO -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    if (ConfigBus.config.effect == Effects.AUDIO_REACTIVE && RuntimeState.serviceRunning) {
                        RemoteBridge.dispatch("mode", Effects.AUDIO_REACTIVE)
                    }
                } else {
                    toast("Permiso de audio denegado")
                }
            }
            REQ_NOTIFICATIONS -> {
                if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                    toast("Notificaciones activadas: la app se mantendrá viva en segundo plano")
                } else {
                    toast("Sin notificaciones la app puede cerrarse: actívalas en Ajustes")
                }
                refreshStats()
            }
        }
    }

    // ------------------------------------------------------------------ root

    private fun buildRoot(): View {
        val root = FrameLayout(this)
        root.setBackgroundColor(Palette.BG)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(buildHeader())
        column.addView(buildTabs())
        updateBanner = labelText("", 11f, Palette.ACCENT, true).apply {
            setPadding(dp(24), dp(2), dp(24), dp(6))
            visibility = View.GONE
            setOnClickListener { UpdateChecker.open(this@MainActivity) }
        }
        column.addView(updateBanner)
        content = FrameLayout(this)
        column.addView(
            content,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )
        root.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        showTab(0)
        return root
    }

    private fun buildHeader(): View {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
        }
        val brand = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        line.addView(labelText("SERCH", 18f, Palette.ACCENT, true))
        line.addView(labelText("AMBILIGHT", 18f, Palette.TEXT, true))
        brand.addView(line)
        brand.addView(
            labelText("TV AMBILIGHT · ESP32 · UDP 4210", 10f, Palette.DIM, true).apply {
                letterSpacing = 0.14f
                setPadding(0, dp(2), 0, 0)
            }
        )
        header.addView(brand, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        statusPill = labelText("● Detenido", 11f, Palette.RED, true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = rounded(0x22F87171, dp(999), Palette.RED, dp(1))
        }
        header.addView(statusPill)
        return header
    }

    private fun buildTabs(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(24), dp(2), dp(24), dp(6))
        }
        val names = listOf("Principal", "Efectos", "Configuración")
        tabButtons.clear()
        names.forEachIndexed { index, name ->
            val b = tabButton(name, index == currentTab) { showTab(index) }
            tabButtons.add(b)
            row.addView(
                b,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
            )
        }
        return row
    }

    private fun showTab(index: Int) {
        currentTab = index
        tabButtons.forEachIndexed { i, tv ->
            val active = i == index
            tv.setTextColor(if (active) Palette.INK else Palette.MUTED)
            tv.background = if (active) {
                rounded(Palette.ACCENT, dp(12), 0, 0)
            } else {
                focusBackground(Palette.CARD, 0xFF1B2B42.toInt(), dp(12), Palette.STROKE, Palette.ACCENT, dp(2))
            }
        }
        content.removeAllViews()
        preview = null
        statDevice = null
        statLeds = null
        statFps = null
        statMode = null
        powerButton = null
        syncButton = null
        totalLedsText = null
        cornerButton = null
        orderButton = null
        directionButton = null
        installSummary = null
        effectsGrid = null
        colorRow = null
        qualityRow = null
        deviceInfo = null
        ledSliders.clear()
        effectViews.clear()

        val view = when (index) {
            1 -> buildEffectsTab()
            2 -> buildConfigTab()
            else -> buildPrincipalTab()
        }
        content.addView(view, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ))
        main.removeCallbacks(previewTick)
        if (index == 0 && uiStarted) {
            lastPreviewSeq = -1L
            main.post(previewTick)
        }
        refreshStats()
    }

    // ------------------------------------------------------------- principal

    private fun buildPrincipalTab(): View {
        val (scroll, column) = scrollColumn()

        val pv = AmbilightPreviewView(this).apply {
            setSlots(LedMapper(ConfigBus.config).slots)
        }
        preview = pv
        previewSlotsVersion = ConfigBus.version
        column.addView(
            pv,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(300))
        )
        column.addCard(statsCard())
        column.addCard(controlCard())
        if (!CaptureAccessibilityService.isEnabled(this) || !Settings.canDrawOverlays(this)) {
            column.addCard(setupCard())
        }
        column.addCard(quickCard())
        column.addCard(quickSamplingCard())

        val note = labelText(
            "La captura se detiene al apagar la pantalla. Si activas el servicio de " +
                "accesibilidad, el diálogo de permiso se confirma solo al encender el TV Box.",
            11f, Palette.DIM, false
        ).apply {
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(4), dp(14), dp(4), 0)
        }
        column.addView(note)
        return scroll
    }

    private fun statsCard(): View {
        val card = card(14)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val (deviceCol, deviceValue) = stat("TV", "—")
        val (ledsCol, ledsValue) = stat("LEDS", "—")
        val (fpsCol, fpsValue) = stat("FPS", "0")
        val (modeCol, modeValue) = stat("MODO", "—")
        statDevice = deviceValue
        statLeds = ledsValue
        statFps = fpsValue
        statMode = modeValue
        row.addView(deviceCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.3f))
        row.addView(ledsCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
        row.addView(fpsCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
        row.addView(modeCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f))
        card.addView(row)
        return card
    }

    private fun stat(label: String, value: String): Pair<LinearLayout, TextView> {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(labelText(label, 9.5f, Palette.DIM, true).apply { letterSpacing = 0.12f })
        val v = labelText(value, 17f, Palette.TEXT, true).apply { setPadding(0, dp(3), 0, 0) }
        col.addView(v)
        return col to v
    }

    private fun controlCard(): View {
        val card = card(14)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val pb = primaryButton("INICIAR", { onPower() })
        val sb = ghostButton("SINCRONIZAR", { onSync() })
        powerButton = pb
        syncButton = sb
        row.addView(pb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            rightMargin = dp(6)
        })
        row.addView(sb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(6)
        })
        card.addView(row)
        deviceInfo = labelText("Sin conexión con el ESP32", 11f, Palette.DIM, false).apply {
            setPadding(dp(2), dp(10), dp(2), 0)
        }
        card.addView(deviceInfo)
        return card
    }

    private fun setupCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Arranque automático"))
        val accOk = CaptureAccessibilityService.isEnabled(this)
        val overlayOk = Settings.canDrawOverlays(this)
        card.addView(
            labelText(
                "Para que la captura empiece sola al encender el TV Box, activa estos " +
                    "dos permisos. Sin ellos Android bloquea el diálogo de captura en " +
                    "segundo plano y tendrás que abrir la app a mano.",
                11f, Palette.MUTED, false
            ).apply { setLineSpacing(dp(3).toFloat(), 1f); setPadding(0, dp(2), 0, dp(8)) }
        )
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val acc = if (accOk) {
            ghostButton("Accesibilidad ✓", { toast("Accesibilidad ya activada") })
        } else {
            primaryButton("Activar Accesibilidad", { openAccessibility() })
        }
        val ov = if (overlayOk) {
            ghostButton("Superposición ✓", { toast("Superposición ya concedida") })
        } else {
            ghostButton("Permitir superposición", { requestOverlay() })
        }
        row.addView(acc, weight(1f, 4))
        row.addView(ov, weight(1f, 4))
        card.addView(row)
        return card
    }

    private fun quickCard(): View {
        val card = card(14)
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(ghostButton("Calibrar LEDs", { openCalibration() }), weight(1f, 6))
        row1.addView(ghostButton("Wi-Fi ESP32", { openProvision() }), weight(1f, 6))
        card.addView(row1)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row2.addView(ghostButton("Mando QR", { showRemoteDialog() }), weight(1f, 6))
        row2.addView(ghostButton("Buscar ESP32", { discoverFromUi() }), weight(1f, 6))
        card.addView(row2)
        return card
    }

    private fun weight(value: Float, margin: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, value).apply {
            leftMargin = dp(margin)
            rightMargin = dp(margin)
        }
    }

    private fun quickSamplingCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Muestreo de pantalla"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, 0)
        }
        qualityRow = row
        card.addView(row)
        renderQualityRow()
        val bars = toggleRow("Recortar barras negras", ConfigBus.config.blackBars) { value ->
            config = config.copy(blackBars = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }
        card.addView(
            bars.root,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        return card
    }

    // --------------------------------------------------------------- efectos

    private fun buildEffectsTab(): View {
        val (scroll, column) = scrollColumn()
        column.addView(labelText("Efectos", 24f, Palette.TEXT, true))
        column.addView(
            labelText(
                "Los efectos de color los renderiza el ESP32. Audio se calcula en el TV Box " +
                    "y se envía por UDP.",
                12f, Palette.MUTED, false
            ).apply { setPadding(0, dp(4), 0, dp(10)) }
        )

        val grid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        effectsGrid = grid
        column.addCard(presetCard(), 4)
        column.addView(grid)
        renderEffectsGrid()

        column.addCard(brightnessCard())
        column.addCard(speedCard())
        column.addCard(audioCard())
        column.addCard(colorCard())
        return scroll
    }

    private fun presetCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Perfiles rápidos"))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        Presets.all.forEach { id ->
            row.addView(ghostButton(Presets.label(id), { applyPreset(id) }), weight(1f, 3))
        }
        card.addView(row)
        card.addView(
            labelText(
                "Cine, Deportes, Música y Noche ajustan imagen, FPS y efecto sin tocar la instalación.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(0, dp(8), 0, 0) }
        )
        return card
    }

    private fun applyPreset(id: String) {
        config = Presets.apply(ConfigBus.config, id)
        store.save(config)
        if (config.effect == Effects.AUDIO_REACTIVE) requestAudioPermission()
        if (RuntimeState.serviceRunning) {
            AmbilightService.reload(this)
        }
        renderEffectsGrid()
        effectViews[config.effect]?.requestFocus()
        colorRow?.let { renderColorRow() }
        toast("Perfil ${Presets.label(id)} aplicado")
    }

    private fun renderEffectsGrid() {
        val grid = effectsGrid ?: return
        grid.removeAllViews()
        val active = ConfigBus.config.effect
        val effects = Effects.all
        var i = 0
        while (i < effects.size) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (col in 0 until 5) {
                val index = i + col
                if (index >= effects.size) {
                    row.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
                    continue
                }
                val name = effects[index]
                val cardView = effectCard(
                    Effects.label(name),
                    Effects.subtitle(name),
                    name == active,
                    accentFor(name)
                ) {
                    selectEffect(name)
                }
                cardView.id = View.generateViewId()
                effectViews[name] = cardView
                row.addView(cardView, LinearLayout.LayoutParams(0, dp(78), 1f).apply {
                    leftMargin = dp(4)
                    rightMargin = dp(4)
                    bottomMargin = dp(8)
                })
            }
            grid.addView(row)
            i += 5
        }
    }

    private fun accentFor(effect: String): Int = when (effect) {
        Effects.FIRE -> Palette.GOLD
        Effects.OCEAN, Effects.SCREEN -> Palette.ACCENT
        Effects.AURORA, Effects.GRADIENT, Effects.AUDIO_REACTIVE -> Palette.ACCENT2
        Effects.RAINBOW -> 0xFFFF5FD2.toInt()
        Effects.STATIC_COLOR, Effects.BREATHING, Effects.FLASH -> Palette.GREEN
        else -> Palette.ACCENT
    }

    private fun brightnessCard(): View {
        val card = card(14)
        val row = sliderRow(
            "Brillo", 0, 100, ConfigBus.config.brightness, suffix = "%"
        ) { value ->
            if (value != config.brightness) {
                config = config.copy(brightness = value)
                store.save(config)
                RuntimeState.brightness = value
                if (RuntimeState.serviceRunning) RemoteBridge.dispatch("brightness", value.toString())
            }
        }
        card.addView(row.root)
        return card
    }

    private fun speedCard(): View {
        val card = card(14)
        val row = sliderRow(
            "Velocidad del efecto", 1, 100, ConfigBus.config.effectSpeed
        ) { value ->
            if (value != config.effectSpeed) {
                config = config.copy(effectSpeed = value)
                store.save(config)
                RuntimeState.speed = value
                if (RuntimeState.serviceRunning) RemoteBridge.dispatch("speed", value.toString())
            }
        }
        card.addView(row.root)
        return card
    }

    private fun audioCard(): View {
        val card = card(14)
        val row = sliderRow(
            "Sensibilidad de audio", 20, 300, (ConfigBus.config.audioSensitivity * 100).toInt(), suffix = "%"
        ) { value ->
            if ((ConfigBus.config.audioSensitivity * 100).toInt() != value) {
                config = config.copy(audioSensitivity = value / 100f)
                store.save(config)
                if (RuntimeState.serviceRunning) RemoteBridge.dispatch("sound", value.toString())
            }
        }
        card.addView(row.root)
        return card
    }

    private fun colorCard(): View {
        val card = card(14)
        card.addView(labelText("COLOR", 11f, Palette.MUTED, true).apply { letterSpacing = 0.12f })
        val cr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        colorRow = cr
        card.addView(cr)
        renderColorRow()
        return card
    }

    private fun renderColorRow() {
        val row = colorRow ?: return
        row.removeAllViews()
        val selected = ConfigBus.config.effectColor
        Labels.colors.forEachIndexed { index, color ->
            val swatch = TextView(this).apply {
                text = ""
                isFocusable = true
                isClickable = true
                background = focusBackground(color, color, dp(12), 0, Color.WHITE, dp(3))
                setOnClickListener { selectColor(color) }
                setOnFocusChangeListener { view, focused ->
                    view.animate().scaleX(if (focused) 1.12f else 1f)
                        .scaleY(if (focused) 1.12f else 1f).setDuration(100).start()
                }
                if (color == selected) {
                    foreground = null
                    setTextColor(Color.WHITE)
                    text = "✓"
                    gravity = Gravity.CENTER
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                }
            }
            row.addView(swatch, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            })
        }
    }

    private fun selectEffect(name: String) {
        config = ConfigBus.config.copy(effect = name)
        store.save(config)
        RuntimeState.effect = name
        if (name == Effects.AUDIO_REACTIVE) requestAudioPermission()
        if (name == Effects.SCREEN) {
            if (RuntimeState.serviceRunning) {
                RemoteBridge.dispatch("capture", "1")
            } else {
                requestCapture()
            }
        } else if (RuntimeState.serviceRunning) {
            RemoteBridge.dispatch("mode", name)
        } else {
            // Los efectos de firmware no necesitan permiso de captura.
            AmbilightService.standby(this)
        }
        renderEffectsGrid()
        effectViews[name]?.requestFocus()
        colorRow?.let { renderColorRow() }
    }

    private fun selectColor(color: Int) {
        config = ConfigBus.config.copy(effectColor = color)
        store.save(config)
        RuntimeState.color = color
        if (RuntimeState.serviceRunning) {
            RemoteBridge.dispatch("color", String.format(Locale.US, "#%06X", color and 0xFFFFFF))
        }
        renderColorRow()
        val index = Labels.colors.indexOf(color)
        if (index >= 0) colorRow?.getChildAt(index)?.requestFocus()
    }

    // --------------------------------------------------------------- ajustes

    private fun buildConfigTab(): View {
        val (scroll, column) = scrollColumn()
        column.addView(labelText("Configuración", 24f, Palette.TEXT, true))
        column.addView(
            labelText(
                "Ajusta el mapeo del perímetro y la calidad de captura. Los cambios se " +
                    "guardan al instante.",
                12f, Palette.MUTED, false
            ).apply { setPadding(0, dp(4), 0, dp(10)) }
        )

        column.addCard(deviceCard())
        column.addCard(ledsCard())
        column.addCard(imageCard())
        column.addCard(startupCard())
        column.addCard(actionsCard())
        return scroll
    }

    private fun deviceCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Dispositivo ESP32"))
        boundText = labelText("", 11f, Palette.ACCENT, false).apply {
            setPadding(0, dp(4), 0, dp(8))
        }
        card.addView(boundText)
        card.addView(labelText(
            "Si tienes varias tiras, vincula cada TV con su ESP32. La app siempre usará el último vinculado.",
            10f, Palette.DIM, false
        ).apply { setPadding(0, 0, 0, dp(10)) })
        card.addView(inputRow("Dirección IP", config.deviceIp, "192.168.1.50") { value ->
            val ip = value.trim()
            if (ip != config.deviceIp) {
                // Una IP escrita a mano define un dispositivo nuevo: se limpia
                // la vinculación anterior para no rechazarlo por su viejo ID.
                config = config.copy(deviceIp = ip, deviceId = "", deviceName = "")
                store.save(config)
                RuntimeState.deviceId = ""
                RuntimeState.deviceName = ""
                if (RuntimeState.serviceRunning) AmbilightService.reload(this)
            }
        })
        card.addView(
            inputRow("Puerto UDP", config.devicePort.toString(), "4210", numeric = true) { value ->
                val port = value.toIntOrNull()?.coerceIn(1, 65535) ?: config.devicePort
                if (port != config.devicePort) {
                    config = config.copy(devicePort = port)
                    store.save(config)
                    if (RuntimeState.serviceRunning) AmbilightService.reload(this)
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(ghostButton("Buscar / elegir ESP32", { discoverFromUi() }), weight(1f, 0))
        card.addView(row)
        return card
    }

    private fun ledsCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Perímetro de LEDs"))
        totalLedsText = labelText("Total: ${ConfigBus.config.totalLeds} LEDs", 12f, Palette.ACCENT, true)
        card.addView(totalLedsText)

        card.addView(ledSlider("Arriba", ConfigBus.config.ledTop) { v ->
            config = config.copy(ledTop = v); saveLedCounts()
        }.root)
        card.addView(ledSlider("Derecha", ConfigBus.config.ledRight) { v ->
            config = config.copy(ledRight = v); saveLedCounts()
        }.root)
        card.addView(ledSlider("Abajo", ConfigBus.config.ledBottom) { v ->
            config = config.copy(ledBottom = v); saveLedCounts()
        }.root)
        card.addView(ledSlider("Izquierda", ConfigBus.config.ledLeft) { v ->
            config = config.copy(ledLeft = v); saveLedCounts()
        }.root)

        card.addView(sliderRow(
            "Grosor de banda", 2, 14, (ConfigBus.config.band * 100).toInt(), suffix = "%"
        ) { value ->
            config = config.copy(band = value / 100f)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }.root)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        val cb = ghostButton("Inicio: ${Labels.corners[config.startCorner]}", {
            config = config.copy(startCorner = (config.startCorner + 1) % 4)
            store.save(config)
            refreshInstallLabels()
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        })
        val ob = ghostButton("Corrección color: ${config.colorOrder}", {
            val idx = ConfigStore.COLOR_ORDERS.indexOf(config.colorOrder)
            val next = ConfigStore.COLOR_ORDERS[(idx + 1) % ConfigStore.COLOR_ORDERS.size]
            config = config.copy(colorOrder = next)
            store.save(config)
            orderButton?.text = "Corrección color: $next"
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        })
        cornerButton = cb
        orderButton = ob
        row.addView(cb, weight(1f, 4))
        row.addView(ob, weight(1f, 4))
        card.addView(row)

        card.addView(ghostButton("Dirección: ${Labels.directionFor(config.startCorner, config.clockwise)}", {
            config = config.copy(clockwise = !config.clockwise)
            store.save(config)
            refreshInstallLabels()
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }).apply { directionButton = this },
            LinearLayout.LayoutParams(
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
                "Pulsa 'Inicio' hasta la esquina donde empieza el primer LED físico " +
                    "(visto desde el frente del televisor). Pulsa 'Dirección' para indicar " +
                    "hacia dónde sale la tira desde esa esquina. Usa Calibración: el LED 0 " +
                    "se ve blanco y la flecha muestra el recorrido.",
                10f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(8), dp(2), 0) }
        )
        card.addView(
            labelText(
                "Corrección color: déjala en RGB si es WS2812B (el firmware ya usa GRB). " +
                    "Si rojo/verde salen cambiados, prueba GRB.",
                10f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(4), dp(2), 0) }
        )

        card.addView(ghostButton("Abrir calibración en vivo", { openCalibration() }),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) })
        refreshInstallLabels()
        return card
    }

    private fun refreshInstallLabels() {
        cornerButton?.text = "Inicio: ${Labels.corners[config.startCorner]}"
        directionButton?.text =
            "Dirección: ${Labels.directionFor(config.startCorner, config.clockwise)}"
        installSummary?.text = "La tira empieza en ${Labels.corners[config.startCorner]}" +
            " y sigue ${Labels.directionFor(config.startCorner, config.clockwise)}"
    }

    private fun ledSlider(label: String, value: Int, onChange: (Int) -> Unit): SliderRow {
        val row = sliderRow(label, 0, 600, value) { v ->
            if (!syncingLeds) onChange(v)
        }
        ledSliders.add(row)
        return row
    }

    private fun saveLedCounts() {
        config = store.save(config)
        totalLedsText?.text = "Total: ${config.totalLeds} LEDs"
        // Si el total supera el máximo, ConfigStore reparte los LEDs entre los
        // cuatro lados; hay que reflejarlo en los controles.
        val counts = listOf(config.ledTop, config.ledRight, config.ledBottom, config.ledLeft)
        syncingLeds = true
        ledSliders.forEachIndexed { index, row ->
            val value = counts.getOrElse(index) { 0 }
            if (row.bar.progress != value) row.bar.progress = value
            row.valueText.text = value.toString()
        }
        syncingLeds = false
        // El firmware sólo enciende hasta el total que conoce, y en los efectos
        // que dibuja él mismo no recibe tramas: hay que avisarle al instante o
        // el final de la tira se queda apagado hasta reiniciar el servicio.
        if (RuntimeState.serviceRunning) AmbilightService.applyLedTotal(this)
    }

    private fun imageCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Imagen y color"))

        card.addView(sliderRow(
            "Gamma", 100, 320, (config.gamma * 100).toInt(), step = 5
        ) { value ->
            config = config.copy(gamma = value / 100f)
            store.save(config)
        }.root)

        card.addView(sliderRow(
            "Saturación", 0, 160, (config.saturation * 100).toInt(), step = 5, suffix = "%"
        ) { value ->
            config = config.copy(saturation = value / 100f)
            store.save(config)
        }.root)

        card.addView(sliderRow(
            "Suavizado", 0, 95, (config.smoothing * 100).toInt(), suffix = "%"
        ) { value ->
            config = config.copy(smoothing = value / 100f)
            store.save(config)
        }.root)

        card.addView(sliderRow(
            "FPS de captura", 15, 60, config.fps
        ) { value ->
            config = config.copy(fps = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }.root)

        card.addView(sliderRow(
            "Retardo de la tira", 0, 250, config.latencyMs, step = 10, suffix = " ms"
        ) { value ->
            config = config.copy(latencyMs = value)
            store.save(config)
        }.root)

        card.addView(sliderRow(
            "Ganancia R", 50, 150, config.gainR, suffix = "%"
        ) { value ->
            config = config.copy(gainR = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }.root)

        card.addView(sliderRow(
            "Ganancia G", 50, 150, config.gainG, suffix = "%"
        ) { value ->
            config = config.copy(gainG = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }.root)

        card.addView(sliderRow(
            "Ganancia B", 50, 150, config.gainB, suffix = "%"
        ) { value ->
            config = config.copy(gainB = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }.root)
        card.addView(
            labelText(
                "Gamma, corrección de color y ganancias actúan sobre los colores " +
                    "que envía el TV Box (modo Pantalla y Audio). Los efectos que " +
                    "dibuja el ESP32 se generan en la propia tira.",
                10f, Palette.DIM, false
            ).apply { setPadding(0, dp(6), 0, 0) }
        )

        card.addView(labelText("Fuente de captura", 12f, Palette.MUTED, true).apply {
            setPadding(0, dp(12), 0, 0)
        })
        val sr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        sourceRow = sr
        card.addView(sr)
        renderSourceRow()
        card.addView(
            labelText(
                "Proyección: 15–60 FPS, pero Android deja fuera el plano de vídeo " +
                    "hardware de muchos TV Box, así que algunos reproductores IPTV se " +
                    "ven negros.\n" +
                    "Accesibilidad: usa otro camino de captura (~3 FPS) que sí suele " +
                    "incluir ese vídeo, y no pide el diálogo de permiso al arrancar. " +
                    "Requiere el servicio de accesibilidad activo.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(8), dp(2), 0) }
        )

        card.addView(labelText("Calidad de muestreo", 12f, Palette.MUTED, true).apply {
            setPadding(0, dp(14), 0, 0)
        })
        val qr = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        qualityRow = qr
        card.addView(qr)
        renderQualityRow()
        card.addView(labelText(
            "Bajo: un color por lado (uniforme) · Medio: zonas · Alto: LED por LED (máxima fidelidad)",
            10f, Palette.DIM, false
        ).apply { setPadding(0, dp(4), 0, 0) })

        val bars = toggleRow("Detectar barras negras", config.blackBars) { value ->
            config = config.copy(blackBars = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }
        card.addView(bars.root, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        val auto = toggleRow("Refuerzo en escenas oscuras", config.autoBrightness) { value ->
            config = config.copy(autoBrightness = value)
            store.save(config)
        }
        card.addView(auto.root, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        val compat = toggleRow("Modo compatible (superposiciones)", config.compatMode) { value ->
            config = config.copy(compatMode = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }
        card.addView(compat.root, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        card.addView(
            labelText(
                "Los reproductores IPTV (Xuper y similares) pueden dibujar el vídeo " +
                    "en un plano hardware que la captura no ve, sin opción de " +
                    "decodificación por software. Si la tira se queda en negro, prueba " +
                    "la otra fuente. Con el cambio automático activo, la app lo intenta " +
                    "por ti al detectar varios segundos de imagen negra.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(8), dp(2), 0) }
        )

        val overlay = toggleRow("Superposición de captura (apps y reproductores)", config.forceOverlay) { value ->
            config = config.copy(forceOverlay = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }
        card.addView(overlay.root, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        card.addView(
            labelText(
                "Muestra una capa transparente sobre toda la pantalla para forzar la " +
                    "composición por GPU. Permite capturar colores en apps y " +
                    "reproductores que no usan TextureView (VLC, ExoPlayer, IPTV, " +
                    "launchers). Requiere permiso \"Mostrar sobre otras apps\".",
                10.5f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(8), dp(2), 0) }
        )

        val fallback = toggleRow("Cambio automático de fuente", config.autoFallback) { value ->
            config = config.copy(autoFallback = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }
        card.addView(fallback.root, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })
        card.addView(
            labelText(
                "Si la captura se queda en negro varios segundos, prueba la otra fuente " +
                    "(Proyección / Accesibilidad) sin cambiar tu preferencia. Se rearma " +
                    "cuando vuelve a haber imagen.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(8), dp(2), 0) }
        )
        return card
    }

    private fun renderQualityRow() {
        val row = qualityRow ?: return
        row.removeAllViews()
        Labels.qualities.forEachIndexed { index, name ->
            val active = index == ConfigBus.config.quality
            val b = if (active) {
                primaryButton(name) { setQuality(index) }
            } else {
                ghostButton(name) { setQuality(index) }
            }
            row.addView(b, weight(1f, 4))
        }
    }

    private fun setQuality(index: Int) {
        if (index == config.quality) return
        config = config.copy(quality = index)
        store.save(config)
        renderQualityRow()
        qualityRow?.getChildAt(index)?.requestFocus()
        if (RuntimeState.serviceRunning) AmbilightService.reload(this)
    }

    private fun renderSourceRow() {
        val row = sourceRow ?: return
        row.removeAllViews()
        CaptureSource.all.forEach { source ->
            val active = source == ConfigBus.config.captureSource
            val label = if (source == CaptureSource.ACCESSIBILITY) "Accesibilidad" else "Proyección"
            val b = if (active) {
                primaryButton(label) { setCaptureSource(source) }
            } else {
                ghostButton(label) { setCaptureSource(source) }
            }
            row.addView(b, weight(1f, 4))
        }
    }

    private fun setCaptureSource(source: Int) {
        if (source == config.captureSource) return
        if (source == CaptureSource.ACCESSIBILITY && Build.VERSION.SDK_INT < 30) {
            toast("La captura por accesibilidad requiere Android 11 o superior")
            return
        }
        config = config.copy(captureSource = CaptureSource.sanitize(source))
        store.save(config)
        renderSourceRow()
        if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        if (source == CaptureSource.ACCESSIBILITY &&
            !CaptureAccessibilityService.isEnabled(this)
        ) {
            toast("Activa el servicio de accesibilidad para usar esta fuente")
            openAccessibility()
        } else if (source == CaptureSource.PROJECTION) {
            startCapture()
        }
    }

    private fun startupCard(): View {
        val card = card(14)
        card.addView(sectionTitle("Arranque y sistema"))

        val status = labelText("", 11.5f, Palette.MUTED, false).apply {
            setPadding(0, dp(2), 0, dp(10))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        persistenceStatus = status
        card.addView(status)

        card.addView(toggleRow("Autoarranque al encender", config.autoStart) { value ->
            config = config.copy(autoStart = value)
            store.save(config)
            if (value) {
                Watchdog.arm(this)
                AmbilightService.autostart(this)
            } else {
                Watchdog.disarm(this)
            }
        }.root)

        card.addView(toggleRow("Inicio silencioso (sin abrir la app)", config.silentStart) { value ->
            config = config.copy(silentStart = value)
            store.save(config)
        }.root)

        val startupButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        startupButtons.addView(
            ghostButton("Reiniciar servicio", { restartService() }),
            weight(1f, 4)
        )
        startupButtons.addView(
            ghostButton("Permitir inicio en segundo plano", { requestOverlay() }),
            weight(1f, 4)
        )
        card.addView(startupButtons)

        card.addView(toggleRow("Apagar LEDs con la pantalla", config.screenOffShutdown) { value ->
            config = config.copy(screenOffShutdown = value)
            store.save(config)
        }.root)

        card.addView(toggleRow("Mando web por Wi-Fi", config.webRemote) { value ->
            config = config.copy(webRemote = value)
            store.save(config)
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }.root)

        card.addView(
            inputRow("Puerto del mando web", config.webPort.toString(), "8080", numeric = true) { value ->
                val port = value.toIntOrNull()?.coerceIn(1024, 65535) ?: config.webPort
                if (port != config.webPort) {
                    config = config.copy(webPort = port)
                    store.save(config)
                    if (RuntimeState.serviceRunning) AmbilightService.reload(this)
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )
        return card
    }

    private fun actionsCard(): View {
        val card = card(14)
        card.addView(primaryButton("Aplicar y reiniciar", { applyAndRestart() }))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row.addView(ghostButton("Accesibilidad", { openAccessibility() }), weight(1f, 4))
        row.addView(ghostButton("Batería", { requestBatteryExemption() }), weight(1f, 4))
        card.addView(row)
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row2.addView(ghostButton("Notificaciones", { requestNotificationPermissionUi() }), weight(1f, 4))
        row2.addView(ghostButton("Superposición", { requestOverlay() }), weight(1f, 4))
        card.addView(row2)
        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row3.addView(ghostButton("Probar superposición", { testOverlay() }), weight(1f, 4))
        row3.addView(ghostButton("Guardar y salir", { finish() }), weight(1f, 4))
        card.addView(row3)
        val row4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        row4.addView(ghostButton("Buscar actualización", {
            toast("Buscando actualización en GitHub…")
            UpdateChecker.maybeCheck(this, force = true)
        }), weight(1f, 4))
        row4.addView(ghostButton("Versión ${BuildConfig.VERSION_NAME}", {
            UpdateChecker.open(this)
        }), weight(1f, 4))
        card.addView(row4)
        card.addView(
            labelText(
                "El servicio de accesibilidad sólo pulsa \"Iniciar ahora\" en el diálogo " +
                    "de captura. No lee ni envía ningún otro contenido.",
                10.5f, Palette.DIM, false
            ).apply { setPadding(dp(2), dp(12), dp(2), 0) }
        )
        return card
    }

    // ------------------------------------------------------------- acciones

    private fun onPower() {
        if (!RuntimeState.serviceRunning) {
            // Los efectos del firmware no necesitan permiso de captura.
            if (ConfigBus.config.effect == Effects.SCREEN) {
                startCapture()
            } else {
                AmbilightService.standby(this)
            }
            return
        }
        // El servicio decide: en modo pantalla sin captura, "encender"
        // significa pedir/reanudar la captura; el resto es potencia de LEDs.
        RemoteBridge.dispatch("power", "toggle")
    }

    private fun onSync() {
        if (RuntimeState.capturing) {
            if (RuntimeState.serviceRunning) {
                RemoteBridge.dispatch("capture_stop", "1")
            } else {
                AmbilightService.stop(this)
            }
            toast("Captura detenida")
            return
        }
        // SINCRONIZAR siempre deja la app en modo pantalla.
        if (config.effect != Effects.SCREEN) {
            config = store.update { it.copy(effect = Effects.SCREEN) }
            if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        }
        if (RuntimeState.serviceRunning) {
            RemoteBridge.dispatch("capture", "1")
        } else {
            startCapture()
        }
    }

    private fun applyAndRestart() {
        // ConfigBus es la fuente de verdad: el mando web puede haber cambiado
        // ajustes mientras esta Activity estaba abierto y guardar la copia
        // local los sobrescribiría con valores antiguos.
        config = store.save(ConfigBus.config)
        if (RuntimeState.serviceRunning) {
            AmbilightService.reload(this)
            toast("Configuración aplicada")
        } else if (config.effect == Effects.SCREEN) {
            startCapture()
        } else {
            AmbilightService.standby(this)
            toast("Configuración aplicada")
        }
    }

    /** Vuelve a armar el vigilante y levanta el servicio sin cerrar la app. */
    private fun restartService() {
        Watchdog.arm(this)
        RuntimeState.captureSuppressed = false
        if (ConfigBus.config.effect == Effects.SCREEN) {
            AmbilightService.autostart(this)
        } else {
            AmbilightService.standby(this)
        }
        toast("Servicio reiniciado")
        main.postDelayed({ refreshStats() }, 900L)
    }

    private fun requestCapture() {
        if (captureRequested) return
        captureRequested = true
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching {
            startActivityForResult(manager.createScreenCaptureIntent(), REQ_CAPTURE)
            CaptureAccessibilityService.poke()
        }.onFailure {
            captureRequested = false
            toast("No se pudo abrir el permiso de captura")
        }
    }

    private fun maybeAutoCapture() {
        if (!autoCapture) return
        autoCapture = false
        if (RuntimeState.capturing || RuntimeState.captureSuppressed) return
        main.postDelayed({
            if (!isFinishing && !RuntimeState.capturing) startCapture()
        }, 700L)
    }

    /**
     * Inicia la captura con la fuente configurada. La proyección pide el
     * diálogo del sistema; la accesibilidad arranca el motor sin diálogo.
     */
    private fun startCapture() {
        if (ConfigBus.config.captureSource != CaptureSource.ACCESSIBILITY) {
            requestCapture()
            return
        }
        if (!CaptureAccessibilityService.isEnabled(this)) {
            toast("Activa el servicio de accesibilidad para la captura compat")
            openAccessibility()
            return
        }
        if (RuntimeState.serviceRunning) {
            RemoteBridge.dispatch("capture", "1")
        } else {
            AmbilightService.requestCapture(this)
        }
    }

    private fun discoverFromUi() {
        toast("Buscando ESP32 en la red…")
        DeviceDiscovery(
            { devices ->
                main.post {
                    refreshStats()
                    when {
                        devices.isEmpty() -> toast("No se encontró ningún ESP32")
                        devices.size == 1 -> {
                            bindDevice(devices[0])
                            toast("ESP32 vinculado en ${devices[0].ip}")
                        }
                        else -> {
                            val cfg = ConfigBus.config
                            val current = devices.indexOfFirst { d ->
                                (cfg.deviceId.isNotBlank() && d.id.equals(cfg.deviceId, true)) ||
                                    d.ip == cfg.deviceIp
                            }
                            val labels = devices.mapIndexed { index, d ->
                                val mark = if (index == current) " ✓" else ""
                                "${d.label}$mark"
                            }.toTypedArray()
                            AlertDialog.Builder(this)
                                .setTitle("Elige el ESP32 de esta TV")
                                .setItems(labels) { _, which -> bindDevice(devices[which]) }
                                .setNegativeButton("Cancelar", null)
                                .show()
                        }
                    }
                }
            },
            { main.post { refreshStats() } }
        ).start()
    }

    /** Vincula esta app a un ESP32 concreto y recuerda su ID para el futuro. */
    private fun bindDevice(device: DeviceDiscovery.Device) {
        val old = ConfigBus.config
        val updated = old.copy(
            deviceIp = device.ip,
            deviceId = device.id,
            deviceName = device.displayName
        )
        store.save(updated)
        config = updated
        RuntimeState.deviceOnline = true
        RuntimeState.deviceIp = device.ip
        RuntimeState.deviceId = device.id
        RuntimeState.deviceName = device.displayName
        RuntimeState.deviceMode = device.mode
        RuntimeState.deviceLeds = device.leds
        RuntimeState.deviceFps = device.fps
        RuntimeState.deviceBrightness = device.brightness
        RuntimeState.deviceSpeed = device.speed
        RuntimeState.lastError = ""
        toast("Vinculado a ${device.displayName} (${device.ip})")
        if (RuntimeState.serviceRunning) AmbilightService.reload(this)
        refreshStats()
    }

    private fun openCalibration() {
        if (RuntimeState.serviceRunning) AmbilightService.setPaused(this, true)
        startActivity(Intent(this, CalibrationActivity::class.java))
    }

    private fun openProvision() {
        startActivity(Intent(this, ProvisionActivity::class.java))
    }

    private fun openAccessibility() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure { toast("Abre Ajustes > Accesibilidad manualmente") }
    }

    private fun requestBatteryExemption() {
        runCatching {
            val intent = Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }.onFailure { toast("Ajustes > Batería > Sin restricciones") }
    }

    private fun requestOverlay() {
        runCatching {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        }.onFailure { toast("Ajustes > Aplicaciones > Mostrar sobre otras apps") }
    }

    /**
     * Para que la captura arranque sola al encender o desbloquear, Android
     * exige una de estas dos cosas: el servicio de accesibilidad activo
     * (vinculado por el sistema) o "Mostrar sobre otras apps" (para que el
     * servicio pueda abrir el diálogo de captura desde segundo plano y colocar
     * la capa que fuerza la composición GPU). Si no hay ninguna, se avisa una
     * vez por ejecución con accesos directos.
     */
    private fun maybeShowBackgroundSetup() {
        if (setupPromptShown) return
        if (!ConfigBus.config.autoStart || ConfigBus.config.effect != Effects.SCREEN) return
        if (Settings.canDrawOverlays(this)) return
        if (CaptureAccessibilityService.isEnabled(this)) return
        setupPromptShown = true
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("Arranque automático sin abrir la app")
                .setMessage(
                    "Android bloquea la captura de pantalla cuando la app está en " +
                        "segundo plano. Para que el ambilight empiece solo al encender " +
                        "el TV Box o al desbloquear, activa UNA de estas opciones:\n\n" +
                        "• Accesibilidad: SerchAmbilight confirma solo el diálogo de captura.\n" +
                        "• Mostrar sobre otras apps: permite abrir ese diálogo desde " +
                        "segundo plano y fuerza la composición por GPU para leer apps " +
                        "con SurfaceView/reproductores.\n\n" +
                        "Sin ninguna, tendrás que abrir la app o pulsar la notificación " +
                        "para conceder la captura tras cada reinicio."
                )
                .setPositiveButton("Superposición") { _, _ -> requestOverlay() }
                .setNeutralButton("Accesibilidad") { _, _ -> openAccessibility() }
                .setNegativeButton("Ahora no", null)
                .show()
        }
    }

    /** Muestra un marco de 3 s para comprobar que la superposición funciona. */
    private fun testOverlay() {
        if (!Settings.canDrawOverlays(this)) {
            toast("Concede \"Mostrar sobre otras apps\" y vuelve a probar")
            requestOverlay()
            return
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val border = object : View(this) {
            private val paint = Paint().apply {
                style = Paint.Style.STROKE
                strokeWidth = dp(6).toFloat()
                color = Palette.ACCENT
                isAntiAlias = true
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                val inset = dp(5).toFloat()
                canvas.drawRect(inset, inset, width - inset, height - inset, paint)
            }
        }
        border.setBackgroundColor(Color.TRANSPARENT)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        runCatching { wm.addView(border, params) }.onFailure {
            toast("No se pudo mostrar: ${it.message}")
            return
        }
        border.invalidate()
        toast("Superposición visible 3 s · la captura ya puede leer apps con overlay hardware")
        main.postDelayed({ runCatching { wm.removeViewImmediate(border) } }, 3_000L)
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    private fun requestNotificationPermissionUi() {
        if (Build.VERSION.SDK_INT < 33) {
            toast("Las notificaciones ya están activas en este Android")
            return
        }
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            toast("Permiso de notificaciones ya concedido")
        } else {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    private fun requestAudioPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_AUDIO)
        }
    }

    private fun showRemoteDialog() {
        val cfg = ConfigBus.config
        val url = RuntimeState.webRemoteUrl.ifBlank {
            "http://${WebRemoteServer.localIpv4()}:${cfg.webPort}/"
        }
        val dialog = Dialog(this)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(20))
            background = rounded(Palette.CARD, dp(22), Palette.STROKE, dp(1))
        }
        box.addView(labelText("Mando remoto", 20f, Palette.TEXT, true))
        box.addView(
            labelText("Escanea el código con tu teléfono", 12f, Palette.MUTED, false).apply {
                setPadding(0, dp(4), 0, dp(14))
            }
        )
        val size = dp(240)
        val qr = QrUtil.bitmap(url, size)
        if (qr != null) {
            val image = ImageView(this).apply {
                setImageBitmap(qr)
                setPadding(dp(10), dp(10), dp(10), dp(10))
                background = rounded(Color.WHITE, dp(16))
            }
            box.addView(image, LinearLayout.LayoutParams(size + dp(20), size + dp(20)))
        } else {
            box.addView(labelText("No se pudo generar el QR", 12f, Palette.RED, false))
        }
        box.addView(
            labelText(url, 12f, Palette.ACCENT, true).apply {
                setPadding(0, dp(12), 0, dp(4))
                gravity = Gravity.CENTER
            }
        )
        box.addView(
            labelText(
                "El teléfono debe estar en la misma red Wi-Fi que el TV Box.",
                10.5f, Palette.DIM, false
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, 0, 0, dp(12))
            }
        )
        box.addView(ghostButton("Cerrar", { dialog.dismiss() }))
        dialog.setContentView(box)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.setOnShowListener {
            dialog.window?.setLayout(dp(340), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        dialog.show()
    }

    // ---------------------------------------------------------------- estado

    private fun deviceLabel(): String {
        val name = RuntimeState.deviceName.ifBlank { ConfigBus.config.deviceName }
        return if (name.isNotBlank()) "$name (${RuntimeState.deviceIp})" else RuntimeState.deviceIp
    }

    private fun refreshStats() {
        val cfg = ConfigBus.config
        config = cfg

        val update = UpdateChecker.available(this)
        if (update == null) {
            updateBanner?.visibility = View.GONE
        } else {
            updateBanner?.visibility = View.VISIBLE
            updateBanner?.text =
                "⬆ Actualización ${update.version} disponible · toca para descargar desde GitHub"
        }

        boundText?.text = when {
            cfg.deviceId.isNotBlank() ->
                "Vinculado a: ${cfg.deviceName.ifBlank { cfg.deviceId.take(6) }} (#${cfg.deviceId.take(6)}) · ${cfg.deviceIp}"
            cfg.deviceIp.isNotBlank() -> "Vinculado por IP: ${cfg.deviceIp} (firmware sin ID)"
            else -> "Sin vincular · usa Buscar / elegir ESP32"
        }

        val pill = when {
            RuntimeState.capturing && RuntimeState.deviceOnline -> "● Sinc. ${RuntimeState.deviceIp}"
            RuntimeState.capturing -> "● Capturando"
            RuntimeState.deviceOnline -> "● ${RuntimeState.deviceIp}"
            RuntimeState.serviceRunning -> "● En espera"
            else -> "● Detenido"
        }
        if (pill != lastPill) {
            lastPill = pill
            statusPill.text = pill
            val color = when {
                RuntimeState.capturing -> Palette.GREEN
                RuntimeState.deviceOnline -> Palette.ACCENT
                RuntimeState.serviceRunning -> Palette.GOLD
                else -> Palette.RED
            }
            statusPill.setTextColor(color)
            statusPill.background = rounded((color and 0x00FFFFFF) or 0x22000000, dp(999), color, dp(1))
        }

        statDevice?.text = when {
            RuntimeState.capturing -> "CAPTURANDO"
            RuntimeState.deviceOnline -> "ONLINE"
            RuntimeState.serviceRunning -> "EN ESPERA"
            else -> "DETENIDO"
        }
        statDevice?.setTextColor(
            when {
                RuntimeState.capturing -> Palette.GREEN
                RuntimeState.deviceOnline -> Palette.ACCENT
                RuntimeState.serviceRunning -> Palette.GOLD
                else -> Palette.MUTED
            }
        )
        statLeds?.text = (if (RuntimeState.deviceLeds > 0) RuntimeState.deviceLeds else cfg.totalLeds).toString()
        statFps?.text = RuntimeState.captureFps.toString()
        statMode?.text = Effects.label(RuntimeState.effect)

        deviceInfo?.text = when {
            RuntimeState.captureHint.isNotEmpty() -> RuntimeState.captureHint
            RuntimeState.deviceOnline && RuntimeState.capturing ->
                "${deviceLabel()} · ${RuntimeState.deviceLeds} LEDs · " +
                    "${RuntimeState.deviceMode} · ${RuntimeState.deviceFps} FPS" +
                    sourceSuffix()
            RuntimeState.deviceOnline ->
                "${deviceLabel()} · ${RuntimeState.deviceLeds} LEDs · listo para capturar"
            RuntimeState.capturing -> "Capturando la pantalla${sourceSuffix()} · ESP32 sin conexión"
            RuntimeState.serviceRunning -> "Servicio en espera · pulsa INICIAR CAPTURA"
            else -> "Sin conexión. Pulsa INICIAR CAPTURA para comenzar."
        }

        powerButton?.text = when {
            !RuntimeState.serviceRunning ->
                if (cfg.effect == Effects.SCREEN) "INICIAR CAPTURA" else "ENCENDER EFECTO"
            cfg.effect == Effects.SCREEN && !RuntimeState.capturing -> "INICIAR CAPTURA"
            RuntimeState.power -> "APAGAR LUCES"
            else -> "ENCENDER LUCES"
        }
        syncButton?.text = when {
            RuntimeState.capturing -> "DETENER"
            cfg.effect == Effects.SCREEN -> "REANUDAR"
            else -> "SINCRONIZAR"
        }

        val nowMs = System.currentTimeMillis()
        if (nowMs - lastPersistenceMs >= 2_000L) {
            lastPersistenceMs = nowMs
            val pm = getSystemService(PowerManager::class.java)
            val batteryOk = pm?.isIgnoringBatteryOptimizations(packageName) == true
            val overlayOk = Settings.canDrawOverlays(this)
            val accOk = CaptureAccessibilityService.isEnabled(this)
            val notifOk = if (Build.VERSION.SDK_INT >= 33) {
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true
            persistenceStatus?.text = buildString {
                append(if (RuntimeState.serviceRunning) "Servicio activo" else "Servicio detenido")
                append(" · ")
                append(if (RuntimeState.capturing) "capturando" else "sin captura")
                append(" · ")
                append(if (RuntimeState.captureSuppressed) "detenido a mano" else "auto-recuperación")
                append('\n')
                append("Fuente: ")
                append(CaptureSource.label(ConfigBus.config.captureSource))
                append('\n')
                append(if (batteryOk) "Batería sin restricciones" else "Batería optimizada")
                append(" · ")
                append(if (overlayOk) "superposición OK" else "sin superposición")
                append('\n')
                append(if (accOk) "Accesibilidad activa" else "Accesibilidad desactivada")
                append('\n')
                append(if (notifOk) "Notificaciones activas (app persistente)" else "Notificaciones desactivadas")
            }
            persistenceStatus?.setTextColor(
                when {
                    RuntimeState.capturing && batteryOk && overlayOk && accOk -> Palette.GREEN
                    RuntimeState.serviceRunning -> Palette.GOLD
                    else -> Palette.MUTED
                }
            )
        }
    }

    private fun sourceSuffix(): String =
        if (RuntimeState.captureSourceMode == CaptureSource.ACCESSIBILITY) {
            " · accesibilidad ~3 FPS"
        } else {
            ""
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

    companion object {
        const val EXTRA_AUTO_CAPTURE = "com.serch.ambilight.AUTO_CAPTURE"
        private const val REQ_CAPTURE = 4210
        private const val REQ_NOTIFICATIONS = 4211
        private const val REQ_AUDIO = 4212
    }
}
