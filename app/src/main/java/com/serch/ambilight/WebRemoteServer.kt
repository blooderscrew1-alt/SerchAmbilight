package com.serch.ambilight

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.util.Collections

/**
 * Servidor HTTP mínimo (ServerSocket) que sirve el mando web y su API.
 * Pensado para una sola persona en la red local; no usa frameworks.
 */
class WebRemoteServer(
    private val port: Int,
    private val stateProvider: () -> String
) {

    @Volatile
    private var running = false
    private var server: ServerSocket? = null
    private var thread: Thread? = null

    fun start(): Boolean {
        if (running) return true
        return runCatching {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress(port))
            s.soTimeout = 800
            server = s
            running = true
            thread = Thread({ loop() }, "serch-web").apply {
                isDaemon = true
                start()
            }
            true
        }.getOrElse {
            running = false
            false
        }
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        server = null
        thread = null
    }

    private fun loop() {
        while (running) {
            val s = server ?: break
            val client = try {
                s.accept()
            } catch (_: java.net.SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                break
            }
            runCatching { handle(client) }
        }
    }

    private fun handle(client: java.net.Socket) {
        client.use { socket ->
            socket.soTimeout = 4000
            val input = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(input) ?: return
            // Consume cabeceras.
            var guard = 0
            while (guard++ < 64) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val target = parts[1]
            val uri = runCatching { URI(target) }.getOrNull()
            val path = uri?.path ?: "/"
            val query = parseQuery(uri?.rawQuery)

            val out = BufferedOutputStream(socket.getOutputStream())
            if (method == "OPTIONS") {
                writeResponse(out, 204, "text/plain", "")
                return
            }
            if (method != "GET" && method != "HEAD") {
                writeResponse(out, 405, "text/plain", "Método no permitido")
                return
            }

            when (path) {
                "/", "/index.html" -> writeResponse(out, 200, "text/html; charset=utf-8", RemotePage.HTML)
                "/api/state" -> writeResponse(out, 200, "application/json", stateProvider())
                "/api/cmd" -> {
                    val action = query["a"] ?: ""
                    val value = query["v"] ?: ""
                    if (action.isBlank()) {
                        writeResponse(out, 400, "application/json", "{\"ok\":false}")
                    } else {
                        RemoteBridge.dispatch(action, value)
                        writeResponse(out, 200, "application/json", "{\"ok\":true}")
                    }
                }
                "/manifest.webmanifest", "/manifest.json" ->
                    writeResponse(out, 200, "application/manifest+json; charset=utf-8", WebAssets.MANIFEST)
                "/icon.png", "/icon-512.png" ->
                    writeBinaryResponse(out, 200, "image/png", WebAssets.ICON_512_B64)
                "/icon-192.png" ->
                    writeBinaryResponse(out, 200, "image/png", WebAssets.ICON_192_B64)
                "/apple-touch-icon.png" ->
                    writeBinaryResponse(out, 200, "image/png", WebAssets.ICON_180_B64)
                "/favicon.ico" ->
                    writeBinaryResponse(out, 200, "image/png", WebAssets.ICON_192_B64)
                else -> writeResponse(out, 404, "text/plain; charset=utf-8", "No encontrado")
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
            if (sb.length > 8192) break
        }
        return sb.toString()
    }

    private fun parseQuery(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val map = HashMap<String, String>()
        for (pair in raw.split('&')) {
            val eq = pair.indexOf('=')
            val key = if (eq >= 0) pair.substring(0, eq) else pair
            val value = if (eq >= 0) pair.substring(eq + 1) else ""
            map[decode(key)] = decode(value)
        }
        return map
    }

    private fun decode(s: String): String =
        runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    private fun writeResponse(out: OutputStream, code: Int, type: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val reason = when (code) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            else -> "OK"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (code != 204) out.write(bytes)
        out.flush()
    }

    private fun writeBinaryResponse(out: OutputStream, code: Int, type: String, base64Body: String) {
        val bytes = Base64.decode(base64Body, Base64.DEFAULT)
        val reason = when (code) {
            200 -> "OK"; 204 -> "No Content"; 400 -> "Bad Request"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; else -> "OK"
        }
        val header = buildString {
            append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(type).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: public, max-age=86400\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(Charsets.US_ASCII))
        if (code != 204) out.write(bytes)
        out.flush()
    }

    companion object {
        fun localIpv4(): String {
            return runCatching {
                val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                for (nif in interfaces) {
                    if (!nif.isUp || nif.isLoopback) continue
                    for (addr in Collections.list(nif.inetAddresses)) {
                        if (addr is Inet4Address && addr.isSiteLocalAddress) {
                            return@runCatching addr.hostAddress ?: "127.0.0.1"
                        }
                    }
                }
                "127.0.0.1"
            }.getOrDefault("127.0.0.1")
        }
    }
}
