package com.serch.ambilight

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Recupera el servicio cuando la TV se enciende o se desbloquea aunque el
 * proceso haya sido eliminado mientras tanto.
 *
 * El servicio ya reacciona a SCREEN_ON/USER_PRESENT mientras está vivo, pero
 * ese receptor es dinámico: desaparece con el proceso. Este receptor estático
 * es la red de seguridad que vuelve a levantarlo (y rearma el vigilante) en
 * cuanto el sistema emite una de esas señales. El usuario que pulsó Detener
 * no se ve afectado: [Watchdog.isArmed] sigue en falso y no se arranca nada.
 */
class ScreenWakeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_SCREEN_ON,
            Intent.ACTION_USER_PRESENT,
            "android.intent.action.DREAMING_STOPPED" -> {
                val cfg = runCatching { ConfigStore(context).load() }.getOrNull()
                    ?: return
                if (!cfg.autoStart || !Watchdog.isArmed(context)) return
                runCatching { Watchdog.arm(context) }
                AmbilightService.autostart(context)
            }
        }
    }
}
