package com.audioshare.app.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import com.audioshare.app.core.NativeCore
import org.json.JSONObject
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.sqrt

data class MicUplinkState(
    val running: Boolean = false,
    val muted: Boolean = false,
    val gain: Float = 1.0f,
    val transportLabel: String = "",
    val level: Float = 0f,
    val error: String? = null,
)

/** One explicit recording session, pinned to a single encrypted destination. */
class MicUplinkEngine {
    private val _state = MutableStateFlow(MicUplinkState())
    val state = _state.asStateFlow()
    private val generation = AtomicLong()
    @Volatile private var worker: Thread? = null
    @Volatile private var muted = false
    @Volatile private var gain = 1.0f
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var recorder: AudioRecord? = null

    fun fail(message: String) {
        stop()
        _state.value = MicUplinkState(error = message, gain = gain)
    }

    fun start(host: String, sender: ((ByteArray) -> String)?, valid: () -> Boolean, ended: () -> Unit) {
        stop()
        val id = generation.incrementAndGet()
        muted = false
        _state.value = MicUplinkState(running = true, gain = gain)
        val thread = Thread({
            var handle = 0L
            var lan: DatagramSocket? = null
            var failure: String? = null
            try {
                val send: (ByteArray) -> String
                if (sender != null) {
                    send = sender
                } else {
                    check(host.isNotBlank()) { "请先配对电脑" }
                    val address = InetAddress.getByName(host)
                    check(address.isSiteLocalAddress || address.isLinkLocalAddress) { "请选择局域网地址" }
                    if (id != generation.get()) return@Thread
                    val sock = DatagramSocket()
                    lan = sock
                    socket = sock
                    sock.connect(address, 19003)
                    handle = NativeCore.createSession()
                    check(handle != 0L) { "无法初始化麦克风" }
                    connectLan(sock, handle)
                    send = { raw ->
                        val sealed = NativeCore.encryptMicPacket(handle, raw) ?: error("麦克风加密失败")
                        sock.send(DatagramPacket(sealed, sealed.size))
                        "LAN E2EE"
                    }
                }
                if (generation.get() == id && valid()) capture(id, valid, send)
            } catch (e: Exception) {
                failure = e.message ?: "麦克风已停止"
            } finally {
                lan?.close()
                if (handle != 0L) NativeCore.destroySession(handle)
                if (generation.get() == id) {
                    _state.value = MicUplinkState(error = failure, gain = gain)
                    ended()
                }
            }
        }, "AudioShare-MicUplink")
        worker = thread
        thread.start()
    }

    private fun connectLan(sock: DatagramSocket, handle: Long) {
        val hello = ("ASMK1" + NativeCore.getClientX25519Pub(handle)).toByteArray()
        val reply = DatagramPacket(ByteArray(1500), 1500)
        sock.soTimeout = 500
        repeat(3) {
            sock.send(DatagramPacket(hello, hello.size))
            try {
                sock.receive(reply)
            } catch (_: SocketTimeoutException) {
                return@repeat
            }
            val msg = JSONObject(String(reply.data, 0, reply.length, Charsets.UTF_8))
            val pub = msg.getString("pub")
            val wrapped = msg.getString("wrapped")
            check(pub.isNotBlank() && wrapped.isNotBlank())
            val status = NativeCore.configureSession(
                handle, msg.getJSONObject("spec").toString(), pub, wrapped, 1, true
            )
            check(status.startsWith("OK:")) { "麦克风握手失败" }
            return
        }
        error("电脑未响应，请开启新版麦克风接收")
    }

