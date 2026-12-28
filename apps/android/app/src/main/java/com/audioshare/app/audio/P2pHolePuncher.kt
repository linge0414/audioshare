package com.audioshare.app.audio

import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Lightweight STUN + UDP hole-punch helper for Milestone 5.
 * Runs alongside an active Relay WSS session and seamlessly upgrades audio to direct UDP
 * when NAT traversal succeeds, falling back automatically if UDP goes quiet.
 */
class P2pHolePuncher(
    private val onAudioFrame: (ByteArray, Int) -> Boolean,
    private val onP2pStateChanged: (Boolean) -> Unit,
) {
    companion object {
        private val PING_MAGIC = "ASP2PPNG".toByteArray(Charsets.US_ASCII)
        private val PONG_MAGIC = "ASP2PPON".toByteArray(Charsets.US_ASCII)
        private val RTT_PING = "ASRTTPNG".toByteArray(Charsets.US_ASCII)
        private val RTT_PONG = "ASRTTPON".toByteArray(Charsets.US_ASCII)
        private const val CTRL_LEN = 16
        private const val STUN_MAGIC_COOKIE = 0x2112A442
        private val STUN_SERVERS = listOf(
            "stun.miwifi.com" to 3478,
            "stun.cloudflare.com" to 3478,
            "stun.l.google.com" to 19302,
        )
    }

    private val rng = SecureRandom()
    private val token: ByteArray = ByteArray(8).also { rng.nextBytes(it) }
    val tokenHex: String = token.joinToString("") { "%02x".format(it) }

    private var socket: DatagramSocket? = null
    private val running = AtomicBoolean(false)
    private val p2pVerified = AtomicBoolean(false)
    private val lastAudioAtMs = AtomicLong(0)
    private val reportedActive = AtomicBoolean(false)

    private val remoteCandidates = CopyOnWriteArrayList<InetSocketAddress>()
    @Volatile private var verifiedPeer: InetSocketAddress? = null

    // Keep NAT pings backward-compatible. Only timestamped replies from the
    // active audio endpoint can produce an RTT sample.
    private val pendingProbe = AtomicLong(0)
    private data class Sample(val peer: InetSocketAddress, val at: Long, val rtt: Int)
    @Volatile private var sample: Sample? = null
    @Volatile private var audioPeer: InetSocketAddress? = null

    fun recentRttMs(now: Long): Int? = sample?.takeIf {
        isAudioActive() && it.peer == audioPeer && now - it.at in 0L..9000L
    }?.rtt

    private var recvThread: Thread? = null
    private var punchThread: Thread? = null

    /** True if direct P2P UDP audio frames arrived within the last 4 seconds. */
    fun isAudioActive(): Boolean {
        val last = lastAudioAtMs.get()
        return last > 0L && (android.os.SystemClock.elapsedRealtime() - last) < 4000L
    }

    /** Sends an already E2EE-sealed reverse-mic packet directly over the verified P2P UDP hole. */
    fun sendRawPacket(bytes: ByteArray): Boolean {
        if (!running.get() || !p2pVerified.get() || !isAudioActive()) return false
        val sock = socket ?: return false
        val peer = verifiedPeer ?: return false
        if (sock.isClosed) return false
        return runCatching {
            sock.send(DatagramPacket(bytes, bytes.size, peer))
            true
        }.getOrDefault(false)
    }

    /** Opens local UDP socket, queries STUN, and returns `ControlMessage::P2pOffer` JSON. */
    fun startAndBuildOffer(): JSONObject {
        val sock = DatagramSocket(0)
        socket = sock
        running.set(true)

        val candidatesArr = JSONArray()

        // 1. Discover public NAT-mapped ServerReflexive candidate via STUN.
        val srflx = discoverStun(sock)
        if (srflx != null) {
            candidatesArr.put(JSONObject().apply {
                put("addr", "${srflx.address.hostAddress}:${srflx.port}")
                put("kind", "server_reflexive")
            })
        }

        // 2. Gather local IPv4 Host candidates (useful if phone & PC are behind same router/VPN).
        for (ip in localIpv4Addresses()) {
            candidatesArr.put(JSONObject().apply {
                put("addr", "$ip:${sock.localPort}")
                put("kind", "host")
            })
        }

        // Start receiving loop AFTER STUN finishes so it owns `sock.receive()`.
        startRecvLoop(sock)

        val signal = JSONObject().apply {
            put("token_hex", tokenHex)
            put("candidates", candidatesArr)
        }
        return JSONObject().apply {
            put("type", "p2p_offer")
            put("sdp_or_quic_params", signal.toString())
        }
    }

    /** Processes host `P2pAnswer` JSON and begins asynchronous UDP hole-punch bursts. */
    fun handleAnswer(answerPayload: JSONObject) {
        val raw = answerPayload.optString("sdp_or_quic_params", "")
        if (raw.isEmpty()) return
        runCatching {
            val signal = JSONObject(raw)
            val arr = signal.optJSONArray("candidates") ?: return
            remoteCandidates.clear()
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                val addrStr = item.optString("addr", "")
                val colon = addrStr.lastIndexOf(':')
                if (colon > 0) {
                    val host = addrStr.substring(0, colon)
                    val port = addrStr.substring(colon + 1).toIntOrNull() ?: continue
                    if (port in 1..65535) {
                        remoteCandidates.add(InetSocketAddress(host, port))
                    }
                }
            }
            if (remoteCandidates.isNotEmpty()) {
                startPunchAndKeepaliveLoop()
            }
        }
    }

    fun close() {
        running.set(false)
        p2pVerified.set(false)
        reportedActive.set(false)
        runCatching { recvThread?.interrupt() }
        runCatching { punchThread?.interrupt() }
        runCatching { socket?.close() }
        socket = null
    }

    private fun startRecvLoop(sock: DatagramSocket) {
        recvThread = Thread({
            sock.soTimeout = 1000
            val buf = ByteArray(8192)
            val pkt = DatagramPacket(buf, buf.size)
            while (running.get() && !sock.isClosed) {
                try {
                    if (reportedActive.get() && !isAudioActive()) {
                        if (reportedActive.compareAndSet(true, false)) {
                            sample = null
                            pendingProbe.set(0)
                            audioPeer = null
                            onP2pStateChanged(false)
                        }
                    }
                    pkt.length = buf.size
                    sock.receive(pkt)
                    val len = pkt.length
                    if (len == 24 && startsWith(buf, RTT_PONG) && matchesToken(buf)) {
                        val peer = InetSocketAddress(pkt.address, pkt.port)
                        val sent = ByteBuffer.wrap(buf).getLong(16)
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (peer == audioPeer && sent > 0 && now - sent in 0L..2999L &&
                            pendingProbe.compareAndSet(sent, 0L)) {
                            sample = Sample(peer, now, (now - sent).toInt())
                        }
                        continue
                    }
                    if (len == CTRL_LEN && startsWith(buf, PING_MAGIC) && matchesToken(buf)) {
                        val peer = InetSocketAddress(pkt.address, pkt.port)
                        verifiedPeer = peer
                        p2pVerified.set(true)
                        val pong = buildCtrl(PONG_MAGIC)
                        runCatching { sock.send(DatagramPacket(pong, pong.size, pkt.address, pkt.port)) }
                        continue
                    }
                    if (len == CTRL_LEN && startsWith(buf, PONG_MAGIC) && matchesToken(buf)) {
                        verifiedPeer = InetSocketAddress(pkt.address, pkt.port)
                        p2pVerified.set(true)
                        continue
                    }
                    // AudioFrame wire packets start with version byte 0x01.
                    if (len >= 20 && buf[0].toInt() == 1 && onAudioFrame(buf, len)) {
                        verifiedPeer = InetSocketAddress(pkt.address, pkt.port)
                        p2pVerified.set(true)
                        audioPeer = verifiedPeer
                        lastAudioAtMs.set(android.os.SystemClock.elapsedRealtime())
                        if (reportedActive.compareAndSet(false, true)) {
                            onP2pStateChanged(true)
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    break
                }
            }
        }, "AudioShare-P2P-Recv").apply {
            isDaemon = true
            start()
        }
    }

    private fun startPunchAndKeepaliveLoop() {
        val sock = socket ?: return
        punchThread?.interrupt()
        punchThread = Thread({
            val ping = buildCtrl(PING_MAGIC)
            // Initial aggressive burst to pierce NATs quickly.
            for (i in 0 until 22) {
                if (!running.get() || sock.isClosed || p2pVerified.get()) break
                for (target in remoteCandidates) {
                    runCatching { sock.send(DatagramPacket(ping, ping.size, target)) }
                }
                try {
                    Thread.sleep(160)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
            // Keep NAT pinhole open with lightweight pings every 3s.
            while (running.get() && !sock.isClosed) {
                val peer = verifiedPeer
                if (peer != null) {
                    runCatching { sock.send(DatagramPacket(ping, ping.size, peer)) }
                }
                val target = audioPeer
                if (target != null && isAudioActive()) {
                    val sent = android.os.SystemClock.elapsedRealtime()
                    val probe = ByteBuffer.allocate(24).put(RTT_PING).put(token).putLong(sent).array()
                    pendingProbe.set(sent)
                    runCatching { sock.send(DatagramPacket(probe, probe.size, target)) }
                }
                try {
                    Thread.sleep(3000)
                } catch (_: InterruptedException) {
                    return@Thread
                }
            }
        }, "AudioShare-P2P-Punch").apply {
            isDaemon = true
            start()
        }
    }

    private fun buildCtrl(magic: ByteArray): ByteArray {
        val out = ByteArray(CTRL_LEN)
        System.arraycopy(magic, 0, out, 0, 8)
        System.arraycopy(token, 0, out, 8, 8)
        return out
    }

    private fun startsWith(buf: ByteArray, prefix: ByteArray): Boolean {
        for (i in prefix.indices) {
            if (buf[i] != prefix[i]) return false
        }
        return true
    }

    private fun matchesToken(buf: ByteArray): Boolean {
        for (i in 0 until 8) {
            if (buf[8 + i] != token[i]) return false
        }
        return true
    }

    private fun discoverStun(sock: DatagramSocket): InetSocketAddress? {
        val prevTimeout = runCatching { sock.soTimeout }.getOrDefault(0)
        sock.soTimeout = 700
        val recv = ByteArray(512)
        try {
            for ((host, port) in STUN_SERVERS) {
                val resolved = runCatching { InetAddress.getAllByName(host) }.getOrNull() ?: continue
                val ipv4 = resolved.firstOrNull { it is Inet4Address } ?: continue
                val txId = ByteArray(12).also { rng.nextBytes(it) }
                val req = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN).apply {
                    putShort(0x0001.toShort())
                    putShort(0)
                    putInt(STUN_MAGIC_COOKIE)
                    put(txId)
                }.array()

                if (runCatching { sock.send(DatagramPacket(req, req.size, ipv4, port)) }.isFailure) continue
                val pkt = DatagramPacket(recv, recv.size)
                for (attempt in 0 until 3) {
                    val got = runCatching { sock.receive(pkt) }.isSuccess
                    if (!got) break
                    val mapped = parseStunResponse(recv, pkt.length, txId)
                    if (mapped != null) return mapped
                }
            }
            return null
        } finally {
            runCatching { sock.soTimeout = prevTimeout }
        }
    }

    private fun parseStunResponse(buf: ByteArray, len: Int, txId: ByteArray): InetSocketAddress? {
        if (len < 20) return null
        val bb = ByteBuffer.wrap(buf, 0, len).order(ByteOrder.BIG_ENDIAN)
        val msgType = bb.short.toInt() and 0xFFFF
        val msgLen = bb.short.toInt() and 0xFFFF
        val cookie = bb.int
        if (msgType != 0x0101 || cookie != STUN_MAGIC_COOKIE) return null
        for (i in 0 until 12) {
            if (buf[8 + i] != txId[i]) return null
        }
        val end = minOf(20 + msgLen, len)
        var off = 20
        val cookieBytes = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(STUN_MAGIC_COOKIE).array()
        while (off + 4 <= end) {
            val attrType = ((buf[off].toInt() and 0xFF) shl 8) or (buf[off + 1].toInt() and 0xFF)
            val attrLen = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
            off += 4
            if (off + attrLen > end) break
            if (attrType == 0x0020 && attrLen >= 8 && (buf[off + 1].toInt() and 0xFF) == 0x01) {
                val xPort = ((buf[off + 2].toInt() and 0xFF) shl 8) or (buf[off + 3].toInt() and 0xFF)
                val port = xPort xor (STUN_MAGIC_COOKIE ushr 16)
                val ip = ByteArray(4) { i -> (buf[off + 4 + i].toInt() xor cookieBytes[i].toInt()).toByte() }
                return InetSocketAddress(InetAddress.getByAddress(ip), port)
            }
            off += (attrLen + 3) and 3.inv()
        }
        return null
    }

    private fun localIpv4Addresses(): List<String> {
        val out = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val ni = ifaces.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val addrs = ni.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("169.254.")) out.add(ip)
                    }
                }
            }
        }
        return out
    }
}
