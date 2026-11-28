package com.serch.ambilight

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL

/**
 * Comprueba GitHub buscando una versión nueva del APK. No descarga en
 * segundo plano: avisa y abre el enlace directo de GitHub en el navegador,
 * para que el usuario confirme la instalación con el gestor de paquetes.
 */
object UpdateChecker {
    private const val TAG = "UpdateChecker"
    private const val CHECK_URL =
        "https://raw.githubusercontent.com/blooderscrew1-alt/SerchAmbilight/main/update.json"
    private const val CHANNEL = "serch_updates"
    private const val NOTIFICATION_ID = 77
    private const val PREFS = "serch_updates"
    private const val K_LAST_CHECK = "lastCheck"
    private const val K_AVAILABLE = "available"
    private const val K_VERSION = "version"
    private const val K_URL = "url"
    private const val K_NOTES = "notes"
    private const val K_NOTIFIED = "notified"
    private const val INTERVAL_MS = 6L * 60 * 60 * 1000

    data class Info(val version: String, val url: String, val notes: String)

    /** Datos de la última actualización detectada, o null si no hay ninguna. */
    fun available(context: Context): Info? {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!p.getBoolean(K_AVAILABLE, false)) return null
        val url = p.getString(K_URL, "").orEmpty()
        if (!isGithubUrl(url)) return null
        return Info(
            p.getString(K_VERSION, "").orEmpty(),
            url,
            p.getString(K_NOTES, "").orEmpty()
        )
    }

    /** Abre el APK directamente desde GitHub. */
    fun open(context: Context) {
        val info = available(context) ?: return
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(info.url))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** Consulta GitHub como máximo cada 6 horas (o siempre que force = true). */
    fun maybeCheck(context: Context, force: Boolean = false) {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - p.getLong(K_LAST_CHECK, 0L) < INTERVAL_MS) return
        p.edit().putLong(K_LAST_CHECK, now).apply()

        Thread({
            val raw = runCatching {
                val conn = URL(CHECK_URL).openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                conn.readTimeout = 6000
                conn.useCaches = false
                conn.setRequestProperty("User-Agent", "SerchAmbilight/${BuildConfig.VERSION_CODE}")
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    conn.inputStream.bufferedReader().use { it.readText() }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull() ?: return@Thread

            val code = Regex(""""versionCode"\s*:\s*(\d+)""")
                .find(raw)?.groupValues?.get(1)?.toIntOrNull() ?: return@Thread
            if (code <= BuildConfig.VERSION_CODE) {
                p.edit().putBoolean(K_AVAILABLE, false).apply()
                return@Thread
            }
            val version = Regex(""""versionName"\s*:\s*"([^"]+)"""")
                .find(raw)?.groupValues?.get(1) ?: "v$code"
            val url = Regex(""""url"\s*:\s*"([^"]+)"""")
                .find(raw)?.groupValues?.get(1).orEmpty()
            if (!isGithubUrl(url)) return@Thread
            val notes = Regex(""""notes"\s*:\s*"([^"]+)"""")
                .find(raw)?.groupValues?.get(1) ?: ""

            p.edit()
                .putBoolean(K_AVAILABLE, true)
                .putString(K_VERSION, version)
                .putString(K_URL, url)
                .putString(K_NOTES, notes)
                .apply()

            if (p.getString(K_NOTIFIED, "") != code.toString()) {
                p.edit().putString(K_NOTIFIED, code.toString()).apply()
                notify(context, Info(version, url, notes))
            }
            Log.i(TAG, "Actualización $version disponible en $url")
        }, "serch-update-check").apply { isDaemon = true }.start()
    }

    private fun isGithubUrl(url: String): Boolean =
        url.startsWith("https://github.com/") ||
            url.startsWith("https://raw.githubusercontent.com/")

    private fun notify(context: Context, info: Info) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Actualizaciones", NotificationManager.IMPORTANCE_DEFAULT)
            )
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(info.url))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_IMMUTABLE else 0
        val pending = PendingIntent.getActivity(context, NOTIFICATION_ID, intent, flags)
        val text = info.notes.ifBlank { "Toca para descargar el APK desde GitHub" }

        @Suppress("DEPRECATION")
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(context, CHANNEL)
        } else {
            Notification.Builder(context)
        }
        val notification = builder
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Actualización disponible: ${info.version}")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }
}
