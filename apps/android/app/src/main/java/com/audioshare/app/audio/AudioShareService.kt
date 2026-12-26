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
import android.graphics.drawable.Icon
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
    private var destroyed = false
    private val refreshPlayback = Runnable { syncNotificationAndMediaSession() }

    private fun scheduleRefresh() {
        // The audio worker and the network thread may report the same transition.
        mainHandler.removeCallbacks(refreshPlayback)
        mainHandler.post(refreshPlayback)
    }

    private fun foreground(text: String, playback: Boolean, recording: Boolean) {
        if (!playback && !recording) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            return
        }
        val note = buildNotification(text, engine.stats.value.muted, playback)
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
            syncNotificationAndMediaSession()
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
                mainHandler.removeCallbacks(refreshPlayback)
                syncNotificationAndMediaSession(customText = "耳机已断开，已自动静音防止外放")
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
        engine.onFocusStateChanged = { scheduleRefresh() }
        engine.onConnectionStateChanged = { scheduleRefresh() }
        createNotificationChannel()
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
                if (!cur.running) return START_NOT_STICKY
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
        if (destroyed) return
        mainHandler.removeCallbacks(refreshPlayback)
        val cur = engine.stats.value
        isRunning = cur.running
        isPausedByFocus = cur.pausedByFocus
        isMuted = cur.muted
        activeSubtitle = when {
            cur.connected -> cur.activeChannel
            cur.running -> "正在连接…"
            else -> ""
        }
        requestTileRefresh()
        if (!cur.running) {
            releaseMediaSession()
            return
        }
        val paused = cur.muted || cur.pausedByFocus
        val title = when {
            cur.pausedByFocus -> "其他应用正在播放"
            cur.muted -> "收听已静音"
            !cur.connected -> "正在连接电脑…"
            else -> "正在收听"
        }
        // Keep computer names, addresses and room codes off the lock screen.
        val detail = listOfNotNull(
            cur.activeChannel.takeIf { cur.connected },
            "已加密".takeIf { cur.connected && cur.encrypted },
            "麦克风开启".takeIf { micForeground }
        ).joinToString(" · ").ifEmpty { "电脑音频" }
        updateMediaSessionState(!paused, title, detail)
        getSystemService(NotificationManager::class.java).notify(
            NOTIFICATION_ID, buildNotification(customText ?: "$title · $detail", paused, true)
        )
    }

    private fun createLockScreenArtwork(): Bitmap {
        val bitmap = Bitmap.createBitmap(384, 384, Bitmap.Config.ARGB_8888)
        getDrawable(R.drawable.ic_audioshare_brand)?.apply {
            setBounds(0, 0, bitmap.width, bitmap.height)
            draw(Canvas(bitmap))
        }
        return bitmap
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
        if (mediaSession == null) initMediaSession()
        foreground("正在连接电脑…", true, false)
        engine.start(config)
        if (engine.stats.value.running) {
            syncNotificationAndMediaSession()
        } else {
            // Preserve the engine's startup error for the activity.
            unregisterNoisyReceiver()
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            syncNotificationAndMediaSession()
        }
    }

    fun stopStreaming() {
        micForeground = false
        mic.stop()
        engine.stop()
        unregisterNoisyReceiver()
        isRunning = false
        isPausedByFocus = false
        activeSubtitle = ""
        mainHandler.removeCallbacks(refreshPlayback)
        releaseMediaSession()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        requestTileRefresh()
    }

    override fun onDestroy() {
        destroyed = true
        engine.onConnectionStateChanged = null
        engine.onFocusStateChanged = null
        mainHandler.removeCallbacksAndMessages(null)
        micForeground = false
        mic.stop()
        unregisterNoisyReceiver()
        unregisterNetworkCallback()
        isRunning = false
        isPausedByFocus = false
        activeSubtitle = ""
        requestTileRefresh()
        engine.destroy()
        releaseMediaSession()
        releaseWakeLock()
        super.onDestroy()
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun releaseMediaSession() {
        val session = mediaSession ?: return
        mediaSession = null
        session.setPlaybackState(PlaybackState.Builder()
            .setState(PlaybackState.STATE_STOPPED, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
            .build())
        session.setMetadata(null)
        session.isActive = false
        session.release()
    }

    private fun initMediaSession() {
        mediaSession = MediaSession(this, "AudioShareMediaSession").apply {
            setSessionActivity(openApp())
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (!engine.stats.value.running) return
                    engine.setMuted(false)
                    if (engine.stats.value.pausedByFocus) engine.resumeFromFocusLoss()
                    syncNotificationAndMediaSession()
                }

                override fun onPause() {
                    // Keep receiving live audio so resuming never replays stale audio.
                    if (engine.stats.value.running) engine.setMuted(true)
                }

                override fun onStop() {
                    if (!engine.stats.value.running) return
                    stopStreaming()
                    stopSelf()
                }

                override fun onCustomAction(action: String, extras: android.os.Bundle?) {
                    when (action) {
                        ACTION_STOP -> onStop()
                        STOP_MIC -> if (micForeground) stopMic()
                    }
                }
            })
        }
    }

    private fun updateMediaSessionState(isPlaying: Boolean, title: String, detail: String) {
        if (mediaSession == null) initMediaSession()
        val session = mediaSession ?: return
        val code = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        val playback = PlaybackState.Builder()
            .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP)
            .setState(code, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (isPlaying) 1f else 0f)
            .addCustomAction(ACTION_STOP, "断开", R.drawable.ic_disconnect)
        if (micForeground) playback.addCustomAction(STOP_MIC, "关闭麦克风", R.drawable.ic_mic_stop)
        session.setPlaybackState(playback.build())
        session.setMetadata(MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, detail)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "AudioShare")
            .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, detail)
            .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, lockScreenArt)
            .build())
        session.isActive = true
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

    private fun buildNotification(contentText: String, paused: Boolean, playback: Boolean): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(if (micForeground) "AudioShare · 麦克风已开启" else "AudioShare")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_qs_audioshare)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setContentIntent(openApp())

        fun control(id: Int, action: String, label: String, icon: Int) {
            val intent = PendingIntent.getService(
                this, id, Intent(this, AudioShareService::class.java).setAction(action),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(Notification.Action.Builder(
                Icon.createWithResource(this, icon), label, intent
            ).build())
        }

        if (playback) {
            control(1, ACTION_TOGGLE_MUTE, if (paused) "恢复声音" else "静音",
                if (paused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause)
            control(2, ACTION_STOP, "断开", R.drawable.ic_disconnect)
            mediaSession?.sessionToken?.let { token ->
                builder.style = Notification.MediaStyle().setMediaSession(token).apply {
                    if (micForeground) setShowActionsInCompactView(0, 1, 2)
                    else setShowActionsInCompactView(0, 1)
                }
            }
        }
        if (micForeground) control(3, STOP_MIC, "关闭麦克风", R.drawable.ic_mic_stop)
        return builder.build()
    }
}
