package com.airremote.net

import android.content.Context
import android.net.wifi.WifiManager
import com.airremote.model.DiscoveredHost
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * UDP LAN discovery is strictly address discovery only.
 * Host TLS identity is NEVER trusted from UDP and must always be verified via TLS + out-of-band confirmation.
 */
object LanDiscovery {
    const val UDP_PORT = 27182
    private val DISCOVER_BYTES = "AIR_REMOTE_DISCOVER".toByteArray(Charsets.UTF_8)

    fun parseDiscoveryResponse(jsonStr: String, senderIp: String): DiscoveredHost? {
        return try {
            val obj = JSONObject(jsonStr)
            if (obj.optString("service") != "air-remote") return null
            val name = obj.optString("name").ifBlank { senderIp }
            val hostId = obj.optString("hostId").ifBlank { name }
            val wsPort = obj.optInt("wsPort", 27183)
            val protocolVersion = obj.optInt("protocolVersion", 0)
            val tls = obj.optBoolean("tls", false)
            val serverVersion = obj.optString("serverVersion", "")
            val ips = mutableListOf<String>()
            val arr = obj.optJSONArray("ips")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val ip = arr.optString(i).trim()
                    if (ip.isNotEmpty() && !ips.contains(ip)) ips.add(ip)
                }
            }
            if (senderIp.isNotBlank() && !ips.contains(senderIp)) {
                ips.add(0, senderIp)
            }
            if (ips.isEmpty()) return null
            DiscoveredHost(
                hostId = hostId,
                name = name,
                ips = ips,
                wsPort = wsPort,
                protocolVersion = protocolVersion,
                tls = tls,
                serverVersion = serverVersion,
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val targets = linkedSetOf<InetAddress>()
        try {
            targets.add(InetAddress.getByName("255.255.255.255"))
        } catch (_: Exception) {}

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return targets.toList()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    val bcast = ia.broadcast
                    if (addr is Inet4Address && bcast != null) {
                        targets.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {}

        return targets.toList()
    }

    /**
     * Broadcasts discovery packets over both global and subnet-directed addresses while
     * holding WifiManager.MulticastLock for Xiaomi/OPPO/Huawei/Pixel compatibility.
     */
    suspend fun scanOnce(context: Context, timeoutMs: Long = 1800L): List<DiscoveredHost> =
        withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, DiscoveredHost>()
            val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = try {
                wifi?.createMulticastLock("AirRemoteDiscovery")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
                null
            }

            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket().apply {
                    broadcast = true
                    soTimeout = 300
                }
                val targets = collectBroadcastAddresses()
                fun sendProbes() {
                    for (addr in targets) {
                        try {
                            val packet = DatagramPacket(
                                DISCOVER_BYTES,
                                DISCOVER_BYTES.size,
                                addr,
                                UDP_PORT,
                            )
                            socket.send(packet)
                        } catch (_: Exception) {}
                    }
                }

                sendProbes()
                val start = System.currentTimeMillis()
                var sentSecond = false
                val buf = ByteArray(4096)

                while (System.currentTimeMillis() - start < timeoutMs) {
                    if (!sentSecond && System.currentTimeMillis() - start > 650L) {
                        sendProbes()
                        sentSecond = true
                    }
                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        socket.receive(resp)
                        val body = String(resp.data, 0, resp.length, Charsets.UTF_8)
                        val senderIp = resp.address?.hostAddress.orEmpty()
                        val host = parseDiscoveryResponse(body, senderIp)
                        if (host != null) {
                            found[host.hostId] = host
                        }
                    } catch (_: SocketTimeoutException) {
                        // continue until total timeout
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { socket?.close() } catch (_: Exception) {}
                try {
                    if (lock?.isHeld == true) lock.release()
                } catch (_: Exception) {}
            }

            found.values.toList()
        }
}
