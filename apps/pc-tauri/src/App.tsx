import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { getCurrentWindow, LogicalSize } from "@tauri-apps/api/window";
import { openUrl } from "@tauri-apps/plugin-opener";
import { QRCodeSVG } from "qrcode.react";
import {
  Activity,
  AlertTriangle,
  AppWindow,
  ArrowDownCircle,
  ChevronDown,
  ChevronUp,
  Globe,
  Maximize2,
  Mic,
  MicOff,
  Minimize2,
  Minus,
  Pin,
  PinOff,
  Play,
  QrCode,
  RefreshCw,
  ShieldCheck,
  Smartphone,
  Speaker,
  Square,
  Usb,
  Volume2,
  VolumeX,
  Wifi,
  X,
} from "lucide-react";
import { detectDefaultLang, Lang, STRINGS } from "./i18n";

interface MicStatus {
  running: boolean;
  port: number;
  deviceName: string;
  active: boolean;
  muted: boolean;
  level: number;
  packetsReceived: number;
  senderAddr: string;
}

interface AudioHealth {
  hasOutputDevice: boolean;
  deviceCount: number;
  defaultDeviceName: string | null;
  virtualDriverHint: string | null;
  virtualDriverUrl: string;
}

interface AudioDevice {
  index: number;
  name: string;
  isDefault: boolean;
  sampleRate: number;
  channels: number;
}

interface AudioApp {
  pid: number;
  name: string;
  isActive: boolean;
}

interface LanInterface {
  name: string;
  ip: string;
}

interface ConnectedClient {
  id: string;
  deviceName: string;
  channel: string;
  addr: string;
  quality: "good" | "fair" | "poor";
  lostPackets: number;
  jitterMs: number;
  rttMs: number | null;
  idleSecs: number;
}

interface HostStatus {
  version: string;
  running: boolean;
  muted: boolean;
  sourceDesc: string;
  port: number;
  lanInterfaces: LanInterface[];
  adbEnabled: boolean;
  relayEnabled: boolean;
  relayConnected: boolean;
  relayUrl: string;
  roomId: string;
  relayKey: string;
  hostFingerprint: string;
  roomFingerprint: string;
  preset: string;
  localClients: number;
  relayClients: number;
  p2pClients: number;
  bitrateKbps: number;
  packetsSent: number;
  clients: ConnectedClient[];
}

const PRESETS = [
  { id: "low_latency", label: "低延迟", desc: "10ms · 96k" },
  { id: "balanced", label: "均衡", desc: "20ms · 128k" },
  { id: "relay_saver", label: "省流", desc: "20ms · 64k" },
] as const;

const DEFAULT_UPDATE_URL =
  "https://api.github.com/repos/linge0414/audioshare/releases/latest";

interface UpdateInfo {
  latestVersion: string;
  name: string;
  notes: string;
  htmlUrl: string;
  downloadUrl: string | null;
}

function compareSemver(a: string, b: string): number {
  const parse = (s: string) =>
    s
      .trim()
      .replace(/^v/i, "")
      .split("-")[0]
      .split(".")
      .map((n) => parseInt(n, 10) || 0);
  const pa = parse(a);
  const pb = parse(b);
  const len = Math.max(pa.length, pb.length);
  for (let i = 0; i < len; i++) {
    const va = pa[i] ?? 0;
    const vb = pb[i] ?? 0;
    if (va !== vb) return va > vb ? 1 : -1;
  }
  return 0;
}

function randomRoomCode(): string {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  let out = "";
  for (let i = 0; i < 6; i++) {
    out += chars[Math.floor(Math.random() * chars.length)];
  }
  return out;
}

function WaveformCanvas({
  bars,
  active,
  muted,
  compact = false,
}: {
  bars: number[];
  active: boolean;
  muted: boolean;
  compact?: boolean;
}) {
  const canvasRef = useRef<HTMLCanvasElement | null>(null);

  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;
    const ctx = canvas.getContext("2d");
    if (!ctx) return;
    const dpr = window.devicePixelRatio || 1;
    const w = canvas.clientWidth || (compact ? 110 : 320);
    const h = canvas.clientHeight || (compact ? 24 : 38);
    canvas.width = w * dpr;
    canvas.height = h * dpr;
    ctx.setTransform(dpr, 0, 0, dpr, 0, 0);
    ctx.clearRect(0, 0, w, h);

    const count = bars.length || 20;
    const gap = compact ? 2 : 4;
    const barW = Math.max(2, (w - gap * (count - 1)) / count);
    const grad = ctx.createLinearGradient(0, h, 0, 0);
    if (!active) {
      grad.addColorStop(0, "rgba(100,116,139,0.25)");
      grad.addColorStop(1, "rgba(148,163,184,0.35)");
    } else if (muted) {
      grad.addColorStop(0, "rgba(245,158,11,0.4)");
      grad.addColorStop(1, "rgba(251,191,36,0.75)");
    } else {
      grad.addColorStop(0, "#2563eb");
      grad.addColorStop(0.6, "#06b6d4");
      grad.addColorStop(1, "#34d399");
    }
    ctx.fillStyle = grad;

    for (let i = 0; i < count; i++) {
      const val = active ? Math.max(4, bars[i] ?? 0) : 6;
      const bh = Math.max(3, (val / 100) * (h - 2));
      const x = i * (barW + gap);
      const y = (h - bh) / 2;
      const r = Math.min(barW / 2, bh / 2);
      ctx.beginPath();
      ctx.roundRect(x, y, barW, bh, r);
      ctx.fill();
    }
  }, [bars, active, muted, compact]);

  return (
    <canvas
      ref={canvasRef}
      className={compact ? "w-24 h-6 shrink-0" : "w-full h-7"}
    />
  );
}

