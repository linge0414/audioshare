package com.audioshare.app.audio

import android.app.Notification
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.service.quicksettings.TileService
import com.audioshare.app.MainActivity
import com.audioshare.app.R
import org.json.JSONArray

class AudioShareService : Service() {
    companion object {
        const val CHANNEL_ID = "audioshare_playback"
        const val NOTIFICATION_ID = 1001
        const val STOP_MIC = "com.audioshare.app.STOP_MIC"
        const val ACTION_STOP = "com.audioshare.app.ACTION_STOP"
        const val ACTION_TOGGLE_MUTE = "com.audioshare.app.ACTION_TOGGLE_MUTE"
        const val ACTION_START_LAST = "com.audioshare.app.ACTION_START_LAST"

        @Volatile var isRunning: Boolean = false
        @Volatile var isPausedByFocus: Boolean = false
        @Volatile var isMuted: Boolean = false
        @Volatile var activeSubtitle: String = ""
    }

    inner class LocalBinder : Binder() {
        fun getService(): AudioShareService = this@AudioShareService
    }

    val mic = MicUplinkEngine()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var micForeground = false

    private fun foreground(text: String, playback: Boolean, recording: Boolean) {
        if (!playback && !recording) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        val note = buildNotification(text, engine.stats.value.muted)
        if (Build.VERSION.SDK_INT >= 30) {
            val types = (if (playback) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0) or
                (if (recording) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0)
            startForeground(NOTIFICATION_ID, note, types)
        } else if (Build.VERSION.SDK_INT == 29 && playback) {
            startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } else {
            startForeground(NOTIFICATION_ID, note)
        }
    }

    fun startMic(host: String) {
        try {
            micForeground = true
            foreground("麦克风已开启", engine.stats.value.running, true)
            engine.startMic(mic, host) {
                mainHandler.post {
                    if (micForeground && !mic.state.value.running) finishMic()
                }
            }
        } catch (e: Exception) {
            mic.fail(e.message ?: "无法启动麦克风")
            finishMic()
        }
    }

    private fun finishMic() {
        micForeground = false
        foreground("麦克风已关闭", engine.stats.value.running, false)
        syncNotificationAndMediaSession()
    }

    fun stopMic() {
        mic.stop()
        if (micForeground) finishMic()
    }

