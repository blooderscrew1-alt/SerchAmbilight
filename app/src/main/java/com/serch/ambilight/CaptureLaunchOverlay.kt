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
 * Capa mínima que se muestra ANTES de abrir el diálogo de consentimiento de
 * MediaProjection desde segundo plano.
 *
 * Desde Android 10 el sistema bloquea los inicios de actividad lanzados por una
 * app que no está en primer plano. Las exenciones son:
 *  - tener un servicio de accesibilidad activo (vinculado por el sistema), o
 *  - tener el permiso "Mostrar sobre otras apps" Y una ventana de tipo
 *    [WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY] visible.
 *
 * Android 15 endureció esa segunda exención: además del permiso, la ventana
 * debe existir y estar visible en el momento del `startActivity()`. Por eso el
 * servicio muestra esta capa unos milisegundos antes de lanzar la solicitud de
 * captura. Es casi transparente (2 %), no toca, no recibe foco y se retira en
 * cuanto la captura arranca o el intento caduca.
 *
 * No se usa la capa de composición del motor ([ScreenOverlay]) porque esta debe
 * existir incluso cuando aún no hay token de proyección.
 */
class CaptureLaunchOverlay(context: Context) {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var view: View? = null
    private var added = false

    /** Último error, para poder avisar en la notificación. */
    @Volatile
    var lastError: String? = null
        private set

    /** La ventana existe y el sistema la considera visible en este momento. */
    @Volatile
    var windowVisible: Boolean = false
        private set

    val isShowing: Boolean
        get() = added && view != null

    fun canShow(): Boolean =
        Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(app)

    /** @return true si la ventana está (o ya estaba) puesta y visible. */
    fun show(): Boolean = onMainSync {
        if (added) {
            // Android 15 evalúa la visibilidad en el instante del startActivity:
            // si el sistema ocultó la capa hay que retirarla y volver a ponerla.
            if (windowVisible) return@onMainSync true
            runCatching { view?.let { wm.removeViewImmediate(it) } }
            added = false
        }
        if (!canShow()) {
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
            alpha = OVERLAY_ALPHA
            if (Build.VERSION.SDK_INT >= 30) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        try {
            wm.addView(view, params)
            added = true
            lastError = null
            true
        } catch (t: Throwable) {
            added = false
            lastError = t.message ?: "No se pudo crear la ventana de inicio"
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

    /**
     * Ejecuta [block] en el hilo principal. WindowManager exige un hilo con
     * Looper y el principal es el único que tiene todos los recursos de UI
     * inicializados en cualquier momento del ciclo de vida del servicio.
     */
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
        /** 2 % de opacidad: imperceptible, pero la capa sigue siendo visible. */
        private const val OVERLAY_ALPHA = 0.02f
    }
}
