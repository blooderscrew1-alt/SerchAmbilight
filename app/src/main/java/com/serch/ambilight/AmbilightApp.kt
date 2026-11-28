package com.serch.ambilight

import android.app.Application

class AmbilightApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // El almacén cifrado no existe antes del desbloqueo. Si el proceso
        // arranca demasiado pronto (arranque del sistema), no se debe tumbar:
        // la carga va protegida y el servicio se recupera con USER_UNLOCKED.
        runCatching { ConfigStore.init(this) }

        // Aviso de actualizaciones publicadas en GitHub (silencioso y limitado
        // a una consulta cada 6 horas; no interrumpe el arranque del servicio).
        runCatching { UpdateChecker.maybeCheck(this) }

        // Arrancar el servicio al crear la app, para que esté listo incluso si
        // el usuario nunca abrió la actividad principal. Se usa autostart (no
        // standby) para que, si la captura se perdió, también se recupere.
        runCatching {
            val cfg = ConfigStore(this).load()
            if (cfg.autoStart && Watchdog.isArmed(this)) {
                AmbilightService.autostart(this)
                Watchdog.arm(this)
            }
        }
    }
}
