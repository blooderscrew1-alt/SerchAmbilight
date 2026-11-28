package com.serch.ambilight

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Superposición transparente de pantalla completa que fuerza al compositor del
 * sistema (SurfaceFlinger) a usar composición por GPU en lugar de planos
 * hardware (overlays). Así los reproductores y apps que dibujan directamente
 * en un overlay hardware (VLC, ExoPlayer, apps IPTV, launchers, menús) quedan
 * visibles para MediaProjection y los LEDs pueden sincronizarse.
 *
 * La ventana NO puede ser totalmente transparente: una capa con alfa 0 se
 * descarta durante la composición y el reproductor vuelve al plano hardware.
 * Se usa un alfa mínimo (2 %) imperceptible pero distinto de cero, suficiente
 * para que SurfaceFlinger mezcle la capa y baje el vídeo a la GPU.
 *
 * La ventana no toca ni recibe foco, y sólo se muestra mientras la captura
 * está activa. Todas las operaciones se ejecutan en el hilo principal porque
 * WindowManager espera un Looper con la cola de UI completa.
 */
class ScreenOverlay(private val context: Context) {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var view: View? = null
    private var added = false

    /** Último error, para poder avisar al usuario en la notificación. */
    @Volatile
    var lastError: String? = null
        private set

    /** El sistema considera la capa visible ahora mismo. */
    @Volatile
    var windowVisible: Boolean = false
        private set

    val isShowing: Boolean get() = added && view != null

    /** ¿Existe y está realmente visible? (requisito de Android 15). */
    fun isVisibleNow(): Boolean = isShowing && windowVisible

    /** @return true si la ventana está (o ya estaba) puesta. */
    fun show(): Boolean = onMainSync {
        if (added) {
            // Si el sistema la ocultó (SystemUI reiniciado, cambio de display),
            // Android 15 no la tendría en cuenta: se retira y se vuelve a poner.
            if (windowVisible) return@onMainSync true
            runCatching { view?.let { wm.removeViewImmediate(it) } }
            added = false
        }
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(app)) {
            lastError = "Concede \"Mostrar sobre otras apps\""
            return@onMainSync false
        }
        if (view == null) {
            view = OverlayView(app)
        }
        val type = if (Build.VERSION.SDK_INT >= 26) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_SYSTEM_ALERT
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = 0
            // Alfa distinto de cero: con 0 el compositor puede saltarse la capa.
            alpha = OVERLAY_ALPHA
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        return@onMainSync try {
            wm.addView(view, params)
            added = true
            lastError = null
            true
        } catch (t: Throwable) {
            added = false
            lastError = t.message ?: "No se pudo crear la superposición"
            runCatching { view?.let { wm.removeViewImmediate(it) } }
            false
        }
    }

    fun hide() {
        onMainSync {
            if (!added) return@onMainSync
            runCatching { view?.let { wm.removeViewImmediate(it) } }
            added = false
            windowVisible = false
        }
    }

    fun release() {
        hide()
        onMainSync { view = null }
    }

    private fun <T> onMainSync(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        var result: T? = null
        main.post {
            try {
                result = block()
            } finally {
                latch.countDown()
            }
        }
        latch.await(1_500, TimeUnit.MILLISECONDS)
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private inner class OverlayView(context: Context) : View(context) {
        init {
            // Fondo negro opaco; la transparencia la aporta el alfa de la
            // ventana (2 %). Si se usara un color casi transparente, el
            // resultado redondearía a alfa 0 y el compositor volvería a
            // saltarse la capa.
            setBackgroundColor(0xFF000000.toInt())
            alpha = 1f
        }

        override fun onWindowVisibilityChanged(visibility: Int) {
            super.onWindowVisibilityChanged(visibility)
            windowVisible = visibility == VISIBLE
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            windowVisible = windowVisibility == VISIBLE
        }

        override fun onDetachedFromWindow() {
            windowVisible = false
            super.onDetachedFromWindow()
        }
    }

    companion object {
        /** 2 % de opacidad: invisible, pero mantiene la capa en la composición. */
        private const val OVERLAY_ALPHA = 0.02f
    }
}
