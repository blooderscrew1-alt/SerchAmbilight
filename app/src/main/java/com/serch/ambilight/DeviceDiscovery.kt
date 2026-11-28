package com.serch.ambilight

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface

/**
 * Descubre los ESP32 enviando DISCOVER por broadcast al puerto 4210 y leyendo
 * las respuestas STATE/BEACON del firmware.
 *
 * Antes se elegía la primera respuesta: con dos ESP32 en la casa eso podía
 * emparejar cada TV con la tira contraria. Ahora se recogen todas las respuestas
 * de la ventana de descubrimiento y la app elige la que tiene el ID guardado
 * (último ESP32 usado). Si no hay vinculación, sólo se elige automáticamente
 * cuando responde un único dispositivo; con varios se muestra la lista.
 */
class DeviceDiscovery(
    private val onDevices: (List<Device>) -> Unit,
    private val onFinished: () -> Unit = {},
    private val preferredId: String = "",
    private val preferredIp: String = ""
) {

    data class Device(
        val ip: String,
        val leds: Int,
        val mode: String,
        val fps: Int,
        val brightness: Int,
        val speed: Int,
        val power: Boolean,
        /** ID único del firmware (efuse). Vacío en firmwares anteriores. */
        val id: String = "",
        /** Nombre amigable configurado en el portal Wi-Fi del ESP32. */
        val name: String = ""
    ) {
        /** Clave para deduplicar: el ID cuando existe, si no la IP. */
        val key: String get() = id.ifBlank { ip }

        val displayName: String
            get() = name.replace('_', ' ').trim().ifBlank {
                if (id.isBlank()) "ESP32 $ip" else "ESP32 ${id.take(6)}"
            }

        val label: String
            get() = buildString {
                append(displayName).append(" · ").append(ip)
                if (leds > 0) append(" · ").append(leds).append(" LEDs")
                if (id.isNotBlank()) append(" · #").append(id.take(6))
            }
    }

    @Volatile
    private var running = false
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    fun start() {
        if (running) return
        running = true
        thread = Thread({ run() }, "serch-discovery").apply {
            isDaemon = true
            start()
        }
    }

    fun cancel() {
        running = false
        runCatching { socket?.close() }
        socket = null
    }

    private fun run() {
        val sock = runCatching {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(0))
                soTimeout = 350
            }
        }.getOrNull()
        if (sock == null) {
            running = false
            runCatching { onDevices(emptyList()) }
            runCatching { onFinished() }
            return
        }
        socket = sock
        val found = LinkedHashMap<String, Device>()
        try {
            val payload = "DISCOVER".toByteArray(Charsets.US_ASCII)
            val targets = buildList {
                add(InetAddress.getByName("255.255.255.255"))
                add(InetAddress.getByName("192.168.4.1"))
                localBroadcasts().forEach { add(it) }
            }.distinct()

            for (target in targets) {
                runCatching {
                    sock.send(DatagramPacket(payload, payload.size, target, PORT))
                }
            }

            val deadline = System.currentTimeMillis() + 2600
            val buf = ByteArray(1024)
            while (running && System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buf, buf.size)
                try {
                    sock.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
                val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                if (!isState(text)) continue
                val device = toDevice(parse(text), packet.address?.hostAddress) ?: continue
                found[device.key] = device

                // Si aparece el dispositivo vinculado no hace falta esperar al
                // resto: es el único al que la app va a conectarse.
                if (matchesPreferred(device)) break
            }
        } finally {
            val wasRunning = running
            running = false
            runCatching { sock.close() }
            socket = null
            if (wasRunning) runCatching { onDevices(found.values.toList()) }
            runCatching { onFinished() }
        }
    }

    private fun matchesPreferred(device: Device): Boolean {
        val id = preferredId.trim()
        if (id.isNotBlank() && device.id.equals(id, true)) return true
        val ip = preferredIp.trim()
        return ip.isNotBlank() && device.ip == ip &&
            (id.isBlank() || device.id.isBlank() || device.id.equals(id, true))
    }

    private fun localBroadcasts(): List<InetAddress> {
        val out = ArrayList<InetAddress>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.interfaceAddresses) {
                    val broadcast = addr.broadcast ?: continue
                    if (broadcast is Inet4Address) out += broadcast
                }
            }
        }
        return out
    }

    companion object {
        const val PORT = 4210

        /**
         * Consulta directa (unicast) a una IP concreta. Comprueba que en la IP
         * guardada sigue estando el último ESP32 vinculado antes de enviar
         * fotogramas o comandos.
         */
        fun probe(ip: String, port: Int = PORT, timeoutMs: Int = 800): Device? {
            val addr = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return null
            val sock = runCatching {
                DatagramSocket().apply { soTimeout = timeoutMs }
            }.getOrNull() ?: return null
            try {
                val payload = "GET_STATE".toByteArray(Charsets.US_ASCII)
                sock.send(DatagramPacket(payload, payload.size, addr, port))
                val deadline = System.currentTimeMillis() + timeoutMs.toLong()
                val buf = ByteArray(1024)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(packet)
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    } catch (_: Exception) {
                        break
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                    if (!isState(text)) continue
                    val device = toDevice(parse(text), packet.address?.hostAddress) ?: continue
                    if (device.ip == ip || packet.address?.hostAddress == ip) return device
                }
                return null
            } finally {
                runCatching { sock.close() }
            }
        }

        private fun isState(text: String): Boolean =
            text.startsWith("STATE") || text.startsWith("BEACON")

        private fun toDevice(map: Map<String, String>, fallbackIp: String?): Device? {
            val ip = map["ip"]?.takeIf { it.isNotBlank() && it != "0.0.0.0" }
                ?: fallbackIp
            if (ip.isNullOrBlank()) return null
            return Device(
                ip = ip,
                leds = map["leds"]?.toIntOrNull() ?: 0,
                mode = map["mode"] ?: "",
                fps = map["fps"]?.toIntOrNull() ?: 0,
                brightness = map["brightness"]?.toIntOrNull() ?: -1,
                speed = map["speed"]?.toIntOrNull() ?: -1,
                power = map["power"]?.equals("true", true) ?: true,
                id = map["id"]?.trim().orEmpty(),
                name = map["name"]?.trim().orEmpty()
            )
        }

        private fun parse(text: String): Map<String, String> {
            val map = HashMap<String, String>()
            for (part in text.split(' ')) {
                val eq = part.indexOf('=')
                if (eq > 0) map[part.substring(0, eq)] = part.substring(eq + 1)
            }
            return map
        }

        /**
         * Devuelve el dispositivo vinculado (último usado) dentro de la lista de
         * respuestas. Nunca elige otro distinto de forma silenciosa.
         */
        fun selectBound(devices: List<Device>, cfg: AmbilightConfig): Device? {
            val id = cfg.deviceId.trim()
            if (id.isNotBlank()) {
                devices.firstOrNull { it.id.equals(id, true) }?.let { return it }
            }
            val ip = cfg.deviceIp.trim()
            if (ip.isNotBlank()) {
                devices.firstOrNull { d ->
                    d.ip == ip && (
                        cfg.deviceId.isBlank() ||
                            d.id.isBlank() ||
                            d.id.equals(cfg.deviceId, true)
                        )
                }?.let { return it }
            }
            return null
        }
    }
}
