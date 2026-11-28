package com.serch.ambilight

import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Cliente del portal cautivo del ESP32 (192.168.4.1) para escanear redes,
 * guardar credenciales y consultar el estado.
 */
class WifiProvisioner(private val host: String = "192.168.4.1") {

    data class Network(val ssid: String, val rssi: Int, val channel: Int)
    data class Status(val connected: Boolean, val ip: String, val apIp: String, val fps: Int, val leds: Int)

    private val main = Handler(Looper.getMainLooper())

    fun scan(callback: (Result<List<Network>>) -> Unit) {
        Thread {
            var lastError: String? = null
            val deadline = System.currentTimeMillis() + 22_000
            while (System.currentTimeMillis() < deadline) {
                val result = runCatching { get("/scan") }
                if (result.isSuccess) {
                    val body = result.getOrThrow()
                    if (body.contains("\"running\"")) {
                        Thread.sleep(700)
                        continue
                    }
                    val parsed = runCatching { parseNetworks(body) }
                    if (parsed.isSuccess) {
                        post { callback(Result.success(parsed.getOrThrow())) }
                        return@Thread
                    }
                    lastError = parsed.exceptionOrNull()?.message
                } else {
                    lastError = result.exceptionOrNull()?.message
                }
                Thread.sleep(900)
            }
            val msg = lastError ?: "Sin respuesta del ESP32"
            post { callback(Result.failure(Exception(msg))) }
        }.apply { isDaemon = true }.start()
    }

    fun connect(ssid: String, pass: String, leds: Int, callback: (Result<Unit>) -> Unit) {
        Thread {
            val query = "ssid=" + enc(ssid) + "&pass=" + enc(pass) + "&leds=" + leds
            val result = runCatching { get("/connect?$query") }
            post {
                result.fold(
                    { callback(Result.success(Unit)) },
                    { callback(Result.failure(it)) }
                )
            }
        }.apply { isDaemon = true }.start()
    }

    fun forget(callback: (Result<Unit>) -> Unit) {
        Thread {
            val result = runCatching { get("/forget") }
            post {
                result.fold(
                    { callback(Result.success(Unit)) },
                    { callback(Result.failure(it)) }
                )
            }
        }.apply { isDaemon = true }.start()
    }

    fun status(callback: (Result<Status>) -> Unit) {
        Thread {
            val result = runCatching {
                val o = JSONObject(get("/status"))
                Status(
                    connected = o.optString("status") == "CONNECTED",
                    ip = o.optString("ip"),
                    apIp = o.optString("ap_ip"),
                    fps = o.optInt("fps"),
                    leds = o.optInt("leds")
                )
            }
            post { callback(result) }
        }.apply { isDaemon = true }.start()
    }

    private fun get(path: String): String {
        val url = URL("http://$host$path")
        val conn = url.openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = 4000
        conn.readTimeout = 9000
        conn.useCaches = false
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            if (code !in 200..299) throw Exception("HTTP $code")
            body
        } finally {
            conn.disconnect()
        }
    }

    private fun parseNetworks(body: String): List<Network> {
        val array = JSONArray(body)
        val list = ArrayList<Network>(array.length())
        for (i in 0 until array.length()) {
            val o = array.optJSONObject(i) ?: continue
            val ssid = o.optString("ssid")
            if (ssid.isBlank()) continue
            list += Network(ssid, o.optInt("rssi"), o.optInt("ch"))
        }
        list.sortByDescending { it.rssi }
        return list
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun post(block: () -> Unit) {
        main.post(block)
    }

    companion object {
        const val AP_SSID = "Ambilight_ESP32"
        const val AP_IP = "192.168.4.1"
        const val PORTAL_URL = "http://192.168.4.1/"
        const val AP_QR = "WIFI:T:nopass;S:Ambilight_ESP32;;"
    }
}
