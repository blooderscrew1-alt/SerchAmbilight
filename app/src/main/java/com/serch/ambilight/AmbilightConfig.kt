package com.serch.ambilight

import android.content.Context
import android.content.SharedPreferences

/**
 * Configuración completa de SerchAmbilight. Se guarda en SharedPreferences y se
 * publica en [ConfigBus] para que el motor de captura la lea sin tocar disco.
 */
data class AmbilightConfig(
    val deviceIp: String = "",
    val devicePort: Int = 4210,
    /**
     * Identidad única del ESP32 (ID de efuse) aprendida al vincularlo. La app
     * siempre prefiere este dispositivo aunque haya varios ESP32 respondiendo
     * el descubrimiento UDP. Vacío en firmwares antiguos sin ID.
     */
    val deviceId: String = "",
    val deviceName: String = "",
    val autoDiscover: Boolean = true,

    val ledTop: Int = 30,
    val ledRight: Int = 18,
    val ledBottom: Int = 30,
    val ledLeft: Int = 18,
    val startCorner: Int = 0,          // 0 TL, 1 TR, 2 BR, 3 BL
    val clockwise: Boolean = true,
    val colorOrder: String = "RGB",
    val band: Float = 0.055f,          // grosor de la banda de muestreo

    val gamma: Float = 2.2f,
    val saturation: Float = 1.0f,
    val smoothing: Float = 0.20f,
    val brightness: Int = 80,
    val gainR: Int = 100,              // balance de blancos por canal (%)
    val gainG: Int = 100,
    val gainB: Int = 100,
    val autoBrightness: Boolean = true, // protección de escenas oscuras

    val fps: Int = 30,
    val quality: Int = 1,              // 0 bajo, 1 medio, 2 alto
    val blackBars: Boolean = true,
    val latencyMs: Int = 0,            // compensación de retardo de la tira

    val effect: String = Effects.SCREEN,
    val effectColor: Int = 0xFFFFFFFF.toInt(),
    val effectSpeed: Int = 50,
    val audioSensitivity: Float = 1.0f,

    val autoStart: Boolean = true,
    val silentStart: Boolean = true,
    val screenOffShutdown: Boolean = true,
    val webRemote: Boolean = true,
    val webPort: Int = 8080,
    val compatMode: Boolean = false,
    val forceOverlay: Boolean = true,
    /**
     * Si la captura entrega imagen negra de forma persistente, prueba la otra
     * fuente (Proyección <-> Accesibilidad) antes de dar el aviso al usuario.
     * No cambia la preferencia guardada: el motor usa una fuente efectiva
     * distinta sólo mientras dure el episodio de imagen negra.
     */
    val autoFallback: Boolean = true,
    /**
     * Fuente de captura:
     *  - [CaptureSource.PROJECTION] (0): MediaProjection, 15–60 FPS, requiere
     *    conceder el permiso de captura (diálogo del sistema).
     *  - [CaptureSource.ACCESSIBILITY] (1): capturas mediante el servicio de
     *    accesibilidad, ~3 FPS, sin diálogo de permiso. Usa otro camino de
     *    captura del sistema que en muchos TV Box incluye el plano de vídeo
     *    hardware que MediaProjection no puede leer.
     */
    val captureSource: Int = CaptureSource.PROJECTION
) {
    val totalLeds: Int
        get() = (ledTop + ledRight + ledBottom + ledLeft).coerceIn(1, 1500)

    val validIp: String
        get() = deviceIp.trim()
}

/** Fuentes de captura de pantalla disponibles. */
object CaptureSource {
    const val PROJECTION = 0
    const val ACCESSIBILITY = 1

    val all = listOf(PROJECTION, ACCESSIBILITY)

    fun label(source: Int): String = when (source) {
        ACCESSIBILITY -> "Accesibilidad (compat)"
        else -> "Proyección (fluido)"
    }

