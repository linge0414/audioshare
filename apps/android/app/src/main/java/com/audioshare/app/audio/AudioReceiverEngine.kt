package com.audioshare.app.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import android.os.SystemClock
import com.audioshare.app.core.NativeCore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class TransportMode(val label: String) {
    AUTO("自动选路"),
    USB_TCP("USB"),
    WIFI_UDP("Wi-Fi"),
    RELAY_WSS("公网中继"),
}

enum class QualityPreset(
    val wireName: String,
    val label: String,
    val frameMs: Int,
    val bitrateKbps: Int,
    val fec: Boolean,
    val targetJitterMs: Int,
) {
    LOW_LATENCY("low_latency", "低延迟 10ms", 10, 96, false, 20),
    BALANCED("balanced", "均衡 20ms", 20, 128, true, 40),
    RELAY_SAVER("relay_saver", "省流 64k", 20, 64, true, 100),
}

enum class AudioCodecOption(val wireName: String, val label: String) {
    OPUS("opus", "Opus 压缩"),
    PCM16_LOSSLESS("pcm16_le", "PCM 无损 1536k"),
}

data class StreamTuning(
    val codec: AudioCodecOption = AudioCodecOption.OPUS,
    val frameMs: Int = 20,
    val bitrateKbps: Int = 128,
    val targetJitterMs: Int = 40,
    val fec: Boolean = true,
) {
    fun shortLabel(): String = when (codec) {
        AudioCodecOption.PCM16_LOSSLESS -> "无损 ${frameMs}ms · 缓冲 ${formatMs(targetJitterMs)}"
        AudioCodecOption.OPUS -> "${bitrateKbps}k ${frameMs}ms · 缓冲 ${formatMs(targetJitterMs)}"
    }

    companion object {
        fun fromPreset(preset: QualityPreset): StreamTuning = StreamTuning(
            codec = AudioCodecOption.OPUS,
            frameMs = preset.frameMs,
            bitrateKbps = preset.bitrateKbps,
            targetJitterMs = preset.targetJitterMs,
            fec = preset.fec,
        )

        fun formatMs(ms: Int): String =
            if (ms >= 1000) "${"%.1f".format(ms / 1000f)}s" else "${ms}ms"
    }
}

data class ConnectionConfig(
    val lanHost: String,
    val port: Int,
    val relayUrl: String,
    val roomId: String,
    val relayKey: String,
    val mode: TransportMode,
    val preset: QualityPreset,
    val tuning: StreamTuning = StreamTuning.fromPreset(preset),
    val allowMixWithOtherApps: Boolean = false,
)

data class LinkSample(
    val timeMs: Long, val received: Long, val lost: Long, val underruns: Int,
    val buffer: Int, val target: Int, val jitter: Float,
)

data class StreamStats(
    val running: Boolean = false,
    val connected: Boolean = false,
    val pausedByFocus: Boolean = false,
    val statusText: String = "未连接",
    val activeChannel: String = "-",
    val hostName: String = "",
    val mode: TransportMode = TransportMode.AUTO,
    val preset: QualityPreset = QualityPreset.BALANCED,
    val encrypted: Boolean = false,
    val keyFingerprint: String = "",
    val packetsReceived: Long = 0,
    val packetsLost: Long = 0,
    val plcFrames: Long = 0,
    val lateDropped: Long = 0,
    val overflowDropped: Long = 0,
    val playbackUnderruns: Int = 0,
    val decryptErrors: Long = 0,
    val decodeErrors: Long = 0,
    val bitrateKbps: Double = 0.0,
    val bufferedMs: Int = 0,
    val targetMs: Int = 0,
    val jitterMs: Float = 0f,
    val rttMs: Int? = null,
    val relayRttMs: Int? = null,
    val p2pRttMs: Int? = null,
    val p2p: Boolean = false,
    val startedAt: Long = 0,
    val samples: List<LinkSample> = emptyList(),
    val trackMs: Int = 0,
    val frameMs: Int = 0,
    val driftPpm: Int = 0,
    val volume: Float = 1.0f,
    val muted: Boolean = false,
)

