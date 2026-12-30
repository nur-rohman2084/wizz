package com.wizlocal.control

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

data class BulbStatus(
    val ip: String,
    val online: Boolean,
    val state: Boolean = false,
    val dimming: Int = 100,
    val temp: Int = 4000,
    val rssi: Int = 0
)

object WizUdpClient {
    private const val WIZ_PORT = 38899
    private const val TARGET_MAC = "444f8ec05cf2"
    private const val GET_PILOT = """{"method":"getPilot","params":{}}"""

    fun sendOnce(ip: String, jsonPayload: String, timeoutMs: Int = 1000): String? {
        var socket: DatagramSocket? = null
        return try {
            socket = DatagramSocket()
            socket.soTimeout = timeoutMs
            val data = jsonPayload.toByteArray(Charsets.UTF_8)
            val addr = InetAddress.getByName(ip)
            socket.send(DatagramPacket(data, data.size, addr, WIZ_PORT))

            val buf = ByteArray(1024)
            val recv = DatagramPacket(buf, buf.size)
            socket.receive(recv)
            String(recv.data, 0, recv.length, Charsets.UTF_8)
        } catch (_: Exception) {
            null
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
    }

    fun sendWithRetry(ip: String, jsonPayload: String): String? {
        repeat(3) {
            val res = sendOnce(ip, jsonPayload, 1000)
            if (res != null) return res
        }
        return null
    }

    fun parseStatus(ip: String, rawJson: String): BulbStatus {
        return try {
            val root = JSONObject(rawJson)
            val res = root.optJSONObject("result") ?: return BulbStatus(ip, true)
            BulbStatus(
                ip = ip,
                online = true,
                state = res.optBoolean("state", false),
                dimming = res.optInt("dimming", 100),
                temp = res.optInt("temp", 4000),
                rssi = res.optInt("rssi", 0)
            )
        } catch (_: Exception) {
            BulbStatus(ip, true)
        }
    }

    fun discoverBulb(savedIp: String?): BulbStatus? {
        if (!savedIp.isNullOrBlank()) {
            val reply = sendWithRetry(savedIp, GET_PILOT)
            if (reply != null && reply.contains(TARGET_MAC, ignoreCase = true)) {
                return parseStatus(savedIp, reply)
            }
        }

        val prefix = detectSubnetPrefix() ?: "192.168.1"
        val found = AtomicReference<BulbStatus?>(null)
        val pool = Executors.newFixedThreadPool(32)

        // Broadcast terlebih dahulu
        pool.submit {
            var sock: DatagramSocket? = null
            try {
                sock = DatagramSocket()
                sock.broadcast = true
                sock.soTimeout = 1000
                val data = GET_PILOT.toByteArray(Charsets.UTF_8)
                sock.send(DatagramPacket(data, data.size, InetAddress.getByName("255.255.255.255"), WIZ_PORT))
                val buf = ByteArray(1024)
                val recv = DatagramPacket(buf, buf.size)
                sock.receive(recv)
                val text = String(recv.data, 0, recv.length, Charsets.UTF_8)
                if (text.contains(TARGET_MAC, ignoreCase = true)) {
                    found.compareAndSet(null, parseStatus(recv.address.hostAddress ?: "", text))
                }
            } catch (_: Exception) {
            } finally {
                try { sock?.close() } catch (_: Exception) {}
            }
        }

        // Sweep subnet /24 paralel
        for (i in 1..254) {
            val candidate = "$prefix.$i"
            pool.submit {
                if (found.get() != null) return@submit
                val reply = sendOnce(candidate, GET_PILOT, 700)
                if (reply != null && reply.contains(TARGET_MAC, ignoreCase = true)) {
                    found.compareAndSet(null, parseStatus(candidate, reply))
                }
            }
        }

        pool.shutdown()
        pool.awaitTermination(3, TimeUnit.SECONDS)
        return found.get()
    }

    private fun detectSubnetPrefix(): String? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && addr.isSiteLocalAddress) {
                        val parts = addr.hostAddress?.split(".") ?: continue
                        if (parts.size == 4) return "${parts[0]}.${parts[1]}.${parts[2]}"
                    }
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }
}