    fun subtitle(source: Int): String = when (source) {
        ACCESSIBILITY -> "~3 FPS · lee video hardware"
        else -> "15–60 FPS · requiere permiso"
    }

    fun sanitize(source: Int): Int =
        if (all.contains(source)) source else PROJECTION
}

object Effects {    const val SCREEN = "SCREEN"
    const val STATIC_COLOR = "STATIC_COLOR"
    const val RAINBOW = "RAINBOW"
    const val FIRE = "FIRE"
    const val OCEAN = "OCEAN"
    const val AURORA = "AURORA"
    const val BREATHING = "BREATHING"
    const val GRADIENT = "GRADIENT"
    const val AUDIO_REACTIVE = "AUDIO_REACTIVE"
    const val FLASH = "FLASH"

    /** Efectos que el firmware ESP32 sabe dibujar por sí mismo. */
    val firmware = listOf(
        STATIC_COLOR, RAINBOW, FIRE, OCEAN, AURORA,
        BREATHING, GRADIENT, FLASH
    )

    val all = listOf(
        SCREEN, STATIC_COLOR, RAINBOW, FIRE, OCEAN,
        AURORA, BREATHING, GRADIENT, AUDIO_REACTIVE, FLASH
    )

    fun label(effect: String): String = when (effect) {
        SCREEN -> "Pantalla"
        STATIC_COLOR -> "Color fijo"
        RAINBOW -> "Arcoíris"
        FIRE -> "Fuego"
        OCEAN -> "Océano"
        AURORA -> "Aurora"
        BREATHING -> "Respiración"
        GRADIENT -> "Gradiente"
        AUDIO_REACTIVE -> "Audio"
        FLASH -> "Flash"
        else -> effect
    }

    fun subtitle(effect: String): String = when (effect) {
        SCREEN -> "Sincroniza la TV"
        STATIC_COLOR -> "Un solo tono"
        RAINBOW -> "Onda de color"
        FIRE -> "Llamas vivas"
        OCEAN -> "Olas azules"
        AURORA -> "Cielo polar"
        BREATHING -> "Pulso suave"
        GRADIENT -> "Degradado"
        AUDIO_REACTIVE -> "Micrófono"
        FLASH -> "Estrobo"
        else -> ""
    }

    fun isFirmware(effect: String): Boolean = firmware.contains(effect)

    fun sanitize(effect: String?): String {
        val e = effect?.uppercase() ?: SCREEN
        return if (all.contains(e)) e else SCREEN
    }
}

/**
 * Perfiles rápidos. Ajustan la cadena de imagen sin tocar la instalación física
 * de la tira (contadores, esquina y orden de color se conservan).
 */
object Presets {
    const val CINE = "CINE"
    const val DEPORTES = "DEPORTES"
    const val MUSICA = "MUSICA"
    const val NOCHE = "NOCHE"

    val all = listOf(CINE, DEPORTES, MUSICA, NOCHE)

    fun label(id: String): String = when (id) {
        CINE -> "Cine"
        DEPORTES -> "Deportes"
        MUSICA -> "Música"
        NOCHE -> "Noche"
        else -> id
    }

    fun subtitle(id: String): String = when (id) {
        CINE -> "Barras negras + suavizado"
        DEPORTES -> "Alta respuesta"
        MUSICA -> "Efecto audio"
        NOCHE -> "Brillo contenido"
        else -> ""
    }

    fun apply(c: AmbilightConfig, id: String): AmbilightConfig = when (id) {
        DEPORTES -> c.copy(
            effect = Effects.SCREEN,
            quality = 2,
            fps = 60,
            smoothing = 0.08f,
            saturation = 1.15f,
            gamma = 2.0f,
            brightness = 90,
            blackBars = true,
            autoBrightness = false
        )
        MUSICA -> c.copy(
            effect = Effects.AUDIO_REACTIVE,
            quality = 1,
            fps = 60,
            smoothing = 0.20f,
            saturation = 1.2f,
            brightness = 85,
            autoBrightness = false
        )
        NOCHE -> c.copy(
            effect = Effects.SCREEN,
            quality = 1,
            fps = 24,
            smoothing = 0.45f,
            saturation = 0.95f,
            gamma = 2.5f,
            brightness = 35,
            blackBars = true,
            autoBrightness = true
        )
        else -> c.copy(
            effect = Effects.SCREEN,
            quality = 1,
            fps = 30,
            smoothing = 0.25f,
            saturation = 1.0f,
            gamma = 2.2f,
            brightness = 75,
            blackBars = true,
            autoBrightness = true
        )
    }
}