class AudioReceiverEngine(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket persistent stream
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val _stats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = _stats.asStateFlow()
    private val _spectrumLevels = MutableStateFlow(FloatArray(20))
    val spectrumLevels: StateFlow<FloatArray> = _spectrumLevels.asStateFlow()
    @Volatile private var lastSpectrumUpdateMs = 0L
    private val spectrumWork = FloatArray(20)

    private var workerJob: Job? = null
    private var statsJob: Job? = null
    @Volatile private var playoutThread: Thread? = null
    private val audioLock = Any()
    private var trackFramesWritten = 0L
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var audioAttrs: AudioAttributes? = null
    private var focusRequest: AudioFocusRequest? = null
    private val directSocket = java.util.concurrent.atomic.AtomicReference<Socket?>()
    @Volatile private var activeWebSocket: WebSocket? = null
    @Volatile private var activeP2pPuncher: P2pHolePuncher? = null

    private val running = AtomicBoolean(false)
    private val sessionGen = AtomicLong(0)
    private val pausedByFocus = AtomicBoolean(false)
    private val bytesCounter = AtomicLong(0)
    private val nativeHandle = AtomicLong(0)
    @Volatile private var currentAllowMix = false
    @Volatile private var lastConfig: ConnectionConfig? = null
    @Volatile private var lastWifiUpgradeProbeAt = 0L
    private val fastReconnectRequested = AtomicBoolean(false)
    @Volatile var onFocusStateChanged: ((Boolean) -> Unit)? = null
    @Volatile var onConnectionStateChanged: (() -> Unit)? = null

    private fun isGenActive(gen: Long): Boolean = running.get() && sessionGen.get() == gen

    @Volatile private var currentVolume = 1.0f
    @Volatile private var isMuted = false

    private fun updatePausedByFocus(paused: Boolean) {
        val changed = pausedByFocus.getAndSet(paused) != paused
        if (_stats.value.pausedByFocus != paused) {
            _stats.value = _stats.value.copy(pausedByFocus = paused)
        }
        if (changed) {
            onFocusStateChanged?.invoke(paused)
        }
    }

    private fun buildFocusRequest(attrs: AudioAttributes): AudioFocusRequest =
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setAcceptsDelayedFocusGain(true)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                if (currentAllowMix) return@OnAudioFocusChangeListener
                updatePausedByFocus(true)
                synchronized(audioLock) {
                    audioTrack?.let {
                        runCatching { it.pause() }
                        runCatching { it.flush() }
                        trackFramesWritten = 0L
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (currentAllowMix) return@OnAudioFocusChangeListener
                if (!isMuted) {
                    applyVolume(currentVolume.coerceAtMost(1f) * 0.25f)
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                updatePausedByFocus(false)
                synchronized(audioLock) {
                    audioTrack?.let {
                        if (it.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            runCatching { it.play() }
                        }
                    }
                }
                applyVolume(if (isMuted) 0f else currentVolume.coerceAtMost(1f))
            }
        }
    }

    fun start(config: ConnectionConfig) {
        stop()
        if (!NativeCore.isLoaded) {
            _stats.value = _stats.value.copy(
                running = false,
                connected = false,
                statusText = "错误: Rust 核心库 (.so) 未加载"
            )
            return
        }

        val myGen = sessionGen.incrementAndGet()
        running.set(true)
        lastConfig = config
        currentAllowMix = config.allowMixWithOtherApps
        pausedByFocus.set(false)
        fastReconnectRequested.set(false)
        bytesCounter.set(0)

        _stats.value = _stats.value.copy(
            running = true,
            connected = false,
            pausedByFocus = false,
            activeChannel = "-",
            mode = config.mode,
            preset = config.preset,
            encrypted = false,
            keyFingerprint = "",
            samples = emptyList(), startedAt = 0L, p2p = false,
            decryptErrors = 0, decodeErrors = 0,
            relayRttMs = null, rttMs = null, p2pRttMs = null,
            bufferedMs = 0, targetMs = 0, trackMs = 0, driftPpm = 0, jitterMs = 0f,
            packetsReceived = 0,
            packetsLost = 0,
            plcFrames = 0,
            lateDropped = 0,
            overflowDropped = 0,
            playbackUnderruns = 0,
            bitrateKbps = 0.0,
            statusText = "正在探测最佳通道 (${config.mode.label})..."
        )

        workerJob = scope.launch {
            runAutoReconnectLoop(config, myGen)
        }

        statsJob = scope.launch {
            var lastBytes = 0L
            var lastAt = SystemClock.elapsedRealtime()
            while (isActive && isGenActive(myGen)) {
                delay(1000)
                if (!isGenActive(myGen)) break
                val now = SystemClock.elapsedRealtime()
                val elapsedMs = (now - lastAt).coerceAtLeast(1L)
                lastAt = now
                val totalBytes = bytesCounter.get()
                val kbps = ((totalBytes - lastBytes) * 8.0) / elapsedMs.toDouble()
                lastBytes = totalBytes

                val h = nativeHandle.get()
                if (h != 0L && isGenActive(myGen)) {
                    runCatching {
                        val json = NativeCore.getMetricsJson(h)
                        if (json.isNotBlank() && isGenActive(myGen)) {
                            val m = JSONObject(json)
                            if (m.has("packets_received")) {
                                val (underruns, queuedMs) = synchronized(audioLock) {
                                    audioTrack?.let { track ->
                                        val pending = (trackFramesWritten - track.playbackHeadPosition.toLong()) and 0xffffffffL
                                        val queued = pending.coerceAtMost(track.bufferSizeInFrames.toLong())
                                        track.underrunCount to (queued * 1000 / track.sampleRate).toInt()
                                    } ?: (0 to 0)
                                }
                                val point = LinkSample(now, m.optLong("packets_received"), m.optLong("packets_lost"),
                                    underruns, m.optInt("buffered_ms"), m.optInt("target_ms"), m.optDouble("jitter_ms", 0.0).toFloat())
                                _stats.update { current ->
                                    if (!current.connected || nativeHandle.get() != h || !isGenActive(myGen)) {
                                        return@update current
                                    }
                                    val window = current.samples.dropWhile { now - it.timeMs > 60_000L } + point
                                    current.copy(
                                        samples = window, trackMs = queuedMs,
                                        p2pRttMs = if (current.p2p) activeP2pPuncher?.recentRttMs(now) else null,
                                        packetsReceived = point.received, packetsLost = point.lost,
                                        plcFrames = m.optLong("plc_frames"),
                                        lateDropped = m.optLong("late_dropped"),
                                        overflowDropped = m.optLong("overflow_dropped"),
                                        playbackUnderruns = underruns,
                                        decryptErrors = m.optLong("decrypt_errors"),
                                        decodeErrors = m.optLong("decode_errors"),
                                        bufferedMs = point.buffer, targetMs = point.target, jitterMs = point.jitter,
                                        driftPpm = m.optInt("drift_ppm"),
                                        encrypted = m.optBoolean("encrypted", current.encrypted),
                                        bitrateKbps = kbps,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun stop() {
        sessionGen.incrementAndGet()
        running.set(false)
        runCatching { directSocket.getAndSet(null)?.close() }
        val wsToClose = activeWebSocket
        activeWebSocket = null
        activeP2pPuncher = null
        runCatching { wsToClose?.cancel() }
        workerJob?.cancel()
        statsJob?.cancel()
        workerJob = null
        statsJob = null
        stopPlayoutThread()
        releaseAudio()
        val h = nativeHandle.getAndSet(0)
        if (h != 0L) {
            NativeCore.destroySession(h)
        }
        pausedByFocus.set(false)
        _spectrumLevels.value = FloatArray(20)
        _stats.value = _stats.value.copy(
            running = false,
            connected = false,
            pausedByFocus = false,
            activeChannel = "-",
            statusText = "已断开",
            bitrateKbps = 0.0,
        )
        onConnectionStateChanged?.invoke()
    }

    fun notifyNetworkChanged(wifiAvailable: Boolean) {
        if (!running.get()) return
        val gen = sessionGen.get()
        val cur = _stats.value
        val cfg = lastConfig ?: return
        if (!cur.connected) {
            fastReconnectRequested.set(true)
            return
        }
        // When on Relay/P2P in AUTO mode and Wi-Fi becomes available, probe LAN gently
        // before switching so non-office Wi-Fi never interrupts a working stream.
        val onRelayOrP2p = cur.activeChannel.contains("中继") || cur.activeChannel.contains("P2P")
        if (wifiAvailable && cfg.mode == TransportMode.AUTO && onRelayOrP2p && cfg.lanHost.isNotBlank()) {
            val now = System.currentTimeMillis()
            if (now - lastWifiUpgradeProbeAt < 8000L) return
            lastWifiUpgradeProbeAt = now
            scope.launch(Dispatchers.IO) {
                val reachable = runCatching {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(cfg.lanHost.trim(), cfg.port), 600)
                    }
                    true
                }.getOrDefault(false)
                if (reachable && isGenActive(gen) && _stats.value.connected) {
                    val stillRelay = _stats.value.activeChannel.contains("中继") || _stats.value.activeChannel.contains("P2P")
                    if (stillRelay) {
                        start(cfg)
                    }
                }
            }
        }
    }

    fun resumeFromFocusLoss() {
        if (!running.get()) return
        if (!currentAllowMix) {
            synchronized(audioLock) {
                val attrs = audioAttrs
                if (focusRequest == null && attrs != null) {
                    focusRequest = buildFocusRequest(attrs)
                }
                focusRequest?.let { runCatching { audioManager.requestAudioFocus(it) } }
            }
        }
        updatePausedByFocus(false)
        synchronized(audioLock) {
            audioTrack?.let {
                if (it.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { it.play() }
                }
            }
        }
        applyVolume(if (isMuted) 0f else currentVolume)
    }

    fun setAllowMixWithOtherApps(allow: Boolean) {
        currentAllowMix = allow
        if (!running.get()) return
        if (allow) {
            synchronized(audioLock) {
                focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
                focusRequest = null
            }
            if (pausedByFocus.get()) {
                resumeFromFocusLoss()
            }
        } else {
            synchronized(audioLock) {
                val attrs = audioAttrs
                if (focusRequest == null && attrs != null) {
                    val req = buildFocusRequest(attrs)
                    focusRequest = req
                    val res = runCatching { audioManager.requestAudioFocus(req) }
                        .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
                    if (res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) {
                        updatePausedByFocus(true)
                        audioTrack?.let { runCatching { it.pause() } }
                    }
                }
            }
        }
    }

    fun setVolume(volume: Float) {
        currentVolume = volume.coerceIn(0f, 2f)
        if (!isMuted) {
            applyVolume(currentVolume.coerceAtMost(1f))
        }
        _stats.value = _stats.value.copy(volume = currentVolume)
    }

    fun setMuted(muted: Boolean) {
        isMuted = muted
        applyVolume(if (muted) 0f else currentVolume.coerceAtMost(1f))
        _stats.value = _stats.value.copy(muted = muted)
        onConnectionStateChanged?.invoke()
    }

    // Pin the return path to the connection on which the user enabled the mic.
    // Never reinterpret a failed relay send as permission to contact a saved LAN IP.
    fun startMic(mic: MicUplinkEngine, host: String, ended: () -> Unit) {
        val id = nativeHandle.get()
        val gen = sessionGen.get()
        val ws = activeWebSocket
        val connected = _stats.value.connected
        check(!running.get() || (connected && id != 0L)) { "请等待电脑连接完成" }
        val valid = {
            sessionGen.get() == gen && (!connected ||
                (nativeHandle.get() == id && _stats.value.connected && activeWebSocket === ws))
        }
        if (ws == null) {
            val addr = directSocket.get()?.inetAddress
            check(!connected || addr != null) { "麦克风通道未就绪" }
            val target = addr?.takeUnless { it.isLoopbackAddress }?.hostAddress ?: host
            mic.start(target, null, valid, ended)
            return
        }
        check(connected && _stats.value.encrypted) { "等待加密连接" }
        mic.start("", { raw ->
            val sealed = NativeCore.encryptMicPacket(id, raw) ?: error("麦克风加密失败")
            if (activeP2pPuncher?.sendRawPacket(sealed) == true) {
                "P2P E2EE"
            } else {
                check(ws.queueSize() < 64 * 1024 && ws.send(ByteString.of(*sealed))) {
                    "中继不可用，麦克风已停止"
                }
                "Relay E2EE"
            }
        }, valid, ended)
    }

    fun destroy() {
        stop()
        scope.cancel()
        okHttp.dispatcher.executorService.shutdown()
    }

    private fun applyVolume(gain: Float) {
        synchronized(audioLock) {
            audioTrack?.let { runCatching { it.setVolume(gain.coerceIn(0f, 1f)) } }
        }
    }

    private fun updateSpectrumFromPcm16(pcm: ByteArray) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastSpectrumUpdateMs < 55L) return
        lastSpectrumUpdateMs = now
        val numSamples = pcm.size / 2
        if (numSamples < 20) return
        val step = numSamples / 20
        val out = FloatArray(20)
        for (band in 0 until 20) {
            var sumSq = 0.0
            val start = band * step
            val end = (start + step).coerceAtMost(numSamples)
            var s = start
            while (s < end) {
                val bi = s * 2
                val lo = pcm[bi].toInt() and 0xFF
                val hi = pcm[bi + 1].toInt()
                val v = ((hi shl 8) or lo) / 32768.0
                sumSq += v * v
                s++
            }
            val rms = kotlin.math.sqrt(sumSq / (end - start).coerceAtLeast(1)).toFloat()
            val level = if (isMuted) 0f else (rms * 3.4f).coerceIn(0f, 1f)
            val prev = spectrumWork[band]
            val smoothed = if (level > prev) level else (prev * 0.72f).coerceAtLeast(level)
            spectrumWork[band] = smoothed
            out[band] = smoothed
        }
        _spectrumLevels.value = out
    }

    private fun applySoftwareGainPcm16(pcm: ByteArray, gain: Float) {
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

    private suspend fun runAutoReconnectLoop(config: ConnectionConfig, myGen: Long) {
        var backoffMs = 1200L
        var lastConnectedAt = 0L
        while (isGenActive(myGen)) {
            val candidates = buildCandidateChain(config)
            if (candidates.isEmpty()) {
                _stats.value = _stats.value.copy(
                    running = false,
                    connected = false,
                    statusText = "请填写局域网 IP 或公网中继地址"
                )
                if (sessionGen.get() == myGen) running.set(false)
                return
            }

            val errors = mutableListOf<String>()
            var hadSuccessfulSession = false

            for (channel in candidates) {
                if (!isGenActive(myGen)) break

                val handle = NativeCore.createSession()
                nativeHandle.set(handle)
                val becameConnected = AtomicBoolean(false)

                try {
                    when (channel) {
                        TransportMode.USB_TCP -> {
                            _stats.value = _stats.value.copy(
                                connected = false,
                                statusText = "探测 ① USB 隧道 (127.0.0.1:${config.port})..."
                            )
                            runDirectSession(
                                handle = handle,
                                myGen = myGen,
                                host = "127.0.0.1",
                                port = config.port,
                                useUdp = false,
                                connectTimeoutMs = 400,
                                channelLabel = "USB 隧道 (ADB)",
                                preset = config.preset,
                                tuning = config.tuning,
                                onConnected = { lastConnectedAt = SystemClock.elapsedRealtime(); becameConnected.set(true) },
                            )
                        }
                        TransportMode.WIFI_UDP -> {
                            _stats.value = _stats.value.copy(
                                connected = false,
                                statusText = "探测 ② Wi-Fi 局域网 (${config.lanHost}:${config.port})..."
                            )
                            runDirectSession(
                                handle = handle,
                                myGen = myGen,
                                host = config.lanHost.trim(),
                                port = config.port,
                                useUdp = true,
                                connectTimeoutMs = 1500,
                                channelLabel = "Wi-Fi 局域网 (UDP)",
                                preset = config.preset,
                                tuning = config.tuning,
                                onConnected = { lastConnectedAt = SystemClock.elapsedRealtime(); becameConnected.set(true) },
                            )
                        }
                        TransportMode.RELAY_WSS -> {
                            _stats.value = _stats.value.copy(
                                connected = false,
                                statusText = "探测 ③ 公网中继 (${config.roomId})..."
                            )
                            runRelaySession(
                                handle = handle,
                                myGen = myGen,
                                config = config,
                                onConnected = { lastConnectedAt = SystemClock.elapsedRealtime(); becameConnected.set(true) },
                            )
                        }
                        TransportMode.AUTO -> Unit
                    }
                    if (becameConnected.get()) {
                        hadSuccessfulSession = true
                    }
                } catch (e: Exception) {
                    val reason = e.message ?: e.javaClass.simpleName
                    errors.add("${channel.label}: $reason")
                    if (becameConnected.get()) {
                        hadSuccessfulSession = true
                    }
                } finally {
                    if (sessionGen.get() == myGen) {
                        stopPlayoutThread()
                        releaseAudio()
                        runCatching { activeWebSocket?.cancel() }
                        activeWebSocket = null
                    }
                    NativeCore.destroySession(handle)
                    nativeHandle.compareAndSet(handle, 0)
                }

                // Only restart from top priority if a session actually connected and later dropped.
                if (hadSuccessfulSession) {
                    if (SystemClock.elapsedRealtime() - lastConnectedAt >= 5000) {
                        backoffMs = 250L
                    }
                    break
                }
            }

            if (!isGenActive(myGen)) break

            val errSummary = errors.joinToString(" | ")
            _stats.value = _stats.value.copy(
                connected = false,
                activeChannel = "-",
                bitrateKbps = 0.0,
                statusText = "正在自动重连 (${backoffMs} ms)... $errSummary"
            )
            onConnectionStateChanged?.invoke()
            var waitedMs = 0L
            var wokeEarly = false
            while (waitedMs < backoffMs && isGenActive(myGen)) {
                if (fastReconnectRequested.getAndSet(false)) {
                    wokeEarly = true
                    break
                }
                delay(150)
                waitedMs += 150
            }
            backoffMs = if (wokeEarly) 500L else (backoffMs * 2).coerceAtMost(8000L)
        }
    }

    private fun buildCandidateChain(config: ConnectionConfig): List<TransportMode> {
        return when (config.mode) {
            TransportMode.AUTO -> buildList {
                // Priority: ① USB -> ② Wi-Fi LAN -> ③ Public Relay
                add(TransportMode.USB_TCP)
                if (config.lanHost.isNotBlank()) add(TransportMode.WIFI_UDP)
                if (config.relayUrl.isNotBlank() && config.roomId.isNotBlank()) {
                    add(TransportMode.RELAY_WSS)
                }
            }
            TransportMode.USB_TCP -> listOf(TransportMode.USB_TCP)
            TransportMode.WIFI_UDP -> if (config.lanHost.isNotBlank()) listOf(TransportMode.WIFI_UDP) else emptyList()
            TransportMode.RELAY_WSS -> if (config.relayUrl.isNotBlank() && config.roomId.isNotBlank()) {
                listOf(TransportMode.RELAY_WSS)
            } else {
                emptyList()
            }
        }
    }

    private fun runDirectSession(
        handle: Long,
        myGen: Long,
        host: String,
        port: Int,
        useUdp: Boolean,
        connectTimeoutMs: Int,
        channelLabel: String,
        preset: QualityPreset,
        tuning: StreamTuning,
        onConnected: () -> Unit,
    ) {
        val udpSocket = if (useUdp) DatagramSocket(0) else null
        val tcpSocket = Socket()

        try {
            if (!isGenActive(myGen) || !directSocket.compareAndSet(null, tcpSocket)) return
            if (!isGenActive(myGen)) return
            tcpSocket.tcpNoDelay = true
            tcpSocket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            tcpSocket.soTimeout = 5000

            val writer = OutputStreamWriter(tcpSocket.getOutputStream(), Charsets.UTF_8)
            val bufferedInput = BufferedInputStream(tcpSocket.getInputStream())

            // 1. Hello
            writer.write(buildHelloJson(udpSocket?.localPort).toString() + "\n")
            writer.flush()

            // 2. Welcome
            val welcomeLine = readLineUtf8(bufferedInput)
                ?: throw IllegalStateException("服务端未返回握手响应")
            val welcome = JSONObject(welcomeLine)
            val hostName = welcome.optString("host_name", host)
            var activeSpecJson = welcome.getJSONObject("spec")

            // 3. X25519 KeyExchange
            writer.write(buildKeyExchangeJson(NativeCore.getClientX25519Pub(handle)).toString() + "\n")
            writer.flush()

            // 4. Host KeyExchange with wrapped RoomAudioKey
            val kexReplyLine = readLineUtf8(bufferedInput)
                ?: throw IllegalStateException("服务端未返回密钥协商响应")
            val kexReply = JSONObject(kexReplyLine)
            val hostX25519Pub = kexReply.getString("x25519_pub_b64")
            val wrappedRoomKey = kexReply.optString("encrypted_room_key_b64", "")
            val keyId = kexReply.optInt("key_id", 1)

            // 5. Negotiate custom audio codec / bitrate / frame / jitter tuning
            writer.write(buildStreamConfigJson(preset, tuning).toString() + "\n")
            writer.flush()

            val cfgAckLine = readLineUtf8(bufferedInput)
            if (cfgAckLine != null) {
                val cfgAck = JSONObject(cfgAckLine)
                if (cfgAck.has("spec")) {
                    activeSpecJson = cfgAck.getJSONObject("spec")
                }
            }

            // Clear read timeout once handshake completes (silence periods must not disconnect).
            tcpSocket.soTimeout = 0

            val isOrderedStream = (udpSocket == null)
            val frameMs = activeSpecJson.optInt("frame_duration_ms", tuning.frameMs)
            val floorMs = if (isOrderedStream) 10 else frameMs * 2
            activeSpecJson.put("target_jitter_ms", maxOf(tuning.targetJitterMs, floorMs).coerceIn(10, 3000))
            val fingerprint = configureRustReceiver(
                handle,
                activeSpecJson,
                hostX25519Pub,
                wrappedRoomKey,
                keyId,
                orderedStream = isOrderedStream,
            )

            if (!isGenActive(myGen)) return
            stopPlayoutThread()
            val targetJitterMs = activeSpecJson.optInt("target_jitter_ms", tuning.targetJitterMs)
            initAudioTrack(activeSpecJson.optInt("sample_rate", 48000), targetJitterMs, isRelay = false)
            startPlayoutThread(handle, myGen)
            onConnected()

            _stats.value = _stats.value.copy(
                connected = true,
                activeChannel = channelLabel,
                startedAt = SystemClock.elapsedRealtime(), samples = emptyList(), frameMs = frameMs,
                rttMs = null, relayRttMs = null, p2pRttMs = null, p2p = false,
                hostName = hostName,
                encrypted = wrappedRoomKey.isNotEmpty(),
                keyFingerprint = fingerprint,
                statusText = "已连接到 $hostName ($channelLabel · ${tuning.shortLabel()})"
            )
            onConnectionStateChanged?.invoke()

            if (udpSocket != null) {
                receiveUdpLoop(handle, udpSocket, tcpSocket, writer, bufferedInput, myGen)
            } else {
                receiveTcpLoop(handle, DataInputStream(bufferedInput), myGen)
            }
        } finally {
            runCatching { udpSocket?.close() }
            directSocket.compareAndSet(tcpSocket, null)
            runCatching { tcpSocket.close() }
        }
    }

    private fun runRelaySession(
        handle: Long,
        myGen: Long,
        config: ConnectionConfig,
        onConnected: () -> Unit,
    ) {
        val url = buildRelayClientUrl(config.relayUrl, config.roomId, config.relayKey)
        val textQueue = LinkedBlockingQueue<String>()
        val openLatch = CountDownLatch(1)
        val closedLatch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val pipelineReady = AtomicBoolean(false)
        var p2pPuncher: P2pHolePuncher? = null

        val request = Request.Builder().url(url).build()
        val ws = okHttp.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                openLatch.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                textQueue.offer(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (!pipelineReady.get() || !isGenActive(myGen)) return
                // Once direct P2P UDP audio is flowing, ignore duplicate relay frames.
                if (p2pPuncher?.isAudioActive() == true) return
                val arr = bytes.toByteArray()
                if (arr.size > 1 && arr[0].toInt() == 0x01) {
                    val frameBytes = arr.copyOfRange(1, arr.size)
                    if (pushAndWake(handle, frameBytes, frameBytes.size)) {
                        bytesCounter.addAndGet(frameBytes.size.toLong())
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = if (response != null) {
                    IllegalStateException("HTTP ${response.code}: ${t.message ?: response.message}", t)
                } else {
                    t
                }
                failure.compareAndSet(null, detail)
                openLatch.countDown()
                closedLatch.countDown()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closedLatch.countDown()
            }
        })
        activeWebSocket = ws

        if (!openLatch.await(6, TimeUnit.SECONDS)) {
            throw IllegalStateException("连接公网中继超时")
        }
        failure.get()?.let { throw it }

        // Wait for Joined event (and wait for HostOnline if PC hasn't joined yet).
        var hostOnline = false
        while (running.get() && !hostOnline) {
            val line = textQueue.poll(500, TimeUnit.MILLISECONDS)
            if (closedLatch.count == 0L) {
                throw failure.get() ?: IllegalStateException("中继连接已关闭")
            }
            if (line == null) continue
            val obj = JSONObject(line)
            when (obj.optString("event")) {
                "joined" -> {
                    hostOnline = obj.optBoolean("host_online", false)
                    if (!hostOnline) {
                        _stats.value = _stats.value.copy(
                            statusText = "已接入公网房间 ${config.roomId}，等待 PC 上线..."
                        )
                    }
                }
                "host_online" -> hostOnline = true
                "error" -> throw IllegalStateException(obj.optString("message", "中继鉴权或房间错误"))
            }
        }
        if (!running.get()) return

        fun sendRelayEnvelope(payload: JSONObject) {
            val env = JSONObject().apply {
                put("to", "host")
                put("from", "")
                put("payload", payload)
            }
            ws.send(env.toString())
        }

        fun awaitControlPayload(expectedType: String): JSONObject {
            val deadline = System.currentTimeMillis() + 6000L
            while (running.get() && System.currentTimeMillis() < deadline) {
                if (closedLatch.count == 0L) {
                    throw failure.get() ?: IllegalStateException("中继握手时连接断开")
                }
                val line = textQueue.poll(300, TimeUnit.MILLISECONDS) ?: continue
                val obj = JSONObject(line)
                if (obj.optString("event") == "host_offline") {
                    throw IllegalStateException("PC 端已离线")
                }
                val payload = obj.optJSONObject("payload") ?: continue
                if (payload.optString("type") == expectedType) {
                    return payload
                }
            }
            throw IllegalStateException("等待中继控制消息 $expectedType 超时")
        }

        // 1. Hello -> Welcome
        sendRelayEnvelope(buildHelloJson(null))
        val welcome = awaitControlPayload("welcome")
        val hostName = welcome.optString("host_name", "PC")
        var activeSpecJson = welcome.getJSONObject("spec")

        // 2. X25519 KeyExchange -> wrapped RoomAudioKey
        sendRelayEnvelope(buildKeyExchangeJson(NativeCore.getClientX25519Pub(handle)))
        val kexReply = awaitControlPayload("key_exchange")
        val hostX25519Pub = kexReply.getString("x25519_pub_b64")
        val wrappedRoomKey = kexReply.optString("encrypted_room_key_b64", "")
        val keyId = kexReply.optInt("key_id", 1)

        // 3. Negotiate custom codec / bitrate / frame / jitter tuning
        sendRelayEnvelope(buildStreamConfigJson(config.preset, config.tuning))
        val cfgAck = awaitControlPayload("stream_config")
        if (cfgAck.has("spec")) {
            activeSpecJson = cfgAck.getJSONObject("spec")
        }

        // Preserve requested scene buffers. UDP can drain the relay cushion gradually.
        val directJitterMs = maxOf(
            160,
            config.tuning.targetJitterMs,
            activeSpecJson.optInt("target_jitter_ms", 0),
        ).coerceAtMost(3000)
        val localJitterMs = maxOf(240, directJitterMs)
        activeSpecJson.put("target_jitter_ms", localJitterMs)

        val fingerprint = configureRustReceiver(
            handle,
            activeSpecJson,
            hostX25519Pub,
            wrappedRoomKey,
            keyId,
            orderedStream = true,
        )

        if (!isGenActive(myGen)) return
        stopPlayoutThread()
        initAudioTrack(activeSpecJson.optInt("sample_rate", 48000), localJitterMs, isRelay = true)
        pipelineReady.set(true)
        startPlayoutThread(handle, myGen)
        onConnected()

        _stats.value = _stats.value.copy(
            connected = true,
            activeChannel = "公网中继 (WSS)",
            startedAt = SystemClock.elapsedRealtime(), samples = emptyList(), frameMs = activeSpecJson.optInt("frame_duration_ms", config.tuning.frameMs),
            rttMs = null, relayRttMs = null, p2pRttMs = null, p2p = false,
            hostName = hostName,
            encrypted = wrappedRoomKey.isNotEmpty(),
            keyFingerprint = fingerprint,
            statusText = "已连接到 $hostName (公网中继 · 正在尝试 P2P 打洞直连...)"
        )
        onConnectionStateChanged?.invoke()

        // Start non-blocking P2P UDP hole-punching upgrade over the existing WSS signaling channel.
        val puncher = P2pHolePuncher(
            onAudioFrame = { buf, len ->
                val accepted = pipelineReady.get() && isGenActive(myGen) && pushAndWake(handle, buf, len)
                if (accepted) bytesCounter.addAndGet(len.toLong())
                accepted
            },
            onP2pStateChanged = { active ->
                if (!isGenActive(myGen) || nativeHandle.get() != handle) return@P2pHolePuncher
                // Keep queued audio while switching the target and loss policy.
                runCatching { NativeCore.changeRoute(handle, if (active) directJitterMs else localJitterMs, !active) }
                _stats.update { current ->
                    current.copy(
                        p2p = active, p2pRttMs = null,
                        activeChannel = if (active) "P2P 直连 (UDP)" else "公网中继 (WSS)",
                        statusText = if (active) {
                            "已连接到 $hostName (P2P 打洞直连 · ${config.preset.label})"
                        } else {
                            "已连接到 $hostName (公网中继回落 · ${config.preset.label})"
                        }
                    )
                }
                onConnectionStateChanged?.invoke()
            }
        )
        p2pPuncher = puncher
        activeP2pPuncher = puncher
        scope.launch(Dispatchers.IO) {
            if (!isGenActive(myGen)) return@launch
            runCatching {
                val offer = puncher.startAndBuildOffer()
                if (isGenActive(myGen)) {
                    sendRelayEnvelope(offer)
                }
            }
        }

        // Monitor relay lifecycle events, P2P answer, and periodic RTT heartbeat.
        var lastRelayHbSent = -4000L
        var lastRelayAck = 0L
        try {
            while (isGenActive(myGen) && closedLatch.count > 0L) {
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastRelayHbSent >= 4000L) {
                    lastRelayHbSent = nowMs
                    if (nowMs - lastRelayAck > 10_000 && _stats.value.relayRttMs != null) {
                        _stats.update { it.copy(relayRttMs = null) }
                    }
                    val curStats = _stats.value
                    sendRelayEnvelope(JSONObject().apply {
                        put("type", "heartbeat")
                        put("client_time_ms", nowMs)
                        put("lost_packets", curStats.packetsLost)
                        put("jitter_ms", curStats.jitterMs.toInt().coerceAtLeast(0))
                        (if (curStats.p2p) curStats.p2pRttMs else curStats.relayRttMs)?.let { put("rtt_ms", it) }
                    })
                }
                val line = textQueue.poll(1000, TimeUnit.MILLISECONDS) ?: continue
                val obj = JSONObject(line)
                if (obj.optString("event") == "host_offline") {
                    throw IllegalStateException("PC 端已断开中继")
                }
                val payload = obj.optJSONObject("payload") ?: continue
                when (payload.optString("type")) {
                    "p2p_answer" -> puncher.handleAnswer(payload)
                    "heartbeat_ack" -> {
                        val sentAt = payload.optLong("client_time_ms", 0L)
                        if (sentAt == lastRelayHbSent && isGenActive(myGen)) {
                            lastRelayAck = SystemClock.elapsedRealtime()
                            val rtt = (lastRelayAck - sentAt).coerceIn(0L, 60_000L).toInt()
                            _stats.update { it.copy(relayRttMs = rtt) }
                        }
                    }
                }
            }
            failure.get()?.let { throw it }
        } finally {
            puncher.close()
            p2pPuncher = null
            if (activeP2pPuncher === puncher) activeP2pPuncher = null
        }
    }

    private fun configureRustReceiver(
        handle: Long,
        specJson: JSONObject,
        hostX25519Pub: String,
        wrappedRoomKey: String,
        keyId: Int,
        orderedStream: Boolean,
    ): String {
        val cfgRes = NativeCore.configureSession(
            handle,
            specJson.toString(),
            hostX25519Pub,
            wrappedRoomKey,
            keyId,
            orderedStream,
        )
        if (!cfgRes.startsWith("OK:")) {
            throw IllegalStateException("初始化解密与解码器失败: $cfgRes")
        }
        return cfgRes.removePrefix("OK:")
    }

    private fun buildHelloJson(udpListenPort: Int?): JSONObject = JSONObject().apply {
        put("type", "hello")
        put("device_id", "android-${Build.MODEL}")
        put("device_name", "${Build.MANUFACTURER} ${Build.MODEL}")
        put("ed25519_pub_b64", "")
        put("protocol_version", 1)
        if (udpListenPort != null) {
            put("udp_listen_port", udpListenPort)
        } else {
            put("udp_listen_port", JSONObject.NULL)
        }
    }

    private fun buildKeyExchangeJson(clientPubB64: String): JSONObject = JSONObject().apply {
        put("type", "key_exchange")
        put("x25519_pub_b64", clientPubB64)
        put("encrypted_room_key_b64", JSONObject.NULL)
        put("key_id", 0)
    }

    private fun buildStreamConfigJson(preset: QualityPreset, tuning: StreamTuning): JSONObject {
        val safeFrameMs = if (tuning.codec == AudioCodecOption.PCM16_LOSSLESS) {
            minOf(tuning.frameMs, 10)
        } else {
            tuning.frameMs
        }
        val safeBitrate = if (tuning.codec == AudioCodecOption.PCM16_LOSSLESS) {
            1536
        } else {
            tuning.bitrateKbps.coerceIn(32, 320)
        }
        val safeFec = if (tuning.codec == AudioCodecOption.PCM16_LOSSLESS) false else tuning.fec
        val reqSpecObj = JSONObject().apply {
            put("codec", tuning.codec.wireName)
            put("sample_rate", 48000)
            put("channels", 2)
            put("frame_duration_ms", safeFrameMs)
            put("bitrate_kbps", safeBitrate)
            put("fec", safeFec)
            put("target_jitter_ms", tuning.targetJitterMs.coerceIn(10, 3000))
        }
        return JSONObject().apply {
            put("type", "stream_config")
            put("preset", preset.wireName)
            put("spec", reqSpecObj)
        }
    }

    private fun buildRelayClientUrl(rawUrl: String, room: String, key: String): String {
        val base = rawUrl.trim().trimEnd('/')
        val sep = if (base.contains("?")) "&" else "?"
        val encRoom = URLEncoder.encode(room.trim(), "UTF-8")
        val sb = StringBuilder("$base${sep}room=$encRoom&role=client")
        if (key.isNotBlank()) {
            sb.append("&token=").append(URLEncoder.encode(key.trim(), "UTF-8"))
        }
        return sb.toString()
    }

    private fun pushAndWake(handle: Long, data: ByteArray, length: Int): Boolean {
        if (!NativeCore.pushPacket(handle, data, length)) return false
        java.util.concurrent.locks.LockSupport.unpark(playoutThread)
        return true
    }

    private fun startPlayoutThread(handle: Long, myGen: Long) {
        val prev = playoutThread
        playoutThread = null
        if (prev != null) {
            prev.interrupt()
            runCatching { prev.join(300) }
        }
        synchronized(audioLock) {
            audioTrack?.let {
                if (it.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    runCatching { it.play() }
                }
            }
        }
        val t = Thread({
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
            while (isGenActive(myGen) && !Thread.currentThread().isInterrupted) {
                if (pausedByFocus.get()) {
                    // Drain incoming PCM frames so Rust's jitter buffer never overflows
                    // or builds up stale multi-second lag while another app holds focus.
                    val drained = runCatching { NativeCore.pullPcmFrame(handle) }.getOrNull()
                    if (drained == null) {
                        java.util.concurrent.locks.LockSupport.parkNanos(4_000_000L)
                    }
                    continue
                }
                val pcm = runCatching { NativeCore.pullPcmFrame(handle) }.getOrNull()
                if (pcm == null) {
                    java.util.concurrent.locks.LockSupport.parkNanos(4_000_000L)
                } else {
                    val softGain = if (!isMuted && currentVolume > 1.0f) currentVolume else 1.0f
                    if (softGain > 1.001f) {
                        applySoftwareGainPcm16(pcm, softGain)
                    }
                    updateSpectrumFromPcm16(pcm)
                    var offset = 0
                    while (offset < pcm.size && isGenActive(myGen) && !pausedByFocus.get() && !Thread.currentThread().isInterrupted) {
                        val written = synchronized(audioLock) {
                            val track = audioTrack
                            if (track == null || !isGenActive(myGen)) {
                                -1
                            } else {
                                runCatching {
                                    track.write(pcm, offset, pcm.size - offset, AudioTrack.WRITE_NON_BLOCKING)
                                        .also { if (it > 0) trackFramesWritten += it / 4 }
                                }.getOrDefault(-1)
                            }
                        }
                        if (written < 0) break
                        if (written == 0) {
                            try { Thread.sleep(4) } catch (_: InterruptedException) { break }
                        } else {
                            offset += written
                        }
                    }
                }
            }
        }, "AudioShare-Playout-$myGen")
        t.start()
        playoutThread = t
    }

    private fun stopPlayoutThread() {
        val t = playoutThread
        playoutThread = null
        if (t == null) return
        t.interrupt()
        // Pause/flush before join so any in-progress AudioTrack write unblocks immediately.
        synchronized(audioLock) {
            audioTrack?.let {
                runCatching { it.pause() }
                runCatching { it.flush() }
            }
        }
        runCatching { t.join(500) }
    }

    private fun receiveUdpLoop(
        handle: Long,
        udpSocket: DatagramSocket,
        controlSocket: Socket,
        controlWriter: OutputStreamWriter,
        controlInput: BufferedInputStream,
        myGen: Long,
    ) {
        udpSocket.soTimeout = 1000
        val lastAck = AtomicLong(SystemClock.elapsedRealtime())
        val heartbeat = Thread({
            try {
                while (isGenActive(myGen) && !controlSocket.isClosed) {
                    val start = SystemClock.elapsedRealtime()
                    val sent = System.currentTimeMillis()
                    val curStats = _stats.value
                    val request = JSONObject().apply {
                        put("type", "heartbeat")
                        put("client_time_ms", sent)
                        put("lost_packets", curStats.packetsLost)
                        put("jitter_ms", curStats.jitterMs.toInt().coerceAtLeast(0))
                        if (curStats.rttMs != null) put("rtt_ms", curStats.rttMs)
                    }
                    controlWriter.write(request.toString() + "\n")
                    controlWriter.flush()
                    while (isGenActive(myGen)) {
                        val remaining = start + 3000 - SystemClock.elapsedRealtime()
                        if (remaining <= 0) break
                        controlSocket.soTimeout = remaining.toInt()
                        val line = try {
                            readLineUtf8(controlInput) ?: return@Thread
                        } catch (_: java.net.SocketTimeoutException) {
                            break
                        }
                        val ack = JSONObject(line)
                        if (ack.optString("type") == "heartbeat_ack" &&
                            ack.optLong("client_time_ms") == sent
                        ) {
                            val rtt = (SystemClock.elapsedRealtime() - start).coerceIn(0L, 60_000L).toInt()
                            _stats.update { it.copy(rttMs = rtt) }
                            lastAck.set(SystemClock.elapsedRealtime())
                            break
                        }
                    }
                    Thread.sleep((start + 3000 - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                }
            } catch (_: Exception) {
                // Closing UDP wakes the receiver and returns control to the reconnect loop.
            } finally {
                udpSocket.close()
            }
        }, "AudioShare-Heartbeat")
        heartbeat.start()
        val buf = ByteArray(8192)
        val packet = DatagramPacket(buf, buf.size)
        try {
            while (isGenActive(myGen)) {
                if (SystemClock.elapsedRealtime() - lastAck.get() >= 9000) {
                    throw java.net.SocketTimeoutException("PC 心跳超时")
                }
                try {
                    packet.length = buf.size
                    udpSocket.receive(packet)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                }
                if (pushAndWake(handle, buf, packet.length)) {
                    bytesCounter.addAndGet(packet.length.toLong())
                }
            }
        } finally {
            heartbeat.interrupt()
            controlSocket.close()
        }
    }

    private fun receiveTcpLoop(handle: Long, input: DataInputStream, myGen: Long) {
        val frameBuf = ByteArray(8192)
        while (isGenActive(myGen)) {
            val frameLen = input.readUnsignedShort()
            if (frameLen <= 0 || frameLen > frameBuf.size) {
                throw IllegalStateException("非法帧长度: $frameLen")
            }
            input.readFully(frameBuf, 0, frameLen)
            if (pushAndWake(handle, frameBuf, frameLen)) {
                bytesCounter.addAndGet(frameLen.toLong())
            }
        }
    }

    private fun initAudioTrack(sampleRate: Int, targetJitterMs: Int, isRelay: Boolean) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        audioAttrs = attrs

        val shouldStartPaused = if (!currentAllowMix) {
            val focusReq = buildFocusRequest(attrs)
            focusRequest = focusReq
            val focusRes = runCatching { audioManager.requestAudioFocus(focusReq) }
                .getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            focusRes == AudioManager.AUDIOFOCUS_REQUEST_DELAYED
        } else {
            focusRequest = null
            false
        }
        updatePausedByFocus(shouldStartPaused)

        val channelMask = AudioFormat.CHANNEL_OUT_STEREO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        // 3840 bytes = 20ms at 48kHz stereo PCM16.
        // Scale hardware ring smoothly while keeping it below targetJitterMs so Rust's queue never starves.
        val bufferSize = when {
            isRelay || targetJitterMs >= 200 -> maxOf(minBuf, sampleRate * 4 / 10)
            targetJitterMs <= 20 -> minBuf // ultra-low latency for gaming
            else -> maxOf(minBuf, sampleRate * 4 / 25) // 40 ms stereo PCM16
        }
        val perfMode = if (!isRelay && targetJitterMs <= 60) {
            AudioTrack.PERFORMANCE_MODE_LOW_LATENCY
        } else {
            AudioTrack.PERFORMANCE_MODE_NONE
        }

        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .setEncoding(encoding)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(perfMode)
            .build()

        synchronized(audioLock) {
            track.setVolume(if (isMuted) 0f else currentVolume.coerceAtMost(1f))
            if (!shouldStartPaused) {
                track.play()
            }
            trackFramesWritten = 0L
            audioTrack = track
        }
    }

    private fun releaseAudio() {
        synchronized(audioLock) {
            focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
            focusRequest = null
            audioAttrs = null
            pausedByFocus.set(false)
            audioTrack?.let {
                runCatching { it.pause() }
                runCatching { it.flush() }
                runCatching { it.release() }
            }
            audioTrack = null
        }
    }

    private fun readLineUtf8(input: BufferedInputStream): String? {
        val bytes = ArrayList<Byte>(256)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (bytes.isEmpty()) null else String(bytes.toByteArray(), Charsets.UTF_8)
            }
            if (b == '\n'.code) {
                return String(bytes.toByteArray(), Charsets.UTF_8).trimEnd('\r')
            }
            bytes.add(b.toByte())
        }
    }
}
