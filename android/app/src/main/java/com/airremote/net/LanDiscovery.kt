package com.airremote.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * Discovers AirRemote Windows receivers on the local network via UDP broadcast (port 27182).
 */
object LanDiscovery {
    suspend fun discover(
        udpPort: Int = Protocol.DEFAULT_UDP_PORT,
        timeoutMs: Int = 1500,
    ): List<DiscoveredHost> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, DiscoveredHost>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 300
            }

            val payload = Protocol.DISCOVER_MAGIC.toByteArray(Charsets.UTF_8)
            val targets = collectBroadcastAddresses()
            for (addr in targets) {
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, addr, udpPort))
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            val buffer = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val senderIp = packet.address?.hostAddress ?: ""
                    val host = Protocol.parseDiscoveryResponse(text, senderIp)
                    if (host != null) {
                        found["${host.primaryIp}:${host.wsPort}"] = host
                    }
                } catch (_: SocketTimeoutException) {
                    // Continue until overall deadline
                }
            }
        } catch (_: Exception) {
            // Return whatever was discovered
        } finally {
            runCatching { socket?.close() }
        }
        found.values.toList()
    }

    private fun collectBroadcastAddresses(): List<InetAddress> {
        val result = LinkedHashSet<InetAddress>()
        runCatching { result.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces != null && interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ifAddr in nif.interfaceAddresses) {
                    if (ifAddr.address is Inet4Address && ifAddr.broadcast != null) {
                        result.add(ifAddr.broadcast)
                    }
                }
            }
        }
        return result.toList()
    }
}
