package com.serch.ambilight

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Asistente para conectar el ESP32 a la Wi-Fi de casa. El teléfono puede
 * escanear el QR, entrar al portal del ESP32 y guardar las credenciales.
 */
class ProvisionActivity : Activity() {

    private lateinit var store: ConfigStore
    private val provisioner = WifiProvisioner()

    private var ssidField: EditText? = null
    private var passField: EditText? = null
    private var ledsField: EditText? = null
    private var scanStatus: TextView? = null
    private var networkList: LinearLayout? = null
    private var statusText: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = ConfigStore(this)
        store.load()
        enterImmersive()
        setContentView(buildRoot())
        scan()
        refreshStatus()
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
        header.addView(ghostButton("‹ VOLVER", { finish() }))
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        titles.addView(labelText("Wi-Fi del ESP32", 22f, Palette.TEXT, true))
        titles.addView(
            labelText(
                "Configura la red una sola vez. Después todo funciona por la red local.",
                12f, Palette.MUTED, false
            )
        )
        header.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusText = labelText("Sin comprobar", 12f, Palette.GOLD, true)
        header.addView(statusText)
        column.addView(header)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(18), 0, dp(18), dp(14))
        }
        body.addView(
            buildQrPanel(),
            LinearLayout.LayoutParams(dp(430), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                rightMargin = dp(12)
            }
        )
        body.addView(buildConnectPanel(), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        column.addView(
            body,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        root.addView(column)
        return root
    }

    private fun buildQrPanel(): View {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(Palette.CARD, dp(20), Palette.STROKE, dp(1))
            setPadding(dp(22), dp(20), dp(22), dp(18))
        }
        box.addView(labelText("1 · Conecta tu teléfono", 13f, Palette.TEXT, true))
        box.addView(
            labelText(
                "Escanea este QR y el teléfono se unirá a la red del ESP32.",
                11f, Palette.MUTED, false
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(14))
            }
        )
        val size = dp(210)
        val qr = QrUtil.bitmap(WifiProvisioner.AP_QR, size)
        if (qr != null) {
            box.addView(
                ImageView(this).apply {
                    setImageBitmap(qr)
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = rounded(Color.WHITE, dp(16))
                },
                LinearLayout.LayoutParams(size + dp(20), size + dp(20))
            )
        }
        box.addView(
            labelText(WifiProvisioner.AP_SSID, 15f, Palette.ACCENT, true).apply {
                setPadding(0, dp(10), 0, 0)
            }
        )
        box.addView(
            labelText("2 · Abre el portal del ESP32", 13f, Palette.TEXT, true).apply {
                setPadding(0, dp(16), 0, 4)
            }
        )
        box.addView(
            labelText(WifiProvisioner.PORTAL_URL, 13f, Palette.ACCENT, true)
        )
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(ghostButton("Abrir portal", { openUrl(WifiProvisioner.PORTAL_URL) }), weight(1f, 4))
        row.addView(ghostButton("Ajustes Wi-Fi", { openWifiSettings() }), weight(1f, 4))
        box.addView(row)
        box.addView(
            labelText(
                "Si el TV Box está conectado por cable, puedes usar el teléfono para configurar " +
                    "el ESP32 sin desconectar nada.",
                10.5f, Palette.DIM, false
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(14), 0, 0)
            }
        )
        return box
    }

    private fun buildConnectPanel(): View {
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            isVerticalScrollBarEnabled = false
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

        val configCard = card(16)
        configCard.addView(sectionTitle("Conexión directa desde el TV Box"))
        configCard.addView(
            labelText(
                "Solo funciona si este equipo está unido a la red " + WifiProvisioner.AP_SSID + ".",
                10.5f, Palette.DIM, false
            ).apply { setPadding(0, dp(2), 0, dp(10)) }
        )

        ssidField = edit("Red Wi-Fi (SSID)", InputType.TYPE_CLASS_TEXT)
        passField = edit("Contraseña", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        ledsField = edit(
            "Número total de LEDs",
            InputType.TYPE_CLASS_NUMBER
        ).apply { setText(ConfigBus.config.totalLeds.toString()) }

        configCard.addView(ssidField)
        configCard.addView(passField, topMargin(8))
        configCard.addView(ledsField, topMargin(8))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(ghostButton("Escanear redes", { scan() }), weight(1f, 4))
        row.addView(primaryButton("Guardar y conectar", { connect() }), weight(1f, 4))
        configCard.addView(row)
        col.addCard(configCard, 0)

        val scanCard = card(16)
        scanCard.addView(sectionTitle("Redes encontradas"))
        scanStatus = labelText("Pulsa Escanear redes", 11f, Palette.MUTED, false)
        scanCard.addView(scanStatus)
        networkList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        scanCard.addView(networkList)
        col.addCard(scanCard, 10)

        val stateCard = card(16)
        stateCard.addView(sectionTitle("Estado del ESP32"))
        stateCard.addView(
            labelText(
                "El portal responde en 192.168.4.1 cuando el equipo está en modo configuración.",
                10.5f, Palette.DIM, false
            )
        )
        stateCard.addView(
            ghostButton("Comprobar estado", { refreshStatus() }),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        )
        stateCard.addView(
            ghostButton("Olvidar red guardada", { forget() }),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        )
        col.addCard(stateCard, 10)
        return scroll
    }

    private fun edit(hint: String, type: Int): EditText {
        return EditText(this).apply {
            this.hint = hint
            inputType = type
            setTextColor(Palette.TEXT)
            setHintTextColor(Palette.DIM)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            isSingleLine = true
            setPadding(dp(14), dp(11), dp(14), dp(11))
            background = focusBackground(Palette.CARD2, 0xFF1B2B42.toInt(), dp(12), Palette.STROKE, Palette.ACCENT, dp(2))
        }
    }

    // ------------------------------------------------------------- acciones

    private fun scan() {
        val label = scanStatus ?: return
        label.text = "Escaneando redes 2.4 GHz… puede tardar unos segundos."
        label.setTextColor(Palette.GOLD)
        val list = networkList ?: return
        list.removeAllViews()
        provisioner.scan { result ->
            if (isFinishing || isDestroyed) return@scan
            result.fold(
                { networks ->
                    label.text = if (networks.isEmpty()) {
                        "No se encontraron redes. Prueba otra vez."
                    } else {
                        "${networks.size} redes encontradas"
                    }
                    label.setTextColor(Palette.GREEN)
                    list.removeAllViews()
                    for (network in networks) {
                        val row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(12), dp(9), dp(12), dp(9))
                            background = focusBackground(
                                Palette.CARD2, 0xFF1B2B42.toInt(), dp(11),
                                Palette.STROKE, Palette.ACCENT, dp(2)
                            )
                            isFocusable = true
                            isClickable = true
                            setOnClickListener {
                                ssidField?.setText(network.ssid)
                                passField?.requestFocus()
                            }
                        }
                        val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                        info.addView(labelText(network.ssid, 13f, Palette.TEXT, true))
                        info.addView(labelText("Canal ${network.channel} · ${network.rssi} dBm", 10f, Palette.DIM, false))
                        row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                        row.addView(labelText("USAR", 11f, Palette.ACCENT, true))
                        list.addView(
                            row,
                            LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            ).apply { topMargin = dp(6) }
                        )
                    }
                },
                { error ->
                    label.text = "No se pudo escanear. ¿Estás en la red del ESP32? " +
                        (error.message ?: "")
                    label.setTextColor(Palette.RED)
                }
            )
        }
    }

    private fun connect() {
        val ssid = ssidField?.text?.toString()?.trim().orEmpty()
        val pass = passField?.text?.toString().orEmpty()
        val leds = ledsField?.text?.toString()?.toIntOrNull()
            ?: ConfigBus.config.totalLeds
        if (ssid.isBlank()) {
            toast("Escribe o elige una red Wi-Fi")
            return
        }
        val label = scanStatus
        label?.text = "Enviando credenciales al ESP32…"
        label?.setTextColor(Palette.GOLD)
        provisioner.connect(ssid, pass, leds) { result ->
            if (isFinishing || isDestroyed) return@connect
            result.fold(
                {
                    label?.text = "Credenciales enviadas. El ESP32 se reiniciará en la nueva red."
                    label?.setTextColor(Palette.GREEN)
                    toast("ESP32 configurado")
                },
                { error ->
                    label?.text = "Error: ${error.message ?: "sin respuesta"}"
                    label?.setTextColor(Palette.RED)
                    toast("No se pudo configurar")
                }
            )
        }
    }

    private fun refreshStatus() {
        provisioner.status { result ->
            if (isFinishing || isDestroyed) return@status
            result.fold(
                { status ->
                    val text = if (status.connected) {
                        "Conectado · IP ${status.ip} · ${status.leds} LEDs · ${status.fps} FPS"
                    } else {
                        "En modo configuración · AP ${status.apIp}"
                    }
                    statusText?.text = text
                    statusText?.setTextColor(if (status.connected) Palette.GREEN else Palette.GOLD)
                },
                {
                    statusText?.text = "ESP32 no responde en 192.168.4.1"
                    statusText?.setTextColor(Palette.DIM)
                }
            )
        }
    }

    private fun forget() {
        provisioner.forget { result ->
            if (isFinishing || isDestroyed) return@forget
            result.fold(
                {
                    toast("Red olvidada")
                    refreshStatus()
                },
                { toast("No se pudo olvidar la red") }
            )
        }
    }

    private fun openUrl(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            toast("Abre $url en el navegador del teléfono")
        }
    }

    private fun openWifiSettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
        }.onFailure {
            try {
                startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            } catch (_: ActivityNotFoundException) {
                toast("Abre Ajustes > Wi-Fi manualmente")
            }
        }
    }

    private fun topMargin(value: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(value) }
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