export default function App() {
  const appWindow = useMemo(() => getCurrentWindow(), []);
  const [health, setHealth] = useState<AudioHealth | null>(null);
  const [devices, setDevices] = useState<AudioDevice[]>([]);
  const [apps, setApps] = useState<AudioApp[]>([]);
  const [status, setStatus] = useState<HostStatus | null>(null);
  const [waveform, setWaveform] = useState<number[]>(() => Array(20).fill(0));

  const [miniMode, setMiniMode] = useState(false);
  const [alwaysOnTop, setAlwaysOnTop] = useState(false);
  const [qrExpanded, setQrExpanded] = useState<boolean>(
    () => localStorage.getItem("as_qr_expanded") !== "false"
  );

  const [sourceMode, setSourceMode] = useState<"system" | "app">(() =>
    localStorage.getItem("as_source_mode") === "app" ? "app" : "system"
  );
  const [selectedDevice, setSelectedDevice] = useState<number | null>(() => {
    const raw = localStorage.getItem("as_device_index");
    return raw !== null && raw !== "" ? Number(raw) : null;
  });
  const [selectedPid, setSelectedPid] = useState<number | null>(() => {
    const raw = localStorage.getItem("as_target_pid");
    return raw !== null && raw !== "" ? Number(raw) : null;
  });
  const [preset, setPreset] = useState<string>(() => localStorage.getItem("as_preset") || "balanced");
  const [port, setPort] = useState<number>(() => Number(localStorage.getItem("as_port")) || 19000);
  const [enableAdb, setEnableAdb] = useState<boolean>(() => localStorage.getItem("as_enable_adb") !== "false");
  const [autoStartStream, setAutoStartStream] = useState<boolean>(() => localStorage.getItem("as_autostream") === "true");
  const [autoBoot, setAutoBoot] = useState<boolean>(false);
  const [selectedLanIp, setSelectedLanIp] = useState<string>("");
  const autoStartedRef = useRef(false);

  const [showRelay, setShowRelay] = useState<boolean>(false);
  const [relayUrl, setRelayUrl] = useState<string>(() => localStorage.getItem("as_relay_url") || "");
  const [roomId, setRoomId] = useState<string>(() => localStorage.getItem("as_room_id") || randomRoomCode());
  const [relayKey, setRelayKey] = useState<string>(() => localStorage.getItem("as_relay_key") || "");

  const [busy, setBusy] = useState(false);
  const [errorMsg, setErrorMsg] = useState<string | null>(null);

  const [updateUrl, setUpdateUrl] = useState<string>(
    () => localStorage.getItem("as_update_url") || ""
  );
  const [updateInfo, setUpdateInfo] = useState<UpdateInfo | null>(null);
  const [showUpdateNotes, setShowUpdateNotes] = useState(false);
  const [updateStatus, setUpdateStatus] = useState<string | null>(null);
  const [checkingUpdate, setCheckingUpdate] = useState(false);
  const autoCheckedUpdateRef = useRef(false);

  const [lang, setLang] = useState<Lang>(() => detectDefaultLang());
  const t = STRINGS[lang];
  const [micStatus, setMicStatus] = useState<MicStatus>({
    running: false,
    port: 19003,
    deviceName: "",
    active: false,
    muted: false,
    level: 0,
    packetsReceived: 0,
    senderAddr: "",
  });
  const [micDevice, setMicDevice] = useState<number | null>(() => {
    const raw = localStorage.getItem("as_mic_device");
    return raw !== null && raw !== "" ? Number(raw) : null;
  });

  const refreshAudioMeta = useCallback(async () => {
    try {
      const [h, devs, activeApps, st] = await Promise.all([
        invoke<AudioHealth>("get_audio_health"),
        invoke<AudioDevice[]>("list_devices"),
        invoke<AudioApp[]>("list_audio_apps"),
        invoke<HostStatus>("get_status"),
      ]);
      setHealth(h);
      setDevices(devs);
      setApps(activeApps);
      setStatus(st);
      if (selectedLanIp === "" && st.lanInterfaces.length > 0) {
        setSelectedLanIp(st.lanInterfaces[0].ip);
      }
      if (selectedPid === null && activeApps.length > 0) {
        setSelectedPid(activeApps[0].pid);
      }
      invoke("refresh_tray_sources").catch(() => {});
    } catch (e) {
      setErrorMsg(String(e));
    }
  }, [selectedLanIp, selectedPid]);

  useEffect(() => {
    refreshAudioMeta();
    invoke<boolean>("get_autostart").then(setAutoBoot).catch(() => {});
  }, [refreshAudioMeta]);

  const checkForUpdates = useCallback(
    async (manual: boolean) => {
      if (checkingUpdate) return;
      setCheckingUpdate(true);
      if (manual) setUpdateStatus("正在检查更新...");
      const endpoint = updateUrl.trim() || DEFAULT_UPDATE_URL;
      const currentVer = status?.version || "0.8.3";
      try {
        const resp = await fetch(endpoint, {
          headers: { Accept: "application/vnd.github+json" },
        });
        if (resp.status === 404) {
          if (manual) {
            setUpdateStatus(
              "未找到 Release (404)：若仓库为私有请转为公开或配置自定义更新地址"
            );
          }
          return;
        }
        if (!resp.ok) {
          if (manual) setUpdateStatus(`检查失败 (HTTP ${resp.status})`);
          return;
        }
        const data = await resp.json();
        const rawTag = String(data.tag_name || data.version || "").trim();
        if (!rawTag) {
          if (manual) setUpdateStatus("更新响应缺少版本号");
          return;
        }
        const latest = rawTag.replace(/^v/i, "");
        if (compareSemver(latest, currentVer) <= 0) {
          setUpdateInfo(null);
          if (manual) setUpdateStatus(`已是最新版本 v${currentVer}`);
          return;
        }
        const ignored = localStorage.getItem("as_ignored_update_ver");
        if (!manual && ignored === latest) return;

        let downloadUrl: string | null = data.setup_url || null;
        if (Array.isArray(data.assets)) {
          const setupAsset = data.assets.find((a: { name?: string }) =>
            /setup\.exe$/i.test(a?.name || "")
          );
          const exeAsset = data.assets.find((a: { name?: string }) =>
            /\.exe$/i.test(a?.name || "")
          );
          const picked = setupAsset || exeAsset;
          if (picked?.browser_download_url) {
            downloadUrl = String(picked.browser_download_url);
          }
        }
        setUpdateInfo({
          latestVersion: latest,
          name: String(data.name || `v${latest}`),
          notes: String(data.body || data.notes || "").trim(),
          htmlUrl: String(
            data.html_url || "https://github.com/linge0414/audioshare/releases"
          ),
          downloadUrl,
        });
        if (manual) setUpdateStatus(`发现新版本 v${latest}`);
      } catch (e) {
        if (manual) setUpdateStatus(`检查更新失败: ${String(e)}`);
      } finally {
        setCheckingUpdate(false);
      }
    },
    [checkingUpdate, status?.version, updateUrl]
  );

  useEffect(() => {
    if (autoCheckedUpdateRef.current) return;
    autoCheckedUpdateRef.current = true;
    const t = setTimeout(() => {
      checkForUpdates(false);
    }, 2200);
    return () => clearTimeout(t);
  }, [checkForUpdates]);

  const startWithCurrentConfig = useCallback(async () => {
    localStorage.setItem("as_source_mode", sourceMode);
    localStorage.setItem("as_device_index", selectedDevice === null ? "" : String(selectedDevice));
    localStorage.setItem("as_target_pid", selectedPid === null ? "" : String(selectedPid));
    localStorage.setItem("as_preset", preset);
    localStorage.setItem("as_port", String(port));
    localStorage.setItem("as_enable_adb", String(enableAdb));
    localStorage.setItem("as_autostream", String(autoStartStream));
    localStorage.setItem("as_relay_url", relayUrl.trim());
    localStorage.setItem("as_room_id", roomId.trim());
    localStorage.setItem("as_relay_key", relayKey.trim());

    const st = await invoke<HostStatus>("start_streaming", {
      config: {
        port,
        sourceMode,
        deviceIndex: selectedDevice,
        targetPid: selectedPid,
        preset,
        enableAdb,
        relayUrl: relayUrl.trim(),
        roomId: roomId.trim(),
        relayKey: relayKey.trim(),
      },
    });
    setStatus(st);
  }, [sourceMode, selectedDevice, selectedPid, preset, port, enableAdb, autoStartStream, relayUrl, roomId, relayKey]);

  useEffect(() => {
    if (autoStartedRef.current || !autoStartStream || !health?.hasOutputDevice || !status || status.running) {
      return;
    }
    autoStartedRef.current = true;
    startWithCurrentConfig().catch((e) => setErrorMsg(String(e)));
  }, [autoStartStream, health, status, startWithCurrentConfig]);

  useEffect(() => {
    const timer = setInterval(async () => {
      try {
        const [st, ms] = await Promise.all([
          invoke<HostStatus>("get_status"),
          invoke<MicStatus>("get_mic_status"),
        ]);
        setStatus(st);
        setMicStatus(ms);
        if (!selectedLanIp && st.lanInterfaces.length > 0) {
          setSelectedLanIp(st.lanInterfaces[0].ip);
        }
      } catch {
        // ignore transient poll error
      }
    }, 1000);
    return () => clearInterval(timer);
  }, [selectedLanIp]);

  const handleToggleMic = async () => {
    setErrorMsg(null);
    try {
      if (micStatus.running) {
        const ms = await invoke<MicStatus>("stop_mic_receiver");
        setMicStatus(ms);
      } else {
        const ms = await invoke<MicStatus>("start_mic_receiver", {
          port: 19003,
          deviceIndex: micDevice,
        });
        setMicStatus(ms);
      }
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const handleToggleLang = () => {
    const next: Lang = lang === "zh" ? "en" : "zh";
    setLang(next);
    localStorage.setItem("as_lang", next);
  };

  // Smooth ~12fps waveform polling while streaming
  useEffect(() => {
    if (!status?.running) {
      setWaveform(Array(20).fill(0));
      return;
    }
    const timer = setInterval(async () => {
      try {
        const bars = await invoke<number[]>("get_waveform");
        if (Array.isArray(bars) && bars.length > 0) {
          setWaveform(bars);
        }
      } catch {
        // ignore
      }
    }, 85);
    return () => clearInterval(timer);
  }, [status?.running]);

  const handleToggleMiniMode = async () => {
    const next = !miniMode;
    setMiniMode(next);
    try {
      if (next) {
        await appWindow.setAlwaysOnTop(true);
        setAlwaysOnTop(true);
        await appWindow.setSize(new LogicalSize(320, 68));
      } else {
        await appWindow.setSize(new LogicalSize(480, 760));
        await appWindow.setAlwaysOnTop(false);
        setAlwaysOnTop(false);
      }
    } catch {
      // ignore window resize error on restricted env
    }
  };

  const handleTogglePin = async () => {
    const next = !alwaysOnTop;
    setAlwaysOnTop(next);
    try {
      await appWindow.setAlwaysOnTop(next);
    } catch {
      // ignore
    }
  };

  const handleToggleStream = async () => {
    setBusy(true);
    setErrorMsg(null);
    try {
      if (status?.running) {
        const st = await invoke<HostStatus>("stop_streaming");
        setStatus(st);
      } else {
        await startWithCurrentConfig();
      }
    } catch (e) {
      setErrorMsg(String(e));
    } finally {
      setBusy(false);
    }
  };

  const handleToggleAutoBoot = async (checked: boolean) => {
    try {
      const updated = await invoke<boolean>("set_autostart", { enabled: checked });
      setAutoBoot(updated);
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const handleKickClient = async (id: string) => {
    try {
      await invoke("kick_client", { id });
      const st = await invoke<HostStatus>("get_status");
      setStatus(st);
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const handleToggleMute = async () => {
    try {
      await invoke<boolean>("toggle_mute");
      const st = await invoke<HostStatus>("get_status");
      setStatus(st);
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const handleHotSwitchSource = async (
    nextMode: "system" | "app",
    nextDev: number | null,
    nextPid: number | null
  ) => {
    setSourceMode(nextMode);
    setSelectedDevice(nextDev);
    setSelectedPid(nextPid);
    localStorage.setItem("as_source_mode", nextMode);
    localStorage.setItem("as_device_index", nextDev === null ? "" : String(nextDev));
    localStorage.setItem("as_target_pid", nextPid === null ? "" : String(nextPid));
    if (!status?.running) return;
    if (nextMode === "app" && nextPid === null) return;
    setErrorMsg(null);
    try {
      const st = await invoke<HostStatus>("switch_source", {
        sourceMode: nextMode,
        deviceIndex: nextDev,
        targetPid: nextPid,
      });
      setStatus(st);
      invoke("refresh_tray_sources").catch(() => {});
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const handleHotSwitchPreset = async (nextPreset: string) => {
    setPreset(nextPreset);
    localStorage.setItem("as_preset", nextPreset);
    if (!status?.running) return;
    setErrorMsg(null);
    try {
      const st = await invoke<HostStatus>("switch_preset", { preset: nextPreset });
      setStatus(st);
    } catch (e) {
      setErrorMsg(String(e));
    }
  };

  const activeIp = selectedLanIp || status?.lanInterfaces?.[0]?.ip || "127.0.0.1";
  const versionLabel = status?.version || "0.4.0";

  const pairUri = useMemo(() => {
    const params = new URLSearchParams();
    params.set("ip", activeIp);
    params.set("port", String(status?.running ? status.port : port));
    params.set("preset", status?.running ? status.preset : preset);
    const rUrl = (status?.running ? status.relayUrl : relayUrl).trim();
    const rRoom = (status?.running ? status.roomId : roomId).trim();
    const rKey = (status?.running ? status.relayKey : relayKey).trim();
    if (rUrl && rRoom) {
      params.set("relay", rUrl);
      params.set("room", rRoom);
      if (rKey) params.set("key", rKey);
    }
    return `audioshare://pair?${params.toString()}`;
  }, [activeIp, port, preset, relayUrl, roomId, relayKey, status]);

  const isRunning = status?.running ?? false;
  const totalClients = (status?.localClients ?? 0) + (status?.relayClients ?? 0);

  // Mini Floating Bar Mode
  if (miniMode) {
    return (
      <div
        data-tauri-drag-region
        className="h-screen w-screen bg-slate-950/95 border border-slate-700/70 rounded-2xl px-3 flex items-center gap-2.5 select-none shadow-2xl"
      >
        <div
          data-tauri-drag-region
          className="flex items-center gap-2 min-w-0 flex-1 cursor-move"
        >
          <span
            className={`w-2.5 h-2.5 rounded-full shrink-0 ${
              !isRunning
                ? "bg-slate-600"
                : status?.muted
                  ? "bg-amber-400"
                  : "bg-emerald-400 animate-pulse"
            }`}
          />
          <WaveformCanvas
            bars={waveform}
            active={isRunning}
            muted={status?.muted ?? false}
            compact
          />
          <span className="text-[11px] font-mono text-slate-300 truncate">
            {isRunning ? `${status?.bitrateKbps.toFixed(0)}k` : "待机"}
          </span>
        </div>

        <button
          onClick={handleToggleMute}
          disabled={!isRunning}
          className={`p-1.5 rounded-lg border transition cursor-pointer disabled:opacity-40 ${
            status?.muted
              ? "bg-amber-500/20 border-amber-500/50 text-amber-300"
              : "bg-slate-900 border-slate-800 text-slate-300 hover:bg-slate-800"
          }`}
          title="静音 (Ctrl+Alt+M)"
        >
          {status?.muted ? <VolumeX className="w-3.5 h-3.5" /> : <Volume2 className="w-3.5 h-3.5" />}
        </button>

        <button
          onClick={handleToggleStream}
          disabled={busy || (health !== null && !health.hasOutputDevice)}
          className={`p-1.5 rounded-lg transition cursor-pointer disabled:opacity-40 ${
            isRunning
              ? "bg-rose-500/90 hover:bg-rose-500 text-white"
              : "bg-blue-500 hover:bg-blue-400 text-white"
          }`}
          title={isRunning ? "停止推流 (Ctrl+Alt+S)" : "开始推流"}
        >
          {isRunning ? <Square className="w-3.5 h-3.5 fill-current" /> : <Play className="w-3.5 h-3.5 fill-current" />}
        </button>

        <button
          onClick={handleToggleMiniMode}
          className="p-1.5 rounded-lg bg-slate-900 border border-slate-800 text-slate-300 hover:bg-slate-800 transition cursor-pointer"
          title="展开主窗口"
        >
          <Maximize2 className="w-3.5 h-3.5" />
        </button>
      </div>
    );
  }

  return (
    <div className="h-screen overflow-hidden bg-gradient-to-b from-slate-950 via-[#090f1d] to-slate-950 text-slate-100 flex flex-col border border-slate-800/80">
      {/* Custom Title Bar */}
      <div
        data-tauri-drag-region
        className="h-10 px-3.5 flex items-center justify-between bg-slate-950/80 backdrop-blur border-b border-slate-800/70 select-none shrink-0"
      >
        <div data-tauri-drag-region className="flex items-center gap-2 min-w-0">
          <div className="w-5 h-5 rounded-md bg-gradient-to-br from-blue-500 to-cyan-400 flex items-center justify-center">
            <Activity className="w-3.5 h-3.5 text-white" />
          </div>
          <span data-tauri-drag-region className="text-xs font-semibold tracking-wide text-slate-100">
            AudioShare
          </span>
          <span className="text-[10px] font-mono px-1.5 py-0.5 rounded-md bg-slate-800/90 text-slate-400 border border-slate-700/60">
            v{versionLabel}
          </span>
        </div>

        <div className="flex items-center gap-1">
          <button
            onClick={handleToggleLang}
            className="px-1.5 py-0.5 rounded-lg text-[10px] font-medium text-slate-300 bg-slate-800/80 hover:bg-slate-700/80 border border-slate-700/60 transition cursor-pointer"
            title="Switch Language / 切换语言"
          >
            {lang === "zh" ? "EN" : "中"}
          </button>
          <button
            onClick={handleTogglePin}
            className={`p-1.5 rounded-lg transition cursor-pointer ${
              alwaysOnTop
                ? "text-sky-400 bg-sky-500/15"
                : "text-slate-400 hover:text-slate-200 hover:bg-slate-800/80"
            }`}
            title={alwaysOnTop ? t.unpin : t.pin}
          >
            {alwaysOnTop ? <Pin className="w-3.5 h-3.5" /> : <PinOff className="w-3.5 h-3.5" />}
          </button>
          <button
            onClick={handleToggleMiniMode}
            className="p-1.5 rounded-lg text-slate-400 hover:text-slate-200 hover:bg-slate-800/80 transition cursor-pointer"
            title="迷你悬浮窗模式"
          >
            <Minimize2 className="w-3.5 h-3.5" />
          </button>
          <button
            onClick={() => appWindow.minimize()}
            className="p-1.5 rounded-lg text-slate-400 hover:text-slate-200 hover:bg-slate-800/80 transition cursor-pointer"
            title="最小化"
          >
            <Minus className="w-3.5 h-3.5" />
          </button>
          <button
            onClick={() => appWindow.hide()}
            className="p-1.5 rounded-lg text-slate-400 hover:text-rose-300 hover:bg-rose-500/20 transition cursor-pointer"
            title="隐藏至系统托盘"
          >
            <X className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>

      {/* Main Content */}
      <div className="dashboard min-h-0 flex-1 overflow-y-auto p-3 flex flex-col gap-2.5">
        {/* Control Hero Bar + Real-time Waveform */}
        <div className="rounded-2xl bg-gradient-to-br from-sky-950/80 to-slate-900 border border-sky-900/70 p-3 flex flex-col gap-2 shadow-lg shadow-black/20">
          <div className="flex items-center justify-between gap-2">
            <div className="min-w-0">
              <div className="flex items-center gap-2">
                <span
                  className={`w-2.5 h-2.5 rounded-full shrink-0 ${
                    !isRunning
                      ? "bg-slate-600"
                      : status?.muted
                        ? "bg-amber-400"
                        : "bg-emerald-400 animate-pulse"
                  }`}
                />
                <span className="text-sm font-semibold text-slate-100 truncate">
                  {isRunning
                    ? status?.muted
                      ? t.mutedCount(totalClients)
                      : t.streaming(totalClients)
                    : t.ready}
                </span>
              </div>
              <p className="text-[11px] text-slate-400 mt-0.5 truncate">
                {isRunning
                  ? `${status?.bitrateKbps.toFixed(1)} kbps · E2EE ${status?.roomFingerprint}`
                  : t.readySub}
              </p>
            </div>

            <div className="flex items-center gap-1.5 shrink-0">
              {isRunning && (
                <button
                  onClick={handleToggleMute}
                  className={`p-2 rounded-xl border transition cursor-pointer ${
                    status?.muted
                      ? "bg-amber-500/20 border-amber-500/50 text-amber-300"
                      : "bg-slate-950/70 border-slate-700/80 text-slate-300 hover:bg-slate-800"
                  }`}
                  title={t.muteHint}
                >
                  {status?.muted ? <VolumeX className="w-4 h-4" /> : <Volume2 className="w-4 h-4" />}
                </button>
              )}
              <button
                onClick={handleToggleStream}
                disabled={busy || (health !== null && !health.hasOutputDevice)}
                className={`px-3.5 py-2 rounded-xl text-xs font-medium flex items-center gap-1.5 transition cursor-pointer disabled:opacity-40 ${
                  isRunning
                    ? "bg-rose-500/90 hover:bg-rose-500 text-white"
                    : "bg-gradient-to-r from-blue-600 to-cyan-500 hover:from-blue-500 hover:to-cyan-400 text-white shadow-md shadow-blue-500/25"
                }`}
                title={t.streamHint}
              >
                {isRunning ? <Square className="w-3.5 h-3.5 fill-current" /> : <Play className="w-3.5 h-3.5 fill-current" />}
                {isRunning ? t.stopStream : t.startStream}
              </button>
            </div>
          </div>

          {isRunning && totalClients > 0 && (
            <div className="rounded-lg bg-slate-950/50 px-2 py-1">
              <WaveformCanvas bars={waveform} active={isRunning} muted={status?.muted ?? false} />
            </div>
          )}
        </div>

        {/* Auto-Update Banner */}
        {updateInfo && (
          <div className="rounded-xl bg-sky-500/15 border border-sky-500/40 px-3 py-2.5 text-xs text-sky-100 flex items-center justify-between gap-2">
            <div className="flex items-center gap-2 min-w-0">
              <ArrowDownCircle className="w-4 h-4 text-sky-400 shrink-0" />
              <div className="min-w-0">
                <div className="font-medium truncate">
                  发现新版本 v{updateInfo.latestVersion}
                </div>
                {updateInfo.notes && (
                  <div className="text-[10px] text-sky-200/80 truncate">
                    {updateInfo.notes.split("\n")[0]}
                  </div>
                )}
              </div>
            </div>
            <div className="flex items-center gap-1 shrink-0">
              {updateInfo.notes && (
                <button
                  onClick={() => setShowUpdateNotes(true)}
                  className="px-2 py-1 rounded-lg bg-sky-500/20 text-sky-200 hover:bg-sky-500/30 transition cursor-pointer"
                >
                  详情
                </button>
              )}
              <button
                onClick={() => openUrl(updateInfo.downloadUrl || updateInfo.htmlUrl)}
                className="px-2.5 py-1 rounded-lg bg-sky-500 text-slate-950 font-medium hover:bg-sky-400 transition cursor-pointer"
              >
                下载
              </button>
              <button
                onClick={() => {
                  localStorage.setItem("as_ignored_update_ver", updateInfo.latestVersion);
                  setUpdateInfo(null);
                  setShowUpdateNotes(false);
                }}
                className="p-1 rounded-lg text-sky-300/80 hover:bg-sky-500/20 cursor-pointer"
                title="忽略此版本"
              >
                <X className="w-3.5 h-3.5" />
              </button>
            </div>
          </div>
        )}

        {/* Full Changelog Modal */}
        {showUpdateNotes && updateInfo && (
          <div className="fixed inset-0 z-50 bg-black/65 backdrop-blur-sm flex items-center justify-center p-4">
            <div className="w-full max-w-md rounded-2xl bg-slate-900 border border-slate-700 p-4 shadow-2xl flex flex-col gap-3">
              <div className="flex items-center justify-between">
                <div>
                  <h2 className="text-sm font-semibold text-slate-100">
                    发现新版本 v{updateInfo.latestVersion}
                  </h2>
                  <p className="text-[11px] text-slate-400">{updateInfo.name}</p>
                </div>
                <button
                  onClick={() => setShowUpdateNotes(false)}
                  className="p-1 rounded-lg text-slate-400 hover:bg-slate-800 cursor-pointer"
                >
                  <X className="w-4 h-4" />
                </button>
              </div>
              <pre className="max-h-64 overflow-y-auto whitespace-pre-wrap text-[11px] leading-relaxed text-slate-200 bg-slate-950/90 border border-slate-800 rounded-xl p-3 font-sans">
                {updateInfo.notes || "暂无详细更新说明。"}
              </pre>
              <div className="flex justify-end gap-2">
                <button
                  onClick={() => setShowUpdateNotes(false)}
                  className="px-3 py-1.5 rounded-lg bg-slate-800 text-slate-200 text-xs hover:bg-slate-700 cursor-pointer"
                >
                  关闭
                </button>
                <button
                  onClick={() => openUrl(updateInfo.downloadUrl || updateInfo.htmlUrl)}
                  className="px-3 py-1.5 rounded-lg bg-sky-500 text-slate-950 text-xs font-medium hover:bg-sky-400 cursor-pointer"
                >
                  前往下载
                </button>
              </div>
            </div>
          </div>
        )}

        {/* Missing Audio Device Guidance */}
        {health && !health.hasOutputDevice && (
          <div className="rounded-xl bg-amber-500/15 border border-amber-500/40 p-3 text-xs text-amber-200 flex flex-col gap-2">
            <div className="flex items-start gap-2">
              <AlertTriangle className="w-4 h-4 shrink-0 mt-0.5 text-amber-400" />
              <span>{health.virtualDriverHint}</span>
            </div>
            <button
              onClick={() => openUrl(health.virtualDriverUrl)}
              className="self-start px-3 py-1.5 rounded-lg bg-amber-500 text-slate-950 font-medium hover:bg-amber-400 transition cursor-pointer"
            >
              前往下载轻量虚拟声卡 (VB-Cable)
            </button>
          </div>
        )}

        {errorMsg && (
          <div className="rounded-xl bg-rose-500/15 border border-rose-500/40 px-3 py-2 text-xs text-rose-200">
            {errorMsg}
          </div>
        )}

        {/* Collapsible QR Pairing Card */}
        <div className="rounded-2xl bg-slate-900/90 border border-slate-800 overflow-hidden">
          <button
            onClick={() => {
              const next = !qrExpanded;
              setQrExpanded(next);
              localStorage.setItem("as_qr_expanded", String(next));
            }}
            className="w-full px-3.5 py-2.5 flex items-center justify-between text-xs hover:bg-slate-800/50 transition cursor-pointer"
          >
            <span className="flex items-center gap-2 text-slate-200 font-medium min-w-0">
              <QrCode className="w-4 h-4 text-sky-400 shrink-0" />
              <span className="truncate">{lang === "zh" ? "扫码配对" : "Pair via QR"}{!qrExpanded && ` · ${activeIp}:${port}`}</span>
            </span>
            <span className="flex items-center gap-1.5 text-[11px] text-slate-400 shrink-0">
              {lang === "zh" ? (qrExpanded ? "收起" : "展开") : (qrExpanded ? "Hide" : "Show")}
              {qrExpanded ? <ChevronUp className="w-3.5 h-3.5" /> : <ChevronDown className="w-3.5 h-3.5" />}
            </span>
          </button>

          {qrExpanded && (
            <div className="px-3 pb-3 flex gap-3 items-center">
              <div className="bg-white p-2 rounded-xl shrink-0 shadow-inner">
                <QRCodeSVG value={pairUri} size={112} level="M" />
              </div>
              <div className="flex-1 min-w-0 flex flex-col gap-1.5 text-xs">
                <div className="flex items-center gap-1.5 text-slate-300">
                  <Wifi className="w-3.5 h-3.5 text-sky-400 shrink-0" />
                  {status && status.lanInterfaces.length > 1 ? (
                    <select
                      value={activeIp}
                      onChange={(e) => setSelectedLanIp(e.target.value)}
                      className="bg-slate-800 border border-slate-700 rounded-md px-1.5 py-0.5 text-[11px] text-slate-100 max-w-full truncate"
                    >
                      {status.lanInterfaces.map((ifc) => (
                        <option key={ifc.ip} value={ifc.ip}>
                          {ifc.ip}:{port} ({ifc.name})
                        </option>
                      ))}
                    </select>
                  ) : (
                    <span className="font-mono text-[11px] truncate">
                      {activeIp}:{port}
                    </span>
                  )}
                </div>

                <div className="flex items-center gap-1.5 text-slate-400 text-[11px]">
                  <Usb className="w-3.5 h-3.5 text-cyan-400 shrink-0" />
                  <span>
                    {isRunning
                      ? status?.adbEnabled
                        ? "USB 自动隧道已就绪"
                        : "未检测到 ADB"
                      : "插线自动建立 ADB 隧道"}
                  </span>
                </div>

                {isRunning && (
                  <div className="flex items-center gap-1.5 text-emerald-300 text-[11px]">
                    <ShieldCheck className="w-3.5 h-3.5 shrink-0" />
                    <span className="font-mono truncate">
                      Key {status?.roomFingerprint}
                    </span>
                  </div>
                )}

                {status?.relayEnabled && (
                  <div className="flex items-center gap-1.5 text-violet-300 text-[11px]">
                    <Globe className="w-3.5 h-3.5 shrink-0" />
                    <span className="truncate">
                      {status.relayConnected
                        ? status.p2pClients > 0
                          ? `中继在线 · P2P直连 ${status.p2pClients} 台`
                          : `中继在线 (${status.roomId})`
                        : "中继重连中..."}
                    </span>
                  </div>
                )}
              </div>
            </div>
          )}
        </div>

        {/* Connected Clients List with Connection Quality */}
        {isRunning && status && status.clients && status.clients.length > 0 && (
          <div className="rounded-2xl bg-slate-900/90 border border-slate-800 p-3 flex flex-col gap-1.5">
            <div className="text-[11px] font-medium text-slate-400 flex items-center gap-1.5">
              <Smartphone className="w-3.5 h-3.5 text-emerald-400" />
              已连接设备 ({status.clients.length})
            </div>
            {status.clients.map((c) => {
              const qColor =
                c.quality === "good"
                  ? "bg-emerald-400"
                  : c.quality === "fair"
                    ? "bg-amber-400"
                    : "bg-rose-400";
              const qLabel =
                c.quality === "good" ? "良好" : c.quality === "fair" ? "一般" : "较弱";
              return (
                <div
                  key={c.id}
                  className="flex items-center justify-between gap-2 bg-slate-950/80 border border-slate-800/80 rounded-xl px-2.5 py-1.5 text-xs"
                >
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-1.5">
                      <span className={`w-2 h-2 rounded-full shrink-0 ${qColor}`} title={`连接质量: ${qLabel}`} />
                      <span className="text-slate-100 truncate font-medium">{c.deviceName}</span>
                      <span className="text-[10px] px-1.5 py-0.5 rounded bg-slate-800 text-slate-300 shrink-0">
                        {qLabel}
                      </span>
                    </div>
                    <div className="text-[10px] text-slate-400 truncate mt-0.5">
                      {c.channel}
                      {c.rttMs !== null ? ` · RTT ${c.rttMs}ms` : ""} · 抖动 {c.jitterMs}ms · 丢包 {c.lostPackets} · {c.addr}
                    </div>
                  </div>
                  <button
                    onClick={() => handleKickClient(c.id)}
                    className="p-1 rounded-lg text-slate-400 hover:text-rose-400 hover:bg-rose-500/10 transition cursor-pointer"
                    title="断开该设备"
                  >
                    <X className="w-3.5 h-3.5" />
                  </button>
                </div>
              );
            })}
          </div>
        )}

        {/* Audio Source Section */}
        <div className="rounded-2xl bg-slate-900/90 border border-slate-800 p-3 flex flex-col gap-2">
          <div className="flex items-center justify-between">
            <div className="flex gap-1 bg-slate-950 p-1 rounded-xl border border-slate-800">
              <button
                onClick={() => handleHotSwitchSource("system", selectedDevice, selectedPid)}
                className={`px-2.5 py-1 rounded-lg text-xs flex items-center gap-1.5 transition cursor-pointer ${
                  sourceMode === "system" ? "bg-slate-800 text-white font-medium" : "text-slate-400 hover:text-slate-200"
                }`}
              >
                <Speaker className="w-3.5 h-3.5" /> 系统全局
              </button>
              <button
                onClick={() => handleHotSwitchSource("app", selectedDevice, selectedPid ?? apps[0]?.pid ?? null)}
                className={`px-2.5 py-1 rounded-lg text-xs flex items-center gap-1.5 transition cursor-pointer ${
                  sourceMode === "app" ? "bg-slate-800 text-white font-medium" : "text-slate-400 hover:text-slate-200"
                }`}
              >
                <AppWindow className="w-3.5 h-3.5" /> 单应用采集
              </button>
            </div>

            <button
              onClick={refreshAudioMeta}
              className="p-1.5 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 transition cursor-pointer"
              title="刷新设备与应用列表（同步更新托盘菜单）"
            >
              <RefreshCw className="w-3.5 h-3.5" />
            </button>
          </div>

          {sourceMode === "system" ? (
            <select
              value={selectedDevice === null ? "" : String(selectedDevice)}
              onChange={(e) =>
                handleHotSwitchSource(
                  "system",
                  e.target.value === "" ? null : Number(e.target.value),
                  selectedPid
                )
              }
              className="w-full bg-slate-950 border border-slate-800 rounded-xl px-3 py-2 text-xs text-slate-100"
            >
              <option value="">跟随 Windows 默认输出设备（热插拔自动跟随）</option>
              {devices.map((d) => (
                <option key={d.index} value={d.index}>
                  {d.isDefault ? "★ " : ""}
                  {d.name} ({d.sampleRate} Hz)
                </option>
              ))}
            </select>
          ) : apps.length > 0 ? (
            <select
              value={selectedPid === null ? "" : String(selectedPid)}
              onChange={(e) =>
                handleHotSwitchSource("app", selectedDevice, Number(e.target.value))
              }
              className="w-full bg-slate-950 border border-slate-800 rounded-xl px-3 py-2 text-xs text-slate-100"
            >
              {apps.map((a) => (
                <option key={a.pid} value={a.pid}>
                  {a.isActive ? "[播放中] " : "[空闲] "}
                  {a.name} (PID {a.pid})
                </option>
              ))}
            </select>
          ) : (
            <div className="text-xs text-slate-400 bg-slate-950 border border-slate-800 rounded-xl px-3 py-2">
              未发现活跃音频应用，请先播放声音后点右上角刷新。
            </div>
          )}
        </div>

        {/* Reverse Microphone Card (Phone -> PC) */}
        <div className="rounded-2xl bg-slate-900/90 border border-slate-800 p-3 flex flex-col gap-2">
          <div className="flex items-center justify-between gap-2">
            <div className="flex items-center gap-2 min-w-0">
              {micStatus.running ? (
                micStatus.muted ? (
                  <MicOff className="w-4 h-4 text-amber-400 shrink-0" />
                ) : (
                  <Mic className="w-4 h-4 text-emerald-400 shrink-0" />
                )
              ) : (
                <Mic className="w-4 h-4 text-slate-400 shrink-0" />
              )}
              <div className="min-w-0">
                <div className="text-xs font-medium text-slate-200 truncate">
                  {t.reverseMic}
                </div>
                <div className="text-[11px] text-slate-400 break-words">
                  {micStatus.running
                    ? micStatus.active
                      ? micStatus.muted
                        ? t.micMuted
                        : t.micActive(micStatus.senderAddr, micStatus.packetsReceived)
                      : t.micListening(micStatus.port)
                    : t.micOutputDev}
                </div>
              </div>
            </div>

            <button
              onClick={handleToggleMic}
              className={`px-2.5 py-1.5 rounded-lg text-[11px] font-medium shrink-0 transition cursor-pointer ${
                micStatus.running
                  ? "bg-rose-500/20 border border-rose-500/50 text-rose-200 hover:bg-rose-500/30"
                  : "bg-sky-500/15 hover:bg-sky-500/25 text-sky-200 border border-sky-500/40"
              }`}
            >
              {micStatus.running ? t.micStop : t.micStart}
            </button>
          </div>

          <select
            disabled={micStatus.running}
            value={micDevice === null ? "" : String(micDevice)}
            onChange={(e) => {
              const v = e.target.value === "" ? null : Number(e.target.value);
              setMicDevice(v);
              localStorage.setItem("as_mic_device", v === null ? "" : String(v));
            }}
            className="w-full bg-slate-950 border border-slate-800 rounded-xl px-3 py-1.5 text-xs text-slate-100 disabled:opacity-50"
          >
            <option value="">{t.micDefaultOut}</option>
            {devices.map((d) => (
              <option key={d.index} value={d.index}>
                {d.name}
              </option>
            ))}
          </select>

          {micStatus.running && (
            <div className="h-1.5 w-full rounded-full bg-slate-950 overflow-hidden">
              <div
                className="h-full bg-gradient-to-r from-emerald-500 to-cyan-400 transition-all duration-100"
                style={{ width: `${micStatus.muted ? 0 : micStatus.level}%` }}
              />
            </div>
          )}
        </div>

        {/* Quality Preset & Local Options */}
        <div className="rounded-2xl bg-slate-900/90 border border-slate-800 p-3 flex flex-col gap-2">
          <div className="flex items-center justify-between text-xs">
            <span className="text-slate-300 font-medium">
              {lang === "zh" ? "Opus 音质" : "Opus quality"}
            </span>
            <label className="flex items-center gap-1.5 text-slate-400 cursor-pointer">
              <input
                type="checkbox"
                disabled={isRunning}
                checked={enableAdb}
                onChange={(e) => setEnableAdb(e.target.checked)}
                className="accent-blue-500"
              />
              {lang === "zh" ? "自动 USB 隧道" : "Auto USB tunnel"}
            </label>
          </div>
          <div className="grid grid-cols-3 gap-2">
            {PRESETS.map((p) => (
              <button
                key={p.id}
                onClick={() => handleHotSwitchPreset(p.id)}
                className={`rounded-xl border px-2.5 py-2 text-left transition cursor-pointer ${
                  preset === p.id
                    ? "bg-blue-500/15 border-blue-500 text-blue-200"
                    : "bg-slate-950 border-slate-800 text-slate-400 hover:border-slate-700"
                }`}
              >
                <div className="text-xs font-medium">{p.label}</div>
                <div className="text-[10px] opacity-75">{p.desc}</div>
              </button>
            ))}
          </div>
        </div>

        {/* Daily Automation Options */}
        <div className="rounded-2xl bg-slate-900/90 border border-slate-800 px-3.5 py-2.5 flex items-center justify-between text-xs text-slate-300">
          <label className="flex items-center gap-1.5 cursor-pointer">
            <input
              type="checkbox"
              checked={autoBoot}
              onChange={(e) => handleToggleAutoBoot(e.target.checked)}
              className="accent-blue-500"
            />
            开机自启
          </label>
          <label className="flex items-center gap-1.5 cursor-pointer">
            <input
              type="checkbox"
              checked={autoStartStream}
              onChange={(e) => {
                const v = e.target.checked;
                setAutoStartStream(v);
                localStorage.setItem("as_autostream", String(v));
              }}
              className="accent-blue-500"
            />
            打开软件自动推流
          </label>
        </div>

        {/* Public Relay Collapsible Section */}
        <div className="rounded-2xl bg-slate-900/90 border border-slate-800 overflow-hidden">
          <button
            onClick={() => setShowRelay((v) => !v)}
            className="w-full px-3.5 py-2.5 flex items-center justify-between text-xs font-medium text-slate-300 hover:bg-slate-800/60 transition cursor-pointer"
          >
            <span className="flex items-center gap-1.5">
              <Globe className="w-3.5 h-3.5 text-violet-400" />
              {t.relayAdvanced}
            </span>
            {showRelay ? <ChevronUp className="w-4 h-4" /> : <ChevronDown className="w-4 h-4" />}
          </button>

          {showRelay && (
            <div className="px-3.5 pb-3.5 pt-1 flex flex-col gap-2 text-xs border-t border-slate-800/80">
              <div className="grid grid-cols-3 gap-2">
                <div className="col-span-2">
                  <label className="text-[10px] text-slate-400 block mb-1">中继 WSS 地址</label>
                  <input
                    disabled={isRunning}
                    value={relayUrl}
                    onChange={(e) => setRelayUrl(e.target.value)}
                    placeholder="wss://relay.example.com/ws"
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-50"
                  />
                </div>
                <div>
                  <label className="text-[10px] text-slate-400 block mb-1">本地端口</label>
                  <input
                    disabled={isRunning}
                    type="number"
                    value={port}
                    onChange={(e) => setPort(Number(e.target.value) || 19000)}
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-50"
                  />
                </div>
              </div>

              <div className="grid grid-cols-2 gap-2">
                <div>
                  <label className="text-[10px] text-slate-400 block mb-1">房间号</label>
                  <div className="flex gap-1">
                    <input
                      disabled={isRunning}
                      value={roomId}
                      onChange={(e) => setRoomId(e.target.value)}
                      className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs font-mono text-slate-100 disabled:opacity-50"
                    />
                    <button
                      disabled={isRunning}
                      onClick={() => setRoomId(randomRoomCode())}
                      className="px-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 cursor-pointer disabled:opacity-50"
                      title="随机房间号"
                    >
                      🎲
                    </button>
                  </div>
                </div>
                <div>
                  <label className="text-[10px] text-slate-400 block mb-1">Access Key</label>
                  <input
                    disabled={isRunning}
                    type="password"
                    value={relayKey}
                    onChange={(e) => setRelayKey(e.target.value)}
                    placeholder="中继访问密钥"
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-50"
                  />
                </div>
              </div>

              <div>
                <label className="text-[10px] text-slate-400 block mb-1">自定义更新检查地址（选填，留空走 GitHub Release）</label>
                <div className="flex gap-1.5">
                  <input
                    value={updateUrl}
                    onChange={(e) => {
                      const v = e.target.value;
                      setUpdateUrl(v);
                      localStorage.setItem("as_update_url", v.trim());
                    }}
                    placeholder={DEFAULT_UPDATE_URL}
                    className="flex-1 bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100"
                  />
                  <button
                    onClick={() => checkForUpdates(true)}
                    disabled={checkingUpdate}
                    className="px-2.5 py-1.5 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-200 text-xs shrink-0 cursor-pointer disabled:opacity-50"
                  >
                    {checkingUpdate ? "检查中" : "检查更新"}
                  </button>
                </div>
                {updateStatus && (
                  <p className="text-[10px] text-slate-400 mt-1">{updateStatus}</p>
                )}
              </div>
            </div>
          )}
        </div>

        <div className="flex items-center justify-center gap-2 text-[10px] text-slate-500 mt-auto pt-1">
          <span>{t.footerHotkeys(versionLabel)}</span>
          <button
            onClick={() => checkForUpdates(true)}
            disabled={checkingUpdate}
            className="text-sky-400/90 hover:text-sky-300 underline cursor-pointer disabled:opacity-50"
          >
            {t.checkUpdate}
          </button>
        </div>
      </div>
    </div>
  );
}
