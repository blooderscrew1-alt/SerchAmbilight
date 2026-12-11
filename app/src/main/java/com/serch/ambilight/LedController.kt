package com.serch.ambilight

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Envía tramas V2 fragmentadas y comandos de texto al firmware Serch LED.
 *
 * Trama V2:
 *   AA 55 02 00 | total BE16 | offset BE16 | count BE16 | last u8 | RGB...
 *
 * El firmware escribe los bytes tal cual en los campos CRGB y FastLED aplica su
 * propio COLOR_ORDER (GRB en el firmware de referencia), así que [order] es una
 * compensación opcional: "RGB" no toca nada y es lo correcto para una tira
 * WS2812B estándar. Los demás valores intercambian canales para corregir tiras
 * cuyo orden físico no coincide con el compilado en el ESP32.
 */
class LedController {

    private val lock = Any()
    private var socket: DatagramSocket? = null
    private var address: InetAddress? = null
    private var port: Int = 4210

    private var order: String = "RGB"
    private var gamma: Float = 0f
    private var gainR: Int = 100
    private var gainG: Int = 100
    private var gainB: Int = 100
    private var lutR: ByteArray = identity()
    private var lutG: ByteArray = identity()
    private var lutB: ByteArray = identity()
    private val packet = ByteArray(HEADER + CHUNK * 3)
    private val sendDatagram = DatagramPacket(packet, HEADER)

    @Volatile
    var lastSendMs: Long = 0L
        private set

    @Volatile
    var sentPackets: Int = 0
        private set

    fun configure(cfg: AmbilightConfig) {
        synchronized(lock) {
            port = cfg.devicePort
            val ip = cfg.validIp
            address = if (ip.isEmpty()) null else runCatching { InetAddress.getByName(ip) }.getOrNull()
            order = cfg.colorOrder
            if (cfg.gamma != gamma || cfg.gainR != gainR || cfg.gainG != gainG || cfg.gainB != gainB) {
                gamma = cfg.gamma
                gainR = cfg.gainR.coerceIn(50, 150)
                gainG = cfg.gainG.coerceIn(50, 150)
                gainB = cfg.gainB.coerceIn(50, 150)
                rebuildLuts()
            }
            if (socket == null) {
                socket = runCatching {
                    DatagramSocket().apply { broadcast = true }
                }.getOrNull()
            }
        }
    }

    fun isReady(): Boolean = address != null && socket != null

    fun sendFrame(colors: IntArray) {
        val total = colors.size.coerceAtMost(1500)
        if (total <= 0) return
        synchronized(lock) {
            val addr = address ?: return
            val sock = socket ?: return
            var offset = 0
            while (offset < total) {
                val count = minOf(CHUNK, total - offset)
                packet[0] = 0xAA.toByte()
                packet[1] = 0x55.toByte()
                packet[2] = 0x02
                packet[3] = 0x00
                putShort(packet, 4, total)
                putShort(packet, 6, offset)
                putShort(packet, 8, count)
                packet[10] = if (offset + count >= total) 1 else 0

                var p = HEADER
                for (i in offset until offset + count) {
                    val c = colors[i]
                    val r = lutR[(c ushr 16) and 0xFF]
                    val g = lutG[(c ushr 8) and 0xFF]
                    val b = lutB[c and 0xFF]
                    when (order) {
                        "RBG" -> { packet[p] = r; packet[p + 1] = b; packet[p + 2] = g }
                        "GRB" -> { packet[p] = g; packet[p + 1] = r; packet[p + 2] = b }
                        "GBR" -> { packet[p] = g; packet[p + 1] = b; packet[p + 2] = r }
                        "BRG" -> { packet[p] = b; packet[p + 1] = r; packet[p + 2] = g }
                        "BGR" -> { packet[p] = b; packet[p + 1] = g; packet[p + 2] = r }
                        else -> { packet[p] = r; packet[p + 1] = g; packet[p + 2] = b }
                    }
                    p += 3
                }
                runCatching {
                    sendDatagram.setData(packet, 0, HEADER + count * 3)
                    sendDatagram.address = addr
                    sendDatagram.port = port
                    sock.send(sendDatagram)
                    lastSendMs = System.currentTimeMillis()
                    sentPackets++
                }
                offset += count
            }
        }
    }

    fun sendCommand(command: String) {
        synchronized(lock) {
            val addr = address ?: return
            val sock = socket ?: return
            val data = command.toByteArray(Charsets.UTF_8)
            runCatching {
                sock.send(DatagramPacket(data, data.size, addr, port))
                RuntimeState.lastCommand = command
                if (BuildConfig.DEBUG) {
                    android.util.Log.i("SerchCmd", "UDP -> ${addr.hostAddress}:$port : $command")
                }
                lastSendMs = System.currentTimeMillis()
            }
        }
    }

    fun sendRaw(data: ByteArray, target: InetAddress, targetPort: Int) {
        synchronized(lock) {
            val sock = socket ?: return
            runCatching { sock.send(DatagramPacket(data, data.size, target, targetPort)) }
        }
    }

    fun close() {
        synchronized(lock) {
            runCatching { socket?.close() }
            socket = null
            address = null
        }
    }

    private fun rebuildLuts() {
        val g = gamma.coerceIn(1f, 3.2f)
        for (i in 0..255) {
            val base = Math.pow(i / 255.0, g.toDouble())
            lutR[i] = ((base * 255.0 * gainR / 100.0).toInt()).coerceIn(0, 255).toByte()
            lutG[i] = ((base * 255.0 * gainG / 100.0).toInt()).coerceIn(0, 255).toByte()
            lutB[i] = ((base * 255.0 * gainB / 100.0).toInt()).coerceIn(0, 255).toByte()
        }
    }

    private fun identity(): ByteArray = ByteArray(256) { it.toByte() }

    private fun putShort(buf: ByteArray, at: Int, value: Int) {
        buf[at] = ((value ushr 8) and 0xFF).toByte()
        buf[at + 1] = (value and 0xFF).toByte()
    }

    companion object {
        const val CHUNK = 480
        const val HEADER = 11
    }
}
