package com.serch.ambilight

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Arranque automático tras reiniciar el TV Box o actualizar la app.
 *
 * Se arma siempre el vigilante (JobScheduler + alarma) y se intenta levantar
 * el servicio en primer plano. La captura de pantalla no puede sobrevivir a un
 * reinicio (el permiso de MediaProjection es de un solo proceso), así que el
 * servicio arranca en espera y él mismo pide la captura en cuanto la pantalla
 * está encendida, el equipo desbloqueado y el diálogo del sistema puede
 * confirmarse con accesibilidad.
 *
 * Importante: no se maneja LOCKED_BOOT_COMPLETED. En ese momento el almacén
 * cifrado (SharedPreferences) todavía no está disponible y arrancar el
 * servicio hacía que el proceso muriera antes de poder recuperarse.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON" &&
            action != "com.htc.intent.action.QUICKBOOT_POWERON" &&
            action != Intent.ACTION_USER_UNLOCKED
        ) return

        // Respetar la decisión del usuario de detener el servicio: si pulsó
        // Detener, el vigilante queda desarmado y un reinicio no debe revivirlo.
        if (!Watchdog.isArmed(context)) return
        runCatching { Watchdog.arm(context) }
        // Reintentos escalonados: si el primer arranque del servicio falla (el
        // sistema aún está montando el almacén cifrado o limita el primer
        // plano), estos avisos lo recuperan sin abrir la app.
        runCatching { Watchdog.scheduleBootRetries(context) }

        val config = runCatching { ConfigStore(context).load() }.getOrNull()
            ?: AmbilightConfig()
        if (!config.autoStart) return

        // Se arranca el servicio para cualquier efecto, no sólo para SCREEN.
        // El servicio decide después si además hay que pedir la captura y
        // espera a que la pantalla esté desbloqueada antes de mostrarla.
        AmbilightService.autostart(context)
    }
}