    @SuppressLint("MissingPermission")
    private fun capture(id: Long, valid: () -> Boolean, send: (ByteArray) -> String) {
        val mono = AudioFormat.CHANNEL_IN_MONO
        val format = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(24_000, mono, format)
        check(minBuf > 0) { "设备不支持 24 kHz 录音" }
        val pcm = ByteArray(960)
        val packet = ByteArray(972)
        val header = ByteBuffer.wrap(packet).order(ByteOrder.BIG_ENDIAN)
        header.put("ASMIC1".toByteArray())
        packet[11] = 24
        var seq = kotlin.random.Random.nextInt()
        var retries = 0
        var lastUi = 0L
        while (generation.get() == id) {
            check(valid()) { "连接已变化，麦克风已停止" }
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                24_000, mono, format, maxOf(minBuf, pcm.size * 4))
            recorder = rec
            try {
                if (generation.get() != id) return
                check(rec.state == AudioRecord.STATE_INITIALIZED) { "无法初始化录音设备" }
                rec.startRecording()
                check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "无法开始录音" }
                var emptyReads = 0
                var goodFrames = 0
                frames@ while (generation.get() == id) {
                    var offset = 0
                    while (offset < pcm.size) {
                        val n = rec.read(pcm, offset, pcm.size - offset)
                        if (generation.get() != id) return
                        if (n == AudioRecord.ERROR_DEAD_OBJECT) break@frames
                        check(n >= 0) { "录音读取失败 ($n)" }
                        if (n == 0) {
                            check(++emptyReads <= 25) { "录音设备无响应" }
                            Thread.sleep(4)
                            continue
                        }
                        emptyReads = 0
                        offset += n
                    }
                    check(valid()) { "连接已变化，麦克风已停止" }
                    val silent = muted
                    packet[6] = if (silent) 1 else 0
                    header.putInt(7, seq++)
                    if (silent) {
                        packet.fill(0, 12)
                    } else {
                        val g = gain
                        if (g <= 0.001f) {
                            pcm.fill(0)
                        } else if (abs(g - 1.0f) >= 0.001f) {
                            applyGainPcm16(pcm, g)
                        }
                        pcm.copyInto(packet, 12)
                    }
                    if (generation.get() != id) return
                    val label = send(packet)
                    if (++goodFrames >= 50) retries = 0
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastUi >= 80) {
                        lastUi = now
                        _state.update { state ->
                            if (generation.get() != id) state else state.copy(
                                transportLabel = label, level = if (state.muted) 0f else computeRms(pcm))
                        }
                    }
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
                if (recorder === rec) recorder = null
            }
            if (generation.get() != id) return
            check(++retries <= 3) { "录音设备断开，请重新开启" }
            Thread.sleep(150L * retries)
        }
    }

    fun setMuted(value: Boolean) {
        muted = value
        _state.update { it.copy(muted = value, level = if (value) 0f else it.level) }
    }

    fun setGain(value: Float) {
        val clamped = value.coerceIn(0f, 4f)
        gain = clamped
        _state.update { it.copy(gain = clamped) }
    }

    fun stop() {
        generation.incrementAndGet()
        worker?.interrupt()
        socket?.close()
        socket = null
        runCatching { recorder?.stop() }
        worker = null
        _state.value = MicUplinkState(gain = gain)
    }

    private fun applyGainPcm16(pcm: ByteArray, gain: Float) {
        var i = 0
        val end = pcm.size - 1
        while (i < end) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val boosted = (sample * gain).toInt()
            val limited = when {
                boosted > 28000 -> (28000 + (boosted - 28000) / 4).coerceAtMost(32767)
                boosted < -28000 -> (-28000 + (boosted + 28000) / 4).coerceAtLeast(-32768)
                else -> boosted
            }
            pcm[i] = (limited and 0xFF).toByte()
            pcm[i + 1] = ((limited shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun computeRms(pcm: ByteArray): Float {
        var sumSq = 0.0
        val count = pcm.size / 2
        var i = 0
        while (i < pcm.size - 1) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo) / 32768.0
            sumSq += sample * sample
            i += 2
        }
        return (sqrt(sumSq / count.coerceAtLeast(1)) * 3.5).toFloat().coerceIn(0f, 1f)
    }
}
