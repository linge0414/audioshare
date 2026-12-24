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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

data class MicUplinkState(
    val running: Boolean = false,
    val muted: Boolean = false,
    val transportLabel: String = "",
    val level: Float = 0f,
    val error: String? = null,
)

/**
 * Lightweight Phone -> PC reverse microphone uplink over UDP (`ASMIC1`).
 * Captures 24 kHz mono PCM16LE in 20 ms chunks (960B payload, fits in 1 MTU datagram).
 */
class MicUplinkEngine {
    companion object {
        const val DEFAULT_PORT = 19003
        private const val SAMPLE_RATE = 24_000
        private const val CHUNK_SAMPLES = 480 // 20ms @ 24kHz
        private const val CHUNK_BYTES = CHUNK_SAMPLES * 2
        private const val HEADER_LEN = 12
        private val MAGIC = "ASMIC1".toByteArray(Charsets.US_ASCII)
    }

    private val _state = MutableStateFlow(MicUplinkState())
    val state: StateFlow<MicUplinkState> = _state.asStateFlow()

    private val running = AtomicBoolean(false)
    @Volatile private var muted = false
    private var worker: Thread? = null

    @SuppressLint("MissingPermission")
    fun start(
        host: String,
        port: Int = DEFAULT_PORT,
        crossNetSender: ((ByteArray) -> String?)? = null,
    ) {
        stop()
        val cleanHost = host.trim()
        if (cleanHost.isEmpty() && crossNetSender == null) {
            _state.value = MicUplinkState(running = false, error = "请先配对 PC 或填写局域网 IP")
            return
        }
        running.set(true)
        muted = false
        _state.value = MicUplinkState(running = true, muted = false, transportLabel = "", level = 0f, error = null)

        worker = Thread({
            var recorder: AudioRecord? = null
            var socket: DatagramSocket? = null
            try {
                val targetAddr = if (cleanHost.isNotEmpty()) {
                    runCatching { InetAddress.getByName(cleanHost) }.getOrNull()
                } else {
                    null
                }
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBuf <= 0) {
                    throw IllegalStateException("设备不支持 24kHz 录音采样率")
                }
                val recBuf = maxOf(minBuf, CHUNK_BYTES * 4)
                val rec = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    recBuf,
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    rec.release()
                    throw IllegalStateException("初始化麦克风失败，请检查录音权限")
                }
                recorder = rec
                val sock = DatagramSocket(0)
                socket = sock
                rec.startRecording()

                val pcm = ByteArray(CHUNK_BYTES)
                val pktBuf = ByteArray(HEADER_LEN + CHUNK_BYTES)
                val header = ByteBuffer.wrap(pktBuf, 0, HEADER_LEN).order(ByteOrder.BIG_ENDIAN)
                var seq = 0
                var lastUiAt = 0L

                while (running.get() && !Thread.currentThread().isInterrupted) {
                    var offset = 0
                    while (offset < CHUNK_BYTES && running.get()) {
                        val read = rec.read(pcm, offset, CHUNK_BYTES - offset)
                        if (read <= 0) {
                            Thread.sleep(2)
                            break
                        }
                        offset += read
                    }
                    if (!running.get() || offset < CHUNK_BYTES) continue

                    val isMuted = muted
                    header.clear()
                    header.put(MAGIC)
                    header.put(if (isMuted) 0x01.toByte() else 0x00.toByte())
                    header.putInt(seq++)
                    header.put(24.toByte())
                    if (isMuted) {
                        pktBuf.fill(0, HEADER_LEN, HEADER_LEN + CHUNK_BYTES)
                    } else {
                        System.arraycopy(pcm, 0, pktBuf, HEADER_LEN, CHUNK_BYTES)
                    }
                    val crossNetLabel = crossNetSender?.invoke(pktBuf)
                    val activeLabel = if (crossNetLabel != null) {
                        crossNetLabel
                    } else if (targetAddr != null) {
                        runCatching {
                            sock.send(DatagramPacket(pktBuf, pktBuf.size, targetAddr, port))
                        }
                        "LAN UDP"
                    } else {
                        ""
                    }

                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - lastUiAt >= 70L) {
                        lastUiAt = now
                        val lvl = if (isMuted) 0f else computeRms(pcm)
                        _state.value = _state.value.copy(muted = isMuted, transportLabel = activeLabel, level = lvl)
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    _state.value = MicUplinkState(
                        running = false,
                        muted = muted,
                        level = 0f,
                        error = e.message ?: e.javaClass.simpleName,
                    )
                    running.set(false)
                }
            } finally {
                runCatching {
                    recorder?.stop()
                    recorder?.release()
                }
                runCatching { socket?.close() }
                if (!running.get()) {
                    _state.value = _state.value.copy(running = false, level = 0f)
                }
            }
        }, "AudioShare-MicUplink").apply {
            isDaemon = true
            start()
        }
    }

    fun setMuted(value: Boolean) {
        muted = value
        _state.value = _state.value.copy(muted = value, level = if (value) 0f else _state.value.level)
    }

    fun stop() {
        running.set(false)
        val w = worker
        worker = null
        if (w != null) {
            w.interrupt()
            runCatching { w.join(300) }
        }
        _state.value = MicUplinkState(running = false, muted = false, level = 0f, error = null)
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
