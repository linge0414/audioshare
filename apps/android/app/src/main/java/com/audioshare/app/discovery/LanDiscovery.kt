package com.audioshare.app.discovery

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

data class DiscoveredPc(
    val hostName: String,
    val ip: String,
    val port: Int,
    val preset: String,
    val fingerprint: String,
)

object LanDiscovery {
    const val DISCOVERY_PORT = 19002
    private const val BEACON_PREFIX = "ASDISC1\n"
    private val PROBE_BYTES = "ASDISCQ".toByteArray(Charsets.US_ASCII)

    /**
     * Broadcasts a LAN discovery probe on UDP 19002 and listens briefly for active
     * AudioShare PC hosts announcing themselves. Contains no secrets or keys.
     */
    suspend fun discover(timeoutMs: Long = 2200L): List<DiscoveredPc> =
        withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, DiscoveredPc>()
            val sock = runCatching {
                DatagramSocket(DISCOVERY_PORT).apply {
                    reuseAddress = true
                    broadcast = true
                }
            }.getOrElse {
                runCatching {
                    DatagramSocket(0).apply { broadcast = true }
                }.getOrNull() ?: return@withContext emptyList()
            }

            sock.use { s ->
                s.soTimeout = 350
                sendProbes(s)
                val buf = ByteArray(2048)
                val pkt = DatagramPacket(buf, buf.size)
                val deadline = System.currentTimeMillis() + timeoutMs
                var sentSecondProbe = false

                while (System.currentTimeMillis() < deadline) {
                    if (!sentSecondProbe && deadline - System.currentTimeMillis() < timeoutMs / 2) {
                        sentSecondProbe = true
                        sendProbes(s)
                    }
                    try {
                        pkt.length = buf.size
                        s.receive(pkt)
                        val raw = String(buf, 0, pkt.length, Charsets.UTF_8)
                        if (!raw.startsWith(BEACON_PREFIX)) continue
                        val obj = runCatching {
                            JSONObject(raw.removePrefix(BEACON_PREFIX))
                        }.getOrNull() ?: continue
                        val ip = pkt.address?.hostAddress ?: continue
                        val port = obj.optInt("port", 19000)
                        if (port !in 1..65535) continue
                        val key = "$ip:$port"
                        found[key] = DiscoveredPc(
                            hostName = obj.optString("host_name", ip),
                            ip = ip,
                            port = port,
                            preset = obj.optString("preset", "balanced"),
                            fingerprint = obj.optString("fingerprint", ""),
                        )
                    } catch (_: SocketTimeoutException) {
                        // continue listening until deadline
                    } catch (_: Exception) {
                        break
                    }
                }
            }
            found.values.toList()
        }

    private fun sendProbes(sock: DatagramSocket) {
        val targets = linkedSetOf<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val bcast = ia.broadcast
                    if (bcast is Inet4Address) {
                        targets.add(bcast)
                    }
                }
            }
        }
        for (addr in targets) {
            runCatching {
                sock.send(DatagramPacket(PROBE_BYTES, PROBE_BYTES.size, addr, DISCOVERY_PORT))
            }
        }
    }
}
