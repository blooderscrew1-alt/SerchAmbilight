package com.serch.ambilight

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.net.wifi.WifiManager
import android.app.KeyguardManager
import android.provider.Settings

/**
 * Servicio en primer plano que mantiene viva la captura y el envío UDP.
 * También aloja el mando web y reacciona al apagado/encendido de pantalla.
 */
class AmbilightService : Service() {

    private lateinit var store: ConfigStore
    private var engine: AmbilightEngine? = null
    private var web: WebRemoteServer? = null
    private var webPort = -1
    private var receiverRegistered = false
    private var pendingCapture = false
    private var lastStatus = "Servicio activo"
    private var stopping = false
    private var captureAttempts = 0
    private var nextCaptureAt = 0L
    /** Última comprobación de que en la IP vinculada sigue el mismo ESP32. */
    private var lastBindingCheck = 0L
    private var wakeLock: PowerManager.WakeLock? = null
    /** Mantiene el Wi-Fi despierto para que el apagado del ESP32 no se pierda. */
    private var wifiLock: WifiManager.WifiLock? = null
    private var screenOverlay: ScreenOverlay? = null
    /** Ventana mínima que autoriza abrir la captura desde segundo plano. */
    private var launchOverlay: CaptureLaunchOverlay? = null
    private var launchOverlayUntil = 0L
    /** Tipo con el que el servicio está ahora mismo en primer plano (0 = ninguno). */
    private var foregroundType = 0

    private val main = Handler(Looper.getMainLooper())

    /**
     * Vigilante interno: cada pocos segundos comprueba que la captura sigue
     * viva y, si no, la recupera con espera creciente. Es lo que evita tener
     * que abrir la app o cambiar de efecto para que vuelva la sincronización.
     */
    private val health = object : Runnable {
        override fun run() {
            checkHealth()
            main.postDelayed(this, HEALTH_INTERVAL_MS)
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    RuntimeState.lastScreenEvent = "OFF@${System.currentTimeMillis()}"
                    android.util.Log.i("SerchScreen", "ACTION_SCREEN_OFF recibido")
                    hideLaunchOverlay()
                    if (ConfigBus.config.screenOffShutdown) {
                        engine?.screenOff()
                        updateNotification("Pantalla apagada · LEDs en espera")
                        main.postDelayed({ updateWakeLock() }, 1_600L)
                    }
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    RuntimeState.lastScreenEvent = "ON@${System.currentTimeMillis()}"
                    android.util.Log.i("SerchScreen", "ACTION_SCREEN_ON/USER_PRESENT recibido")
                    resumeFromScreenOn()
                    updateWakeLock()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = ConfigStore(this)
        // En un arranque muy temprano el almacén cifrado puede no estar
        // disponible todavía. Nunca debe tumbar el servicio: se usa la
        // configuración por defecto y se recarga en cuanto se pueda.
        runCatching { store.load() }
        launchOverlay = CaptureLaunchOverlay(this)
        createChannel()
        startForegroundSafe("Servicio activo", baseType())
        RuntimeState.serviceRunning = true
        RemoteBridge.handler = { action, value -> onRemote(action, value) }
        registerScreenReceiver()
        startWebIfNeeded()
        ensureStandby()
        // El servicio vuelve a estar en marcha: el vigilante queda armado.
        // Sólo se arma si el usuario quiere autoarranque; si lo desactivó,
        // no tiene sentido despertar el equipo cada 15 minutos.
        if (ConfigBus.config.autoStart) runCatching { Watchdog.arm(this) }
        updateWakeLock()
        main.postDelayed(health, HEALTH_INTERVAL_MS)
    }


    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                if (data != null) {
                    // Permiso nuevo concedido: se reinicia la espera de reintentos.
                    resetCaptureRetry()
                    RuntimeState.captureRequestShown = false
                    // Ya hay permiso: la ventana de autorización de inicio en
                    // segundo plano sobra y se retira.
                    hideLaunchOverlay()
                    // Android 14+ exige que el servicio ya esté en primer plano
                    // con el tipo mediaProjection antes de crear el
                    // VirtualDisplay. El permiso ya está concedido en este
                    // punto (data != null), así que el cambio de tipo es válido.
                    ensureProjectionForeground("Sincronizando con la TV")
                    startEngine(code, data)
                } else {
                    startForegroundSafe("Esperando permiso de captura", baseType())
                    ensureStandby()
                    launchCaptureActivity()
                }
            }

            ACTION_AUTOSTART -> {
                startForegroundSafe("Servicio activo", baseType())
                autostartIfNeeded()
            }

