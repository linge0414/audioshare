package com.audioshare.app

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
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
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

private val SCENE_EMOJI_OPTIONS = listOf("🎧", "🎮", "💿", "☕", "📚", "🛏️", "🚀", "🎙️", "💻", "🎵", "🎬")
private val QUICK_JITTER_MS = listOf(10, 40, 200, 800, 1500, 3000)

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
        val savedLanHost = prefs.getString("lan_host", "192.168.0.104") ?: "192.168.0.104"
        val savedPort = prefs.getString("port", "19000") ?: "19000"
        val savedRelayUrl = prefs.getString("relay_url", "") ?: ""
        val savedRoomId = prefs.getString("room_id", "") ?: ""
        val savedRelayKey = prefs.getString("relay_key", "") ?: ""
        val savedAllowMix = prefs.getBoolean("allow_mix_audio", false)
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
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val boundService by serviceBound.collectAsState()
                    val stats by (boundService?.engine?.stats ?: MutableStateFlow(StreamStats()))
                        .collectAsState()

                    AudioShareHomeScreen(
                        initialLanHost = savedLanHost,
                        initialPort = savedPort,
                        initialRelayUrl = savedRelayUrl,
                        initialRoomId = savedRoomId,
                        initialRelayKey = savedRelayKey,
                        initialAllowMix = savedAllowMix,
                        initialPairedPcs = savedPairedPcs,
                        initialScenes = savedScenes,
                        initialSceneId = savedSceneId,
                        stats = stats,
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
        if (cur.running && cur.pausedByFocus) {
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
    initialAllowMix: Boolean,
    initialPairedPcs: List<PairedPcProfile>,
    initialScenes: List<SceneItem>,
    initialSceneId: String?,
    stats: StreamStats,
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
    var allowMixAudio by remember { mutableStateOf(initialAllowMix) }
    var pairedPcs by remember { mutableStateOf(initialPairedPcs) }
    var showPcSwitcher by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var editingScene by remember { mutableStateOf<SceneItem?>(null) }
    var showAddScene by remember { mutableStateOf(false) }
    var sceneActionTarget by remember { mutableStateOf<SceneItem?>(null) }
    val ctx = LocalContext.current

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

    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.surface,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val stacked = maxWidth.value < 312f * LocalDensity.current.fontScale
                    @Composable fun Brand() {
                        Text("AudioShare", style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    @Composable fun Actions() {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(
                                onClick = {
                                    val opts = ScanOptions().apply {
                                        setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                                        setPrompt("请对准 PC 端 AudioShare 二维码")
                                        setBeepEnabled(false)
                                        setOrientationLocked(true)
                                    }
                                    qrLauncher.launch(opts)
                                },
                                enabled = !stats.running,
                            ) {
                                Text("扫码")
                            }
                            OutlinedButton(onClick = { showSettings = true }) {
                                Text("设置")
                            }
                        }
                    }
                    if (stacked) {
                        Column { Brand(); Actions() }
                    } else {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween) {
                            Brand()
                            Actions()
                        }
                    }
                }
                Text(
                    text = buildString {
                        append(
                            if (stats.hostName.isNotBlank()) {
                                "已连接 · ${stats.hostName}"
                            } else if (roomId.isNotBlank()) {
                                "已配对房间 · $roomId"
                            } else if (lanHost.isNotBlank()) {
                                "目标 PC · $lanHost"
                            } else {
                                "扫码配对电脑即可开始收听"
                            }
                        )
                        if (pairedPcs.size > 1) append("  ▾")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .clickable(enabled = pairedPcs.isNotEmpty()) { showPcSwitcher = true }
                        .padding(vertical = 2.dp),
                )
            }

            // Hero Connection Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (stats.connected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
                    }
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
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
                                    stats.pausedByFocus -> "已暂停（其他应用占用）"
                                    stats.connected -> "正在收听"
                                    stats.running -> "正在连接..."
                                    else -> "未连接"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        if (stats.connected) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.75f)
                            ) {
                                Text(
                                    text = stats.activeChannel,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }

                    Text(
                        text = if (stats.connected) {
                            "${selectedScene.badge} ${selectedScene.title}  ·  ${"%.0f".format(stats.bitrateKbps)} kbps\n播放缓冲  ${stats.bufferedMs} / ${stats.targetMs} ms"
                        } else if (stats.running) {
                            stats.statusText
                        } else {
                            "当前场景：${selectedScene.badge} ${selectedScene.title}（${selectedScene.tuning.shortLabel()}）"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (stats.connected) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )

                    if (stats.pausedByFocus && stats.running) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = onResumePlayback,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(52.dp),
                                shape = RoundedCornerShape(16.dp),
                            ) {
                                Text("恢复收听", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                            }
                            OutlinedButton(
                                onClick = onDisconnect,
                                modifier = Modifier.height(52.dp),
                                shape = RoundedCornerShape(16.dp),
                            ) {
                                Text("停止", fontSize = 16.sp)
                            }
                        }
                    } else {
                        Button(
                            onClick = {
                                if (stats.running) {
                                    onDisconnect()
                                } else if (!isPaired) {
                                    Toast.makeText(ctx, "请先点击右上角「扫码」配对 PC", Toast.LENGTH_SHORT).show()
                                } else {
                                    onConnect(buildConfig(selectedScene), selectedScene.id)
                                }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp),
                            shape = RoundedCornerShape(16.dp),
                            colors = if (stats.running) {
                                ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError,
                                )
                            } else {
                                ButtonDefaults.buttonColors()
                            }
                        ) {
                            Text(
                                text = if (stats.running) "停止收听" else "开始收听",
                                fontSize = 16.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }

            // Scene Mode Grid + Add Custom Scene Button
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "场景模式",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = {
                        editingScene = null
                        showAddScene = true
                    }) {
                        Text("+ 添加自定义场景")
                    }
                }

                val rows = allScenes.chunked(2)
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
                        if (rowItems.size == 1) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }

                Text(
                    text = "长按任意场景卡片可自定义参数或删除",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline,
                )
            }

            // Volume Control Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(20.dp),
            ) {
                Column(modifier = Modifier.padding(horizontal = 18.dp, vertical = 14.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = when {
                                stats.muted -> "接收音量 · 已静音"
                                stats.volume > 1.01f -> "接收音量 · ${(stats.volume * 100).roundToInt()}%（增强）"
                                else -> "接收音量 · ${(stats.volume * 100).roundToInt()}%"
                            },
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        TextButton(onClick = onToggleMute) {
                            Text(if (stats.muted) "恢复" else "静音")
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
            }

            // Subtle Footer Diagnostics Trigger
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = if (stats.connected && stats.encrypted) {
                        "E2EE 已加密 · 点击查看详情"
                    } else {
                        "AudioShare · 点击查看连接详情"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showDiagnostics = true }
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }
        }
    }

    // Add / Edit Scene Sheet (supports BOTH built-in presets and custom scenes!)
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
            title = { Text("${target.badge} ${target.title}") },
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
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showSettings = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "连接与高级设置",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = "日常使用建议直接扫码自动配置；如需手动微调可在此修改。",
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

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedTextField(
                        value = roomId,
                        onValueChange = { roomId = it },
                        label = { Text("房间号") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = relayKey,
                        onValueChange = { relayKey = it },
                        label = { Text("Access Key") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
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
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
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

    // Optional Diagnostics Dialog
    if (showDiagnostics) {
        AlertDialog(
            onDismissRequest = { showDiagnostics = false },
            title = { Text("连接详情") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("状态: ${stats.statusText}", style = MaterialTheme.typography.bodySmall)
                    Text("通道: ${stats.activeChannel}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "加密: ${if (stats.encrypted) "E2EE (${stats.keyFingerprint})" else "未加密"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("码率: ${"%.1f".format(stats.bitrateKbps)} kbps", style = MaterialTheme.typography.bodySmall)
                    Text("缓冲: ${stats.bufferedMs} / ${stats.targetMs} ms", style = MaterialTheme.typography.bodySmall)
                    Text("抖动: ${"%.1f".format(stats.jitterMs)} ms", style = MaterialTheme.typography.bodySmall)
                    Text("收包: ${stats.packetsReceived}", style = MaterialTheme.typography.bodySmall)
                    Text(
                        "丢包 / 迟到 / 溢出: ${stats.packetsLost} / ${stats.lateDropped} / ${stats.overflowDropped}\n播放欠载: ${stats.playbackUnderruns} 次 | 解密 / 解码错误: ${stats.decryptErrors} / ${stats.decodeErrors}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text("时钟漂移: ${stats.driftPpm} ppm", style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(4.dp))
                    Text(coreVersion, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiagnostics = false }) {
                    Text("关闭")
                }
            }
        )
    }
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
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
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
                SCENE_EMOJI_OPTIONS.forEach { emoji ->
                    FilterChip(
                        selected = badge == emoji,
                        onClick = { badge = emoji },
                        label = { Text(emoji, fontSize = 18.sp) }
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
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(text = scene.badge, fontSize = 22.sp)
            Text(
                text = scene.title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = scene.subtitle(),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,

            )
        }
    }
}
