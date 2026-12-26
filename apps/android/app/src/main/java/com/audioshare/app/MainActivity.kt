package com.audioshare.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import com.audioshare.app.update.DEFAULT_UPDATE_URL
import com.audioshare.app.update.UpdateCheckResult
import com.audioshare.app.update.UpdateChecker
import com.audioshare.app.update.UpdateInfo
import com.audioshare.app.discovery.DiscoveredPc
import com.audioshare.app.discovery.LanDiscovery
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.audioshare.app.audio.AudioCodecOption
import com.audioshare.app.audio.AudioShareService
import com.audioshare.app.audio.ConnectionConfig
import com.audioshare.app.audio.MicUplinkState
import com.audioshare.app.i18n.AppLanguage
import com.audioshare.app.i18n.UiStrings
import com.audioshare.app.i18n.resolveStrings
import com.audioshare.app.audio.QualityPreset
import com.audioshare.app.audio.StreamStats
import com.audioshare.app.audio.StreamTuning
import com.audioshare.app.audio.TransportMode
import com.audioshare.app.core.NativeCore
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.roundToInt

data class PairedPcProfile(
    val id: String,
    val name: String,
    val lanHost: String,
    val port: String,
    val relayUrl: String,
    val roomId: String,
    val relayKey: String,
    val lastUsedAt: Long = System.currentTimeMillis(),
)

