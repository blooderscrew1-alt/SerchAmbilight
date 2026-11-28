package com.serch.ambilight

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Servicio de accesibilidad opcional. Su único objetivo es pulsar "Iniciar
 * ahora" en el diálogo de captura de pantalla para que el ambilight arranque
 * solo cuando el TV Box enciende o cuando el sistema retira la proyección.
 *
 * Además de habilitar el auto-permiso, tener este servicio activo hace que
 * Android trate a la app como "vinculada por el sistema" y permita lanzar
 * CaptureRequestActivity desde segundo plano (restricción de Android 10+).
 */
class CaptureAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Ventana en la que el servicio puede tocar la interfaz del sistema. Sólo
     * se arma cuando la propia app acaba de pedir el permiso de captura. Fuera
     * de esa ventana el servicio es completamente pasivo: antes cualquier
     * evento de Ajustes, SystemUI o de una app con "android" en el paquete
     * hacía que pulsara botones y robara el foco del mando.
     */
    @Volatile
    private var armedUntil = 0L

    private fun isArmed(): Boolean =
        armedUntil > 0L && SystemClock.elapsedRealtime() < armedUntil

    override fun onCreate() {
        super.onCreate()
        instance = this
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Asegurar que el servicio principal esté vivo y que la captura se
        // recupere sin que el usuario tenga que abrir la app.
        handler.postDelayed({
            runCatching {
                val cfg = ConfigStore(applicationContext).load()
                if (cfg.autoStart) {
                    Watchdog.arm(applicationContext)
                    AmbilightService.autostart(applicationContext)
                }
            }
        }, 1_200L)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        if (!isArmed()) return
        // El evento de ventanas puede no traer paquete; como ya estamos
        // armados, se comprueba igualmente (collectRoots filtra los paquetes).
        if (e.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            tryConfirm(0)
            return
        }
        val pkg = e.packageName?.toString() ?: ""
        if (!isDialogPackage(pkg)) return

        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> tryConfirm(0)
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /**
     * Paquetes que realmente pueden mostrar el diálogo de consentimiento de
     * captura. Se compara el paquete completo, no un "contains": cualquier app
     * de Google contiene "android" y Ajustes contiene "settings", así que las
     * coincidencias amplias hacían que el servicio pulsara botones en ellas.
     */
    private fun isDialogPackage(pkg: String): Boolean {
        val p = pkg.lowercase()
        if (p == "android" ||
            p == "com.android.systemui" ||
            p == "com.android.permissioncontroller"
        ) return true
        return p.contains("projection") || p.contains("screenrecord")
    }

    private fun tryConfirm(attempt: Int) {
        if (!isArmed()) return
        val roots = collectRoots()
        var dialogSeen = false
        for (root in roots) {
            val text = StringBuilder()
            collectText(root, text, 0, intArrayOf(0))
            if (!looksLikeProjectionDialog(text.toString().lowercase())) continue
            dialogSeen = true
            // Sólo se pulsa un botón cuyo texto sea claramente de confirmación.
            // Se eliminó el "último botón clicable" de reserva: en Ajustes eso
            // pulsaba cualquier cosa y deshacía los cambios del usuario.
            val button = findAllowButton(root, 0, intArrayOf(0))
            if (button != null && clickNode(button)) {
                // El diálogo tarda en desaparecer: se sigue vigilando un
                // instante por si aparece una segunda confirmación.
                handler.postDelayed({ tryConfirm(attempt + 1) }, 700L)
                return
            }
        }
        // Con el diálogo delante se insiste ~8 s (a veces el botón tarda en
        // habilitarse). Si aún no existe, unas pocas comprobaciones más.
        if (dialogSeen) {
            if (attempt < 20) handler.postDelayed({ tryConfirm(attempt + 1) }, 400L)
        } else if (attempt < 6) {
            handler.postDelayed({ tryConfirm(attempt + 1) }, 400L)
        }
    }

    /**
     * Pulsa un nodo. Algunos fabricantes exponen el texto del botón en un
     * TextView no clickable dentro de un contenedor clicable: en ese caso se
     * sube por los padres hasta encontrar algo accionable.
     */
    private fun clickNode(node: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = node
        var depth = 0
        while (current != null && depth < 4) {
            // Sólo se pulsa lo que es realmente clicable. Enviar ACTION_FOCUS
            // a los padres robaba el foco del mando y hacía que los ajustes
            // del sistema (brillo, contraste, etc.) no respondieran.
            if (current.isClickable) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            current = runCatching { current?.parent }.getOrNull()
            depth++
        }
        return false
    }

    private fun collectRoots(): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>(4)
        // Sólo se inspeccionan ventanas del sistema: nunca la propia app, para
        // no pulsar botones de SerchAmbilight por error.
        fun add(root: AccessibilityNodeInfo?) {
            if (root == null) return
            val pkg = root.packageName?.toString() ?: return
            if (!isDialogPackage(pkg)) return
            if (roots.none { it === root }) roots.add(root)
        }
        add(rootInActiveWindow)
        runCatching {
            // Sólo la ventana activa. Recorrer todas las ventanas permitía
            // pulsar nodos de una app en segundo plano bajo el diálogo.
            windows?.forEach { window -> if (window.isActive) add(window.root) }
        }
        return roots
    }

    private fun looksLikeProjectionDialog(text: String): Boolean {
        if (text.isBlank()) return false
        // Frases que sólo aparecen en el consentimiento de captura. "pantalla"
        // a secas no sirve: los Ajustes también la usan en muchos menús.
        if (PROJECTION_PHRASES.none { text.contains(it) }) return false
        return CONFIRM_PHRASES.any { text.contains(it) }
    }

    private fun collectText(
        node: AccessibilityNodeInfo,
        out: StringBuilder,
        depth: Int,
        visited: IntArray
    ) {
        if (depth > 14 || visited[0] > 300) return
        visited[0]++
        node.text?.let { if (it.isNotEmpty()) out.append(it).append(' ') }
        node.contentDescription?.let { if (it.isNotEmpty()) out.append(it).append(' ') }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            collectText(child, out, depth + 1, visited)
        }
    }

    private fun findAllowButton(
        node: AccessibilityNodeInfo,
        depth: Int,
        visited: IntArray
    ): AccessibilityNodeInfo? {
        if (depth > 14 || visited[0] > 300) return null
        visited[0]++

        val label = nodeLabel(node)
        if (label.isNotEmpty() && isAllowLabel(label)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findAllowButton(child, depth + 1, visited)
            if (found != null) return found
        }
        return null
    }

    private fun nodeLabel(node: AccessibilityNodeInfo): String =
        (node.text?.toString() ?: node.contentDescription?.toString() ?: "")
            .trim()
            .lowercase()

    private fun isDenyLabel(label: String): Boolean =
        label.contains("cancel") || label.contains("cancelar") ||
            label.contains("deny") || label.contains("no permitir") ||
            label.contains("detener") || label.contains("stop") ||
            label.contains("ahora no") || label.contains("not now") ||
            label.contains("más tarde") || label.contains("later") ||
            label.contains("no, gracias") || label.contains("no thanks")

    private fun isAllowLabel(label: String): Boolean {
        if (isDenyLabel(label)) return false

        return label == "start now" ||
            label == "iniciar ahora" ||
            label == "empezar ahora" ||
            label == "comenzar ahora" ||
            label == "iniciar transmisión" ||
            label == "iniciar transmision" ||
            label == "iniciar grabación" ||
            label == "iniciar grabacion" ||
            label == "iniciar captura" ||
            label == "iniciar captura de pantalla" ||
            label == "compartir pantalla" ||
            label == "share screen" ||
            label == "start recording" ||
            label == "start capture" ||
            label == "start sharing" ||
            label == "empezar a capturar" ||
            label == "comenzar a capturar" ||
            label == "iniciar" ||
            label == "start" ||
            label == "allow" ||
            label == "permitir" ||
            label == "compartir" ||
            label == "transmitir" ||
            label == "activar" ||
            label == "aceptar" ||
            label == "accept" ||
            label == "continuar" ||
            label == "continue" ||
            label == "ok" ||
            label == "sí" ||
            label == "si" ||
            label == "yes"
    }

    companion object {
        /** Tiempo máximo que el servicio puede tocar la interfaz tras un poke(). */
        private const val ARM_MS = 25_000L

        /** Frases exclusivas del consentimiento de captura de pantalla. */
        private val PROJECTION_PHRASES = arrayOf(
            "captura de pantalla", "captura de la pantalla",
            "captura pantalla", "capturar la pantalla", "capturar pantalla",
            "captura toda la pantalla", "capturar toda la pantalla",
            "capture la pantalla", "capture su pantalla",
            "capture toda la pantalla", "capture screen",
            "acceso completo a tu pantalla",
            "grabar la pantalla", "grabación de pantalla", "grabacion de pantalla",
            "grabación o transmisión", "grabacion o transmision",
            "grabar o transmitir", "grabar o transmitir la pantalla",
            "compartir pantalla", "compartir la pantalla",
            "transmitir pantalla", "transmitir la pantalla",
            "transmisión de tu pantalla", "transmision de tu pantalla",
            "proyectar pantalla", "proyectar la pantalla",
            "ver y controlar tu pantalla", "controlar tu pantalla",
            "empezar a capturar", "comenzar a capturar", "iniciar captura",
            "screen capture", "record screen", "screen recording",
            "share screen", "share your screen", "cast screen",
            "capture all of the screen", "capture all the screen",
            "capture your screen", "all of the screen",
            "cast your screen", "record or cast", "cast or record",
            "start capturing", "start recording", "start sharing"
        )

        /** Palabras de confirmación que acompañan al diálogo. */
        private val CONFIRM_PHRASES = arrayOf(
            "ahora", "now", "iniciar", "start", "permitir", "allow",
            "compartir", "comenzar", "empezar", "continuar", "continue",
            "aceptar", "accept", "ok", "sí", "si ", "yes"
        )

        @Volatile
        private var instance: CaptureAccessibilityService? = null

        /** ¿Puede usarse la captura por accesibilidad? (Android 11+). */
        fun canCapture(): Boolean =
            instance != null && Build.VERSION.SDK_INT >= 30

        /**
         * Toma una captura del display a través del servicio de accesibilidad.
         *
         * Es un camino de captura distinto al de MediaProjection: en muchos
         * TV Box incluye el plano de vídeo hardware (decodificador), que la
         * proyección deja fuera y hace que reproductores IPTV se vean negros.
         * Limitación del sistema: como máximo una captura cada ~333 ms.
         *
         * @return true si la petición se llegó a enviar.
         */
        fun screenshot(callback: (Bitmap?) -> Unit): Boolean {
            val service = instance
            if (service == null || Build.VERSION.SDK_INT < 30) {
                callback(null)
                return false
            }
            return try {
                service.takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    service.mainExecutor,
                    object : AccessibilityService.TakeScreenshotCallback {
                        override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                            val buffer = runCatching { result.hardwareBuffer }.getOrNull()
                            if (buffer == null) {
                                callback(null)
                                return
                            }
                            val bitmap = runCatching {
                                Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                                    ?.copy(Bitmap.Config.ARGB_8888, false)
                            }.getOrNull()
                            runCatching { buffer.close() }
                            callback(bitmap)
                        }

                        override fun onFailure(errorCode: Int) {
                            callback(null)
                        }
                    }
                )
                true
            } catch (t: Throwable) {
                callback(null)
                false
            }
        }

        /**
         * Arma la confirmación automática durante unos segundos y comprueba el
         * diálogo. Sólo se llama cuando la app acaba de pedir la captura; así
         * el servicio nunca actúa mientras el usuario navega por Ajustes u
         * otras apps.
         */
        fun poke() {
            val service = instance ?: return
            if (RuntimeState.capturing) return
            service.armedUntil = SystemClock.elapsedRealtime() + ARM_MS
            service.handler.postDelayed({ service.tryConfirm(0) }, 300L)
        }

        /** Desarma la confirmación (permiso concedido, cancelado o cerrado). */
        fun disarm() {
            instance?.armedUntil = 0L
        }

        /** ¿Está el servicio de accesibilidad activado por el usuario? */
        fun isEnabled(context: Context): Boolean {
            val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as? AccessibilityManager ?: return false
            return manager
                .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { it.resolveInfo.serviceInfo.packageName == context.packageName }
        }
    }
}
