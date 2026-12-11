package com.serch.ambilight

import org.json.JSONArray
import org.json.JSONObject

/**
 * Estado compartido (volátil) entre servicio, UI y control remoto web.
 * La UI lo consulta con un ticker; no se necesita bus de eventos pesado.
 */
object RuntimeState {
    @Volatile var serviceRunning: Boolean = false
    @Volatile var capturing: Boolean = false
    @Volatile var paused: Boolean = false

    /**
     * El usuario pulsó DETENER: la captura no debe recuperarse sola hasta que
     * vuelva a pedirla explícitamente (REANUDAR, INICIAR o el mando web).
     */
    @Volatile var captureSuppressed: Boolean = false

    @Volatile var deviceOnline: Boolean = false
    @Volatile var deviceIp: String = ""
    @Volatile var deviceId: String = ""
    @Volatile var deviceName: String = ""
    @Volatile var deviceMode: String = ""
    @Volatile var deviceLeds: Int = 0
    @Volatile var deviceFps: Int = 0
    @Volatile var deviceBrightness: Int = -1
    @Volatile var deviceSpeed: Int = -1

    @Volatile var captureFps: Int = 0
    @Volatile var lastError: String = ""
    @Volatile var webRemoteUrl: String = ""

    /** Diagnóstico: último evento de pantalla y último comando UDP enviado. */
    @Volatile var lastScreenEvent: String = ""
    @Volatile var lastCommand: String = ""

    /** Fuente de captura en uso (0 proyección, 1 accesibilidad). */
    @Volatile var captureSourceMode: Int = CaptureSource.PROJECTION

    /**
     * Aviso accionable sobre la captura (p. ej. imagen negra porque el
     * reproductor usa un plano de vídeo hardware o FLAG_SECURE).
     */
    @Volatile var captureHint: String = ""

    /**
     * Lo pone CaptureRequestActivity al abrirse. El servicio lo usa para saber
     * si el sistema permitió lanzar la actividad en segundo plano o si, por el
     * contrario, hay que pedir al usuario que pulse la notificación.
     */
    @Volatile var captureRequestShown: Boolean = false

    /** Momento (elapsedRealtime) en que se abrió la última petición de captura. */
    @Volatile var captureRequestAt: Long = 0L

    @Volatile var effect: String = Effects.SCREEN
    @Volatile var power: Boolean = true
    @Volatile var brightness: Int = 80
    @Volatile var speed: Int = 50
    @Volatile var color: Int = 0xFFFFFFFF.toInt()

    @Volatile var lastFrame: IntArray? = null
    @Volatile var frameSeq: Long = 0L
    @Volatile var audioLevels: FloatArray? = null

    fun publishFrame(colors: IntArray?) {
        lastFrame = colors
        frameSeq++
    }

    fun reset() {
        serviceRunning = false
        capturing = false
        paused = false
        captureSuppressed = false
        deviceOnline = false
        deviceIp = ""
        deviceId = ""
        deviceName = ""
        deviceMode = ""
        deviceLeds = 0
        deviceFps = 0
        deviceBrightness = -1
        deviceSpeed = -1
        captureFps = 0
        webRemoteUrl = ""
        lastScreenEvent = ""
        lastCommand = ""
        captureHint = ""
        captureRequestShown = false
        captureRequestAt = 0L
        lastFrame = null
        frameSeq = 0L
        audioLevels = null
    }

    fun configJson(): JSONObject {
        val c = ConfigBus.config
        val o = JSONObject()
        o.put("ip", c.deviceIp)
        o.put("port", c.devicePort)
        o.put("deviceId", c.deviceId)
        o.put("deviceName", c.deviceName)
        o.put("top", c.ledTop)
        o.put("right", c.ledRight)
        o.put("bottom", c.ledBottom)
        o.put("left", c.ledLeft)
        o.put("total", c.totalLeds)
        o.put("corner", c.startCorner)
        o.put("clockwise", c.clockwise)
        o.put("order", c.colorOrder)
        o.put("band", (c.band * 1000).toInt() / 1000f)
        o.put("gamma", (c.gamma * 100).toInt() / 100f)
        o.put("sat", (c.saturation * 100).toInt() / 100f)
        o.put("smooth", (c.smoothing * 100).toInt() / 100f)
        o.put("brightness", c.brightness)
        o.put("gainR", c.gainR)
        o.put("gainG", c.gainG)
        o.put("gainB", c.gainB)
        o.put("autoBright", c.autoBrightness)
        o.put("fps", c.fps)
        o.put("quality", c.quality)
        o.put("bars", c.blackBars)
        o.put("latency", c.latencyMs)
        o.put("autostart", c.autoStart)
        o.put("silent", c.silentStart)
        o.put("screenOff", c.screenOffShutdown)
        o.put("web", c.webRemote)
        o.put("webPort", c.webPort)
        o.put("compat", c.compatMode)
        o.put("overlay", c.forceOverlay)
        o.put("fallback", c.autoFallback)
        o.put("source", c.captureSource)
        o.put("color", Labels.hex(c.effectColor))
        o.put("effect", c.effect)
        o.put("speedVal", c.effectSpeed)
        return o
    }

    fun statusJson(): String {
        val o = JSONObject()
        o.put("running", serviceRunning)
        o.put("capturing", capturing)
        o.put("paused", paused)
        o.put("online", deviceOnline)
        o.put("ip", deviceIp)
        o.put("deviceId", deviceId)
        o.put("deviceName", deviceName)
        o.put("mode", deviceMode)
        o.put("deviceLeds", deviceLeds)
        o.put("deviceFps", deviceFps)
        o.put("fps", captureFps)
        o.put("effect", effect)
        o.put("power", power)
        o.put("brightness", brightness)
        o.put("speed", speed)
        o.put("color", Labels.hex(color))
        o.put("error", lastError)
        o.put("hint", captureHint)
        o.put("sourceMode", captureSourceMode)
        o.put("fallbackActive", captureSourceMode != ConfigBus.config.captureSource)
        o.put("screenEvent", lastScreenEvent)
        o.put("lastCommand", lastCommand)
        o.put("remote", webRemoteUrl)
        o.put("effects", JSONArray(Effects.all))
        o.put("presets", JSONArray(Presets.all))
        o.put("config", configJson())
        return o.toString()
    }
}

/**
 * El servidor web local no conoce el servicio; el servicio registra aquí su
 * manejador y el servidor sólo despacha acciones.
 */
object RemoteBridge {
    @Volatile
    var handler: ((String, String) -> Unit)? = null

    fun dispatch(action: String, value: String) {
        handler?.invoke(action, value)
    }
}
