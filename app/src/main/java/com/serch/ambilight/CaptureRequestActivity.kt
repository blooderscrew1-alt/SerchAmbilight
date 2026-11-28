package com.serch.ambilight

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager

/**
 * Actividad transparente que sólo pide el permiso de captura y arranca el
 * servicio. Se usa en el arranque del TV Box para que el inicio sea silencioso:
 * el diálogo del sistema lo confirma el servicio de accesibilidad y esta
 * actividad se cierra sin mostrar interfaz.
 */
class CaptureRequestActivity : Activity() {

    private var requested = false
    private var completed = false
    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { finish() }
    private val pendingPokes = ArrayList<Runnable>(5)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // El servicio usa esta marca para distinguir "el sistema bloqueó el
        // inicio en segundo plano" de "la actividad se abrió y el diálogo
        // está esperando confirmación".
        RuntimeState.captureRequestShown = true
        RuntimeState.captureRequestAt = android.os.SystemClock.elapsedRealtime()
        if (savedInstanceState != null) {
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestProjection()
        // El diálogo del sistema puede tardar en dibujarse en TV Box lentos:
        // se insiste con la confirmación automática varias veces.
        for (delay in longArrayOf(900L, 1_800L, 3_200L, 5_500L, 8_500L)) {
            val task = Runnable {
                if (!completed) CaptureAccessibilityService.poke()
            }
            pendingPokes += task
            main.postDelayed(task, delay)
        }
        // Si el fabricante no entrega el resultado, no dejar una actividad
        // invisible encima para siempre.
        main.postDelayed(timeout, 15_000L)
    }

    override fun onResume() {
        super.onResume()
        // Algunos TV Box no emiten el evento de ventana del diálogo hasta que
        // la actividad está realmente en primer plano.
        if (requested && !completed) CaptureAccessibilityService.poke()
    }

    private fun requestProjection() {
        if (requested) return
        requested = true
        val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        runCatching {
            val consent = if (Build.VERSION.SDK_INT >= 34) {
                // Evita el selector "una app / pantalla completa" de Android
                // 14+: el ambilight necesita siempre la pantalla completa.
                manager.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay()
                )
            } else {
                manager.createScreenCaptureIntent()
            }
            startActivityForResult(consent, REQ_CAPTURE)
            CaptureAccessibilityService.poke()
        }.onFailure {
            finish()
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (completed) return
        if (requested) CaptureAccessibilityService.poke() else requestProjection()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CAPTURE) return
        completed = true
        main.removeCallbacks(timeout)
        pendingPokes.forEach { main.removeCallbacks(it) }
        pendingPokes.clear()
        CaptureAccessibilityService.disarm()
        if (resultCode == RESULT_OK && data != null) {
            RuntimeState.captureRequestShown = true
            AmbilightService.startWithProjection(this, resultCode, data)
        } else {
            // El usuario (o el sistema al bloquear) canceló: el vigilante del
            // servicio volverá a intentarlo cuando la pantalla esté lista.
            RuntimeState.captureRequestShown = false
        }
        finish()
    }

    override fun onDestroy() {
        main.removeCallbacks(timeout)
        pendingPokes.forEach { main.removeCallbacks(it) }
        pendingPokes.clear()
        CaptureAccessibilityService.disarm()
        if (!completed) RuntimeState.captureRequestShown = false
        super.onDestroy()
    }

    companion object {
        private const val REQ_CAPTURE = 4310
    }
}
