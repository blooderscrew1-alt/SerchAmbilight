package com.serch.ambilight

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Motor central: mantiene la captura, el mapeo de LEDs, el envío UDP y los
 * efectos locales. Todo el trabajo pesado ocurre en su propio HandlerThread.
 */
class AmbilightEngine(
    private val context: Context,
    private val onStatus: (String) -> Unit,
    private val onCaptureStopped: () -> Unit
) {
    private val screenOverlay = ScreenOverlay(context)

    private val store = ConfigStore(context)
    private val thread = HandlerThread("serch-engine").apply { start() }
    private val handler = Handler(thread.looper)
    private val controller = LedController()
    private val renderer = EffectRenderer()

    @Volatile
    private var projection: MediaProjection? = null
    private var sampler: ScreenSampler? = null
    /** Captura alternativa por accesibilidad (apps con plano de vídeo hardware). */
    private var screenshotSampler: ScreenshotSampler? = null
    private var audio: AudioReactiveSource? = null
    private var discovery: DeviceDiscovery? = null

    private var mapper: LedMapper? = null
    private var mapperVersion = -1
    private var previous: FloatArray? = null

    @Volatile
    private var running = false
    private var power = true
    private var paused = false
    private var effect = Effects.SCREEN
    private var ignoreProjectionStop = false

    private var frames = 0
    private var fpsWindow = 0L
    private var effectTask: Runnable? = null
    private var testRestore: Runnable? = null
    private var testUntil = 0L
    private var latencyQueue = ArrayDeque<DelayedFrame>()
    private val latestFrameRef = AtomicReference<IntArray?>(null)
    private val spareFrameRef = AtomicReference<IntArray?>(null)
    private val frameDrainScheduled = AtomicBoolean(false)
    private val drainFrameTask = Runnable {
        frameDrainScheduled.set(false)
        val frame = latestFrameRef.getAndSet(null) ?: return@Runnable
        processFrame(frame)
        spareFrameRef.compareAndSet(null, frame)
    }
    private val flushLatencyTask = Runnable {
        if (!running || effect != Effects.SCREEN || !power || paused) return@Runnable
        if (!RuntimeState.capturing || !bindingVerified) return@Runnable
        val wall = System.currentTimeMillis()
        if (wall < testUntil || wall < greetingUntil) return@Runnable
        flushLatencyQueue(SystemClock.elapsedRealtime())
    }

    /** Último fotograma crudo recibido para reanudar pantallas estáticas sin esperar nuevo frame del SO. */
    private var lastCapturedRaw: IntArray? = null

    /** Estado del filtro anti-ruido temporal para estabilizar colores en imágenes estáticas. */
    private var stableRaw: IntArray? = null
    private var driftCount: IntArray? = null
    private var lastAdjustMs = 0L
    private val adjustOutBuffers = arrayOf(IntArray(0), IntArray(0))
    private var adjustOutIdx = 0
    private var effectOutBuf = IntArray(0)
    private var audioScaledLevels = FloatArray(0)

    /**
     * Último fotograma enviado y cuándo (elapsedRealtime). Se reenvía cada
     * poco mientras la captura está activa: el firmware apaga la tira si pasan
     * 5 s sin tramas y una imagen estática puede no generar fotogramas nuevos
     * en MediaProjection. Reenviar el mismo fotograma mantiene la luz exacta.
     */
    @Volatile
    private var lastSentFrame: IntArray? = null
    @Volatile
    private var lastSentAt = 0L

    /** Ganancia del brillo automático, suavizada y con zona muerta para no bombear en escenas fijas. */
    private var autoGain = 1f
    private var lastAutoAvg = -1f

    private val keepAliveTask = object : Runnable {
        override fun run() {
            if (!running) return
            keepAliveTick()
            handler.postDelayed(this, KEEPALIVE_INTERVAL_MS)
        }
    }

    /**
     * Se pone a false cuando la IP guardada responde con otro ID de ESP32.
     * Mientras tanto no se envían fotogramas ni comandos de control (salvo
     * apagar), para no manejar la tira de otra TV.
     */
    @Volatile
    private var bindingVerified = true
    /** Descarta respuestas de verificaciones anteriores si se pide otra. */
    private var verifySeq = 0

    // Saludo de bienvenida: arcoíris de 3 s al conectar con la tira.
    private var greetingTask: Runnable? = null
    private var greetingUntil = 0L
    private var lastGreetingMs = 0L

    // Detección de imagen negra (plano de vídeo hardware o FLAG_SECURE).
    private var darkSinceMs = 0L
    private var lastHintMs = 0L

    /**
     * Fuente realmente en uso. Puede diferir de la preferencia del usuario
     * mientras el fallback automático está intentando recuperar la imagen.
     */
    @Volatile
    private var activeSource: Int = CaptureSource.PROJECTION
    private var fallbackAttempts = 0
    private var fallbackCooldownUntil = 0L

    private fun resetFallback(cfg: AmbilightConfig) {
        activeSource = cfg.captureSource
        fallbackAttempts = 0
        fallbackCooldownUntil = 0L
        darkSinceMs = 0L
    }

    fun isActive(): Boolean = running

    /** La proyección sigue viva y se puede reanudar sin volver a pedir permiso. */
    fun canResume(): Boolean = running &&
        (projection != null || screenshotSampler?.isRunning() == true)

    /** Fuente de captura en uso (para el servicio y la UI). */
    fun usingAccessibilityCapture(): Boolean = screenshotSampler != null

    /**
     * La proyección existe y el muestreo está activo, pero el VirtualDisplay
     * ya no es válido. Pasa con algunos equipos cuando la captura muere en
     * silencio: el servicio sigue vivo, la UI dice "capturando" y la tira se
     * queda congelada. En ese caso hay que rehacer la captura, no esperar a
     * que el usuario abra la app.
     *
     * No se usa la llegada de fotogramas como señal de vida: una pantalla
     * estática puede no generar imágenes nuevas durante minutos y eso no
     * significa que la captura esté muerta. Basarse en los fotogramas
     * recreaba el VirtualDisplay cada pocos segundos sin necesidad.
     */
    fun isCaptureStale(): Boolean {
        if (!running || effect != Effects.SCREEN) return false
        val shot = screenshotSampler
        if (shot != null) return shot.isStale()
        val s = sampler ?: return false
        return !s.isDisplayAlive()
    }

    /** Descarta una captura congelada y avisa al servicio para pedir otra. */
    fun recoverStaleCapture() {
        handler.post {
            if (!running || effect != Effects.SCREEN) return@post
            if (screenshotSampler != null) {
                // La captura por accesibilidad no depende de un token: se
                // reinicia en el sitio, sin molestar al usuario.
                stopAccessibilitySampling()
                startAccessibilityCapture(ConfigBus.config)
                return@post
            }
            if (sampler == null) return@post
            stopSampling()
            stopAudio()
            stopEffectLoop()
            releaseProjection()
            power = false
            RuntimeState.power = false
            RuntimeState.capturing = false
            RuntimeState.captureFps = 0
            lastSentFrame = null
            lastSentAt = 0L
            lastCapturedRaw = null
            stableRaw = null
            driftCount = null
            lastAdjustMs = 0L
            lastAutoAvg = -1f
            latencyQueue.clear()
            sendCommandChecked("SCREEN_STOP")
            sendCommandChecked("SET_POWER false")
            onStatus("Captura congelada · recuperando")
            onCaptureStopped()
        }
    }

    /**
     * Arranque silencioso: deja el servicio, el mando web y los efectos listos
     * sin pedir todavía el permiso de captura. Se usa desde el arranque del
     * TV Box y al abrir la app sin auto-captura.
     */
    fun startStandby() {
        handler.post {
            if (running) return@post
            try {
                val cfg = ConfigBus.config
                controller.configure(cfg)
                resetFallback(cfg)
                running = true
                paused = false
                effect = Effects.sanitize(cfg.effect)
                startKeepAlive()
                // En modo pantalla aún no hay fotogramas: encender la tira
                // mostraría el último contenido o un color viejo. Se queda
                // apagada hasta que exista una captura real.
                power = effect != Effects.SCREEN
                RuntimeState.serviceRunning = true
                RuntimeState.capturing = false
                RuntimeState.paused = false
                RuntimeState.power = power
                RuntimeState.captureFps = 0
                RuntimeState.lastError = ""
                syncRuntime(cfg)
                syncFirmware(cfg)
                verifyBinding()
                if (effect == Effects.SCREEN) {
                    if (useAccessibilityCapture(cfg)) {
                        // Sin diálogo de captura: la accesibilidad ya permite
                        // tomar el display y leer el plano de vídeo hardware.
                        startAccessibilityCapture(cfg)
                    } else {
                        sendCommandChecked("SCREEN_STOP")
                        sendCommandChecked("SET_POWER false")
                    }
                } else {
                    applyEffect(cfg, effect, force = true)
                }
                if (cfg.autoDiscover && cfg.validIp.isEmpty()) discover()
                if (screenshotSampler == null) {
                    onStatus("Servicio en espera · abre la app para capturar")
                }
            } catch (t: Throwable) {
                RuntimeState.lastError = t.message ?: "No se pudo iniciar el servicio"
                onStatus("Error: ${RuntimeState.lastError}")
                stopInternal()
            }
        }
    }

    fun start(resultCode: Int, data: Intent, onProjectionReady: (() -> Unit)? = null) {
        handler.post {
            if (ConfigBus.config.captureSource == CaptureSource.ACCESSIBILITY) {
                // En modo accesibilidad no se necesita token de proyección.
                if (running) startAccessibilityCapture(ConfigBus.config) else startStandby()
                return@post
            }
            if (projection != null) {
                onProjectionReady?.invoke()
                return@post
            }
            try {
                val cfg = ConfigBus.config
                controller.configure(cfg)
                resetFallback(cfg)
                val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val p = manager.getMediaProjection(resultCode, data)
                    ?: throw IllegalStateException("Permiso de captura no válido")
                projection = p
                p.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        handler.post { handleProjectionStop() }
                    }
                }, handler)
                // Android 14+ exige que getMediaProjection() se haya llamado
                // antes de startForeground() con el tipo mediaProjection.
                // El servicio usa este callback para cambiar el tipo.
                onProjectionReady?.invoke()

                running = true
                power = true
                paused = false
                RuntimeState.captureSuppressed = false
                effect = Effects.sanitize(cfg.effect)
                startKeepAlive()
                RuntimeState.serviceRunning = true
                // La captura sólo queda activa si el efecto es SCREEN; si el
                // usuario tenía un efecto del firmware, startSampling no se
                // llama y la interfaz no debe anunciar "Capturando".
                RuntimeState.capturing = false
                RuntimeState.paused = false
                RuntimeState.power = true
                RuntimeState.captureFps = 0
                RuntimeState.lastError = ""
                syncRuntime(cfg)

                syncFirmware(cfg)
                verifyBinding()
                applyEffect(cfg, effect, force = true)
                if (cfg.autoDiscover && cfg.validIp.isEmpty()) discover()
                playGreeting(cfg)
                onStatus("Sincronizando con la TV")
            } catch (t: Throwable) {
                RuntimeState.lastError = t.message ?: "No se pudo iniciar la captura"
                RuntimeState.capturing = false
                onStatus("Error: ${RuntimeState.lastError}")
                stopInternal()
            }
        }
    }

    fun reload() {
        handler.post {
            val cfg = ConfigBus.config
            controller.configure(cfg)
            // Si el equipo está capturando por accesibilidad porque la
            // proyección entregaba negro (fallback automático), no hay token
            // para volver a proyección. Mantener esa captura viva evita que un
            // simple cambio de ajustes deje la tira congelada.
            val keepAccessibility = screenshotSampler != null && projection == null
            if (keepAccessibility) {
                activeSource = CaptureSource.ACCESSIBILITY
                fallbackAttempts = 0
                fallbackCooldownUntil = 0L
                darkSinceMs = 0L
            } else {
                resetFallback(cfg)
            }
            mapper = null
            mapperVersion = -1
            previous = null
            stableRaw = null
            driftCount = null
            lastAdjustMs = 0L
            lastAutoAvg = -1f
            latencyQueue.clear()
            ensureMapper(cfg)
            syncRuntime(cfg)
            if (effect == Effects.SCREEN) {
                if (cfg.captureSource == CaptureSource.ACCESSIBILITY) {
                    // La captura por accesibilidad no usa la proyección ni la
                    // capa GPU: se reinicia para aplicar la nueva instalación.
                    stopSampling()
                    stopAccessibilitySampling()
                    // El token de proyección se libera: Android 14+ no permite
                    // crear un segundo VirtualDisplay con la misma proyección.
                    releaseProjection()
                    startAccessibilityCapture(cfg)
                } else {
                    if (keepAccessibility) {
                        // ensureMapper ya ha actualizado los slots de esta
                        // captura: no la interrumpimos sin una proyección que
                        // pueda sustituirla.
                        mapper?.let { screenshotSampler?.update(it.slots) }
                    } else {
                        stopAccessibilitySampling()
                    }
                    if (sampler == null && projection != null) {
                        startSampling(cfg)
                    } else if (!keepAccessibility) {
                        // La resolución del VirtualDisplay se fija al crear la
                        // captura; cambiar de calidad sólo ajusta el muestreo.
                        mapper?.let { sampler?.update(it.slots, cfg.quality, cfg.blackBars, cfg.fps) }
                        if (RuntimeState.capturing) {
                            if (cfg.forceOverlay) screenOverlay.show() else screenOverlay.hide()
                        }
                    }
                }
            } else {
                stopAccessibilitySampling()
            }
            syncFirmware(cfg)
            verifyBinding()
            if (cfg.effect != effect) applyEffect(cfg, cfg.effect, force = true)
            if (effect == Effects.SCREEN && power && !paused) {
                sampler?.requestRefresh()
                screenshotSampler?.requestRefresh()
            }
        }
    }

    /**
     * Aplica un cambio de instalación de LEDs sin reiniciar la captura.
     *
     * El firmware sólo ilumina hasta `activeTotalLeds`; ese valor lo aprende de
     * las tramas de pantalla o del comando de sincronización. En un efecto que
     * dibuja el propio ESP32 no llegan tramas, así que hay que anunciarle el
     * total explícitamente o la última parte de la tira se queda a oscuras.
     */
    fun applyLedTotal() {
        handler.post {
            val cfg = ConfigBus.config
            controller.configure(cfg)
            // Comando nativo y alias soportado por firmwares anteriores.
            sendCommandChecked("SET_TOTAL_LEDS count=${cfg.totalLeds}")
            sendCommandChecked("SET_LEDS ${cfg.totalLeds}")
            ensureMapper(cfg)
            mapper?.let { screenshotSampler?.update(it.slots) }
            // APP_SYNC también lleva leds=, para firmwares que no conozcan
            // SET_TOTAL_LEDS.
            syncFirmware(cfg)
            if (effect == Effects.SCREEN && power && !paused) {
                sampler?.requestRefresh()
                screenshotSampler?.requestRefresh()
            }
        }
    }

    fun setPower(on: Boolean) {
        handler.post {
            val cfg = ConfigBus.config
            if (on && effect == Effects.SCREEN) {
                RuntimeState.captureSuppressed = false
                val accessibility = cfg.captureSource == CaptureSource.ACCESSIBILITY ||
                    usingAccessibilityCapture()
                if (accessibility) {
                    if (screenshotSampler == null) startAccessibilityCapture(cfg)
                    screenshotSampler?.setActive(true)
                    screenshotSampler?.requestRefresh()
                    power = true
                    RuntimeState.power = true
                    sendCommandChecked("SET_POWER true")
                    syncFirmware(cfg)
                    reemitCachedIfStatic(cfg)
                    onStatus("Luces encendidas")
                    return@post
                }
                if (projection == null) {
                    // Sin permiso de captura no hay contenido que mostrar: no se
                    // enciende la tira con el último fotograma congelado.
                    power = false
                    RuntimeState.power = false
                    onStatus("Concede la captura para encender la tira")
                    return@post
                }
            }
            if (!on) stopGreeting()
            power = on
            RuntimeState.power = on
            if (on) {
                sendCommandChecked("SET_POWER true")
                syncFirmware(cfg)
                if (effect == Effects.SCREEN) {
                    sampler?.setActive(true)
                    if (sampler == null && projection != null) startSampling(cfg)
                    sampler?.requestRefresh()
                    reemitCachedIfStatic(cfg)
                }
            } else {
                screenshotSampler?.setActive(false)
                lastSentFrame = null
                lastSentAt = 0L
                latencyQueue.clear()
                sendCommandChecked("SET_POWER false")
            }
            onStatus(if (on) "Luces encendidas" else "Luces apagadas")
        }
    }

    fun setBrightness(value: Int) {
        val c = store.update { it.copy(brightness = value.coerceIn(0, 100)) }
        RuntimeState.brightness = c.brightness
        sendCommandChecked("SET_BRIGHTNESS val=${c.brightness}")
    }

    fun setSpeed(value: Int) {
        val c = store.update { it.copy(effectSpeed = value.coerceIn(1, 100)) }
        RuntimeState.speed = c.effectSpeed
        sendCommandChecked("SET_SPEED val=${c.effectSpeed}")
        if (Effects.isFirmware(effect)) {
            sendCommandChecked("SET_MODE name=$effect speed=${c.effectSpeed}")
        }
    }

    fun setAudioSensitivity(value: Int) {
        val c = store.update { it.copy(audioSensitivity = (value / 100f).coerceIn(0.2f, 3f)) }
        RuntimeState.lastError = ""
        onStatus("Sensibilidad de audio ${c.audioSensitivity}")
    }

    fun setPreset(id: String) {
        val key = id.uppercase()
        if (!Presets.all.contains(key)) return
        val c = store.update { Presets.apply(it, key) }
        handler.post {
            applyEffect(c, c.effect, force = true)
            controller.configure(c)
            syncFirmware(c)
            onStatus("Perfil ${Presets.label(key)} aplicado")
        }
    }

    fun setColor(color: Int) {
        val c = store.update { it.copy(effectColor = color or 0xFF000000.toInt()) }
        RuntimeState.color = c.effectColor
        val r = (c.effectColor ushr 16) and 0xFF
        val g = (c.effectColor ushr 8) and 0xFF
        val b = c.effectColor and 0xFF
        if (effect == Effects.STATIC_COLOR) {
            sendCommandChecked("SET_COLOR r=$r g=$g b=$b")
            RuntimeState.publishFrame(IntArray(c.totalLeds) { c.effectColor })
        } else if (Effects.isFirmware(effect)) {
            sendCommandChecked("SET_MODE name=$effect speed=${c.effectSpeed} color=${c.effectColor and 0xFFFFFF}")
        }
    }

    fun setEffect(newEffect: String) {
        val e = Effects.sanitize(newEffect)
        val c = store.update { it.copy(effect = e) }
        handler.post { applyEffect(c, e, force = true) }
    }

    fun setPaused(value: Boolean) {
        handler.post {
            paused = value
            RuntimeState.paused = value
            if (value) {
                latencyQueue.clear()
                handler.removeCallbacks(flushLatencyTask)
            } else if (running && power && effect == Effects.SCREEN) {
                sampler?.requestRefresh()
                screenshotSampler?.requestRefresh()
                reemitCachedIfStatic(ConfigBus.config)
            }
        }
    }

    fun discover() {
        handler.post {
            discovery?.cancel()
            onStatus("Buscando ESP32…")
            val cfg = ConfigBus.config
            discovery = DeviceDiscovery(
                { devices ->
                    // El descubrimiento automático nunca sustituye al último
                    // ESP32 vinculado por otro que responda primero.
                    val chosen = DeviceDiscovery.selectBound(devices, cfg)
                        ?: devices.singleOrNull()?.takeIf {
                            cfg.deviceId.isBlank() && cfg.deviceIp.isBlank()
                        }
                    if (chosen == null) {
                        val message = if (devices.isEmpty()) {
                            "ESP32 no encontrado"
                        } else {
                            "Varios ESP32 detectados · elige uno en Buscar ESP32"
                        }
                        handler.post { onStatus(message) }
                        return@DeviceDiscovery
                    }
                    bindDevice(chosen)
                },
                {
                    if (!RuntimeState.deviceOnline) handler.post { onStatus("ESP32 no encontrado") }
                },
                preferredId = cfg.deviceId,
                preferredIp = cfg.deviceIp
            )
            discovery?.start()
        }
    }

    /** Guarda la vinculación y aplica la configuración al ESP32 elegido. */
    private fun bindDevice(device: DeviceDiscovery.Device) {
        val old = ConfigBus.config
        val updated = old.copy(
            deviceIp = device.ip,
            deviceId = device.id,
            deviceName = device.displayName
        )
        if (updated != old) store.save(updated)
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
        bindingVerified = true
        handler.post {
            val cfg = ConfigBus.config
            controller.configure(cfg)
            syncFirmware(cfg)
            // Primera conexión satisfactoria: arcoíris de bienvenida.
            playGreeting(cfg)
        }
        handler.post { onStatus("ESP32 vinculado: ${device.displayName} (${device.ip})") }
    }

    /**
     * Reenvía la orden de encendido al ESP32 al despertar la pantalla, aunque
     * la captura no pueda iniciarse todavía (keyguard, diálogo pendiente...).
     * Evita que la app crea que está encendida mientras la tira sigue apagada.
     */
    fun forcePowerOn() {
        handler.post {
            if (!running || effect != Effects.SCREEN || RuntimeState.captureSuppressed) return@post
            power = true
            RuntimeState.power = true
            sendCommandChecked("SET_POWER true")
            sendCommandChecked("SCREEN_START")
            sendCommandChecked("SET_POWER true")
            // Simétrico al apagado: si quedó algún SET_POWER false en vuelo,
            // estos reintentos imponen el estado encendido al despertar.
            val retryOn = Runnable {
                if (power && !RuntimeState.captureSuppressed) {
                    sendCommandChecked("SET_POWER true")
                }
            }
            handler.postDelayed(retryOn, 400L)
            handler.postDelayed(retryOn, 1_300L)
        }
    }

    /** La pantalla se apagó: LEDs a negro y captura en pausa sin gastar el token. */
    fun screenOff() {
        handler.post {
            android.util.Log.i("SerchScreen", "engine.screenOff() -> apagando LEDs")
            RuntimeState.lastScreenEvent += " / engineOff"
            stopGreeting()
            sendCommandChecked("SCREEN_STOP")
            sendCommandChecked("SET_POWER false")
            // La red del TV puede caer en el mismo instante del apagado: se
            // reenvía la orden con retardos cortos. Si la pantalla vuelve
            // antes, `power` ya es true y los reintentos no se envían.
            val retryOff = Runnable { if (!power) sendCommandChecked("SET_POWER false") }
            handler.postDelayed(retryOff, 350L)
            handler.postDelayed(retryOff, 1_200L)
            // No se destruye el VirtualDisplay: Android 14+ sólo permite
            // crearlo una vez por cada permiso de MediaProjection.
            screenOverlay.hide()
            suspendSampling()
            stopAudio()
            stopEffectLoop()
            testRestore?.let { handler.removeCallbacks(it) }
            testRestore = null
            testUntil = 0L
            power = false
            RuntimeState.power = false
            RuntimeState.captureFps = 0
            lastSentFrame = null
            lastSentAt = 0L
            lastCapturedRaw = null
            stableRaw = null
            driftCount = null
            lastAdjustMs = 0L
            lastAutoAvg = -1f
            latencyQueue.clear()
        }
    }

    /** La pantalla volvió: reanuda el muestreo con la proyección ya concedida. */
    fun screenOn() {
        handler.post {
            if (!running) return@post
            val cfg = ConfigBus.config
            verifyBinding()
            val accessibility = cfg.captureSource == CaptureSource.ACCESSIBILITY ||
                usingAccessibilityCapture()
            if (effect == Effects.SCREEN && accessibility) {
                startAccessibilityCapture(cfg)
                screenshotSampler?.setActive(true)
                RuntimeState.capturing = screenshotSampler != null
                power = screenshotSampler != null
                RuntimeState.power = power
                sendCommandChecked(if (power) "SET_POWER true" else "SET_POWER false")
                if (power) playGreeting(cfg)
                onStatus(if (power) "Luces reanudadas" else "Captura compat sin accesibilidad")
                return@post
            }
            if (effect == Effects.SCREEN && projection == null) {
                power = false
                RuntimeState.power = false
                onStatus("Abre la app para conceder la captura")
                return@post
            }
            power = true
            RuntimeState.power = true
            sendCommandChecked("SET_POWER true")
            if (effect == Effects.SCREEN) {
                if (sampler == null) startSampling(cfg) else {
                    sampler?.setActive(true)
                    sampler?.requestRefresh()
                    RuntimeState.capturing = true
                    if (cfg.forceOverlay) screenOverlay.show()
                }
            } else {
                applyEffect(cfg, effect, force = true)
            }
            playGreeting(cfg)
            onStatus("Luces reanudadas")
        }
    }

    /** Detiene sólo la captura y deja el servicio y el mando web vivos. */
    fun stopCapture() {
        handler.post {
            if (effect != Effects.SCREEN) return@post
            RuntimeState.captureSuppressed = true
            stopGreeting()
            ignoreProjectionStop = true
            stopSampling()
            stopAccessibilitySampling()
            stopAudio()
            stopEffectLoop()
            sendCommandChecked("SCREEN_STOP")
            sendCommandChecked("SET_POWER false")
            power = false
            RuntimeState.power = false
            RuntimeState.capturing = false
            RuntimeState.paused = false
            RuntimeState.captureFps = 0
            lastSentFrame = null
            lastSentAt = 0L
            lastCapturedRaw = null
            stableRaw = null
            driftCount = null
            lastAdjustMs = 0L
            lastAutoAvg = -1f
            latencyQueue.clear()
            releaseProjection()
            onStatus("Captura detenida · pulsa INICIAR para reanudar")
        }
    }

    /** Envía un patrón de prueba directo a la tira (sin captura). */
    fun testPattern(kind: String, index: Int = 0) {
        handler.post {
            stopGreeting()
            val cfg = ConfigBus.config
            controller.configure(cfg)
            testRestore?.let { handler.removeCallbacks(it) }
            testRestore = null
            val n = cfg.totalLeds.coerceIn(1, 1500)
            val mapper = LedMapper(cfg)
            val out = IntArray(n)
            when (kind.uppercase()) {
                "RED" -> java.util.Arrays.fill(out, 0xFFFF0000.toInt())
                "GREEN" -> java.util.Arrays.fill(out, 0xFF00FF00.toInt())
                "BLUE" -> java.util.Arrays.fill(out, 0xFF0000FF.toInt())
                "WHITE" -> java.util.Arrays.fill(out, 0xFFFFFFFF.toInt())
                "SINGLE" -> {
                    java.util.Arrays.fill(out, 0xFF000000.toInt())
                    val i = index.coerceIn(0, n - 1)
                    out[i] = 0xFFFFFFFF.toInt()
                }
                "INSTALL" -> {
                    // Color base por lado (rojo izquierda, verde arriba/abajo,
                    // azul derecha) más un degradado en el orden físico y un
                    // marcador blanco en el LED 0. Con el patrón anterior todos
                    // los LEDs de un borde tenían el mismo color: cambiar la
                    // esquina o el sentido invertía la lista pero la tira se
                    // veía exactamente igual y la opción parecía no funcionar.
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
                else -> java.util.Arrays.fill(out, 0xFFFFFFFF.toInt())
            }
            sendCommandChecked("SET_POWER true")
            sendCommandChecked("SCREEN_START")
            sendFrameChecked(out)
            RuntimeState.publishFrame(out)
            // Oculta los fotogramas de la TV durante un instante para que el
            // patrón se vea aunque la captura esté activa.
            testUntil = System.currentTimeMillis() + 1500L
            val restore = Runnable {
                testRestore = null
                if (!running) return@Runnable
                val currentCfg = ConfigBus.config
                if (effect != Effects.SCREEN) {
                    applyEffect(currentCfg, effect, force = true)
                    // El patrón pudo encender la tira: devuelve el estado
                    // de potencia que tenía el motor antes de la prueba.
                    sendCommandChecked(if (power) "SET_POWER true" else "SET_POWER false")
                } else if (power && !paused) {
                    sampler?.requestRefresh()
                    screenshotSampler?.requestRefresh()
                    reemitCachedIfStatic(currentCfg)
                }
            }
            testRestore = restore
            val restoreDelay = if (effect != Effects.SCREEN) 2600L else 1550L
            handler.postDelayed(restore, restoreDelay)
        }
    }

    /**
     * Arcoíris de bienvenida (3 s) al conseguir conectar con la tira: se usa
     * al arrancar el servicio, al desbloquear/encender la pantalla y cuando el
     * descubrimiento UDP encuentra el ESP32. Se dibuja en el TV Box y se envía
     * por UDP, así funciona también con efectos propios del firmware; al
     * terminar se restaura el efecto y la potencia que tenía el motor.
     */
    private fun playGreeting(cfg: AmbilightConfig) {
        if (!running || !power) return
        val now = System.currentTimeMillis()
        if (now - lastGreetingMs < GREETING_COOLDOWN_MS) return
        if (cfg.validIp.isEmpty() || !controller.isReady()) return
        lastGreetingMs = now
        stopGreeting()
        val n = cfg.totalLeds.coerceIn(1, 1500)
        val out = IntArray(n)
        val started = now
        greetingUntil = now + GREETING_MS
        sendCommandChecked("SET_POWER true")
        sendCommandChecked("SCREEN_START")
        onStatus("Conexión establecida · bienvenida")
        val task = object : Runnable {
            override fun run() {
                if (!running || !power || System.currentTimeMillis() >= greetingUntil) {
                    finishGreeting(ConfigBus.config)
                    return
                }
                val elapsed = System.currentTimeMillis() - started
                renderer.render(
                    Effects.RAINBOW,
                    0xFFFFFFFF.toInt(),
                    70,
                    n,
                    elapsed,
                    null,
                    out
                )
                sendFrameChecked(out)
                RuntimeState.publishFrame(out)
                handler.postDelayed(this, 33L)
            }
        }
        greetingTask = task
        handler.post(task)
    }

    private fun finishGreeting(cfg: AmbilightConfig) {
        if (greetingTask == null) return
        stopGreeting()
        if (!running) return
        if (effect == Effects.SCREEN) {
            sendCommandChecked("SCREEN_START")
            sendCommandChecked(if (power) "SET_POWER true" else "SET_POWER false")
            if (power) {
                if (sampler == null && projection != null) {
                    startSampling(cfg)
                } else {
                    sampler?.setActive(true)
                    sampler?.requestRefresh()
                    screenshotSampler?.setActive(true)
                    screenshotSampler?.requestRefresh()
                    if (sampler != null || screenshotSampler != null) {
                        RuntimeState.capturing = true
                    }
                }
                reemitCachedIfStatic(cfg)
            }
        } else {
            applyEffect(cfg, effect, force = true)
            sendCommandChecked(if (power) "SET_POWER true" else "SET_POWER false")
        }
    }

    private fun stopGreeting() {
        greetingTask?.let { handler.removeCallbacks(it) }
        greetingTask = null
        greetingUntil = 0L
    }

    fun stop() {
        handler.post {
            stopInternal()
            handler.postDelayed({ thread.quitSafely() }, 250)
        }
    }

    private fun stopInternal() {
        stopGreeting()
        running = false
        ignoreProjectionStop = true
        discovery?.cancel()
        discovery = null
        stopSampling()
        stopAccessibilitySampling()
        stopAudio()
        stopEffectLoop()
        testRestore?.let { handler.removeCallbacks(it) }
        testRestore = null
        testUntil = 0L
        stopKeepAlive()
        sendCommandChecked("SCREEN_STOP")
        sendCommandChecked("SET_POWER false")
        releaseProjection()
        controller.close()
        previous = null
        lastCapturedRaw = null
        stableRaw = null
        driftCount = null
        lastAdjustMs = 0L
        lastAutoAvg = -1f
        adjustOutBuffers[0] = IntArray(0)
        adjustOutBuffers[1] = IntArray(0)
        effectOutBuf = IntArray(0)
        audioScaledLevels = FloatArray(0)
        latencyQueue.clear()
        latestFrameRef.set(null)
        spareFrameRef.set(null)
        frameDrainScheduled.set(false)
        handler.removeCallbacks(drainFrameTask)
        handler.removeCallbacks(flushLatencyTask)
        RuntimeState.capturing = false
        RuntimeState.captureHint = ""
        RuntimeState.serviceRunning = false
        RuntimeState.paused = false
    }

    private fun releaseProjection() {
        val p = projection
        projection = null
        if (p != null) {
            ignoreProjectionStop = true
            runCatching { p.stop() }
            handler.postDelayed({ ignoreProjectionStop = false }, 600L)
        }
    }

    private fun handleProjectionStop() {
        if (ignoreProjectionStop) {
            ignoreProjectionStop = false
            return
        }
        if (!running) return
        stopSampling()
        stopAudio()
        stopEffectLoop()
        projection = null
        power = false
        RuntimeState.power = false
        RuntimeState.capturing = false
        lastSentFrame = null
        lastSentAt = 0L
        lastCapturedRaw = null
        stableRaw = null
        driftCount = null
        lastAdjustMs = 0L
        lastAutoAvg = -1f
        latencyQueue.clear()
        sendCommandChecked("SCREEN_STOP")
        onStatus("Captura detenida por el sistema")
        onCaptureStopped()
    }

    /**
     * Comprueba por UDP unicast que en la IP vinculada sigue estando el mismo
     * ESP32. Si otro dispositivo responde con distinto ID, se deja de enviar
     * fotogramas y comandos hasta que el usuario vuelva a vincularlo.
     */
    fun verifyBinding() {
        handler.post {
            val cfg = ConfigBus.config
            val ip = cfg.validIp
            if (ip.isBlank()) {
                verifySeq++
                bindingVerified = true
                RuntimeState.deviceOnline = false
                return@post
            }
            val seq = ++verifySeq
            // Hasta que responda la IP vinculada no se envía nada (salvo
            // apagar): así un ESP32 vecino nunca recibe nuestros fotogramas.
            bindingVerified = false
            Thread({
                val device = DeviceDiscovery.probe(ip, cfg.devicePort)
                handler.post {
                    if (seq != verifySeq) return@post
                    val current = ConfigBus.config
                    if (current.deviceIp != ip) {
                        bindingVerified = true
                        return@post
                    }
                    if (device == null) {
                        RuntimeState.deviceOnline = false
                        RuntimeState.lastError = "ESP32 sin respuesta en $ip"
                        // Puede haber cambiado de IP por DHCP: se busca al mismo
                        // ID por broadcast antes de darlo por perdido.
                        if (current.autoDiscover) discover()
                        return@post
                    }
                    RuntimeState.deviceOnline = true
                    RuntimeState.deviceIp = device.ip
                    RuntimeState.deviceMode = device.mode
                    RuntimeState.deviceLeds = device.leds
                    RuntimeState.deviceFps = device.fps
                    RuntimeState.deviceBrightness = device.brightness
                    RuntimeState.deviceSpeed = device.speed

                    val expected = current.deviceId.trim()
                    val actual = device.id.trim()
                    if (expected.isNotBlank() && actual.isNotBlank() &&
                        !actual.equals(expected, true)
                    ) {
                        bindingVerified = false
                        RuntimeState.lastError =
                            "Hay otro ESP32 en $ip (${device.displayName}). Vuelve a vincularlo."
                        // Sólo se permite apagar al dispositivo desconocido.
                        sendCommandChecked("SCREEN_STOP")
                        sendCommandChecked("SET_POWER false")
                        sampler?.setActive(false)
                        screenshotSampler?.setActive(false)
                        screenOverlay.hide()
                        power = false
                        RuntimeState.power = false
                        lastSentFrame = null
                        lastSentAt = 0L
                        RuntimeState.capturing = false
                        RuntimeState.captureFps = 0
                        onStatus("ESP32 distinto en $ip · vuelve a vincularlo")
                        if (current.autoDiscover) discover()
                        return@post
                    }

                    bindingVerified = true
                    RuntimeState.lastError = ""
                    if (expected.isBlank() && actual.isNotBlank()) {
                        // Firmware con ID detectado por primera vez: se recuerda.
                        val saved = store.save(
                            current.copy(deviceId = actual, deviceName = device.displayName)
                        )
                        RuntimeState.deviceId = saved.deviceId
                        RuntimeState.deviceName = saved.deviceName
                    } else {
                        RuntimeState.deviceId = actual
                        RuntimeState.deviceName = current.deviceName.ifBlank { device.displayName }
                    }
                }
            }, "serch-verify-binding").apply { isDaemon = true }.start()
        }
    }

    private fun sendCommandChecked(command: String) {
        if (!bindingVerified &&
            !command.startsWith("SCREEN_STOP") &&
            !command.startsWith("SET_POWER false")
        ) return
        controller.sendCommand(command)
    }

    private fun sendFrameChecked(colors: IntArray): Boolean {
        if (!bindingVerified) return false
        controller.sendFrame(colors)
        return true
    }

    private fun startKeepAlive() {
        handler.removeCallbacks(keepAliveTask)
        handler.postDelayed(keepAliveTask, KEEPALIVE_INTERVAL_MS)
    }

    private fun stopKeepAlive() {
        handler.removeCallbacks(keepAliveTask)
        handler.removeCallbacks(flushLatencyTask)
        lastSentFrame = null
        lastSentAt = 0L
    }

    /**
     * Reenvía el último fotograma si hace tiempo que no sale ninguno y drena
     * cualquier fotograma pendiente en la cola de latencia. Evita que el
     * firmware apague la tira a los 5 s cuando la imagen está quieta.
     */
    private fun keepAliveTick() {
        if (effect != Effects.SCREEN || !power || paused) return
        if (!RuntimeState.capturing || !bindingVerified) return
        val wall = System.currentTimeMillis()
        if (wall < testUntil || wall < greetingUntil) return
        val now = SystemClock.elapsedRealtime()
        if (flushLatencyQueue(now)) return
        val frame = lastSentFrame ?: return
        if (lastSentAt != 0L && now - lastSentAt < KEEPALIVE_MS) return
        if (sendFrameChecked(frame)) lastSentAt = now
    }

    private fun flushLatencyQueue(now: Long): Boolean {
        if (latencyQueue.isEmpty()) return false
        var ready: IntArray? = null
        while (latencyQueue.isNotEmpty() && latencyQueue.first().deliverAtMs <= now) {
            ready = latencyQueue.removeFirst().colors
        }
        val frame = ready ?: return false
        if (sendFrameChecked(frame)) {
            lastSentFrame = frame
            lastSentAt = now
        }
        return true
    }

    private fun reemitCachedIfStatic(cfg: AmbilightConfig) {
        val cached = lastCapturedRaw ?: return
        if (cached.size != cfg.totalLeds) return
        processFrame(cached)
    }

    private fun syncRuntime(cfg: AmbilightConfig) {
        RuntimeState.effect = effect
        RuntimeState.brightness = cfg.brightness
        RuntimeState.speed = cfg.effectSpeed
        RuntimeState.color = cfg.effectColor
    }

    private fun syncFirmware(cfg: AmbilightConfig) {
        controller.configure(cfg)
        val color = cfg.effectColor and 0xFFFFFF
        // Audio se renderiza en el TV Box: el ESP32 debe quedar en modo UDP
        // (SCREEN) para que su propio efecto no sobrescriba los fotogramas.
        val firmwareMode = if (effect == Effects.AUDIO_REACTIVE) Effects.SCREEN else effect
        sendCommandChecked(
            "APP_SYNC power=${if (power) "true" else "false"} bright=${cfg.brightness} " +
                "speed=${cfg.effectSpeed} leds=${cfg.totalLeds} mode=$firmwareMode color=$color"
        )
        if (effect == Effects.STATIC_COLOR) {
            sendCommandChecked(
                "SET_COLOR r=${(cfg.effectColor ushr 16) and 0xFF} " +
                    "g=${(cfg.effectColor ushr 8) and 0xFF} b=${cfg.effectColor and 0xFF}"
            )
        }
    }

    private fun applyEffect(cfg: AmbilightConfig, newEffect: String, force: Boolean) {
        if (!force && effect == newEffect) return
        if (newEffect == Effects.SCREEN) RuntimeState.captureSuppressed = false
        stopGreeting()
        testRestore?.let { handler.removeCallbacks(it) }
        testRestore = null
        effect = newEffect
        RuntimeState.effect = newEffect
        syncRuntime(cfg)

        when {
            newEffect == Effects.SCREEN -> {
                stopAudio()
                stopEffectLoop()
                resetFallback(cfg)
                if (cfg.captureSource == CaptureSource.ACCESSIBILITY) {
                    // Sin proyección: se captura por accesibilidad.
                    stopSampling()
                    stopAccessibilitySampling()
                    releaseProjection()
                    if (CaptureAccessibilityService.canCapture()) {
                        sendCommandChecked("SCREEN_START")
                        startAccessibilityCapture(cfg)
                    } else {
                        RuntimeState.capturing = false
                        onStatus("Activa Accesibilidad para capturar la pantalla")
                    }
                } else {
                    stopAccessibilitySampling()
                    sendCommandChecked("SCREEN_START")
                    startSampling(cfg)
                }
            }

            newEffect == Effects.AUDIO_REACTIVE -> {
                suspendSampling()
                // El efecto de audio se dibuja en el TV Box y se envía por UDP;
                // el firmware debe estar en modo pantalla para no competir.
                sendCommandChecked("SCREEN_START")
                startAudio()
                startEffectLoop()
            }

            else -> {
                suspendSampling()
                stopAudio()
                stopEffectLoop()
                val color = cfg.effectColor and 0xFFFFFF
                sendCommandChecked("SET_MODE name=$newEffect speed=${cfg.effectSpeed} color=$color")
                if (newEffect == Effects.STATIC_COLOR) {
                    sendCommandChecked(
                        "SET_COLOR r=${(cfg.effectColor ushr 16) and 0xFF} " +
                            "g=${(cfg.effectColor ushr 8) and 0xFF} b=${cfg.effectColor and 0xFF}"
                    )
                }
                RuntimeState.publishFrame(null)
                lastSentFrame = null
                lastSentAt = 0L
            }
        }
    }

    private fun ensureMapper(cfg: AmbilightConfig) {
        if (mapper == null || mapperVersion != ConfigBus.version) {
            mapperVersion = ConfigBus.version
            val m = LedMapper(cfg)
            mapper = m
            previous = null
            stableRaw = null
            driftCount = null
            lastAdjustMs = 0L
            lastAutoAvg = -1f
            controller.configure(cfg)
            sampler?.update(m.slots, cfg.quality, cfg.blackBars, cfg.fps)
            // La captura por accesibilidad tiene su propio búfer de LEDs: si no
            // se actualiza aquí, al cambiar los contadores sigue mandando el
            // total antiguo y el final de la tira se queda apagado.
            screenshotSampler?.update(m.slots)
        }
    }

    private fun startSampling(cfg: AmbilightConfig) {
        val p = projection ?: return
        RuntimeState.captureSourceMode = CaptureSource.PROJECTION
        activeSource = CaptureSource.PROJECTION
        ensureMapper(cfg)
        val m = mapper ?: return
        // La superposición tiene que existir ANTES de crear el VirtualDisplay:
        // así el primer fotograma ya está compuesto por GPU y las apps con
        // overlay hardware no entregan negro.
        val overlayOk = if (cfg.forceOverlay) screenOverlay.show() else {
            screenOverlay.hide()
            true
        }
        if (!overlayOk) {
            onStatus(screenOverlay.lastError ?: "Sin permiso para la superposición de captura")
        }
        val existing = sampler
        if (existing != null) {
            existing.update(m.slots, cfg.quality, cfg.blackBars, cfg.fps)
            existing.setActive(true)
            RuntimeState.capturing = true
            return
        }
        val s = ScreenSampler(context, p) { message ->
            RuntimeState.lastError = message
            onStatus(message)
        }
        sampler = s
        s.start(m.slots, cfg.quality, cfg.blackBars, cfg.fps, cfg.compatMode) { colors ->
            handleFrame(colors)
        }
        if (s.isRunning()) {
            RuntimeState.capturing = true
            if (cfg.forceOverlay && !screenOverlay.isVisibleNow()) screenOverlay.show()
        } else {
            // El token no sirve o el sistema denegó el VirtualDisplay: se
            // descarta para que el usuario pueda conceder una captura nueva.
            sampler = null
            s.release()
            screenOverlay.hide()
            power = false
            RuntimeState.power = false
            RuntimeState.capturing = false
            releaseProjection()
            onStatus("No se pudo iniciar la captura")
        }
    }

    /**
     * Vuelve a poner la superposición si el sistema la retiró (cambio de
     * configuración, muerte del proceso de SystemUI, etc.). Se llama desde el
     * vigilante del servicio mientras la captura está viva.
     */
    fun ensureOverlayAlive() {
        handler.post {
            val cfg = ConfigBus.config
            if (!running || !RuntimeState.capturing || effect != Effects.SCREEN) return@post
            if (!cfg.forceOverlay) {
                screenOverlay.hide()
                return@post
            }
            // Android 15 ignora ventanas no visibles: si el sistema la ocultó,
            // se retira y se vuelve a poner para mantener la composición GPU.
            if (!screenOverlay.isVisibleNow()) {
                screenOverlay.show()
            }
        }
    }


    /** Pausa la entrega de fotogramas sin liberar la proyección. */
    private fun suspendSampling() {
        sampler?.setActive(false)
        screenshotSampler?.setActive(false)
        screenOverlay.hide()
        if (sampler != null || screenshotSampler != null) RuntimeState.capturing = false
        lastSentFrame = null
        lastSentAt = 0L
        latencyQueue.clear()
    }

    private fun stopSampling() {
        val s = sampler
        sampler = null
        screenOverlay.hide()
        if (s != null) {
            s.release()
            RuntimeState.capturing = false
        }
    }

    // ------------------------------------------------- captura por accesibilidad

    private fun useAccessibilityCapture(cfg: AmbilightConfig): Boolean =
        cfg.captureSource == CaptureSource.ACCESSIBILITY &&
            CaptureAccessibilityService.canCapture()

    /**
     * Inicia (o reanuda) la captura mediante el servicio de accesibilidad.
     * No requiere token de MediaProjection ni diálogo del sistema y suele
     * incluir el plano de vídeo hardware de los reproductores IPTV.
     */
    private fun startAccessibilityCapture(cfg: AmbilightConfig) {
        if (!running || effect != Effects.SCREEN) return
        ensureMapper(cfg)
        val m = mapper ?: return
        RuntimeState.captureSourceMode = CaptureSource.ACCESSIBILITY
        activeSource = CaptureSource.ACCESSIBILITY
        val existing = screenshotSampler
        if (existing != null && existing.isRunning() && existing.healthy) {
            existing.setActive(true)
            power = true
            RuntimeState.power = true
            RuntimeState.capturing = true
            startKeepAlive()
            sendCommandChecked("SET_POWER true")
            return
        }
        // Una captura que dejó de entregar fotogramas se descarta y se rehace.
        if (existing != null) stopAccessibilitySampling()
        if (!CaptureAccessibilityService.canCapture()) {
            RuntimeState.capturing = false
            onStatus("Activa Accesibilidad para la captura compat")
            return
        }
        // La capa de composición también ayuda aquí: si el TV Box compone el
        // vídeo en un plano aparte, forzarla mantiene el vídeo en la imagen
        // que devuelve la captura del sistema. Se oculta si el usuario la
        // desactivó o no concedió el permiso.
        if (cfg.forceOverlay) screenOverlay.show() else screenOverlay.hide()
        val s = ScreenshotSampler(
            m.slots,
            cfg.quality,
            cfg.blackBars,
            { colors -> handleFrame(colors) },
            { message -> onStatus(message) }
        )
        screenshotSampler = s
        s.start()
        power = true
        RuntimeState.power = true
        RuntimeState.capturing = true
        RuntimeState.captureFps = 0
        startKeepAlive()
        sendCommandChecked("SCREEN_START")
        sendCommandChecked("SET_POWER true")
        syncRuntime(cfg)
        syncFirmware(cfg)
        onStatus("Capturando por accesibilidad · ~3 FPS")
    }

    private fun stopAccessibilitySampling() {
        val s = screenshotSampler
        screenshotSampler = null
        if (s != null) {
            s.stop()
            if (sampler == null) RuntimeState.capturing = false
        }
    }

    private fun handleFrame(raw: IntArray) {
        if (!running) return
        // Conservar siempre el fotograma MÁS RECIENTE reciclando el búfer sin
        // asignaciones de memoria por fotograma.
        val n = raw.size
        var buf = spareFrameRef.getAndSet(null)
        if (buf == null || buf.size != n) buf = IntArray(n)
        System.arraycopy(raw, 0, buf, 0, n)
        val overwritten = latestFrameRef.getAndSet(buf)
        if (overwritten != null && overwritten.size == n) {
            spareFrameRef.compareAndSet(null, overwritten)
        }
        if (frameDrainScheduled.compareAndSet(false, true)) {
            if (!handler.post(drainFrameTask)) {
                frameDrainScheduled.set(false)
                latestFrameRef.set(null)
            }
        }
    }

    private fun processFrame(raw: IntArray) {
        if (!running || !power || paused) return
        if (effect != Effects.SCREEN) return
        val cached = lastCapturedRaw
        if (cached == null || cached.size != raw.size) {
            lastCapturedRaw = raw.copyOf()
        } else {
            System.arraycopy(raw, 0, cached, 0, raw.size)
        }
        if (System.currentTimeMillis() < testUntil) return
        // Durante el arcoíris de bienvenida no se envían fotogramas de la TV.
        if (System.currentTimeMillis() < greetingUntil) return
        val cfg = ConfigBus.config
        ensureMapper(cfg)
        val stabilized = stabilizeRaw(raw)
        val adjusted = adjust(stabilized, cfg)
        RuntimeState.publishFrame(adjusted)
        // La detección se hace sobre el fotograma crudo: el suavizado puede
        // mantener valores claros durante segundos después de que la captura
        // haya empezado a entregar negro.
        watchForBlackFrame(raw, cfg)
        val toSend = applyLatency(adjusted, cfg) ?: return
        if (sendFrameChecked(toSend)) {
            lastSentFrame = toSend
            lastSentAt = SystemClock.elapsedRealtime()
        }
        countFrame()
    }

    /**
     * Suprime microvariaciones (±1..3 LSB por compresión o dithering) en
     * imágenes estáticas manteniendo transiciones lentas si persisten varios
     * fotogramas seguidos y dejando pasar cambios reales al instante.
     */
    private fun stabilizeRaw(raw: IntArray): IntArray {
        val n = raw.size
        var stable = stableRaw
        var drift = driftCount
        if (stable == null || drift == null || stable.size != n) {
            stable = raw.copyOf()
            drift = IntArray(n)
            stableRaw = stable
            driftCount = drift
            return stable
        }
        for (i in 0 until n) {
            val c = raw[i]
            val s = stable[i]
            if (c == s) {
                drift[i] = 0
                continue
            }
            val dr = kotlin.math.abs(((c ushr 16) and 0xFF) - ((s ushr 16) and 0xFF))
            val dg = kotlin.math.abs(((c ushr 8) and 0xFF) - ((s ushr 8) and 0xFF))
            val db = kotlin.math.abs((c and 0xFF) - (s and 0xFF))
            val maxD = maxOf(dr, dg, db)
            if (maxD <= NOISE_DEADBAND) {
                val hits = drift[i] + 1
                if (hits >= DRIFT_CONFIRM_FRAMES) {
                    stable[i] = c
                    drift[i] = 0
                } else {
                    drift[i] = hits
                }
            } else {
                stable[i] = c
                drift[i] = 0
            }
        }
        return stable
    }

    /**
     * Si la captura entrega negro durante muchos segundos mientras la pantalla
     * está encendida, el problema casi siempre es el plano de vídeo hardware
     * (tunneled/decodificador) o FLAG_SECURE. Se avisa con una sugerencia
     * accionable y sin cambiar nada por el usuario.
     */
    /**
     * Prueba la otra fuente de captura cuando la actual sólo entrega negro.
     * No toca la preferencia guardada: el cambio es temporal y se rearma cuando
     * vuelve a haber imagen. Si ambas fuentes fallan, deja de conmutar para no
     * producir parpadeos y pasa al aviso accionable.
     */
    private fun tryFallback(cfg: AmbilightConfig, now: Long): Boolean {
        if (!cfg.autoFallback) return false
        if (now < fallbackCooldownUntil) return false
        if (fallbackAttempts >= 2) return false
        val target = if (activeSource == CaptureSource.ACCESSIBILITY) {
            CaptureSource.PROJECTION
        } else {
            CaptureSource.ACCESSIBILITY
        }
        val possible: Boolean
        if (target == CaptureSource.ACCESSIBILITY) {
            possible = CaptureAccessibilityService.canCapture()
            if (possible) {
                stopSampling()
                startAccessibilityCapture(cfg)
            }
        } else {
            // Para volver a proyección hace falta el token concedido en su día.
            possible = projection != null
            if (possible) {
                stopAccessibilitySampling()
                startSampling(cfg)
            }
        }
        if (!possible) return false
        fallbackAttempts++
        fallbackCooldownUntil = now + 45_000L
        darkSinceMs = 0L
        RuntimeState.captureHint = if (target == CaptureSource.ACCESSIBILITY) {
            "Imagen negra: probando Accesibilidad (reproductores IPTV)"
        } else {
            "Imagen negra: volviendo a Proyección"
        }
        onStatus(RuntimeState.captureHint)
        return true
    }

    private fun watchForBlackFrame(frame: IntArray, cfg: AmbilightConfig) {
        if (frame.isEmpty()) return
        var maxLum = 0
        var sum = 0L
        for (c in frame) {
            val l = (((c ushr 16) and 0xFF) * 77 +
                ((c ushr 8) and 0xFF) * 151 +
                (c and 0xFF) * 28) shr 8
            sum += l
            if (l > maxLum) maxLum = l
        }
        val avg = sum / frame.size
        val now = System.currentTimeMillis()
        if (maxLum < 12 && avg < 4) {
            if (darkSinceMs == 0L) darkSinceMs = now
            val darkFor = now - darkSinceMs
            // Antes del aviso se intenta la otra fuente: en IPTV y TV Box el
            // plano de vídeo hardware suele ser visible sólo por accesibilidad.
            if (darkFor > 6_000L && tryFallback(cfg, now)) return
            if (darkFor > 15_000L && now - lastHintMs > 90_000L) {
                lastHintMs = now
                RuntimeState.captureHint = if (!cfg.autoFallback) {
                    "Imagen negra: el cambio automático está desactivado. Prueba la " +
                        "otra fuente o activa la superposición para reproductores IPTV."
                } else {
                    "Imagen negra persistente: el reproductor dibuja el vídeo en un " +
                        "plano hardware que la captura no ve. Comprueba que la " +
                        "superposición esté activada o cambia manualmente de fuente."
                }
                onStatus(RuntimeState.captureHint)
            }
        } else {
            darkSinceMs = 0L
            if (fallbackAttempts > 0) fallbackAttempts = 0
            if (RuntimeState.captureHint.isNotEmpty()) {
                RuntimeState.captureHint = ""
                onStatus("Captura normal")
            }
        }
    }

    /** Compensa el retardo visual de la tira por tiempo real para no atascar escenas estáticas. */
    private fun applyLatency(frame: IntArray, cfg: AmbilightConfig): IntArray? {
        val delayMs = cfg.latencyMs.coerceIn(0, 250).toLong()
        if (delayMs <= 0L) {
            latencyQueue.clear()
            handler.removeCallbacks(flushLatencyTask)
            return frame
        }
        val now = SystemClock.elapsedRealtime()
        latencyQueue.addLast(DelayedFrame(now + delayMs, frame.copyOf()))
        while (latencyQueue.size > 16) {
            latencyQueue.removeFirst()
        }
        var ready: IntArray? = null
        while (latencyQueue.isNotEmpty() && latencyQueue.first().deliverAtMs <= now) {
            ready = latencyQueue.removeFirst().colors
        }
        if (ready == null && latencyQueue.isNotEmpty()) {
            handler.removeCallbacks(flushLatencyTask)
            handler.postDelayed(flushLatencyTask, (latencyQueue.first().deliverAtMs - now).coerceAtLeast(1L))
        }
        return ready
    }

    private fun adjust(raw: IntArray, cfg: AmbilightConfig): IntArray {
        val n = raw.size
        var prev = previous
        val firstInit = prev == null || prev.size != n * 3
        if (firstInit) {
            prev = FloatArray(n * 3)
            previous = prev
        }
        val nowMs = SystemClock.elapsedRealtime()
        val dtMs = if (lastAdjustMs == 0L) 33f else (nowMs - lastAdjustMs).coerceIn(8L, 100L).toFloat()
        lastAdjustMs = nowMs

        val smoothing = cfg.smoothing.coerceIn(0f, 0.95f)
        val baseAlpha = when {
            firstInit || smoothing <= 0.001f -> 1f
            else -> (1f - Math.pow(smoothing.toDouble(), (dtMs / 33.3f).toDouble()).toFloat())
                .coerceIn(0.02f, 1f)
        }
        val sat = cfg.saturation.coerceIn(0f, 1.6f)
        var out = adjustOutBuffers[adjustOutIdx]
        if (out.size != n) {
            out = IntArray(n)
            adjustOutBuffers[adjustOutIdx] = out
        }
        adjustOutIdx = adjustOutIdx xor 1
        for (i in 0 until n) {
            val c = raw[i]
            var r = (c ushr 16) and 0xFF
            var g = (c ushr 8) and 0xFF
            var b = c and 0xFF
            if (sat != 1f) {
                val gray = (r * 77 + g * 151 + b * 28) shr 8
                r = Math.round(gray + (r - gray) * sat).coerceIn(0, 255)
                g = Math.round(gray + (g - gray) * sat).coerceIn(0, 255)
                b = Math.round(gray + (b - gray) * sat).coerceIn(0, 255)
            }
            val j = i * 3
            val dr = r - prev[j]
            val dg = g - prev[j + 1]
            val db = b - prev[j + 2]
            val alpha = if (baseAlpha >= 0.999f) {
                1f
            } else {
                val maxDelta = maxOf(kotlin.math.abs(dr), kotlin.math.abs(dg), kotlin.math.abs(db))
                if (maxDelta <= 10f) {
                    baseAlpha
                } else {
                    val boostT = ((maxDelta - 10f) / 54f).coerceIn(0f, 1f)
                    baseAlpha + (1f - baseAlpha) * boostT
                }
            }
            if (alpha >= 0.999f) {
                prev[j] = r.toFloat()
                prev[j + 1] = g.toFloat()
                prev[j + 2] = b.toFloat()
            } else {
                prev[j] += dr * alpha
                prev[j + 1] += dg * alpha
                prev[j + 2] += db * alpha
                if (kotlin.math.abs(r - prev[j]) < 0.5f) prev[j] = r.toFloat()
                if (kotlin.math.abs(g - prev[j + 1]) < 0.5f) prev[j + 1] = g.toFloat()
                if (kotlin.math.abs(b - prev[j + 2]) < 0.5f) prev[j + 2] = b.toFloat()
            }
            out[i] = (0xFF shl 24) or
                (Math.round(prev[j]).coerceIn(0, 255) shl 16) or
                (Math.round(prev[j + 1]).coerceIn(0, 255) shl 8) or
                Math.round(prev[j + 2]).coerceIn(0, 255)
        }
        if (cfg.autoBrightness && n > 0) {
            var lum = 0L
            for (c in out) {
                lum += (((c ushr 16) and 0xFF) * 77 + ((c ushr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8
            }
            val avg = lum.toFloat() / n
            if (lastAutoAvg < 0f || kotlin.math.abs(avg - lastAutoAvg) >= 1.5f) {
                lastAutoAvg = avg
            }
            val refAvg = lastAutoAvg
            val target = if (refAvg < AUTO_BRIGHT_LIMIT) {
                1f + 0.45f * (1f - refAvg / AUTO_BRIGHT_LIMIT)
            } else {
                1f
            }
            autoGain += (target - autoGain) * AUTO_BRIGHT_STEP
            if (kotlin.math.abs(target - autoGain) < 0.008f) autoGain = target
            val boost = autoGain
            if (boost > 1.005f) {
                for (i in 0 until n) {
                    val c = out[i]
                    val r = Math.round(((c ushr 16) and 0xFF) * boost).coerceIn(0, 255)
                    val g = Math.round(((c ushr 8) and 0xFF) * boost).coerceIn(0, 255)
                    val b = Math.round((c and 0xFF) * boost).coerceIn(0, 255)
                    out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        } else {
            autoGain = 1f
            lastAutoAvg = -1f
        }
        return out
    }

    private fun startAudio() {
        stopAudio()
        val granted =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            RuntimeState.lastError = "Concede el micrófono para el efecto Audio"
            onStatus("Audio sin permiso de micrófono")
            return
        }
        val a = AudioReactiveSource()
        if (a.start()) {
            audio = a
        } else {
            RuntimeState.lastError = "Micrófono no disponible en este equipo"
            onStatus("Audio: usando modo simulado")
        }
    }

    private fun stopAudio() {
        val a = audio
        audio = null
        a?.stop()
        RuntimeState.audioLevels = null
    }

    private fun startEffectLoop() {
        stopEffectLoop()
        val task = object : Runnable {
            override fun run() {
                if (!running || effect != Effects.AUDIO_REACTIVE) return
                val cfg = ConfigBus.config
                val n = cfg.totalLeds
                if (effectOutBuf.size != n) effectOutBuf = IntArray(n)
                val out = effectOutBuf
                val rawLevels = audio?.levels
                val levels = if (rawLevels != null && cfg.audioSensitivity != 1f) {
                    if (audioScaledLevels.size != rawLevels.size) {
                        audioScaledLevels = FloatArray(rawLevels.size)
                    }
                    for (i in rawLevels.indices) {
                        audioScaledLevels[i] = (rawLevels[i] * cfg.audioSensitivity).coerceIn(0f, 1f)
                    }
                    audioScaledLevels
                } else {
                    rawLevels
                }
                renderer.render(
                    effect,
                    cfg.effectColor,
                    cfg.effectSpeed,
                    n,
                    System.currentTimeMillis(),
                    levels,
                    out
                )
                val greeting = System.currentTimeMillis() < greetingUntil
                if (power && !paused && !greeting) sendFrameChecked(out)
                if (!greeting) RuntimeState.publishFrame(out)
                RuntimeState.audioLevels = levels
                countFrame()
                handler.postDelayed(this, 33L)
            }
        }
        effectTask = task
        handler.post(task)
    }

    private fun stopEffectLoop() {
        val task = effectTask
        effectTask = null
        if (task != null) handler.removeCallbacks(task)
    }

    private fun countFrame() {
        frames++
        val now = System.currentTimeMillis()
        if (fpsWindow == 0L) fpsWindow = now
        if (now - fpsWindow >= 1000L) {
            RuntimeState.captureFps = frames
            frames = 0
            fpsWindow = now
        }
    }

    private class DelayedFrame(val deliverAtMs: Long, val colors: IntArray)

    companion object {
        /** Duración del arcoíris de bienvenida. */
        private const val GREETING_MS = 3000L

        /** Evita repetir el saludo si encendido y desbloqueo llegan seguidos. */
        private const val GREETING_COOLDOWN_MS = 10_000L

        /** Cada cuánto se comprueba si hace falta reenviar el último fotograma. */
        private const val KEEPALIVE_INTERVAL_MS = 750L

        /**
         * Silencio máximo entre tramas antes de repetir la última. El firmware
         * apaga la tira a los 5 s sin paquetes; 1.5 s deja margen de sobra.
         */
        private const val KEEPALIVE_MS = 1_500L

        /** Luminancia media por debajo de la cual se aplica el refuerzo. */
        private const val AUTO_BRIGHT_LIMIT = 120f

        /** Fracción del ajuste de brillo automático aplicada por fotograma. */
        private const val AUTO_BRIGHT_STEP = 0.14f

        /** Variación mínima por canal (LSB) filtrada en escenas estáticas. */
        private const val NOISE_DEADBAND = 3

        /** Fotogramas consecutivos necesarios para aceptar un cambio menor o igual al deadband. */
        private const val DRIFT_CONFIRM_FRAMES = 6
    }
}