/**
 * Puente en memoria entre la UI, el servicio y el motor. Se evita leer
 * SharedPreferences en cada fotograma.
 */
object ConfigBus {
    @Volatile
    var config: AmbilightConfig = AmbilightConfig()
        private set

    @Volatile
    var version: Int = 0
        private set

    fun publish(c: AmbilightConfig) {
        config = c
        version++
    }
}

class ConfigStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(): AmbilightConfig {
        val c = AmbilightConfig(
            deviceIp = prefs.getString(K_IP, "") ?: "",
            devicePort = prefs.getInt(K_PORT, 4210).coerceIn(1, 65535),
            deviceId = prefs.getString(K_DEVICE_ID, "") ?: "",
            deviceName = prefs.getString(K_DEVICE_NAME, "") ?: "",
            autoDiscover = prefs.getBoolean(K_DISCOVER, true),

            ledTop = prefs.getInt(K_TOP, 30).coerceIn(0, 600),
            ledRight = prefs.getInt(K_RIGHT, 18).coerceIn(0, 600),
            ledBottom = prefs.getInt(K_BOTTOM, 30).coerceIn(0, 600),
            ledLeft = prefs.getInt(K_LEFT, 18).coerceIn(0, 600),
            startCorner = prefs.getInt(K_CORNER, 0).coerceIn(0, 3),
            clockwise = prefs.getBoolean(K_CLOCKWISE, true),
            colorOrder = prefs.getString(K_ORDER, "RGB") ?: "RGB",
            band = prefs.getFloat(K_BAND, 0.055f).coerceIn(0.015f, 0.14f),

            gamma = prefs.getFloat(K_GAMMA, 2.2f).coerceIn(1.0f, 3.2f),
            saturation = prefs.getFloat(K_SAT, 1.0f).coerceIn(0f, 1.6f),
            smoothing = prefs.getFloat(K_SMOOTH, 0.20f).coerceIn(0f, 0.95f),
            brightness = prefs.getInt(K_BRIGHT, 80).coerceIn(0, 100),
            gainR = prefs.getInt(K_GAIN_R, 100).coerceIn(50, 150),
            gainG = prefs.getInt(K_GAIN_G, 100).coerceIn(50, 150),
            gainB = prefs.getInt(K_GAIN_B, 100).coerceIn(50, 150),
            autoBrightness = prefs.getBoolean(K_AUTO_BRIGHT, true),

            fps = prefs.getInt(K_FPS, 30).coerceIn(15, 60),
            quality = prefs.getInt(K_QUALITY, 1).coerceIn(0, 2),
            blackBars = prefs.getBoolean(K_BARS, true),
            latencyMs = prefs.getInt(K_LATENCY, 0).coerceIn(0, 250),

            effect = Effects.sanitize(prefs.getString(K_EFFECT, Effects.SCREEN)),
            effectColor = prefs.getInt(K_COLOR, 0xFFFFFFFF.toInt()),
            effectSpeed = prefs.getInt(K_SPEED, 50).coerceIn(1, 100),
            audioSensitivity = prefs.getFloat(K_AUDIO, 1.0f).coerceIn(0.2f, 3f),

            autoStart = prefs.getBoolean(K_AUTOSTART, true),
            silentStart = prefs.getBoolean(K_SILENT, true),
            screenOffShutdown = prefs.getBoolean(K_SCREENOFF, true),
            webRemote = prefs.getBoolean(K_WEB, true),
            webPort = prefs.getInt(K_WEBPORT, 8080).coerceIn(1024, 65535),
            compatMode = prefs.getBoolean(K_COMPAT, false),
            forceOverlay = prefs.getBoolean(K_OVERLAY, true),
            autoFallback = prefs.getBoolean(K_FALLBACK, true),
            captureSource = CaptureSource.sanitize(prefs.getInt(K_SOURCE, CaptureSource.PROJECTION))
        )
        val safe = normalize(c)
        ConfigBus.publish(safe)
        return safe
    }

    fun save(config: AmbilightConfig): AmbilightConfig {
        val c = normalize(config)
        prefs.edit()
            .putString(K_IP, c.deviceIp)
            .putInt(K_PORT, c.devicePort)
            .putString(K_DEVICE_ID, c.deviceId)
            .putString(K_DEVICE_NAME, c.deviceName)
            .putBoolean(K_DISCOVER, c.autoDiscover)
            .putInt(K_TOP, c.ledTop)
            .putInt(K_RIGHT, c.ledRight)
            .putInt(K_BOTTOM, c.ledBottom)
            .putInt(K_LEFT, c.ledLeft)
            .putInt(K_CORNER, c.startCorner)
            .putBoolean(K_CLOCKWISE, c.clockwise)
            .putString(K_ORDER, c.colorOrder)
            .putFloat(K_BAND, c.band)
            .putFloat(K_GAMMA, c.gamma)
            .putFloat(K_SAT, c.saturation)
            .putFloat(K_SMOOTH, c.smoothing)
            .putInt(K_BRIGHT, c.brightness)
            .putInt(K_GAIN_R, c.gainR)
            .putInt(K_GAIN_G, c.gainG)
            .putInt(K_GAIN_B, c.gainB)
            .putBoolean(K_AUTO_BRIGHT, c.autoBrightness)
            .putInt(K_FPS, c.fps)
            .putInt(K_QUALITY, c.quality)
            .putBoolean(K_BARS, c.blackBars)
            .putInt(K_LATENCY, c.latencyMs)
            .putString(K_EFFECT, c.effect)
            .putInt(K_COLOR, c.effectColor)
            .putInt(K_SPEED, c.effectSpeed)
            .putFloat(K_AUDIO, c.audioSensitivity)
            .putBoolean(K_AUTOSTART, c.autoStart)
            .putBoolean(K_SILENT, c.silentStart)
            .putBoolean(K_SCREENOFF, c.screenOffShutdown)
            .putBoolean(K_WEB, c.webRemote)
            .putInt(K_WEBPORT, c.webPort)
            .putBoolean(K_COMPAT, c.compatMode)
            .putBoolean(K_OVERLAY, c.forceOverlay)
            .putBoolean(K_FALLBACK, c.autoFallback)
            .putInt(K_SOURCE, c.captureSource)
            .apply()
        ConfigBus.publish(c)
        return c
    }

    fun update(block: (AmbilightConfig) -> AmbilightConfig): AmbilightConfig {
        val updated = normalize(block(ConfigBus.config))
        save(updated)
        return updated
    }

    private fun normalize(c: AmbilightConfig): AmbilightConfig {
        val order = if (COLOR_ORDERS.contains(c.colorOrder)) c.colorOrder else "RGB"
        val safe = c.copy(
            ledTop = c.ledTop.coerceIn(0, 600),
            ledRight = c.ledRight.coerceIn(0, 600),
            ledBottom = c.ledBottom.coerceIn(0, 600),
            ledLeft = c.ledLeft.coerceIn(0, 600),
            colorOrder = order,
            captureSource = CaptureSource.sanitize(c.captureSource)
        )
        val total = safe.ledTop + safe.ledRight + safe.ledBottom + safe.ledLeft
        if (total in 1..1500) return safe
        if (total < 1) {
            return safe.copy(ledTop = 1, ledRight = 0, ledBottom = 0, ledLeft = 0)
        }
        // Reparte el total actual de forma proporcional si el usuario se pasa.
        val t = safe.totalLeds
        return safe.copy(
            ledTop = (t * 0.32f).toInt().coerceAtLeast(0),
            ledRight = (t * 0.18f).toInt().coerceAtLeast(0),
            ledBottom = (t * 0.32f).toInt().coerceAtLeast(0),
            ledLeft = (t * 0.18f).toInt().coerceAtLeast(0)
        )
    }

    companion object {
        const val PREFS = "serch_ambilight"
        const val K_IP = "ip"
        const val K_PORT = "port"
        const val K_DEVICE_ID = "device_id"
        const val K_DEVICE_NAME = "device_name"
        const val K_DISCOVER = "discover"
        const val K_TOP = "top"
        const val K_RIGHT = "right"
        const val K_BOTTOM = "bottom"
        const val K_LEFT = "left"
        const val K_CORNER = "corner"
        const val K_CLOCKWISE = "clockwise"
        const val K_ORDER = "order"
        const val K_BAND = "band"
        const val K_GAMMA = "gamma"
        const val K_SAT = "sat"
        const val K_SMOOTH = "smooth"
        const val K_BRIGHT = "bright"
        const val K_GAIN_R = "gain_r"
        const val K_GAIN_G = "gain_g"
        const val K_GAIN_B = "gain_b"
        const val K_AUTO_BRIGHT = "auto_bright"
        const val K_FPS = "fps"
        const val K_QUALITY = "quality"
        const val K_BARS = "bars"
        const val K_LATENCY = "latency"
        const val K_EFFECT = "effect"
        const val K_COLOR = "color"
        const val K_SPEED = "speed"
        const val K_AUDIO = "audio"
        const val K_AUTOSTART = "autostart"
        const val K_SILENT = "silent"
        const val K_SCREENOFF = "screenoff"
        const val K_WEB = "web"
        const val K_WEBPORT = "webport"
        const val K_COMPAT = "compat"
        const val K_OVERLAY = "overlay"
        const val K_FALLBACK = "auto_fallback"
        const val K_SOURCE = "capture_source"

        val COLOR_ORDERS = listOf("RGB", "RBG", "GRB", "GBR", "BRG", "BGR")

        fun init(context: Context) {
            ConfigStore(context).load()
        }
    }
}