private fun loadPairedPcs(rawJson: String?, fallbackLan: String, fallbackPort: String, fallbackRelay: String, fallbackRoom: String, fallbackKey: String): List<PairedPcProfile> {
    val parsed = if (rawJson.isNullOrBlank()) {
        emptyList()
    } else {
        runCatching {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(
                        PairedPcProfile(
                            id = obj.getString("id"),
                            name = obj.optString("name", "PC"),
                            lanHost = obj.optString("lanHost", ""),
                            port = obj.optString("port", "19000"),
                            relayUrl = obj.optString("relayUrl", ""),
                            roomId = obj.optString("roomId", ""),
                            relayKey = obj.optString("relayKey", ""),
                            lastUsedAt = obj.optLong("lastUsedAt", 0L),
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
    if (parsed.isNotEmpty()) return parsed.sortedByDescending { it.lastUsedAt }
    if (fallbackLan.isNotBlank() || (fallbackRelay.isNotBlank() && fallbackRoom.isNotBlank())) {
        val key = fallbackRoom.ifBlank { fallbackLan }
        return listOf(
            PairedPcProfile(
                id = "pc_$key",
                name = if (fallbackRoom.isNotBlank()) "PC ($fallbackRoom)" else fallbackLan,
                lanHost = fallbackLan,
                port = fallbackPort,
                relayUrl = fallbackRelay,
                roomId = fallbackRoom,
                relayKey = fallbackKey,
            )
        )
    }
    return emptyList()
}

private fun serializePairedPcs(pcs: List<PairedPcProfile>): String {
    val arr = JSONArray()
    pcs.take(12).forEach { p ->
        arr.put(JSONObject().apply {
            put("id", p.id)
            put("name", p.name)
            put("lanHost", p.lanHost)
            put("port", p.port)
            put("relayUrl", p.relayUrl)
            put("roomId", p.roomId)
            put("relayKey", p.relayKey)
            put("lastUsedAt", p.lastUsedAt)
        })
    }
    return arr.toString()
}

private fun upsertPairedPc(list: List<PairedPcProfile>, entry: PairedPcProfile): List<PairedPcProfile> {
    val matchKey = if (entry.roomId.isNotBlank()) {
        list.indexOfFirst { it.roomId.equals(entry.roomId, ignoreCase = true) && it.relayUrl == entry.relayUrl }
    } else {
        list.indexOfFirst { it.lanHost == entry.lanHost && it.port == entry.port }
    }
    val updated = list.toMutableList()
    if (matchKey >= 0) {
        val existing = updated[matchKey]
        updated[matchKey] = entry.copy(
            id = existing.id,
            name = if (entry.name.isNotBlank()) entry.name else existing.name,
            lastUsedAt = System.currentTimeMillis(),
        )
    } else {
        updated.add(0, entry.copy(lastUsedAt = System.currentTimeMillis()))
    }
    return updated.sortedByDescending { it.lastUsedAt }.take(12)
}

data class SceneItem(
    val id: String,
    val badge: String,
    val title: String,
    val mode: TransportMode,
    val preset: QualityPreset,
    val tuning: StreamTuning,
    val isBuiltIn: Boolean = false,
) {
    fun subtitle(): String {
        val modeLabel = when (mode) {
            TransportMode.AUTO -> "自动选路"
            TransportMode.WIFI_UDP -> "Wi-Fi"
            TransportMode.USB_TCP -> "USB"
            TransportMode.RELAY_WSS -> "中继/P2P"
        }
        return "$modeLabel · ${tuning.frameMs} ms\n${if (tuning.codec == AudioCodecOption.PCM16_LOSSLESS) "无损" else "${tuning.bitrateKbps}k"} · 缓冲 ${tuning.targetJitterMs} ms"
    }
}

private val BUILT_IN_SCENES = listOf(
    SceneItem(
        id = "office_music",
        badge = "🎵",
        title = "办公听歌",
        mode = TransportMode.AUTO,
        preset = QualityPreset.BALANCED,
        tuning = StreamTuning(AudioCodecOption.OPUS, frameMs = 20, bitrateKbps = 128, targetJitterMs = 40, fec = true),
        isBuiltIn = true,
    ),
    SceneItem(
        id = "low_latency",
        badge = "🎬",
        title = "看剧会议",
        mode = TransportMode.AUTO,
        preset = QualityPreset.LOW_LATENCY,
        tuning = StreamTuning(AudioCodecOption.OPUS, frameMs = 10, bitrateKbps = 96, targetJitterMs = 20, fec = false),
        isBuiltIn = true,
    ),
    SceneItem(
        id = "ultra_game",
        badge = "🎮",
        title = "极速游戏",
        mode = TransportMode.AUTO,
        preset = QualityPreset.LOW_LATENCY,
        tuning = StreamTuning(AudioCodecOption.OPUS, frameMs = 5, bitrateKbps = 64, targetJitterMs = 10, fec = false),
        isBuiltIn = true,
    ),
    SceneItem(
        id = "lossless_hifi",
        badge = "💿",
        title = "无损音乐",
        mode = TransportMode.AUTO,
        preset = QualityPreset.BALANCED,
        tuning = StreamTuning(AudioCodecOption.PCM16_LOSSLESS, frameMs = 5, bitrateKbps = 1536, targetJitterMs = 800, fec = false),
        isBuiltIn = true,
    ),
    SceneItem(
        id = "outside_saver",
        badge = "🌐",
        title = "外出省流",
        mode = TransportMode.RELAY_WSS,
        preset = QualityPreset.RELAY_SAVER,
        tuning = StreamTuning(AudioCodecOption.OPUS, frameMs = 20, bitrateKbps = 64, targetJitterMs = 240, fec = true),
        isBuiltIn = true,
    ),
    SceneItem(
        id = "usb_direct",
        badge = "🔌",
        title = "有线直连",
        mode = TransportMode.USB_TCP,
        preset = QualityPreset.LOW_LATENCY,
        tuning = StreamTuning(AudioCodecOption.OPUS, frameMs = 5, bitrateKbps = 128, targetJitterMs = 20, fec = false),
        isBuiltIn = true,
    ),
)

private val SCENE_EMOJI_OPTIONS = listOf("music", "video", "game", "hifi", "globe", "usb", "headphones", "coffee")
private val QUICK_JITTER_MS = listOf(10, 40, 200, 800, 1500, 3000)

enum class ThemeMode(val label: String) {
    SYSTEM("跟随系统"),
    LIGHT("浅色"),
    DARK("深色"),
}

enum class AccentPreset(val label: String, val primary: Color, val secondary: Color, val containerLight: Color, val containerDark: Color) {
    BLUE("蓝青", Color(0xFF2563EB), Color(0xFF06B6D4), Color(0xFFDBEAFE), Color(0xFF1E3A5F)),
    EMERALD("翡翠", Color(0xFF059669), Color(0xFF10B981), Color(0xFFD1FAE5), Color(0xFF064E3B)),
    INDIGO("靛紫", Color(0xFF6366F1), Color(0xFF8B5CF6), Color(0xFFE0E7FF), Color(0xFF312E81)),
    AMBER("琥珀", Color(0xFFD97706), Color(0xFFF59E0B), Color(0xFFFEF3C7), Color(0xFF78350F)),
}

private fun buildAudioShareColorScheme(dark: Boolean, accent: AccentPreset): ColorScheme {
    return if (dark) {
        darkColorScheme(
            primary = accent.secondary,
            secondary = accent.secondary,
            onPrimary = Color(0xFF041324),
            onSurface = Color(0xFFEDF4FC),
            onSurfaceVariant = Color(0xFFBACADD),
            outlineVariant = Color(0xFF293A51),
            primaryContainer = accent.containerDark,
            secondaryContainer = accent.containerDark,
            onSecondaryContainer = Color(0xFFF1F5F9),
            onPrimaryContainer = Color(0xFFF1F5F9),
            surface = Color(0xFF0B1120),
            surfaceVariant = Color(0xFF162032),
            background = Color(0xFF0B1120),
        )
    } else {
        lightColorScheme(
            primary = when (accent) {
                AccentPreset.AMBER -> Color(0xFF9A5107)
                AccentPreset.EMERALD -> Color(0xFF047857)
                AccentPreset.INDIGO -> Color(0xFF4F46CE)
                AccentPreset.BLUE -> Color(0xFF155FCC)
            },
            onPrimary = Color.White,
            onSurface = Color(0xFF102139),
            onSurfaceVariant = Color(0xFF495E77),
            outlineVariant = Color(0xFFD4DEEA),
            secondary = accent.primary,
            primaryContainer = accent.containerLight,
            secondaryContainer = accent.containerLight,
            onSecondaryContainer = Color(0xFF102139),
            onPrimaryContainer = Color(0xFF0F172A),
            surface = Color(0xFFFFFFFF),
            surfaceVariant = Color(0xFFE9EFF6),
            background = Color(0xFFF4F7FC),
        )
    }
}

private fun sceneIconRes(badge: String): Int = when (badge) {
    "music", "🎵" -> R.drawable.ic_scene_music
    "video", "🎬" -> R.drawable.ic_scene_video
    "game", "🎮" -> R.drawable.ic_scene_game
    "hifi", "💿" -> R.drawable.ic_scene_hifi
    "globe", "🌐" -> R.drawable.ic_scene_globe
    "usb", "🔌" -> R.drawable.ic_scene_usb
    "coffee", "☕" -> R.drawable.ic_scene_coffee
    else -> R.drawable.ic_scene_headphones
}

private fun sceneBadgeLabel(badge: String): String = when (badge) {
    "music", "🎵" -> "音乐"
    "video", "🎬" -> "影音"
    "game", "🎮" -> "游戏"
    "hifi", "💿" -> "无损"
    "globe", "🌐" -> "公网"
    "usb", "🔌" -> "USB"
    "coffee", "☕" -> "休闲"
    else -> "耳机"
}

private fun describeJitterMs(ms: Int): String = when {
    ms <= 20 -> "极速跟手（游戏/音画同步）"
    ms <= 80 -> "低延迟均衡（日常办公）"
    ms <= 300 -> "平滑抗抖（Wi-Fi / 公网推荐）"
    ms <= 1200 -> "超稳听歌（几乎免疫卡顿）"
    else -> "极致防断流（电梯/弱网无损）"
}

private fun defaultScenes(): List<SceneItem> = BUILT_IN_SCENES.map { it.copy() }

private fun loadAllScenes(rawJson: String?): List<SceneItem> {
    if (rawJson.isNullOrBlank()) return defaultScenes()
    val parsed = runCatching {
        val arr = JSONArray(rawJson)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val mode = runCatching {
                    TransportMode.valueOf(obj.optString("mode", TransportMode.AUTO.name))
                }.getOrDefault(TransportMode.AUTO)
                val preset = runCatching {
                    QualityPreset.valueOf(obj.optString("preset", QualityPreset.BALANCED.name))
                }.getOrDefault(QualityPreset.BALANCED)
                val codec = if (obj.optString("codec", "opus") == AudioCodecOption.PCM16_LOSSLESS.wireName) {
                    AudioCodecOption.PCM16_LOSSLESS
                } else {
                    AudioCodecOption.OPUS
                }
                val tuning = StreamTuning(
                    codec = codec,
                    frameMs = obj.optInt("frameMs", preset.frameMs),
                    bitrateKbps = obj.optInt("bitrateKbps", preset.bitrateKbps),
                    targetJitterMs = obj.optInt("targetJitterMs", preset.targetJitterMs),
                    fec = obj.optBoolean("fec", preset.fec),
                )
                add(
                    SceneItem(
                        id = obj.getString("id"),
                        badge = obj.optString("badge", "🎧"),
                        title = obj.getString("title"),
                        mode = mode,
                        preset = preset,
                        tuning = tuning,
                        isBuiltIn = false,
                    )
                )
            }
        }
    }.getOrDefault(emptyList())
    return parsed.ifEmpty { defaultScenes() }
}

private fun serializeAllScenes(scenes: List<SceneItem>): String {
    val arr = JSONArray()
    scenes.forEach { s ->
        arr.put(JSONObject().apply {
            put("id", s.id)
            put("badge", s.badge)
            put("title", s.title)
            put("mode", s.mode.name)
            put("preset", s.preset.name)
            put("codec", s.tuning.codec.wireName)
            put("frameMs", s.tuning.frameMs)
            put("bitrateKbps", s.tuning.bitrateKbps)
            put("targetJitterMs", s.tuning.targetJitterMs)
            put("fec", s.tuning.fec)
        })
    }
    return arr.toString()
}

class MainActivity : ComponentActivity() {
    private var service: AudioShareService? = null
    private val serviceBound = MutableStateFlow<AudioShareService?>(null)

    private val notifPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as AudioShareService.LocalBinder).getService()
            service = svc
            serviceBound.value = svc
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            serviceBound.value = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        val prefs = getSharedPreferences("audioshare_prefs", Context.MODE_PRIVATE)
        val savedLanHost = prefs.getString("lan_host", "") ?: ""
        val savedPort = prefs.getString("port", "19000") ?: "19000"
        val savedRelayUrl = prefs.getString("relay_url", "") ?: ""
        val savedRoomId = prefs.getString("room_id", "") ?: ""
        val savedRelayKey = prefs.getString("relay_key", "") ?: ""
        val savedUpdateUrl = prefs.getString("update_url", "") ?: ""
        val savedIgnoredUpdate = prefs.getString("ignored_update_ver", "") ?: ""
        val savedAllowMix = prefs.getBoolean("allow_mix_audio", false)
        val savedMicGain = prefs.getFloat("mic_gain", 1.0f).coerceIn(0f, 4f)
        val savedLang = runCatching {
            AppLanguage.valueOf(prefs.getString("app_lang", AppLanguage.SYSTEM.name) ?: AppLanguage.SYSTEM.name)
        }.getOrDefault(AppLanguage.SYSTEM)
        val savedThemeMode = runCatching {
            ThemeMode.valueOf(prefs.getString("theme_mode", ThemeMode.SYSTEM.name) ?: ThemeMode.SYSTEM.name)
        }.getOrDefault(ThemeMode.SYSTEM)
        val savedAccent = runCatching {
            AccentPreset.valueOf(prefs.getString("accent_preset", AccentPreset.BLUE.name) ?: AccentPreset.BLUE.name)
        }.getOrDefault(AccentPreset.BLUE)
        val savedPairedPcs = loadPairedPcs(
            prefs.getString("paired_pcs_json", null),
            savedLanHost,
            savedPort,
            savedRelayUrl,
            savedRoomId,
            savedRelayKey,
        )
        val savedAllScenesJson = prefs.getString("all_scenes_json", null)
        val savedScenes = if (savedAllScenesJson != null) {
            loadAllScenes(savedAllScenesJson)
        } else {
            // Migrate existing custom scenes seamlessly alongside built-in defaults.
            val legacyCustom = loadAllScenes(prefs.getString("custom_scenes_json", null))
                .takeIf { prefs.getString("custom_scenes_json", null).isNullOrBlank().not() }
                .orEmpty()
            defaultScenes() + legacyCustom
        }
        val savedSceneId = prefs.getString("scene_id", savedScenes.first().id)

        val intent = Intent(this, AudioShareService::class.java)
        startService(intent)
        bindService(intent, connection, Context.BIND_AUTO_CREATE)

        setContent {
            var themeMode by remember { mutableStateOf(savedThemeMode) }
            var accentPreset by remember { mutableStateOf(savedAccent) }
            var appLang by remember { mutableStateOf(savedLang) }
            val strings = remember(appLang) { resolveStrings(appLang) }
            val useDark = when (themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            SideEffect {
                WindowCompat.getInsetsController(window, window.decorView).apply {
                    isAppearanceLightStatusBars = !useDark
                    isAppearanceLightNavigationBars = !useDark
                }
            }
            MaterialTheme(colorScheme = buildAudioShareColorScheme(useDark, accentPreset)) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val boundService by serviceBound.collectAsState()
                    val micState by (boundService?.mic?.state ?: MutableStateFlow(MicUplinkState(gain = savedMicGain))).collectAsState()
                    val stats by (boundService?.engine?.stats ?: MutableStateFlow(StreamStats()))
                        .collectAsState()
                    val spectrum by (boundService?.engine?.spectrumLevels ?: MutableStateFlow(FloatArray(20)))
                        .collectAsState()

                    AudioShareHomeScreen(
                        initialLanHost = savedLanHost,
                        initialPort = savedPort,
                        initialRelayUrl = savedRelayUrl,
                        initialRoomId = savedRoomId,
                        initialRelayKey = savedRelayKey,
                        initialUpdateUrl = savedUpdateUrl,
                        initialIgnoredUpdate = savedIgnoredUpdate,
                        initialAllowMix = savedAllowMix,
                        onSaveUpdateUrl = { url ->
                            prefs.edit().putString("update_url", url).apply()
                        },
                        onIgnoreUpdate = { ver ->
                            prefs.edit().putString("ignored_update_ver", ver).apply()
                        },
                        initialPairedPcs = savedPairedPcs,
                        initialScenes = savedScenes,
                        initialSceneId = savedSceneId,
                        themeMode = themeMode,
                        accentPreset = accentPreset,
                        appLanguage = appLang,
                        strings = strings,
                        micState = micState,
                        onLanguageChange = { next ->
                            appLang = next
                            prefs.edit().putString("app_lang", next.name).apply()
                        },
                        onStartMic = { host -> boundService?.startMic(host) },
                        onStopMic = { boundService?.stopMic() },
                        onToggleMicMute = { boundService?.mic?.setMuted(!micState.muted) },
                        onMicGainChange = { g ->
                            val clamped = g.coerceIn(0f, 4f)
                            prefs.edit().putFloat("mic_gain", clamped).apply()
                            boundService?.mic?.setGain(clamped)
                        },
                        onThemeModeChange = { next ->
                            themeMode = next
                            prefs.edit().putString("theme_mode", next.name).apply()
                        },
                        onAccentChange = { next ->
                            accentPreset = next
                            prefs.edit().putString("accent_preset", next.name).apply()
                        },
                        stats = stats,
                        spectrum = spectrum,
                        appVersion = BuildConfig.VERSION_NAME,
                        coreVersion = remember { NativeCore.safeCoreVersion() },
                        onSavePairedPcs = { list ->
                            prefs.edit()
                                .putString("paired_pcs_json", serializePairedPcs(list))
                                .apply()
                        },
                        onSaveScenes = { list ->
                            prefs.edit()
                                .putString("all_scenes_json", serializeAllScenes(list))
                                .apply()
                        },
                        onSaveConfig = { lan, port, relay, room, key, sceneId ->
                            prefs.edit()
                                .putString("lan_host", lan)
                                .putString("port", port)
                                .putString("relay_url", relay)
                                .putString("room_id", room)
                                .putString("relay_key", key)
                                .putString("scene_id", sceneId)
                                .apply()
                        },
                        onConnect = { cfg, sceneId ->
                            prefs.edit()
                                .putString("lan_host", cfg.lanHost)
                                .putString("port", cfg.port.toString())
                                .putString("relay_url", cfg.relayUrl)
                                .putString("room_id", cfg.roomId)
                                .putString("relay_key", cfg.relayKey)
                                .putString("scene_id", sceneId)
                                .apply()
                            boundService?.startStreaming(cfg)
                        },
                        onDisconnect = {
                            boundService?.stopStreaming()
                        },
                        onVolumeChange = { vol ->
                            prefs.edit().putFloat("last_volume", vol).apply()
                            boundService?.engine?.setVolume(vol)
                        },
                        onToggleMute = {
                            boundService?.engine?.setMuted(!stats.muted)
                        },
                        onResumePlayback = {
                            boundService?.engine?.setMuted(false)
                            boundService?.engine?.resumeFromFocusLoss()
                        },
                        onAllowMixChange = { allow ->
                            prefs.edit().putBoolean("allow_mix_audio", allow).apply()
                            boundService?.engine?.setAllowMixWithOtherApps(allow)
                        }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        val eng = service?.engine ?: return
        val cur = eng.stats.value
        if (cur.running && cur.pausedByFocus && !cur.muted) {
            eng.resumeFromFocusLoss()
        }
    }

    override fun onDestroy() {
        runCatching { unbindService(connection) }
        super.onDestroy()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AudioShareHomeScreen(
    initialLanHost: String,
    initialPort: String,
    initialRelayUrl: String,
    initialRoomId: String,
    initialRelayKey: String,
    initialUpdateUrl: String,
    initialIgnoredUpdate: String,
    initialAllowMix: Boolean,
    onSaveUpdateUrl: (String) -> Unit,
    onIgnoreUpdate: (String) -> Unit,
    initialPairedPcs: List<PairedPcProfile>,
    initialScenes: List<SceneItem>,
    initialSceneId: String?,
    themeMode: ThemeMode,
    accentPreset: AccentPreset,
    appLanguage: AppLanguage,
    strings: UiStrings,
    micState: MicUplinkState,
    onLanguageChange: (AppLanguage) -> Unit,
    onStartMic: (String) -> Unit,
    onStopMic: () -> Unit,
    onToggleMicMute: () -> Unit,
    onMicGainChange: (Float) -> Unit,
    onThemeModeChange: (ThemeMode) -> Unit,
    onAccentChange: (AccentPreset) -> Unit,
    stats: StreamStats,
    spectrum: FloatArray,
    appVersion: String,
    coreVersion: String,
    onSavePairedPcs: (List<PairedPcProfile>) -> Unit,
    onSaveScenes: (List<SceneItem>) -> Unit,
    onSaveConfig: (String, String, String, String, String, String) -> Unit,
    onConnect: (ConnectionConfig, String) -> Unit,
    onDisconnect: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onToggleMute: () -> Unit,
    onResumePlayback: () -> Unit,
    onAllowMixChange: (Boolean) -> Unit,
) {
    var allScenes by remember { mutableStateOf(initialScenes) }

    var selectedSceneId by remember {
        mutableStateOf(
            if (allScenes.any { it.id == initialSceneId }) {
                initialSceneId!!
            } else {
                allScenes.firstOrNull()?.id ?: BUILT_IN_SCENES.first().id
            }
        )
    }
    val selectedScene = allScenes.firstOrNull { it.id == selectedSceneId }
        ?: allScenes.firstOrNull()
        ?: BUILT_IN_SCENES.first()

    var lanHost by remember { mutableStateOf(initialLanHost) }
    var portText by remember { mutableStateOf(initialPort) }
    var relayUrl by remember { mutableStateOf(initialRelayUrl) }
    var roomId by remember { mutableStateOf(initialRoomId) }
    var relayKey by remember { mutableStateOf(initialRelayKey) }
    var updateUrl by remember { mutableStateOf(initialUpdateUrl) }
    var updateInfo by remember { mutableStateOf<UpdateInfo?>(null) }
    var updateStatus by remember { mutableStateOf<String?>(null) }
    var checkingUpdate by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    var allowMixAudio by remember { mutableStateOf(initialAllowMix) }
    var pairedPcs by remember { mutableStateOf(initialPairedPcs) }
    var showPcSwitcher by remember { mutableStateOf(false) }
    var showLanDiscovery by remember { mutableStateOf(false) }
    var discoveringLan by remember { mutableStateOf(false) }
    var discoveredPcs by remember { mutableStateOf<List<DiscoveredPc>>(emptyList()) }
    var showSettings by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf(DashboardPage.LISTEN) }
    val listenScroll = rememberScrollState()
    val micScroll = rememberScrollState()
    val statsScroll = rememberScrollState()
    val bufferHistory = remember { mutableStateListOf<Float>() }
    val jitterHistory = remember { mutableStateListOf<Float>() }
    var editingScene by remember { mutableStateOf<SceneItem?>(null) }
    var showAddScene by remember { mutableStateOf(false) }
    var sceneActionTarget by remember { mutableStateOf<SceneItem?>(null) }
    val ctx = LocalContext.current
    var confirmLanMic by remember { mutableStateOf(false) }
    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            onStartMic(lanHost.trim())
        } else {
            Toast.makeText(ctx, if (strings.isEnglish) "Microphone permission denied" else "未授予录音权限", Toast.LENGTH_SHORT).show()
        }
    }
    if (confirmLanMic) {
        AlertDialog(
            onDismissRequest = { confirmLanMic = false },
            title = { Text(strings.reverseMicTitle) },
            text = { Text(if (strings.isEnglish) "Send microphone audio to $lanHost over the local network? Only use a trusted network."
                else "通过局域网将麦克风声音发送到 $lanHost？请确认电脑地址正确，并仅在可信网络使用。") },
            confirmButton = { TextButton(onClick = {
                confirmLanMic = false
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }, enabled = lanHost.isNotBlank()) { Text(strings.reverseMicOn) } },
            dismissButton = { TextButton(onClick = { confirmLanMic = false }) {
                Text(if (strings.isEnglish) "Cancel" else "取消")
            } }
        )
    }
    val audioMgr = remember { ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val maxMediaVol = remember { audioMgr.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1) }
    var mediaVolume by remember {
        mutableFloatStateOf(audioMgr.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxMediaVol)
    }

    LaunchedEffect(stats.packetsReceived, stats.connected, stats.bufferedMs, stats.jitterMs) {
        if (stats.connected) {
            bufferHistory.add(stats.bufferedMs.toFloat())
            jitterHistory.add(stats.jitterMs)
            while (bufferHistory.size > 60) bufferHistory.removeAt(0)
            while (jitterHistory.size > 60) jitterHistory.removeAt(0)
        }
    }

    fun recordCurrentPc(nameOverride: String = "") {
        val cleanLan = lanHost.trim()
        val cleanRelay = relayUrl.trim()
        val cleanRoom = roomId.trim()
        if (cleanLan.isEmpty() && (cleanRelay.isEmpty() || cleanRoom.isEmpty())) return
        val displayName = nameOverride.ifBlank {
            if (cleanRoom.isNotBlank()) "PC ($cleanRoom)" else cleanLan
        }
        val entry = PairedPcProfile(
            id = "pc_${UUID.randomUUID()}",
            name = displayName,
            lanHost = cleanLan,
            port = portText.trim().ifEmpty { "19000" },
            relayUrl = cleanRelay,
            roomId = cleanRoom,
            relayKey = relayKey.trim(),
        )
        val updated = upsertPairedPc(pairedPcs, entry)
        pairedPcs = updated
        onSavePairedPcs(updated)
    }

    LaunchedEffect(stats.connected, stats.hostName) {
        if (stats.connected && stats.hostName.isNotBlank()) {
            recordCurrentPc(stats.hostName)
        }
    }

    fun triggerUpdateCheck(manual: Boolean) {
        if (checkingUpdate) return
        checkingUpdate = true
        if (manual) updateStatus = "正在检查更新..."
        coroutineScope.launch {
            when (val res = UpdateChecker.check(appVersion, updateUrl)) {
                is UpdateCheckResult.Available -> {
                    if (manual || res.info.latestVersion != initialIgnoredUpdate) {
                        updateInfo = res.info
                    }
                    if (manual) updateStatus = "发现新版本 v${res.info.latestVersion}"
                }
                is UpdateCheckResult.UpToDate -> {
                    updateInfo = null
                    if (manual) updateStatus = "已是最新版本 v${res.currentVersion}"
                }
                is UpdateCheckResult.Error -> {
                    if (manual) updateStatus = res.message
                }
            }
            checkingUpdate = false
        }
    }

    LaunchedEffect(Unit) {
        delay(2200)
        triggerUpdateCheck(manual = false)
    }

    fun triggerLanDiscovery() {
        if (discoveringLan) return
        discoveringLan = true
        showLanDiscovery = true
        coroutineScope.launch {
            discoveredPcs = LanDiscovery.discover()
            discoveringLan = false
        }
    }

    fun buildConfig(scene: SceneItem): ConnectionConfig = ConnectionConfig(
        lanHost = lanHost.trim(),
        port = portText.toIntOrNull() ?: 19000,
        relayUrl = relayUrl.trim(),
        roomId = roomId.trim(),
        relayKey = relayKey.trim(),
        mode = scene.mode,
        preset = scene.preset,
        tuning = scene.tuning,
        allowMixWithOtherApps = allowMixAudio,
    )

    val qrLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val raw = result.contents ?: return@rememberLauncherForActivityResult
        if (!raw.startsWith("audioshare://pair")) {
            Toast.makeText(ctx, "无效的 AudioShare 配对二维码", Toast.LENGTH_SHORT).show()
            return@rememberLauncherForActivityResult
        }
        runCatching {
            val uri = Uri.parse(raw)
            val scannedIp = uri.getQueryParameter("ip") ?: lanHost
            val scannedPort = uri.getQueryParameter("port")?.toIntOrNull() ?: 19000
            val scannedRelay = uri.getQueryParameter("relay") ?: ""
            val scannedRoom = uri.getQueryParameter("room") ?: ""
            val scannedKey = uri.getQueryParameter("key") ?: ""
            val scannedScene = allScenes.firstOrNull {
                when (uri.getQueryParameter("preset")) {
                    "low_latency" -> it.id == "low_latency"
                    "relay_saver" -> it.id == "outside_saver"
                    else -> it.id == "office_music"
                }
            } ?: selectedScene
            lanHost = scannedIp
            portText = scannedPort.toString()
            relayUrl = scannedRelay
            roomId = scannedRoom
            relayKey = scannedKey
            selectedSceneId = scannedScene.id
            recordCurrentPc(if (scannedRoom.isNotBlank()) "PC ($scannedRoom)" else scannedIp)
            onConnect(
                ConnectionConfig(
                    lanHost = scannedIp,
                    port = scannedPort,
                    relayUrl = scannedRelay,
                    roomId = scannedRoom,
                    relayKey = scannedKey,
                    mode = scannedScene.mode,
                    preset = scannedScene.preset,
                    tuning = scannedScene.tuning,
                    allowMixWithOtherApps = allowMixAudio,
                ),
                scannedScene.id,
            )
            Toast.makeText(ctx, "配对成功，正在连接...", Toast.LENGTH_SHORT).show()
        }.onFailure {
            Toast.makeText(ctx, "解析二维码失败: ${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    val isPaired = lanHost.isNotBlank() || (relayUrl.isNotBlank() && roomId.isNotBlank())

    fun scanPc() {
        val opts = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt("请对准 PC 端 AudioShare 二维码")
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        qrLauncher.launch(opts)
    }

    BackHandler(enabled = page != DashboardPage.LISTEN && !showSettings) {
        page = DashboardPage.LISTEN
    }

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(innerPadding).padding(top = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val scroll = when (page) {
                DashboardPage.LISTEN -> listenScroll
                DashboardPage.MIC -> micScroll
                DashboardPage.STATS -> statsScroll
            }
            Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DashboardHeader(
                    page, { target ->
                        if (page == target) coroutineScope.launch { scroll.animateScrollTo(0) }
                        else page = target
                    }, stats.connected, micState.running,
                    strings.isEnglish, strings.settings, { showSettings = true },
                )
            }
            Column(
                modifier = Modifier.weight(1f).widthIn(max = 640.dp).fillMaxWidth()
                    .verticalScroll(scroll).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (page) {
                    DashboardPage.STATS -> {
                        StatsDetailPage(
                            stats = stats,
                            bufferHistory = bufferHistory,
                            jitterHistory = jitterHistory,
                            appVersion = appVersion,
                            coreVersion = coreVersion,
                            checkingUpdate = checkingUpdate,
                            updateStatus = updateStatus,
                            onCheckUpdate = { triggerUpdateCheck(manual = true) },
                        )
                    }
                    DashboardPage.MIC -> {
                        val useLan = !stats.running || stats.activeChannel.contains("USB")
                        val needsTarget = useLan && lanHost.isBlank()
                        MicrophonePage(
                            micState, strings, needsTarget, onToggleMicMute, onMicGainChange,
                            onToggle = {
                                when {
                                    micState.running -> onStopMic()
                                    needsTarget -> showSettings = true
                                    useLan -> confirmLanMic = true
                                    else -> micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                        )
                    }
                    DashboardPage.LISTEN -> {
                        updateInfo?.let { info ->
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(16.dp),
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "发现新版本 v${info.latestVersion}",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        if (info.notes.isNotBlank()) {
                                            Text(
                                                text = info.notes.lineSequence().firstOrNull().orEmpty(),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                        TextButton(onClick = {
                                            onIgnoreUpdate(info.latestVersion)
                                            updateInfo = null
                                        }) {
                                            Text("忽略")
                                        }
                                        Button(onClick = {
                                            val target = info.apkDownloadUrl ?: info.htmlUrl
                                            runCatching {
                                                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
                                            }
                                        }) {
                                            Text("更新")
                                        }
                                    }
                                }
                            }
                        }

                        if (isPaired || stats.running || pairedPcs.isNotEmpty()) {
                            Text(
                                text = buildString {
                                    append(
                                        if (stats.hostName.isNotBlank() && (stats.connected || stats.running)) {
                                            val state = if (stats.connected) strings.connectedPc else strings.statusConnecting
                                            "$state · ${stats.hostName}"
                                        } else if (roomId.isNotBlank()) {
                                            "已配对房间 · $roomId"
                                        } else if (lanHost.isNotBlank()) {
                                            "目标 PC · $lanHost"
                                        } else {
                                            "扫码配对电脑即可开始收听"
                                        }
                                    )
                                    if (pairedPcs.isNotEmpty()) append("  ▾")
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable(enabled = pairedPcs.isNotEmpty()) { showPcSwitcher = true }
                                    .padding(vertical = 10.dp),
                            )
                        }
                        PlaybackPanel(accentPreset) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(
                                                when {
                                                    stats.pausedByFocus -> Color(0xFFF59E0B)
                                                    stats.connected -> Color(0xFF10B981)
                                                    stats.running -> Color(0xFFF59E0B)
                                                    else -> MaterialTheme.colorScheme.outline
                                                }
                                            )
                                    )
                                    Text(
                                        text = when {
                                            stats.pausedByFocus -> strings.statusPausedFocus
                                            stats.connected -> strings.statusListening
                                            stats.running -> strings.statusConnecting
                                            else -> strings.statusDisconnected
                                        },
                                        color = Color.White,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }

                                if (stats.connected) {
                                    Surface(
                                        shape = RoundedCornerShape(50),
                                        modifier = Modifier.weight(1f, fill = false),
                                        color = Color.White.copy(alpha = 0.14f),
                                        contentColor = Color.White
                                    ) {
                                        Text(
                                            text = stats.activeChannel,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }

                            Text(
                                text = if (stats.connected) {
                                    "${selectedScene.title}  ·  ${"%.0f".format(stats.bitrateKbps)} kbps\n缓冲 ${stats.bufferedMs} / ${stats.targetMs} ms"
                                } else if (stats.running) {
                                    stats.statusText
                                } else if (!isPaired) {
                                    if (strings.isEnglish) "Scan the QR code on your computer." else "打开电脑端 AudioShare，扫描配对二维码。"
                                } else {
                                    "${selectedScene.title}\n${selectedScene.tuning.shortLabel()}"
                                },
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFD9E9FC),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )

                            if (stats.connected) {
                                AudioSpectrumCanvas(
                                    levels = spectrum,
                                    active = stats.connected && !stats.pausedByFocus && !stats.muted,
                                    primaryColor = Color.White,
                                    secondaryColor = accentPreset.secondary,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(38.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.Black.copy(alpha = 0.18f))
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                )
                            } else if (stats.running) {
                                androidx.compose.material3.LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Color.White, trackColor = Color.White.copy(alpha = 0.18f))
                            }

                            if (stats.pausedByFocus && stats.running) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    Button(
                                        onClick = onResumePlayback,
                                        modifier = Modifier
                                            .weight(1f)
                                            .heightIn(min = 48.dp),
                                        shape = RoundedCornerShape(16.dp),
                                    ) {
                                        Text(strings.resumeListening, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                                    }
                                    OutlinedButton(
                                        onClick = onDisconnect,
                                        modifier = Modifier.heightIn(min = 48.dp),
                                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                                        shape = RoundedCornerShape(16.dp),
                                    ) {
                                        Text(strings.stop, fontSize = 16.sp)
                                    }
                                }
                            } else {
                                Button(
                                    onClick = {
                                        if (stats.running) {
                                            onDisconnect()
                                        } else if (!isPaired) {
                                            scanPc()
                                        } else {
                                            onConnect(buildConfig(selectedScene), selectedScene.id)
                                        }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp),
                                    shape = RoundedCornerShape(16.dp),
                                    colors = if (stats.connected) {
                                        ButtonDefaults.buttonColors(
                                            containerColor = MaterialTheme.colorScheme.errorContainer,
                                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                        )
                                    } else {
                                        ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color(0xFF103454))
                                    }
                                ) {
                                    Text(
                                        text = when {
                                            stats.connected -> strings.stopListening
                                            stats.running -> strings.cancelConnection
                                            !isPaired -> if (strings.isEnglish) "Scan to pair" else "扫码配对"
                                            else -> strings.startListening
                                        },
                                        fontSize = 16.sp,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                        }

                        if (!isPaired && !stats.running) {
                            OutlinedButton(onClick = { triggerLanDiscovery() }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (strings.isEnglish) "Find computers on Wi-Fi" else "发现局域网电脑")
                            }
                        }
                        if (!stats.running && isPaired) {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                OutlinedButton(
                                    onClick = { triggerLanDiscovery() },
                                    modifier = Modifier.weight(1f)
                                ) { Text(strings.discover) }
                                FilledTonalButton(
                                    onClick = ::scanPc,
                                    modifier = Modifier.weight(1f)
                                ) { Text(strings.scan) }
                            }
                        }

                        PlaybackVolume(
                            stats, strings, mediaVolume, onToggleMute, onVolumeChange,
                            onMediaVolume = { v ->
                                mediaVolume = v
                                val target = (v * maxMediaVol).roundToInt().coerceIn(0, maxMediaVol)
                                runCatching { audioMgr.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
                            },
                        )

                        // Scene Mode Grid + Add Custom Scene Button
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = strings.sceneModes,
                                    modifier = Modifier.weight(1f),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = {
                                    editingScene = null
                                    showAddScene = true
                                }) {
                                    Text(strings.addCustomScene)
                                }
                            }

                            BoxWithConstraints(Modifier.fillMaxWidth()) {
                                val columns = if (maxWidth.value < 310 * LocalDensity.current.fontScale) 1 else 2
                                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                    val rows = allScenes.chunked(columns)
                                    rows.forEach { rowItems ->
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                                        ) {
                                            rowItems.forEach { scene ->
                                                SceneCard(
                                                    scene = scene,
                                                    selected = selectedSceneId == scene.id,
                                                    modifier = Modifier.weight(1f),
                                                    onClick = {
                                                        if (selectedSceneId == scene.id) return@SceneCard
                                                        selectedSceneId = scene.id
                                                        onSaveConfig(lanHost, portText, relayUrl, roomId, relayKey, scene.id)
                                                        if (stats.running) {
                                                            onConnect(buildConfig(scene), scene.id)
                                                            Toast.makeText(ctx, "已切换至「${scene.title}」", Toast.LENGTH_SHORT).show()
                                                        }
                                                    },
                                                    onLongClick = { sceneActionTarget = scene }
                                                )
                                            }
                                            if (rowItems.size < columns) {
                                                Spacer(modifier = Modifier.weight(1f))
                                            }
                                        }
                                    }
                                }
                            }

                            Text(
                                text = "长按任意场景卡片可自定义参数或删除",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.outline,
                            )
                        }

                        // Subtle Footer Version Trigger
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (stats.connected && stats.encrypted) {
                                    "AudioShare v$appVersion · E2EE 已加密"
                                } else {
                                    "AudioShare v$appVersion · 点击切换至统计页"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { page = DashboardPage.STATS }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }

    if (showAddScene) {
        SceneEditorBottomSheet(
            initialScene = editingScene,
            onDismiss = {
                showAddScene = false
                editingScene = null
            },
            onConfirm = { savedScene ->
                val exists = allScenes.any { it.id == savedScene.id }
                val updated = if (exists) {
                    allScenes.map { if (it.id == savedScene.id) savedScene else it }
                } else {
                    allScenes + savedScene
                }
                allScenes = updated
                onSaveScenes(updated)
                selectedSceneId = savedScene.id
                onSaveConfig(lanHost, portText, relayUrl, roomId, relayKey, savedScene.id)
                if (stats.running && exists) {
                    onConnect(buildConfig(savedScene), savedScene.id)
                }
                showAddScene = false
                editingScene = null
                Toast.makeText(
                    ctx,
                    if (exists) "已更新「${savedScene.title}」" else "已添加「${savedScene.title}」",
                    Toast.LENGTH_SHORT
                ).show()
            }
        )
    }

    // Long-press Action Dialog (Edit / Delete any scene, including presets)
    sceneActionTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { sceneActionTarget = null },
            title = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        painter = painterResource(sceneIconRes(target.badge)),
                        contentDescription = target.title,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp),
                    )
                    Text(target.title)
                }
            },
            text = { Text(target.subtitle()) },
            confirmButton = {
                TextButton(
                    onClick = {
                        editingScene = target
                        sceneActionTarget = null
                        showAddScene = true
                    }
                ) {
                    Text("编辑调优")
                }
            },
            dismissButton = {
                TextButton(
                    enabled = allScenes.size > 1,
                    onClick = {
                        val updated = allScenes.filterNot { it.id == target.id }
                        allScenes = updated
                        onSaveScenes(updated)
                        if (selectedSceneId == target.id) {
                            selectedSceneId = updated.first().id
                            onSaveConfig(lanHost, portText, relayUrl, roomId, relayKey, selectedSceneId)
                        }
                        sceneActionTarget = null
                    }
                ) {
                    Text(
                        if (allScenes.size > 1) "删除" else "至少保留1个",
                        color = if (allScenes.size > 1) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.outline
                    )
                }
            }
        )
    }

    // Advanced Connection Settings Bottom Sheet
    if (showSettings) {
        var revealKey by remember { mutableStateOf(false) }
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            modifier = Modifier.statusBarsPadding(),
            containerColor = MaterialTheme.colorScheme.surface,
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .imePadding().verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (strings.isEnglish) "Settings" else "设置",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(if (strings.isEnglish) "Computer & relay" else "电脑与中继", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    text = if (strings.isEnglish) "Pair to fill in these fields automatically." else "配对后自动填写连接信息，也可以在这里手动修改。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = lanHost,
                        onValueChange = { lanHost = it },
                        label = { Text("PC 局域网 IP") },
                        singleLine = true,
                        modifier = Modifier.weight(2f)
                    )
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                        label = { Text("端口") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }

                OutlinedTextField(
                    value = relayUrl,
                    onValueChange = { relayUrl = it },
                    label = { Text("公网中继 WSS 地址") },
                    placeholder = { Text("wss://relay.example.com/ws") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = roomId,
                        onValueChange = { roomId = it },
                        label = { Text("房间号") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = relayKey,
                        onValueChange = { relayKey = it },
                        label = { Text(if (strings.isEnglish) "Access Key" else "访问密钥") },
                        visualTransformation = if (revealKey) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { revealKey = !revealKey }) {
                                Text(if (strings.isEnglish) {
                                    if (revealKey) "Hide" else "Show"
                                } else {
                                    if (revealKey) "隐藏" else "显示"
                                })
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                androidx.compose.material3.HorizontalDivider()
                Text(if (strings.isEnglish) "Appearance & language" else "外观与语言", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(strings.languageTitle, style = MaterialTheme.typography.titleSmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AppLanguage.entries.forEach { l ->
                        FilterChip(
                            selected = appLanguage == l,
                            onClick = { onLanguageChange(l) },
                            label = { Text(l.label) }
                        )
                    }
                }

                Text(strings.themeTitle, style = MaterialTheme.typography.titleSmall)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    ThemeMode.entries.forEach { m ->
                        FilterChip(
                            selected = themeMode == m,
                            onClick = { onThemeModeChange(m) },
                            label = { Text(m.label) }
                        )
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AccentPreset.entries.forEach { a ->
                        FilterChip(
                            selected = accentPreset == a,
                            onClick = { onAccentChange(a) },
                            label = {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(10.dp)
                                            .clip(CircleShape)
                                            .background(a.primary)
                                    )
                                    Text(a.label)
                                }
                            }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("允许与其他应用混音", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "开启后刷短视频/看视频时不会暂停电脑声音",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = allowMixAudio,
                        onCheckedChange = { checked ->
                            allowMixAudio = checked
                            onAllowMixChange(checked)
                        }
                    )
                }

                OutlinedTextField(
                    value = updateUrl,
                    onValueChange = {
                        updateUrl = it
                        onSaveUpdateUrl(it.trim())
                    },
                    label = { Text("自定义更新地址（选填，留空走 GitHub Release）") },
                    placeholder = { Text(DEFAULT_UPDATE_URL) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    onClick = { triggerUpdateCheck(manual = true) },
                    enabled = !checkingUpdate,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (checkingUpdate) "正在检查更新..." else "检查软件更新 (当前 v$appVersion)")
                }
                updateStatus?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                OutlinedButton(
                    onClick = {
                        runCatching {
                            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
                            if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) {
                                Toast.makeText(ctx, "已加入后台省电白名单", Toast.LENGTH_SHORT).show()
                            } else {
                                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                    data = Uri.parse("package:${ctx.packageName}")
                                }
                                ctx.startActivity(intent)
                            }
                        }.onFailure {
                            runCatching {
                                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("忽略电池优化（防锁屏杀后台）")
                }

                OutlinedButton(
                    onClick = {
                        val defaults = defaultScenes()
                        allScenes = defaults
                        onSaveScenes(defaults)
                        selectedSceneId = defaults.first().id
                        onSaveConfig(lanHost, portText, relayUrl, roomId, relayKey, selectedSceneId)
                        Toast.makeText(ctx, "已恢复 6 个默认预设场景", Toast.LENGTH_SHORT).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("恢复默认预设场景")
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 24.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedButton(
                        onClick = { showSettings = false },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("关闭")
                    }
                    Button(
                        onClick = {
                            onSaveConfig(
                                lanHost.trim(),
                                portText.trim().ifEmpty { "19000" },
                                relayUrl.trim(),
                                roomId.trim(),
                                relayKey.trim(),
                                selectedSceneId,
                            )
                            recordCurrentPc()
                            showSettings = false
                            Toast.makeText(ctx, "设置已保存", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("保存设置")
                    }
                }
            }
        }
    }

    // LAN Auto-Discovery Dialog (Zero-QR connect on same Wi-Fi)
    if (showLanDiscovery) {
        AlertDialog(
            onDismissRequest = { showLanDiscovery = false },
            title = { Text("局域网发现电脑") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (discoveringLan) {
                        Text(
                            "正在扫描局域网内正在推流的 AudioShare PC...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else if (discoveredPcs.isEmpty()) {
                        Text(
                            "未发现局域网内的 PC。请确认电脑端已点击「开始推流」，且与手机在同一路由器的 Wi-Fi 下。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        discoveredPcs.forEach { pc ->
                            Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(12.dp))
                                    .clickable {
                                        lanHost = pc.ip
                                        portText = pc.port.toString()
                                        relayUrl = ""
                                        roomId = ""
                                        relayKey = ""
                                        recordCurrentPc(pc.hostName)
                                        onConnect(
                                            ConnectionConfig(
                                                lanHost = pc.ip,
                                                port = pc.port,
                                                relayUrl = "",
                                                roomId = "",
                                                relayKey = "",
                                                mode = TransportMode.WIFI_UDP,
                                                preset = selectedScene.preset,
                                                tuning = selectedScene.tuning,
                                                allowMixWithOtherApps = allowMixAudio,
                                            ),
                                            selectedScene.id,
                                        )
                                        showLanDiscovery = false
                                        Toast.makeText(ctx, "正在连接 ${pc.hostName}...", Toast.LENGTH_SHORT).show()
                                    },
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                                shape = RoundedCornerShape(12.dp),
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(
                                        text = pc.hostName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = "${pc.ip}:${pc.port}" + if (pc.fingerprint.isNotBlank()) " · Key ${pc.fingerprint}" else "",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !discoveringLan,
                    onClick = { triggerLanDiscovery() }
                ) {
                    Text(if (discoveringLan) "扫描中..." else "重新扫描")
                }
            },
            dismissButton = {
                TextButton(onClick = { showLanDiscovery = false }) {
                    Text("关闭")
                }
            }
        )
    }

    // Saved / Paired PC History Switcher
    if (showPcSwitcher) {
        AlertDialog(
            onDismissRequest = { showPcSwitcher = false },
            title = { Text("切换已配对电脑") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pairedPcs.forEach { pc ->
                        val isCurrent = (pc.roomId.isNotBlank() && pc.roomId == roomId && pc.relayUrl == relayUrl) ||
                            (pc.roomId.isBlank() && pc.lanHost == lanHost && pc.port == portText)
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .clickable {
                                    lanHost = pc.lanHost
                                    portText = pc.port
                                    relayUrl = pc.relayUrl
                                    roomId = pc.roomId
                                    relayKey = pc.relayKey
                                    val updated = upsertPairedPc(pairedPcs, pc)
                                    pairedPcs = updated
                                    onSavePairedPcs(updated)
                                    onSaveConfig(pc.lanHost, pc.port, pc.relayUrl, pc.roomId, pc.relayKey, selectedSceneId)
                                    if (stats.running) {
                                        onConnect(buildConfig(selectedScene), selectedScene.id)
                                    }
                                    showPcSwitcher = false
                                    Toast.makeText(ctx, "已切换至 ${pc.name}", Toast.LENGTH_SHORT).show()
                                },
                            color = if (isCurrent) {
                                MaterialTheme.colorScheme.primaryContainer
                            } else {
                                MaterialTheme.colorScheme.surface
                            },
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = pc.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = if (pc.roomId.isNotBlank()) "房间 ${pc.roomId} · ${pc.lanHost}" else "${pc.lanHost}:${pc.port}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                TextButton(onClick = {
                                    val updated = pairedPcs.filterNot { it.id == pc.id }
                                    pairedPcs = updated
                                    onSavePairedPcs(updated)
                                    if (updated.isEmpty()) showPcSwitcher = false
                                }) {
                                    Text("删除", color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPcSwitcher = false }) {
                    Text("关闭")
                }
            }
        )
    }

    // Long-press dialog title replaced below
    // Advanced diagnostics moved to dedicated StatsDetailPage tab.
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SceneEditorBottomSheet(
    initialScene: SceneItem?,
    onDismiss: () -> Unit,
    onConfirm: (SceneItem) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember { mutableStateOf(initialScene?.title ?: "") }
    var badge by remember { mutableStateOf(initialScene?.badge ?: SCENE_EMOJI_OPTIONS.first()) }
    var mode by remember { mutableStateOf(initialScene?.mode ?: TransportMode.AUTO) }
    var codec by remember { mutableStateOf(initialScene?.tuning?.codec ?: AudioCodecOption.OPUS) }
    var frameMs by remember { mutableStateOf(initialScene?.tuning?.frameMs ?: 20) }
    var bitrateFloat by remember { mutableFloatStateOf((initialScene?.tuning?.bitrateKbps ?: 128).coerceIn(32, 320).toFloat()) }
    var jitterFloat by remember { mutableFloatStateOf((initialScene?.tuning?.targetJitterMs ?: 40).coerceIn(10, 3000).toFloat()) }
    var fec by remember { mutableStateOf(initialScene?.tuning?.fec ?: true) }

    val frameOptions = if (codec == AudioCodecOption.PCM16_LOSSLESS) listOf(5, 10) else listOf(5, 10, 20)
    if (frameMs !in frameOptions) {
        frameMs = frameOptions.first()
    }
    val jitterMs = (jitterFloat / 10f).roundToInt() * 10
    val bitrateKbps = (bitrateFloat / 8f).roundToInt() * 8

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        modifier = Modifier.statusBarsPadding(),
        containerColor = MaterialTheme.colorScheme.surface,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = if (initialScene == null) "添加自定义场景" else "编辑场景调优",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )

            OutlinedTextField(
                value = title,
                onValueChange = { if (it.length <= 10) title = it },
                label = { Text("场景名称（例如：睡前无损、FPS游戏）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Text("图标", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SCENE_EMOJI_OPTIONS.forEach { key ->
                    FilterChip(
                        selected = sceneIconRes(badge) == sceneIconRes(key),
                        onClick = { badge = key },
                        label = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(sceneIconRes(key)),
                                    contentDescription = sceneBadgeLabel(key),
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(sceneBadgeLabel(key), style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    )
                }
            }

            Text("连接通道", style = MaterialTheme.typography.labelLarge)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TransportMode.entries.forEach { m ->
                    FilterChip(
                        selected = mode == m,
                        onClick = { mode = m },
                        label = { Text(m.label) }
                    )
                }
            }

            Text("编码格式", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AudioCodecOption.entries.forEach { c ->
                    FilterChip(
                        selected = codec == c,
                        onClick = {
                            codec = c
                            if (c == AudioCodecOption.PCM16_LOSSLESS && frameMs > 10) frameMs = 5
                        },
                        label = { Text(c.label) }
                    )
                }
            }

            Text(
                text = if (codec == AudioCodecOption.PCM16_LOSSLESS) {
                    "帧长（5ms 单包 960B 不拆片，适合局域网/P2P 无损）"
                } else {
                    "帧长（越小延迟越低，越大越省流量）"
                },
                style = MaterialTheme.typography.labelLarge
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                frameOptions.forEach { f ->
                    FilterChip(
                        selected = frameMs == f,
                        onClick = { frameMs = f },
                        label = { Text("${f} ms") }
                    )
                }
            }

            if (codec == AudioCodecOption.OPUS) {
                Column {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Opus 码率", style = MaterialTheme.typography.labelLarge)
                        Text(
                            text = "$bitrateKbps kbps${if (bitrateKbps >= 256) "（近无损）" else ""}",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                    Slider(
                        value = bitrateFloat,
                        onValueChange = { bitrateFloat = it },
                        valueRange = 32f..320f,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("FEC 抗丢包保护", style = MaterialTheme.typography.labelLarge)
                        Text(
                            "弱网/公网推荐开启；局域网游戏可关闭",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = fec, onCheckedChange = { fec = it })
                }
            } else {
                Text(
                    text = "⚠️ 无损 PCM16LE 固定 1536 kbps（1小时约 690 MB），推荐局域网 / USB / 宽带 P2P 使用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("缓冲延迟", style = MaterialTheme.typography.labelLarge)
                    Text(
                        text = "${StreamTuning.formatMs(jitterMs)} · ${describeJitterMs(jitterMs)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Slider(
                    value = jitterFloat,
                    onValueChange = { jitterFloat = it },
                    valueRange = 10f..3000f,
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    QUICK_JITTER_MS.forEach { presetMs ->
                        FilterChip(
                            selected = jitterMs == presetMs,
                            onClick = { jitterFloat = presetMs.toFloat() },
                            label = { Text(StreamTuning.formatMs(presetMs)) }
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 4.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("取消")
                }
                Button(
                    onClick = {
                        val trimmed = title.trim()
                        if (trimmed.isNotEmpty()) {
                            val derivedPreset = when {
                                frameMs <= 10 && jitterMs <= 40 -> QualityPreset.LOW_LATENCY
                                bitrateKbps <= 80 -> QualityPreset.RELAY_SAVER
                                else -> QualityPreset.BALANCED
                            }
                            val tuning = StreamTuning(
                                codec = codec,
                                frameMs = frameMs,
                                bitrateKbps = if (codec == AudioCodecOption.PCM16_LOSSLESS) 1536 else bitrateKbps.coerceIn(32, 320),
                                targetJitterMs = jitterMs.coerceIn(10, 3000),
                                fec = if (codec == AudioCodecOption.PCM16_LOSSLESS) false else fec,
                            )
                            onConfirm(
                                SceneItem(
                                    id = initialScene?.id ?: "custom_${UUID.randomUUID()}",
                                    badge = badge,
                                    title = trimmed,
                                    mode = mode,
                                    preset = derivedPreset,
                                    tuning = tuning,
                                    isBuiltIn = false,
                                )
                            )
                        }
                    },
                    enabled = title.trim().isNotEmpty(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (initialScene == null) "添加场景" else "保存修改")
                }
            }
        }
    }
}

@Composable
private fun AudioSpectrumCanvas(
    levels: FloatArray,
    active: Boolean,
    primaryColor: Color,
    secondaryColor: Color,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        if (levels.isEmpty()) return@Canvas
        val count = levels.size
        val gap = 4.dp.toPx()
        val barWidth = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2f)
        val brush = if (active) {
            Brush.verticalGradient(listOf(secondaryColor, primaryColor))
        } else {
            Brush.verticalGradient(listOf(Color.Gray.copy(alpha = 0.25f), Color.Gray.copy(alpha = 0.15f)))
        }
        for (i in 0 until count) {
            val v = if (active) levels[i].coerceIn(0.08f, 1f) else 0.1f
            val bh = (size.height * v).coerceAtLeast(4f)
            val x = i * (barWidth + gap)
            val y = (size.height - bh) / 2f
            drawRoundRect(
                brush = brush,
                topLeft = Offset(x, y),
                size = Size(barWidth, bh),
                cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
            )
        }
    }
}

@Composable
private fun TrendLineChart(
    values: List<Float>,
    lineColor: Color,
    label: String,
    unit: String,
) {
    val latest = values.lastOrNull() ?: 0f
    val maxVal = (values.maxOrNull() ?: 10f).coerceAtLeast(10f)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(label, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(
                    text = "${"%.1f".format(latest)} $unit",
                    style = MaterialTheme.typography.labelLarge,
                    color = lineColor,
                )
            }
            Canvas(modifier = Modifier.fillMaxWidth().height(72.dp)) {
                if (values.size < 2) {
                    drawLine(
                        color = lineColor.copy(alpha = 0.3f),
                        start = Offset(0f, size.height / 2f),
                        end = Offset(size.width, size.height / 2f),
                        strokeWidth = 2.dp.toPx(),
                    )
                    return@Canvas
                }
                val path = Path()
                val stepX = size.width / (values.size - 1).coerceAtLeast(1)
                values.forEachIndexed { idx, v ->
                    val x = idx * stepX
                    val y = size.height - ((v / maxVal).coerceIn(0f, 1f) * (size.height - 6f)) - 3f
                    if (idx == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    color = lineColor,
                    style = Stroke(width = 2.5.dp.toPx(), cap = StrokeCap.Round),
                )
            }
        }
    }
}

@Composable
private fun StatsDetailPage(
    stats: StreamStats,
    bufferHistory: List<Float>,
    jitterHistory: List<Float>,
    appVersion: String,
    coreVersion: String,
    checkingUpdate: Boolean,
    updateStatus: String?,
    onCheckUpdate: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StatPair("实时码率", if (stats.connected) "${"%.0f".format(stats.bitrateKbps)} kbps" else "—", Modifier.weight(1f))
            StatPair("往返延迟", stats.rttMs?.takeIf { stats.connected }?.let { "$it ms" } ?: "—", Modifier.weight(1f))
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("连接与安全", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("状态：${stats.statusText}", style = MaterialTheme.typography.bodySmall)
                Text("通道：${stats.activeChannel}", style = MaterialTheme.typography.bodySmall)
                Text(
                    if (!stats.connected) "加密：—" else "加密：${if (stats.encrypted) "E2EE (${stats.keyFingerprint})" else "未加密"}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "时钟漂移：${stats.driftPpm} ppm",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        TrendLineChart(
            values = bufferHistory,
            lineColor = MaterialTheme.colorScheme.primary,
            label = "播放缓冲趋势（近 60 秒）",
            unit = "ms",
        )

        TrendLineChart(
            values = jitterHistory,
            lineColor = MaterialTheme.colorScheme.secondary,
            label = "网络抖动趋势（近 60 秒）",
            unit = "ms",
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("数据包与异常统计", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("累计收包：${stats.packetsReceived}", style = MaterialTheme.typography.bodySmall)
                Text(
                    "丢包 / 迟到 / 溢出：${stats.packetsLost} / ${stats.lateDropped} / ${stats.overflowDropped}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "播放欠载：${stats.playbackUnderruns} 次  ·  PLC 补偿：${stats.plcFrames}",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "解密 / 解码错误：${stats.decryptErrors} / ${stats.decodeErrors}",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "AudioShare Android v$appVersion",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                )
                Text(
                    text = updateStatus ?: coreVersion,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = onCheckUpdate,
                enabled = !checkingUpdate,
            ) {
                Text(if (checkingUpdate) "检查中..." else "检查更新")
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SceneCard(
    scene: SceneItem,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null,
) {
    Card(
        modifier = modifier
            .clip(RoundedCornerShape(18.dp))
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        shape = RoundedCornerShape(18.dp),
        border = if (selected) {
            BorderStroke(2.dp, MaterialTheme.colorScheme.primary)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
        colors = CardDefaults.cardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) {
                        MaterialTheme.colorScheme.primary.copy(alpha = 0.16f)
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    modifier = Modifier.size(30.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            painter = painterResource(sceneIconRes(scene.badge)),
                            contentDescription = null,
                            tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                }
                Text(
                    text = scene.title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = scene.subtitle(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MicrophonePage(
    micState: MicUplinkState,
    strings: UiStrings,
    needsTarget: Boolean,
    onToggleMicMute: () -> Unit,
    onMicGainChange: (Float) -> Unit,
    onToggle: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (micState.running) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = strings.reverseMicTitle,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = when {
                            micState.error != null -> micState.error
                            micState.running && micState.muted -> strings.reverseMicMuted
                            micState.running && micState.transportLabel.isNotEmpty() -> "${strings.reverseMicRunning} (${micState.transportLabel})"
                            micState.running -> if (strings.isEnglish) "Connecting…" else "正在建立加密连接…"
                            needsTarget -> if (strings.isEnglish) "Set the computer’s LAN address first." else "请先在设置中填写电脑的局域网 IP。"
                            else -> strings.reverseMicSub
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (micState.error != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (micState.running) {
                        OutlinedButton(onClick = onToggleMicMute, modifier = Modifier.weight(1f)) {
                            Text(if (micState.muted) strings.unmute else strings.mute)
                        }
                    }
                    Button(
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                        colors = if (micState.running) ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ) else ButtonDefaults.buttonColors(),
                        onClick = onToggle,
                    ) {
                        Text(when {
                            micState.running -> strings.reverseMicOff
                            needsTarget -> strings.settings
                            else -> strings.reverseMicOn
                        })
                    }
                }
            }
            if (micState.running) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(50))
                        .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f))
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(micState.level.coerceIn(0f, 1f))
                            .height(6.dp)
                            .background(MaterialTheme.colorScheme.primary)
                    )
                }
            }
        }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(16.dp)) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val micGainPct = (micState.gain * 100).roundToInt()
                    Text(
                        modifier = Modifier.weight(1f),
                        text = when {
                            micState.gain > 1.01f -> "${strings.micGainLabel} · $micGainPct% (${strings.boostTag})"
                            else -> "${strings.micGainLabel} · $micGainPct%"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (micGainPct != 100) {
                        TextButton(onClick = { onMicGainChange(1.0f) }) {
                            Text(strings.reset)
                        }
                    }
                }
                Slider(
                    value = micState.gain.coerceIn(0f, 4f),
                    onValueChange = { raw ->
                        val stepped = ((raw * 10f).roundToInt() / 10f).coerceIn(0f, 4f)
                        onMicGainChange(stepped)
                    },
                    valueRange = 0f..4f,
                    steps = 39,
                    colors = androidx.compose.material3.SliderDefaults.colors(
                        activeTickColor = Color.Transparent,
                        inactiveTickColor = Color.Transparent,
                    ),
                )
                if (micState.gain > 1.01f) {
                    Text(
                        text = strings.micBoostHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }
    }

    val english = strings.isEnglish
    Text(
        if (english) "Use in calls" else "在电脑通话中使用",
        style = MaterialTheme.typography.titleSmall,
        fontWeight = FontWeight.SemiBold,
    )
    val steps = if (english) listOf(
        "Select CABLE Input on the PC and start receiving.",
        "Start the phone microphone and check the level on the PC.",
        "Select CABLE Output as your call app’s microphone.",
    ) else listOf(
        "电脑端选择 CABLE Input，开启接收。",
        "开启手机麦克风，确认电脑端电平条有变化。",
        "通话软件的麦克风选择 CABLE Output。",
    )
    steps.forEachIndexed { index, step ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(
                Modifier.size(26.dp).background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text((index + 1).toString(), style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onPrimaryContainer)
            }
            Text(step, style = MaterialTheme.typography.bodyMedium)
        }
    }
    Text(
        if (english) "Install VB-Cable for virtual routing. To monitor only, use headphones."
        else "虚拟麦克风需安装 VB-Cable。只想试听时，电脑端选择耳机即可。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun PlaybackVolume(
    stats: StreamStats,
    strings: UiStrings,
    mediaVolume: Float,
    onToggleMute: () -> Unit,
    onVolumeChange: (Float) -> Unit,
    onMediaVolume: (Float) -> Unit,
) {
    var showSystemVolume by rememberSaveable { mutableStateOf(false) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        modifier = Modifier.weight(1f),
                        text = when {
                            stats.muted -> "${strings.gainLabel} · ${strings.muted}"
                            stats.volume > 1.01f -> "${strings.gainLabel} · ${(stats.volume * 100).roundToInt()}% (${strings.boostTag})"
                            else -> "${strings.gainLabel} · ${(stats.volume * 100).roundToInt()}%"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                    )
                    TextButton(onClick = { showSystemVolume = !showSystemVolume }) {
                        Text(if (strings.isEnglish) "System" else "系统音量")
                    }
                    TextButton(onClick = onToggleMute) {
                        Text(if (stats.muted) strings.unmute else strings.mute)
                    }
                }
                Slider(
                    value = stats.volume.coerceIn(0f, 2f),
                    onValueChange = onVolumeChange,
                    valueRange = 0f..2f
                )
                if (stats.volume > 1.01f) {
                    Text(
                        text = "已开启软件增益与软限幅防爆音（最高 200%）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            if (showSystemVolume) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "${strings.mediaVolLabel} · ${(mediaVolume * 100).roundToInt()}%",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Slider(
                    value = mediaVolume,
                    onValueChange = onMediaVolume,
                    valueRange = 0f..1f
                )
            }
        }
    }
}