    private val binder = LocalBinder()
    lateinit var engine: AudioReceiverEngine
        private set
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSession? = null
    private var lastConfig: ConnectionConfig? = null
    private val lockScreenArt: Bitmap by lazy { createLockScreenArtwork() }
    private var noisyReceiverRegistered = false
    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && engine.stats.value.running) {
                engine.setMuted(true)
                syncNotificationAndMediaSession(customText = "耳机已断开，已自动静音防止外放 · 点击恢复")
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val caps = connectivityManager?.getNetworkCapabilities(network)
            val isWifi = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            engine.notifyNetworkChanged(isWifi)
        }

        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            if (isWifi) {
                engine.notifyNetworkChanged(true)
            }
        }

        override fun onLost(network: Network) {
            engine.notifyNetworkChanged(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        engine = AudioReceiverEngine(this)
        val prefs = getSharedPreferences("audioshare_prefs", Context.MODE_PRIVATE)
        val savedVol = prefs.getFloat("last_volume", 1.0f)
        engine.setVolume(savedVol)
        val savedMicGain = prefs.getFloat("mic_gain", 1.0f)
        mic.setGain(savedMicGain)
        engine.onFocusStateChanged = {
            syncNotificationAndMediaSession()
        }
        engine.onConnectionStateChanged = {
            syncNotificationAndMediaSession()
        }
        createNotificationChannel()
        initMediaSession()
        registerNetworkCallback()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP_MIC -> stopMic()
            ACTION_STOP -> {
                stopStreaming()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START_LAST -> {
                val cfg = lastConfig ?: loadLastSavedConfig()
                if (cfg != null) {
                    startStreaming(cfg)
                } else {
                    stopSelf()
                    return START_NOT_STICKY
                }
            }
            ACTION_TOGGLE_MUTE -> {
                val cur = engine.stats.value
                if (cur.pausedByFocus) {
                    engine.setMuted(false)
                    engine.resumeFromFocusLoss()
                } else {
                    engine.setMuted(!cur.muted)
                }
                syncNotificationAndMediaSession()
            }
        }
        return START_STICKY
    }

    private fun loadLastSavedConfig(): ConnectionConfig? {
        val prefs = getSharedPreferences("audioshare_prefs", Context.MODE_PRIVATE)
        val lanHost = prefs.getString("lan_host", "")?.trim().orEmpty()
        val port = prefs.getString("port", "19000")?.toIntOrNull() ?: 19000
        val relayUrl = prefs.getString("relay_url", "")?.trim().orEmpty()
        val roomId = prefs.getString("room_id", "")?.trim().orEmpty()
        val relayKey = prefs.getString("relay_key", "")?.trim().orEmpty()
        val allowMix = prefs.getBoolean("allow_mix_audio", false)
        if (lanHost.isEmpty() && (relayUrl.isEmpty() || roomId.isEmpty())) {
            return null
        }

        var mode = TransportMode.AUTO
        var preset = QualityPreset.BALANCED
        var tuning = StreamTuning.fromPreset(preset)
        val sceneId = prefs.getString("scene_id", null)
        val scenesRaw = prefs.getString("all_scenes_json", null)
        if (!scenesRaw.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(scenesRaw)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    if (obj.optString("id") == sceneId || (sceneId == null && i == 0)) {
                        mode = runCatching { TransportMode.valueOf(obj.optString("mode", mode.name)) }.getOrDefault(mode)
                        preset = runCatching { QualityPreset.valueOf(obj.optString("preset", preset.name)) }.getOrDefault(preset)
                        val codec = if (obj.optString("codec") == AudioCodecOption.PCM16_LOSSLESS.wireName) {
                            AudioCodecOption.PCM16_LOSSLESS
                        } else {
                            AudioCodecOption.OPUS
                        }
                        tuning = StreamTuning(
                            codec = codec,
                            frameMs = obj.optInt("frameMs", preset.frameMs),
                            bitrateKbps = obj.optInt("bitrateKbps", preset.bitrateKbps),
                            targetJitterMs = obj.optInt("targetJitterMs", preset.targetJitterMs),
                            fec = obj.optBoolean("fec", preset.fec),
                        )
                        break
                    }
                }
            }
        }
        return ConnectionConfig(
            lanHost = lanHost,
            port = port,
            relayUrl = relayUrl,
            roomId = roomId,
            relayKey = relayKey,
            mode = mode,
            preset = preset,
            tuning = tuning,
            allowMixWithOtherApps = allowMix,
        )
    }

    private fun syncNotificationAndMediaSession(customText: String? = null) {
        val cur = engine.stats.value
        isRunning = cur.running
        isPausedByFocus = cur.pausedByFocus
        isMuted = cur.muted
        activeSubtitle = when {
            cur.connected -> cur.activeChannel
            cur.running -> "正在连接..."
            else -> ""
        }
        requestTileRefresh()
        if (!cur.running) return
        val paused = cur.muted || cur.pausedByFocus
        val modeLabel = lastConfig?.mode?.label ?: cur.mode.label
        val text = customText ?: when {
            cur.pausedByFocus -> "已因其他应用暂停 · 点击恢复"
            cur.muted -> "已静音 · 点击恢复"
            cur.connected -> "正在收听 (${cur.activeChannel})"
            else -> "正在接收 PC 音频 ($modeLabel)"
        }
        val title = when {
            cur.pausedByFocus -> "AudioShare 已暂停"
            cur.muted -> "AudioShare 已静音"
            else -> "AudioShare · ${cur.hostName.ifBlank { modeLabel }}"
        }
        updateMediaSessionState(isPlaying = !paused, title = title)
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification(text, paused))
    }

    private fun createLockScreenArtwork(): Bitmap {
        val size = 256
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, size.toFloat(), size.toFloat(),
                0xFF2563EB.toInt(), 0xFF06B6D4.toInt(),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawRoundRect(0f, 0f, size.toFloat(), size.toFloat(), 48f, 48f, bgPaint)
        val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 14f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val path = Path().apply {
            moveTo(42f, 128f)
            lineTo(74f, 128f)
            lineTo(94f, 74f)
            lineTo(128f, 182f)
            lineTo(162f, 92f)
            lineTo(182f, 128f)
            lineTo(214f, 128f)
        }
        canvas.drawPath(path, wavePaint)
        return bmp
    }

    private fun requestTileRefresh() {
        runCatching {
            TileService.requestListeningState(
                this,
                ComponentName(this, AudioShareTileService::class.java)
            )
        }
        AudioShareWidgetProvider.updateAllWidgets(this)
    }

    private fun registerNoisyReceiver() {
        if (noisyReceiverRegistered) return
        registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
        noisyReceiverRegistered = true
    }

    private fun unregisterNoisyReceiver() {
        if (!noisyReceiverRegistered) return
        runCatching { unregisterReceiver(noisyReceiver) }
        noisyReceiverRegistered = false
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        runCatching {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            connectivityManager = cm
            val req = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        runCatching { connectivityManager?.unregisterNetworkCallback(networkCallback) }
        networkCallbackRegistered = false
    }

    fun startStreaming(config: ConnectionConfig) {
        if (micForeground) stopMic()
        lastConfig = config
        isRunning = true
        isPausedByFocus = false
        isMuted = engine.stats.value.muted
        activeSubtitle = "正在连接..."
        acquireWakeLock()
        registerNoisyReceiver()
        updateMediaSessionState(isPlaying = true, title = "AudioShare · ${config.mode.label}")
        foreground("正在接收 PC 音频 (${config.mode.label} · ${config.tuning.shortLabel()})", true, false)
        engine.start(config)
        requestTileRefresh()
    }

    fun stopStreaming() {
        micForeground = false
        mic.stop()
        engine.stop()
        unregisterNoisyReceiver()
        isRunning = false
        isPausedByFocus = false
        activeSubtitle = ""
        updateMediaSessionState(isPlaying = false, title = "AudioShare 已停止")
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        requestTileRefresh()
    }

    override fun onDestroy() {
        micForeground = false
        mic.stop()
        unregisterNoisyReceiver()
        unregisterNetworkCallback()
        isRunning = false
        isPausedByFocus = false
        activeSubtitle = ""
        requestTileRefresh()
        engine.destroy()
        mediaSession?.release()
        mediaSession = null
        releaseWakeLock()
        super.onDestroy()
    }

    private fun initMediaSession() {
        val session = MediaSession(this, "AudioShareMediaSession").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    engine.setMuted(false)
                    if (engine.stats.value.running) {
                        engine.resumeFromFocusLoss()
                        syncNotificationAndMediaSession()
                    } else {
                        lastConfig?.let { startStreaming(it) }
                    }
                }

                override fun onPause() {
                    engine.setMuted(true)
                    syncNotificationAndMediaSession()
                }

                override fun onStop() {
                    stopStreaming()
                    stopSelf()
                }
            })
            isActive = true
        }
        mediaSession = session
    }

    private fun updateMediaSessionState(isPlaying: Boolean, title: String) {
        val session = mediaSession ?: return
        val stateCode = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val state = PlaybackState.Builder()
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_PLAY_PAUSE or
                    PlaybackState.ACTION_STOP
            )
            .setState(stateCode, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (isPlaying) 1f else 0f)
            .build()
        session.setPlaybackState(state)
        val subtitle = AudioShareService.activeSubtitle.ifBlank { "PC 无线音频" }
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, "AudioShare E2EE")
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, lockScreenArt)
                .build()
        )
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioShare::PlaybackLock")
            .apply { acquire() }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "AudioShare 音频接收",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "保持锁屏与后台持续接收电脑音频"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(contentText: String, isMuted: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val muteIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, AudioShareService::class.java).apply { action = ACTION_TOGGLE_MUTE },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, AudioShareService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(if (micForeground) "AudioShare · 麦克风已开启" else "AudioShare 运行中")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_qs_audioshare)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    if (isMuted) "恢复声音" else "静音",
                    muteIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    null,
                    "断开",
                    stopIntent
                ).build()
            )

        if (micForeground) {
            val off = PendingIntent.getService(this, 3,
                Intent(this, AudioShareService::class.java).apply { action = STOP_MIC },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(Notification.Action.Builder(null, "关闭麦克风", off).build())
        }
        mediaSession?.sessionToken?.let { token ->
            builder.style = Notification.MediaStyle()
                .setMediaSession(token)
                .setShowActionsInCompactView(0, 1)
                .apply { if (micForeground) setShowActionsInCompactView(0, 1, 2) }
        }
        return builder.build()
    }
}