object Labels {
    val corners = listOf("Sup. izq.", "Sup. der.", "Inf. der.", "Inf. izq.")
    val directions = listOf("Horario", "Antihorario")
    val qualities = listOf("Bajo", "Medio", "Alto")

    /**
     * Descripción humana de hacia dónde sale la tira desde la esquina elegida.
     * Evita que el usuario tenga que traducir "horario/antihorario".
     */
    fun directionFor(corner: Int, clockwise: Boolean): String = when (corner.coerceIn(0, 3)) {
        0 -> if (clockwise) "→ derecha (por arriba)" else "↓ abajo (por izq.)"
        1 -> if (clockwise) "↓ abajo (por derecha)" else "← izquierda (por arriba)"
        2 -> if (clockwise) "← izquierda (por abajo)" else "↑ arriba (por derecha)"
        else -> if (clockwise) "↑ arriba (por izq.)" else "→ derecha (por abajo)"
    }
    val colors = listOf(
        0xFFFFFFFF.toInt(),
        0xFFFF4D4D.toInt(),
        0xFFFFB020.toInt(),
        0xFFFFE066.toInt(),
        0xFF3DDC84.toInt(),
        0xFF38BDF8.toInt(),
        0xFF8B5CF6.toInt(),
        0xFFFF5FD2.toInt()
    )
    val colorNames = listOf("Blanco", "Rojo", "Ámbar", "Amarillo", "Verde", "Cian", "Violeta", "Rosa")

    fun hex(color: Int): String = String.format(java.util.Locale.US, "#%06X", color and 0xFFFFFF)
}