            ACTION_STANDBY -> {
                startForegroundSafe("Servicio activo", baseType())
                ensureStandby()
            }

            ACTION_REQUEST_CAPTURE -> {
                startForegroundSafe("Esperando permiso de captura", baseType())
                ensureStandby()
                RuntimeState.captureSuppressed = false
                if (!RuntimeState.capturing) {
                    val e = engine
                    if (e?.canResume() == true) e.screenOn() else launchCaptureActivity()
                }
            }

            ACTION_RELOAD -> {
                store.load()
                ensureStandby()
                engine?.reload()
                startWebIfNeeded()
                updateWakeLock()
                updateNotification(lastStatus)
            }

            ACTION_PAUSE -> {
                engine?.setPaused(intent.getBooleanExtra(EXTRA_PAUSED, false))
            }

            ACTION_LED_TOTAL -> {
                // Cambio de contadores de LEDs: no reinicia la captura.
                engine?.applyLedTotal()
            }

            ACTION_STOP -> {
                stopEverything()
                return START_NOT_STICKY
            }
 
            else -> {
                // Reinicio por el sistema: se mantiene el servicio en espera y
                // se recupera la captura si el usuario no la había detenido.
                startForegroundSafe("Servicio activo", baseType())
                autostartIfNeeded()
            }
        }
        // START_REDELIVER_INTENT: si el sistema mata el proceso, lo vuelve a
        // crear con el mismo intent, recuperando el estado de captura.
        return START_REDELIVER_INTENT
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // El servicio no se detiene al cerrar la tarea (stopWithTask=false).
        // Se rearma el vigilante y se comprueba la captura por si el cierre
        // de la app se llevó por delante el token de proyección.
        // Si el usuario pulsó Detener, no se rearma el vigilante: cerrar la
        // tarea desde recientes no debe deshacer esa decisión.
        if (!stopping && ConfigBus.config.autoStart) Watchdog.arm(this)
        if (!stopping) {
            // Reiniciar el servicio inmediatamente.
            runCatching {
                val intent = Intent(this, AmbilightService::class.java).setAction(ACTION_AUTOSTART)
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(intent)
                } else {
                    startService(intent)
                }
            }
            main.postDelayed({
                ensureStandby()
                checkHealth()
            }, 1_500L)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        main.removeCallbacks(health)
        hideLaunchOverlay()
        launchOverlay?.release()
        launchOverlay = null
        val shouldRestart = !stopping && ConfigBus.config.autoStart
        engine?.stop()
        engine = null
        stopWeb()
        RemoteBridge.handler = null
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
        RuntimeState.reset()
        if (shouldRestart) {
            // Muerte no solicitada: se intenta volver cuanto antes.
            // Se programan varios reintentos con intervalos crecientes para
            // asegurar que el servicio se recupere aunque el primero falle.
            Watchdog.arm(this)
            Watchdog.scheduleDeathRetries(this)
        }
        super.onDestroy()
    }

    // ------------------------------------------------------------------ motor

    private fun ensureStandby() {
        if (engine != null) return
        val e = AmbilightEngine(
            this,
            { message -> updateNotification(message) },
            { onCaptureLost() }
        )
        engine = e
        e.startStandby()
    }

    /** El sistema retiró la proyección: se reintenta sin abrir la app. */
    private fun onCaptureLost() {
        updateWakeLock()
        if (RuntimeState.captureSuppressed) {
            updateNotification("Captura detenida")
            return
        }
        updateNotification("Recuperando captura…")
        resetCaptureRetry()
        main.postDelayed({ checkHealth() }, 1_200L)
    }

    private fun startEngine(resultCode: Int, data: Intent) {
        resetCaptureRetry()
        val e = engine
        if (e != null && e.canResume()) {
            e.reload()
            updateWakeLock()
            return
        }
        val target = e ?: AmbilightEngine(
            this,
            { message -> updateNotification(message) },
            { onCaptureLost() }
        )
        engine = target
        // Por si el primer intento de startForeground(mediaProjection) se
        // quedó en el tipo base (algunos equipos conceden el appop de
        // proyección con un pequeño retraso), se reintenta en cuanto la
        // proyección existe y antes de crear el VirtualDisplay.
        target.start(resultCode, data) {
            ensureProjectionForeground("Sincronizando con la TV")
        }
        updateWakeLock()
        main.postDelayed({ updateWakeLock() }, 400L)
    }

    private fun resumeFromScreenOn() {
        resetCaptureRetry()
        if (RuntimeState.captureSuppressed) return
        val cfg = ConfigBus.config
        if (!cfg.autoStart) return
        if (cfg.effect != Effects.SCREEN) {
            // Los efectos que dibuja el ESP32 también se apagaron con
            // ACTION_SCREEN_OFF. screenOn() los restaura con SET_MODE/SET_COLOR;
            // antes este return los dejaba apagados hasta que el usuario tocara
            // algo en la app.
            if (isReadyForCapture()) engine?.screenOn()
            return
        }
        // Reenvía la orden de encendido aunque falte desbloquear: la tira y
        // el estado de la app deben coincidir en cuanto la pantalla vuelve.
        engine?.forcePowerOn()
        if (!isReadyForCapture()) return
        if (cfg.captureSource == CaptureSource.ACCESSIBILITY) {
            // La captura compat no usa el diálogo de MediaProjection: se
            // reanuda directamente con el servicio de accesibilidad.
            ensureStandby()
            engine?.screenOn()
            return
        }
        val e = engine
        if (e != null && e.canResume()) {
            e.screenOn()
            return
        }
        // El sistema cerró la proyección al bloquear la pantalla (Android 15+
        // lo hace siempre). Hay que pedir un nuevo permiso: con el servicio de
        // accesibilidad activo el diálogo se confirma solo, y con
        // "Mostrar sobre otras apps" el sistema permite abrirlo en segundo plano.
        launchCaptureActivity()
    }

    /**
     * Arranque solicitado por el sistema (boot, alarma, JobScheduler): deja el
     * servicio en espera y recupera la captura sólo si no hay una viva.
     */
    private fun autostartIfNeeded() {
        ensureStandby()
        val cfg = ConfigBus.config
        if (!cfg.autoStart) return
        // Se arranca para cualquier efecto, no sólo SCREEN: los efectos del
        // firmware también necesitan el servicio vivo para enviar fotogramas.
        if (RuntimeState.capturing) return
        if (RuntimeState.captureSuppressed) return
        val e = engine
        // En modo SCREEN se intenta recuperar la captura; en otros efectos
        // el servicio ya está activo con el efecto correspondiente.
        if (cfg.effect == Effects.SCREEN) {
            engine?.forcePowerOn()
            if (cfg.captureSource == CaptureSource.ACCESSIBILITY) {
                // Sin diálogo: la accesibilidad captura en cuanto esté lista.
                if (!isReadyForCapture()) {
                    updateNotification("Servicio activo · esperando desbloqueo")
                    return
                }
                ensureStandby()
                engine?.screenOn()
                return
            }
            // Si el equipo sigue bloqueado o la pantalla está apagada, se deja
            // en espera: el receptor de USER_PRESENT/SCREEN_ON retomará en
            // cuanto se pueda mostrar el diálogo del sistema.
            if (!isReadyForCapture()) {
                updateNotification("Servicio activo · esperando desbloqueo")
                return
            }
            if (e?.canResume() == true) e.screenOn() else launchCaptureActivity()
        } else {
            // Efecto no-SCREEN: se asegura de que la tira esté encendida.
            e?.setPower(true)
            updateNotification("Servicio activo · ${cfg.effect}")
        }
    }

    /**
     * Comprobación periódica de salud. Recupera la captura con espera
     * creciente cuando el sistema retira el permiso de MediaProjection o mata
     * el VirtualDisplay, sin necesidad de abrir la app.
     */
    private fun checkHealth() {
        if (stopping) return
        updateWakeLock()
        // La ventana de autorización de inicio en segundo plano sólo debe vivir
        // mientras dura el intento; en cuanto hay captura o caduca se retira.
        if (launchOverlay?.isShowing == true) {
            val elapsed = SystemClock.elapsedRealtime()
            if (RuntimeState.capturing || launchOverlayUntil == 0L || elapsed > launchOverlayUntil) {
                hideLaunchOverlay()
            }
        }
        val cfg = ConfigBus.config
        if (!cfg.autoStart) {
            resetCaptureRetry()
            return
        }
        // Un mismo ID de IP puede cambiar de ESP32 por DHCP. Comprobar la
        // identidad evita seguir enviando la TV al dispositivo equivocado.
        val nowElapsed = SystemClock.elapsedRealtime()
        if (nowElapsed - lastBindingCheck > BINDING_CHECK_INTERVAL_MS) {
            lastBindingCheck = nowElapsed
            if (engine == null) ensureStandby()
            engine?.verifyBinding()
        }
        if (cfg.effect != Effects.SCREEN) {
            // No hay captura que vigilar, pero el apagado de pantalla pudo
            // dejar la tira sin corriente. Se corrige en cuanto se pueda.
            if (!RuntimeState.power && isReadyForCapture()) engine?.setPower(true)
            return
        }
        if (!isReadyForCapture()) return
        val e = engine
        if (cfg.captureSource == CaptureSource.ACCESSIBILITY) {
            // Captura compat: no hay token que recuperar ni diálogo que pedir.
            if (RuntimeState.captureSuppressed) return
            if (e == null) {
                ensureStandby()
                return
            }
            if (e.usingAccessibilityCapture() && !e.isCaptureStale()) {
                e.ensureOverlayAlive()
                resetCaptureRetry()
                return
            }
            e.screenOn()
            resetCaptureRetry()
            return
        }
        if (RuntimeState.capturing) {
            // El servicio y el token siguen vivos, pero el VirtualDisplay
            // puede morir en silencio: si ya no es válido, la tira se queda
            // congelada. Se rehace la captura en vez de esperar al usuario.
            // No se mira la llegada de fotogramas: una pantalla estática no
            // genera imágenes nuevas y la captura sigue perfectamente viva.
            if (e != null && e.isCaptureStale()) {
                e.recoverStaleCapture()
                return
            }
            // Si SystemUI reinició o el usuario cambió de app, la ventana
            // transparente puede haberse perdido: se vuelve a poner.
            e?.ensureOverlayAlive()
            resetCaptureRetry()
            return
        }
        if (RuntimeState.captureSuppressed) return
        if (e == null) {
            ensureStandby()
            return
        }
        if (e.canResume()) {
            // La proyección sigue viva: sólo hay que reactivar el muestreo.
            e.screenOn()
            return
        }
        // Sin inicio silencioso, accesibilidad ni superposición no se insiste:
        // cada reintento abriría la app en pantalla y molestaría más que
        // ayudar. Con cualquiera de los tres el arranque puede ser invisible.
        val canAutoRetry = cfg.silentStart ||
            CaptureAccessibilityService.isEnabled(this) ||
            Settings.canDrawOverlays(this)
        if (!canAutoRetry && captureAttempts >= 1) return
        val now = SystemClock.elapsedRealtime()
        if (now < nextCaptureAt) return
        captureAttempts++
        nextCaptureAt = now + retryDelay(captureAttempts)
        launchCaptureActivity()
    }

    private fun resetCaptureRetry() {
        captureAttempts = 0
        nextCaptureAt = 0L
    }

    private fun retryDelay(attempt: Int): Long = when {
        attempt <= 1 -> 4_000L
        attempt == 2 -> 12_000L
        attempt == 3 -> 30_000L
        attempt == 4 -> 60_000L
        else -> 120_000L
    }

    private fun isInteractive(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return true
        return pm.isInteractive
    }

    /**
     * Sólo se pide la captura cuando la pantalla está encendida, el usuario ha
     * desbloqueado y el almacén cifrado está disponible. Lanzar el diálogo
     * antes provoca que Android lo cancele al apagar/bloquear la pantalla.
     */
    private fun isReadyForCapture(): Boolean {
        if (!isInteractive()) return false
        val km = getSystemService(KeyguardManager::class.java)
        if (km != null && km.isKeyguardLocked) return false
        return true
    }

    private fun launchCaptureActivity() {
        if (ConfigBus.config.captureSource == CaptureSource.ACCESSIBILITY) {
            // La fuente compat no necesita consentimiento: se arranca sola.
            ensureStandby()
            engine?.screenOn()
            return
        }
        if (pendingCapture || stopping) return
        if (!isReadyForCapture()) return
        // Si el diálogo de consentimiento ya está abierto, no se lanza otra
        // actividad encima (rompería la confirmación automática).
        if (RuntimeState.captureRequestShown &&
            SystemClock.elapsedRealtime() - RuntimeState.captureRequestAt < 15_000L
        ) return

        // Android 10+ bloquea abrir actividades desde segundo plano. Si la app
        // tiene "Mostrar sobre otras apps", se muestra una capa mínima ANTES
        // del startActivity(): desde Android 15 la exención de SYSTEM_ALERT_WINDOW
        // sólo aplica con una ventana de superposición visible, y las ventanas
        // no visibles se ignoran. Sin este paso el diálogo de captura nunca
        // aparecía al encender o desbloquear y había que abrir la app a mano.
        val overlay = launchOverlay
        val overlayReady = overlay != null && overlay.canShow() && overlay.show()
        launchOverlayUntil = SystemClock.elapsedRealtime() + LAUNCH_OVERLAY_MAX_MS

        pendingCapture = true
        RuntimeState.captureRequestShown = false
        // Se da un instante a WindowManager para registrar la ventana visible
        // antes de pedir la actividad (el sistema evalúa la exención en el
        // momento exacto del startActivity).
        val startDelay = if (overlayReady) 500L else 650L
        main.postDelayed({
            pendingCapture = false
            if (stopping || RuntimeState.capturing) return@postDelayed
            val cfg = ConfigBus.config
            val silent = cfg.silentStart
            // Con el servicio de accesibilidad activo el sistema también
            // permite el inicio en segundo plano (servicio vinculado por el
            // sistema) y, además, confirma el diálogo automáticamente.
            val accessibilityOn = CaptureAccessibilityService.isEnabled(this)
            runCatching {
                val target = if (silent) CaptureRequestActivity::class.java else MainActivity::class.java
                val intent = Intent(this, target).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_NO_ANIMATION
                    )
                    if (!silent) putExtra(MainActivity.EXTRA_AUTO_CAPTURE, true)
                }
                startActivity(intent)
            }.onFailure {
                updateNotification("Pulsa \"Activar captura\" en la notificación")
                return@postDelayed
            }
            CaptureAccessibilityService.poke()
            // Android 10+ bloquea el inicio de actividades en segundo plano
            // salvo exenciones. Si a los 3 s no se abrió nada, se avisa con una
            // acción en la notificación (el toque sí puede abrirla) y el
            // vigilante reintenta con espera creciente.
            main.postDelayed({
                if (stopping || RuntimeState.capturing || RuntimeState.captureRequestShown) {
                    return@postDelayed
                }
                if (overlayReady || accessibilityOn) {
                    updateNotification("Permiso de captura pendiente · se reintenta solo")
                } else {
                    updateNotification("Activa Accesibilidad o Superposición para el autoarranque")
                }
            }, 3_000L)
            // La capa sólo hace falta para autorizar el startActivity(): una
            // vez abierto el diálogo (o fallado el intento) se retira para no
            // atenuar la TV. El siguiente reintento la vuelve a mostrar.
            main.postDelayed({
                if (!RuntimeState.capturing) hideLaunchOverlay()
            }, 5_000L)
        }, startDelay)
    }

    /**
     * Retira la capa de autorización de inicio en segundo plano. También se
     * llama desde el vigilante cuando el intento caduca para que no quede una
     * ventana encima de la TV.
     */
    private fun hideLaunchOverlay() {
        launchOverlayUntil = 0L
        launchOverlay?.hide()
    }


    // --------------------------------------------------------------- remoto

    private fun onRemote(action: String, value: String) {
        val e = engine
        when (action.lowercase()) {
            "power" -> {
                val on = when (value.lowercase()) {
                    "toggle" -> !RuntimeState.power
                    "on", "1", "true" -> true
                    "off", "0", "false" -> false
                    else -> !RuntimeState.power
                }
                val cfg = ConfigBus.config
                if (on && cfg.effect == Effects.SCREEN && !RuntimeState.capturing) {
                    // En modo pantalla "encender" significa reanudar/capturar.
                    RuntimeState.captureSuppressed = false
                    resetCaptureRetry()
                    if (cfg.captureSource == CaptureSource.ACCESSIBILITY) {
                        ensureStandby()
                        engine?.screenOn()
                    } else if (e?.canResume() == true) {
                        e.screenOn()
                    } else {
                        ensureStandby()
                        launchCaptureActivity()
                    }
                } else {
                    e?.setPower(on)
                }
                updateWakeLock()
            }

            "brightness" -> value.toIntOrNull()?.let { e?.setBrightness(it) }
            "speed" -> value.toIntOrNull()?.let { e?.setSpeed(it) }
            "mode", "effect" -> if (value.isNotBlank()) e?.setEffect(value)
            "color" -> parseColor(value)?.let { e?.setColor(it) }
            "preset" -> if (value.isNotBlank()) e?.setPreset(value)
            "sound" -> value.toIntOrNull()?.let { e?.setAudioSensitivity(it) }

            "sync", "reload" -> {
                store.load()
                ensureStandby()
                e?.reload()
                startWebIfNeeded()
            }

            "discover" -> {
                ensureStandby()
                engine?.discover()
            }

            "capture" -> {
                ensureStandby()
                RuntimeState.captureSuppressed = false
                resetCaptureRetry()
                val cfg = ConfigBus.config
                if (cfg.effect != Effects.SCREEN) {
                    store.update { it.copy(effect = Effects.SCREEN) }
                }
                // Sincroniza motor y configuración antes de reanudar; si el
                // efecto cambió, reload() lo aplica.
                engine?.reload()
                val target = engine
                if (ConfigBus.config.captureSource == CaptureSource.ACCESSIBILITY) {
                    ensureStandby()
                    engine?.screenOn()
                } else if (target?.canResume() == true) {
                    target.screenOn()
                } else {
                    launchCaptureActivity()
                }
            }

            "capture_stop" -> {
                e?.stopCapture()
                updateWakeLock()
            }

            "pause" -> e?.setPaused(value == "1" || value.equals("true", true))

            "test" -> {
                val raw = value.uppercase()
                if (raw.startsWith("SINGLE:")) {
                    e?.testPattern("SINGLE", raw.substringAfter(':').toIntOrNull() ?: 0)
                } else {
                    e?.testPattern(raw.ifBlank { "WHITE" })
                }
            }

            "single" -> e?.testPattern("SINGLE", value.toIntOrNull() ?: 0)

            "leds" -> applyLedSettings(value)

            "settings" -> applyImageSettings(value)

            "web" -> {
                val on = value == "1" || value.equals("true", true)
                store.update { it.copy(webRemote = on) }
                startWebIfNeeded()
            }

            "stop" -> stopEverything()
        }
    }

    private fun applyLedSettings(value: String) {
        val pairs = parsePairs(value)
        if (pairs.isEmpty()) return
        store.update { cfg ->
            var c = cfg
            pairs["top"]?.toIntOrNull()?.let { c = c.copy(ledTop = it) }
            pairs["right"]?.toIntOrNull()?.let { c = c.copy(ledRight = it) }
            pairs["bottom"]?.toIntOrNull()?.let { c = c.copy(ledBottom = it) }
            pairs["left"]?.toIntOrNull()?.let { c = c.copy(ledLeft = it) }
            pairs["corner"]?.toIntOrNull()?.let { c = c.copy(startCorner = it.coerceIn(0, 3)) }
            pairs["clockwise"]?.let {
                c = c.copy(clockwise = it == "1" || it.equals("true", true))
            }
            pairs["order"]?.takeIf { ConfigStore.COLOR_ORDERS.contains(it.uppercase()) }?.let {
                c = c.copy(colorOrder = it.uppercase())
            }
            pairs["band"]?.toFloatOrNull()?.let { c = c.copy(band = it.coerceIn(0.015f, 0.14f)) }
            c
        }
        ensureStandby()
        engine?.reload()
    }

    private fun applyImageSettings(value: String) {
        val pairs = parsePairs(value)
        if (pairs.isEmpty()) return
        store.update { cfg ->
            var c = cfg
            pairs["gamma"]?.toFloatOrNull()?.let { c = c.copy(gamma = it.coerceIn(1f, 3.2f)) }
            pairs["sat"]?.toFloatOrNull()?.let { c = c.copy(saturation = it.coerceIn(0f, 1.6f)) }
            pairs["smooth"]?.toFloatOrNull()?.let { c = c.copy(smoothing = it.coerceIn(0f, 0.95f)) }
            pairs["fps"]?.toIntOrNull()?.let { c = c.copy(fps = it.coerceIn(15, 60)) }
            pairs["quality"]?.toIntOrNull()?.let { c = c.copy(quality = it.coerceIn(0, 2)) }
            pairs["bars"]?.let { c = c.copy(blackBars = it == "1" || it.equals("true", true)) }
            pairs["gainR"]?.toIntOrNull()?.let { c = c.copy(gainR = it.coerceIn(50, 150)) }
            pairs["gainG"]?.toIntOrNull()?.let { c = c.copy(gainG = it.coerceIn(50, 150)) }
            pairs["gainB"]?.toIntOrNull()?.let { c = c.copy(gainB = it.coerceIn(50, 150)) }
            pairs["latency"]?.toIntOrNull()?.let { c = c.copy(latencyMs = it.coerceIn(0, 250)) }
            pairs["autobright"]?.let {
                c = c.copy(autoBrightness = it == "1" || it.equals("true", true))
            }
            pairs["compat"]?.let {
                c = c.copy(compatMode = it == "1" || it.equals("true", true))
            }
            pairs["overlay"]?.let {
                c = c.copy(forceOverlay = it == "1" || it.equals("true", true))
            }
            pairs["fallback"]?.let {
                c = c.copy(autoFallback = it == "1" || it.equals("true", true))
            }
            pairs["source"]?.toIntOrNull()?.let {
                c = c.copy(captureSource = CaptureSource.sanitize(it))
            }
            c
        }
        ensureStandby()
        engine?.reload()
    }

    private fun parsePairs(value: String): Map<String, String> {
        val out = HashMap<String, String>()
        for (part in value.split(';', '&')) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            out[part.substring(0, eq).trim()] = part.substring(eq + 1).trim()
        }
        return out
    }

    private fun parseColor(value: String): Int? {
        if (value.startsWith("#")) {
            return runCatching { Color.parseColor(value) }.getOrNull()
        }
        return value.toLongOrNull()?.toInt()
    }

    // ------------------------------------------------------------ mando web

    private fun startWebIfNeeded() {
        val cfg = ConfigBus.config
        if (!cfg.webRemote) {
            stopWeb()
            return
        }
        if (web != null && webPort == cfg.webPort) return
        stopWeb()
        val server = WebRemoteServer(cfg.webPort) { RuntimeState.statusJson() }
        if (server.start()) {
            web = server
            webPort = cfg.webPort
            RuntimeState.webRemoteUrl = "http://${WebRemoteServer.localIpv4()}:${cfg.webPort}/"
        } else {
            webPort = -1
            RuntimeState.lastError = "No se pudo abrir el mando web (puerto ${cfg.webPort})"
        }
    }

    private fun stopWeb() {
        web?.stop()
        web = null
        webPort = -1
        RuntimeState.webRemoteUrl = ""
    }

    // -------------------------------------------------------------- ajustes

    private fun updateWakeLock() {
        val keepAwake = !stopping && (RuntimeState.capturing || RuntimeState.power)
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (wakeLock == null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SerchAmbilight::WakeLock")
            wakeLock?.setReferenceCounted(false)
        }
        val wl = wakeLock ?: return
        if (keepAwake) {
            if (!wl.isHeld) {
                runCatching { wl.acquire() }
            }
        } else {
            if (wl.isHeld) {
                runCatching { wl.release() }
            }
        }
        // El Wi-Fi se apaga al dormir la pantalla en algunos TV Box y con él
        // se pierde el UDP de "apagar LEDs" o los keepalives en pantalla estática.
        runCatching {
            val wm = getSystemService(WifiManager::class.java)
            if (wifiLock == null) {
                @Suppress("DEPRECATION")
                wifiLock = wm?.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "SerchAmbilight::WifiLock"
                )
            }
            val wlWifi = wifiLock ?: return@runCatching
            if (keepAwake) {
                if (!wlWifi.isHeld) wlWifi.acquire()
            } else if (wlWifi.isHeld) {
                wlWifi.release()
            }
        }
    }

    private fun registerScreenReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            val channel = NotificationChannel(
                CHANNEL,
                getString(R.string.notification_channel),
                NotificationManager.IMPORTANCE_LOW
            )
            channel.description = getString(R.string.notification_channel_desc)
            channel.setShowBadge(false)
            channel.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            channel.enableVibration(false)
            channel.setSound(null, null)
            nm.createNotificationChannel(channel)
        }
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val capture = PendingIntent.getActivity(
            this,
            2,
            Intent(this, CaptureRequestActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION
            ),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, AmbilightService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // Acceso rápido a los dos permisos que permiten el arranque invisible.
        val accessibility = PendingIntent.getActivity(
            this,
            3,
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val captureIcon = Icon.createWithResource(this, R.drawable.ic_stat_ambilight)
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_ambilight)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .setColor(Palette.ACCENT)
            .addAction(
                Notification.Action.Builder(
                    captureIcon,
                    getString(R.string.notification_capture),
                    capture
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    captureIcon,
                    "Accesibilidad",
                    accessibility
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    captureIcon,
                    getString(R.string.notification_stop),
                    stop
                ).build()
            )
        if (Build.VERSION.SDK_INT < 26) {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_LOW)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }

    private fun startAsForeground(text: String, type: Int): Boolean {
        val n = notification(text)
        return try {
            if (Build.VERSION.SDK_INT >= 29 && type != 0) {
                startForeground(NOTIF_ID, n, type)
                foregroundType = type
            } else {
                startForeground(NOTIF_ID, n)
                foregroundType = 0
            }
            lastStatus = text
            true
        } catch (t: Throwable) {
            RuntimeState.lastError = t.message ?: "No se pudo iniciar el primer plano"
            false
        }
    }

    /**
     * Pasa el servicio al tipo mediaProjection justo antes de crear el
     * VirtualDisplay.
     *
     * Android 15+ prohíbe que un servicio arrancado por BOOT_COMPLETED pase a
     * un tipo restringido (mediaProjection no está en la lista permitida).
     * El sistema guarda ese motivo ("boot") mientras el servicio siga en
     * primer plano, así que hay que salir y volver a entrar en primer plano:
     * al reentrar recalcula el motivo con el estado actual de la app, que en
     * este momento está en primer plano concediendo el permiso.
     */
    private fun ensureProjectionForeground(text: String) {
        val media = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        val type = projectionType()
        if (type == 0 || (foregroundType and media) != 0) {
            startForegroundSafe(text, type)
            return
        }
        runCatching {
            @Suppress("DEPRECATION")
            stopForeground(false)
        }
        foregroundType = 0
        startForegroundSafe(text, type)
    }

    /**
     * Intenta el tipo pedido y, si el sistema aún no lo permite (por ejemplo
     * el appop de proyección tarda un instante en concederse), cae al tipo
     * base. El motor reintenta el tipo mediaProjection en cuanto la proyección
     * existe.
     */
    private fun startForegroundSafe(text: String, type: Int) {
        if (startAsForeground(text, type)) return
        if (type != baseType()) startAsForeground(text, baseType())
    }

    private fun updateNotification(text: String) {
        main.post {
            lastStatus = text
            runCatching {
                val nm = getSystemService(NotificationManager::class.java) ?: return@runCatching
                nm.notify(NOTIF_ID, notification(text))
            }
        }
    }

    private fun stopEverything() {
        stopping = true
        main.removeCallbacks(health)
        hideLaunchOverlay()
        Watchdog.disarm(this)
        engine?.stop()
        engine = null
        stopWeb()
        updateWakeLock()
        runCatching {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
        stopSelf()
    }

    private fun projectionType(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        val media = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        return media or baseType()
    }

    private fun baseType(): Int {
        if (Build.VERSION.SDK_INT < 29) return 0
        return if (Build.VERSION.SDK_INT >= 34) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
    }

    companion object {
        const val ACTION_START = "com.serch.ambilight.action.START"
        const val ACTION_AUTOSTART = "com.serch.ambilight.action.AUTOSTART"
        const val ACTION_STANDBY = "com.serch.ambilight.action.STANDBY"
        const val ACTION_STOP = "com.serch.ambilight.action.STOP"
        const val ACTION_RELOAD = "com.serch.ambilight.action.RELOAD"
        const val ACTION_PAUSE = "com.serch.ambilight.action.PAUSE"
        const val ACTION_LED_TOTAL = "com.serch.ambilight.action.LED_TOTAL"
        const val ACTION_REQUEST_CAPTURE = "com.serch.ambilight.action.REQUEST_CAPTURE"

        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_PAUSED = "paused"

        const val NOTIF_ID = 4102
        const val CHANNEL = "serch_ambilight_service"

        /** Cada cuánto se comprueba que la captura sigue viva. */
        private const val HEALTH_INTERVAL_MS = 10_000L

        /** Cada cuánto se verifica la identidad del ESP32 vinculado. */
        private const val BINDING_CHECK_INTERVAL_MS = 20_000L

        /** Tiempo máximo que la capa de autorización queda en pantalla. */
        private const val LAUNCH_OVERLAY_MAX_MS = 20_000L

        fun startWithProjection(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, AmbilightService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, data)
            startCompat(context, intent)
        }

        fun autostart(context: Context) {
            startCompat(
                context,
                Intent(context, AmbilightService::class.java).setAction(ACTION_AUTOSTART)
            )
        }

        /** Arranca el servicio sin pedir captura (efectos de firmware, mando web). */
        fun standby(context: Context) {
            startCompat(
                context,
                Intent(context, AmbilightService::class.java).setAction(ACTION_STANDBY)
            )
        }

        fun requestCapture(context: Context) {
            startCompat(
                context,
                Intent(context, AmbilightService::class.java).setAction(ACTION_REQUEST_CAPTURE)
            )
        }

        fun reload(context: Context) {
            startCompat(
                context,
                Intent(context, AmbilightService::class.java).setAction(ACTION_RELOAD)
            )
        }

        fun setPaused(context: Context, paused: Boolean) {
            startCompat(
                context,
                Intent(context, AmbilightService::class.java)
                    .setAction(ACTION_PAUSE)
                    .putExtra(EXTRA_PAUSED, paused)
            )
        }

        /**
         * Avisa al ESP32 y a la captura de que cambió el número de LEDs, sin
         * reiniciar el servicio (útil mientras se arrastran los controles).
         */
        fun applyLedTotal(context: Context) {
            startCompat(
                context,
                Intent(context, AmbilightService::class.java).setAction(ACTION_LED_TOTAL)
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, AmbilightService::class.java))
        }

        private fun startCompat(context: Context, intent: Intent) {
            runCatching {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { t ->
                // En Android 12+ el sistema puede rechazar un servicio en
                // primer plano lanzado desde segundo plano. Se deja constancia
                // y el vigilante reintenta en unos segundos.
                RuntimeState.lastError = t.message ?: "No se pudo iniciar el servicio"
                runCatching { Watchdog.scheduleQuickRestart(context) }
            }
        }
    }
}
