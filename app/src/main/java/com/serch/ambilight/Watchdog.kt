package com.serch.ambilight

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * Capa de persistencia del servicio.
 *
 * Tres mecanismos independientes intentan que el ambilight vuelva solo:
 *  - START_REDELIVER_INTENT en el servicio (lo repone el sistema si muere).
 *  - Un JobScheduler persistente cada 15 minutos (sobrevive reinicios).
 *  - Una alarma de AlarmManager que despierta al equipo aunque esté en Doze.
 *
 * El usuario puede desactivarlo con el botón Detener de la notificación:
 * [disarm] deja constancia y ningún mecanismo vuelve a arrancar el servicio
 * hasta que se abra la app o se pulse un botón de inicio.
 */
object Watchdog {

    const val ACTION_ALARM = "com.serch.ambilight.action.WATCHDOG"

    private const val JOB_ID = 4213
    private const val ALARM_REQUEST_BASE = 4214
    // Cada alarma usa su propio PendingIntent. Si compartieran requestCode,
    // FLAG_UPDATE_CURRENT reemplazaría la anterior y sólo sobreviviría la
    // última programada: el reinicio rápido nunca llegaría a dispararse.
    private const val SLOT_PERIODIC = 0
    private const val SLOT_QUICK = 1
    private const val SLOT_RETRY_1 = 2
    private const val SLOT_RETRY_2 = 3
    private const val SLOT_BOOT_1 = 4
    private const val SLOT_BOOT_2 = 5
    private const val SLOT_BOOT_3 = 6
    private const val SLOT_COUNT = 7
    private const val JOB_INTERVAL_MS = 15 * 60 * 1000L
    private const val ALARM_INTERVAL_MS = 5 * 60 * 1000L
    private const val QUICK_RESTART_MS = 4_000L
    private const val KEY_ARMED = "watchdog_armed"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(ConfigStore.PREFS, Context.MODE_PRIVATE)

    /** Por defecto el vigilante está activo: es lo que espera el usuario. */
    fun isArmed(context: Context): Boolean = prefs(context).getBoolean(KEY_ARMED, true)

    /** Activa el vigilante y programa los dos mecanismos periódicos. */
    fun arm(context: Context) {
        prefs(context).edit().putBoolean(KEY_ARMED, true).apply()
        scheduleJob(context)
        scheduleAlarm(context, ALARM_INTERVAL_MS)
    }

    /** El usuario pidió detener: no se vuelve a arrancar solo. */
    fun disarm(context: Context) {
        prefs(context).edit().putBoolean(KEY_ARMED, false).apply()
        cancelJob(context)
        cancelAlarm(context)
    }

    /**
     * ¿Tiene sentido arrancar? Basta con que el usuario haya activado el
     * autoarranque: los efectos del firmware también viven en este servicio y
     * deben recuperarse si el sistema mata el proceso. [AmbilightService]
     * decide después si además hay que pedir la captura de pantalla.
     */
    fun shouldRun(context: Context): Boolean {
        val cfg = runCatching { ConfigStore(context).load() }.getOrNull() ?: return false
        return cfg.autoStart
    }

    /** Reinicio casi inmediato tras una muerte no solicitada del servicio. */
    fun scheduleQuickRestart(context: Context) {
        scheduleAlarm(context, QUICK_RESTART_MS, SLOT_QUICK)
    }

    /**
     * Reintentos escalonados tras una muerte no solicitada del servicio.
     * Cada uno ocupa una ranura distinta para que no se cancelen entre sí.
     */
    fun scheduleDeathRetries(context: Context) {
        scheduleAlarm(context, QUICK_RESTART_MS, SLOT_QUICK)
        scheduleAlarm(context, 30_000L, SLOT_RETRY_1)
        scheduleAlarm(context, 120_000L, SLOT_RETRY_2)
    }

    /**
     * Reintentos tras el arranque del equipo. Algunos TV Box tardan en
     * desbloquear, montar el almacén cifrado o permitir el primer plano; si el
     * primer intento del receptor falla, estos avisos recuperan el servicio sin
     * que el usuario abra nada.
     */
    fun scheduleBootRetries(context: Context) {
        scheduleAlarm(context, 8_000L, SLOT_BOOT_1)
        scheduleAlarm(context, 25_000L, SLOT_BOOT_2)
        scheduleAlarm(context, 75_000L, SLOT_BOOT_3)
    }

    fun scheduleAlarm(context: Context, delayMs: Long, slot: Int = SLOT_PERIODIC) {
        if (!isArmed(context)) return
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + delayMs.coerceAtLeast(1_000L)
        val pi = pending(context, slot)
        // setExactAndAllowWhileIdle es más preciso que setAndAllowWhileIdle y
        // despierta el equipo incluso en Doze. En Android 12+ el permiso de
        // alarmas exactas puede estar revocado: en ese caso se recurre a la
        // versión inexacta, que también atraviesa Doze.
        val exact = runCatching {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
            true
        }.getOrDefault(false)
        if (!exact) {
            runCatching { am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi) }
        }
    }

    fun scheduleJob(context: Context) {
        if (!isArmed(context)) return
        val js = context.getSystemService(JobScheduler::class.java) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= 24 && js.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, WatchdogJobService::class.java)
            )
                .setPersisted(true)
                .setPeriodic(JOB_INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .build()
            js.schedule(job)
        }
    }

    fun cancelJob(context: Context) {
        runCatching {
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
    }

    fun cancelAlarm(context: Context) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        for (slot in 0 until SLOT_COUNT) {
            runCatching { am.cancel(pending(context, slot)) }
        }
    }

    /** Llamado por la alarma periódica. */
    fun onAlarmFired(context: Context) {
        if (!isArmed(context)) return
        // Las alarmas setAndAllowWhileIdle son de un solo disparo: se reprograma.
        scheduleAlarm(context, ALARM_INTERVAL_MS)
        scheduleJob(context)
        if (!shouldRun(context)) return
        // ACTION_AUTOSTART sólo pide captura si de verdad no hay ninguna viva.
        AmbilightService.autostart(context)
    }

    private fun pending(context: Context, slot: Int): PendingIntent {
        val intent = Intent(context, WatchdogReceiver::class.java).setAction(ACTION_ALARM)
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_BASE + slot,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}

/**
 * JobScheduler persistente: el sistema lo conserva entre reinicios y lo
 * ejecuta aunque la app no se haya abierto.
 */
class WatchdogJobService : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        val context = applicationContext
        if (Watchdog.isArmed(context) && Watchdog.shouldRun(context)) {
            AmbilightService.autostart(context)
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}

/** Receptor de la alarma del vigilante. */
class WatchdogReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Watchdog.ACTION_ALARM) return
        Watchdog.onAlarmFired(context)
    }
}
