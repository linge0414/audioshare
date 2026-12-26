import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { version as packageVersion } from "../package.json";
import { invoke } from "@tauri-apps/api/core";
import { useWindowLayout } from "./useWindowLayout";
import { getCurrentWindow } from "@tauri-apps/api/window";
import { openUrl } from "@tauri-apps/plugin-opener";
import { QRCodeSVG } from "qrcode.react";
import {
  AudioLines,
  Settings2,
  Dices,
  Check,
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
  { id: "low_latency", label: "presetLow", desc: "10ms · 96k" },
  { id: "balanced", label: "presetBalanced", desc: "20ms · 128k" },
  { id: "relay_saver", label: "presetSaver", desc: "20ms · 64k" },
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


  const [idleQrExpanded, setIdleQrExpanded] = useState<boolean>(
    () => localStorage.getItem("as_qr_expanded") !== "false"
  );

  const [liveQrExpanded, setLiveQrExpanded] = useState(false);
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

  const [page, setPage] = useState<"stream" | "mic" | "settings">("stream");
  const contentRef = useRef<HTMLDivElement>(null);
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
  const player = useWindowLayout(appWindow, setErrorMsg);
  const pages = [
    { id: "stream", title: t.streamPage, icon: AudioLines },
    { id: "mic", title: t.micPage, icon: Mic },
    { id: "settings", title: t.settingsPage, icon: Settings2 },
  ] as const;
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
      const currentVer = status?.version || packageVersion;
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
    if (!status?.running || player.mode === "folded") {
      setWaveform(Array(20).fill(0));
      return;
    }
    const timer = setInterval(async () => {
      try {
        if (document.hidden) return;
        const bars = await invoke<number[]>("get_waveform");
        if (Array.isArray(bars) && bars.length > 0) {
          setWaveform(bars);
        }
      } catch {
        // ignore
      }
    }, 85);
    return () => clearInterval(timer);
  }, [status?.running, player.mode]);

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
  const versionLabel = status?.version || packageVersion;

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
  const hasListeners = totalClients > 0;
  const qrExpanded = hasListeners ? liveQrExpanded : idleQrExpanded;
  useEffect(() => {
    if (!hasListeners) setLiveQrExpanded(false);
  }, [hasListeners]);

  // Mini Floating Bar Mode
  const playerText = !isRunning ? t.standby : status?.muted ? t.miniMuted : t.live;
  const playerDetail = isRunning ? `${totalClients} · ${status?.bitrateKbps.toFixed(0)} kbps` : "AudioShare";
  const playerState = !isRunning ? "idle" : status?.muted ? "muted" : "playing";
  if (player.mode === "folded") {
    return (
      <button className={`edge-tab ${player.side} ${playerState}`}
        onMouseEnter={player.enter} onMouseLeave={player.leave}
        onClick={() => player.change("full")}
        title={`${playerText} · ${playerDetail} · ${t.expandWin}`}>
        <img src="/audioshare.svg" width={28} alt="AudioShare" />
        <span className="player-dot" />
        {micStatus.running ? <Mic size={16} aria-label={t.micOn} /> :
          status?.muted ? <VolumeX size={16} /> : <AudioLines size={17} />}
        <span className="text-[11px]">{totalClients}</span>
      </button>
    );
  }

  if (player.mode === "mini") {
    return (
      <div className={`mini-player ${playerState}`}
        onMouseEnter={player.enter} onMouseLeave={player.leave}>
        <div className="mini-grip" data-tauri-drag-region title={errorMsg || t.dockHint}>
          <img src="/audioshare.svg" width={32} alt="" draggable={false} />
          <div className="min-w-0">
            <div className="flex items-center gap-1.5 font-semibold text-[13px]">
              <span className="player-dot" />{playerText}
              {micStatus.running && <Mic size={13} className="text-emerald-300" aria-label={t.micOn} />}
            </div>
            <div className="text-[11px] truncate text-slate-300">{errorMsg || playerDetail}</div>
          </div>
          {isRunning && <WaveformCanvas bars={waveform} active muted={!!status?.muted} compact />}
        </div>
        <button onClick={handleToggleMute} disabled={!isRunning} title={t.muteHint}>
          {status?.muted ? <VolumeX size={17} /> : <Volume2 size={17} />}
        </button>
        <button className={isRunning ? "stop" : "start"} onClick={handleToggleStream}
          disabled={busy || (!isRunning && health !== null && !health.hasOutputDevice)}
          title={isRunning ? t.stopStream : t.startStream}>
          {isRunning ? <Square size={13} fill="currentColor" /> : <Play size={15} fill="currentColor" />}
        </button>
        <button onClick={() => player.change("full")} title={t.expandWin + " (Esc)"}><Maximize2 size={16} /></button>
      </div>
    );
  }

  return (
    <div className="studio h-screen overflow-hidden text-slate-100 flex flex-col border border-slate-800/80">
      {/* Custom Title Bar */}
      <div
        data-tauri-drag-region
        className="titlebar h-11 px-3.5 flex items-center justify-between bg-slate-950/80 backdrop-blur border-b border-slate-800/70 select-none shrink-0"
      >
        <div data-tauri-drag-region className="flex items-center gap-2 min-w-0">
          <img src="/audioshare.svg" alt="" width={26} height={26} draggable={false} className="shrink-0 pointer-events-none" />
          <span data-tauri-drag-region className="text-sm font-semibold tracking-wide text-slate-100">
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
            onClick={player.togglePin}
            className={`p-1.5 rounded-lg transition cursor-pointer ${
              player.pinned
                ? "text-sky-400 bg-sky-500/15"
                : "text-slate-400 hover:text-slate-200 hover:bg-slate-800/80"
            }`}
            title={player.pinned ? t.unpin : t.pin}
          >
            {player.pinned ? <Pin className="w-3.5 h-3.5" /> : <PinOff className="w-3.5 h-3.5" />}
          </button>
          <button
            onClick={() => player.change("mini")}
            className="p-1.5 rounded-lg text-slate-400 hover:text-slate-200 hover:bg-slate-800/80 transition cursor-pointer"
            title={t.miniMode}
          >
            <Minimize2 className="w-3.5 h-3.5" />
          </button>
          <button
            onClick={() => player.miniOnMinimize ? player.change("mini") : appWindow.minimize()}
            className="p-1.5 rounded-lg text-slate-400 hover:text-slate-200 hover:bg-slate-800/80 transition cursor-pointer"
            title={player.miniOnMinimize ? t.miniMode : t.minimize}
          >
            <Minus className="w-3.5 h-3.5" />
          </button>
          <button
            onClick={() => appWindow.hide()}
            className="p-1.5 rounded-lg text-slate-400 hover:text-rose-300 hover:bg-rose-500/20 transition cursor-pointer"
            title={t.hideTray}
          >
            <X className="w-3.5 h-3.5" />
          </button>
        </div>
      </div>

      <div className="console-header">
        <section className="broadcast">
          <svg aria-hidden="true" viewBox="0 0 460 120" preserveAspectRatio="none">
            {Array.from({ length: 17 }, (_, i) => (
              <path key={i} d={`M-10 ${93 + i * 2} C95 ${40 + i * 5},135 ${168 - i * 2},235 ${82 + i * 3} S355 ${-12 + i * 9},480 ${77 - i * 4}`} />
            ))}
          </svg>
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
                <span className="text-lg font-semibold text-slate-100">
                  {isRunning
                    ? status?.muted
                      ? t.mutedCount(totalClients)
                      : t.streaming(totalClients)
                    : t.ready}
                </span>
              </div>
              <p className="text-xs text-slate-300 mt-1">
                {isRunning
                  ? `${status?.bitrateKbps.toFixed(1)} kbps · E2EE`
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
                disabled={busy || (!isRunning && health !== null && !health.hasOutputDevice)}
                className={`px-3.5 py-2 rounded-xl text-xs font-medium flex items-center gap-1.5 transition cursor-pointer disabled:opacity-40 ${
                  isRunning
                    ? "bg-rose-400/15 hover:bg-rose-400/25 text-rose-200 border border-rose-300/30"
                    : "bg-cyan-300 hover:bg-cyan-200 text-slate-950"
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
        </section>
        <nav className="page-switch">
          {pages.map(({id, title, icon: Icon}) => (
            <button key={id} aria-pressed={page === id} onClick={() => {
              setPage(id);
              contentRef.current?.scrollTo(0, 0);
            }}>
              <Icon size={16} />{title}
              {id === "mic" && micStatus.running && <span className="size-2 rounded-full bg-emerald-400" />}
            </button>
          ))}
        </nav>
      </div>
      <div ref={contentRef} className="dashboard min-h-0 flex-1 overflow-y-auto">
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

        {page === "stream" && <>
          {/* Collapsible QR Pairing Card */}
          <div className="rounded-2xl bg-slate-900/90 border border-slate-800 overflow-hidden">
            <button
              aria-expanded={qrExpanded}
              onClick={() => {
                const next = !qrExpanded;
                if (hasListeners) {
                  setLiveQrExpanded(next);
                } else {
                  setIdleQrExpanded(next);
                  localStorage.setItem("as_qr_expanded", String(next));
                }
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
              <div className="pair-layout px-4 pb-4 flex gap-4 items-center">
                <div className="bg-white p-2 rounded-xl shrink-0 shadow-inner">
                  <QRCodeSVG value={pairUri} size={116} level="M" />
                </div>
                <div className="flex-1 min-w-0 flex flex-col gap-2 text-xs">
                  <p className="text-slate-200 font-medium">{t.pairHint}</p>
                  <div className="flex items-center gap-1.5 text-slate-300">
                    <Wifi className="w-3.5 h-3.5 text-sky-400 shrink-0" />
                    {status && status.lanInterfaces.length > 1 ? (
                      <select
                        aria-label="IP"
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
                          ? t.adbReady
                          : t.adbMissing
                        : t.adbHint}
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
                            ? t.relayP2p(status.p2pClients)
                            : t.relayOnline(status.roomId)
                          : t.relayReconnect}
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
                {t.connectedDevices(status.clients.length)}
              </div>
              {status.clients.map((c) => {
                const qColor =
                  c.quality === "good"
                    ? "bg-emerald-400"
                    : c.quality === "fair"
                      ? "bg-amber-400"
                      : "bg-rose-400";
                const qLabel =
                  c.quality === "good" ? t.qGood : c.quality === "fair" ? t.qFair : t.qPoor;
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
                        {c.rttMs !== null ? ` · RTT ${c.rttMs}ms` : ""} · {t.jitter} {c.jitterMs}ms · {t.lost} {c.lostPackets} · {c.addr}
                      </div>
                    </div>
                    <button
                      onClick={() => handleKickClient(c.id)}
                      className="p-1 rounded-lg text-slate-400 hover:text-rose-400 hover:bg-rose-500/10 transition cursor-pointer"
                      title={t.kickDevice}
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
              <div className="source-switch flex gap-1 bg-slate-950 p-1 rounded-xl border border-slate-800">
                <button
                  aria-pressed={sourceMode === "system"}
                  onClick={() => handleHotSwitchSource("system", selectedDevice, selectedPid)}
                  className={`px-2.5 py-1 rounded-lg text-xs flex items-center gap-1.5 transition cursor-pointer ${
                    sourceMode === "system" ? "bg-slate-800 text-white font-medium" : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  <Speaker className="w-3.5 h-3.5" /> {t.sysGlobal}
                </button>
                <button
                  aria-pressed={sourceMode === "app"}
                  onClick={() => handleHotSwitchSource("app", selectedDevice, selectedPid ?? apps[0]?.pid ?? null)}
                  className={`px-2.5 py-1 rounded-lg text-xs flex items-center gap-1.5 transition cursor-pointer ${
                    sourceMode === "app" ? "bg-slate-800 text-white font-medium" : "text-slate-400 hover:text-slate-200"
                  }`}
                >
                  <AppWindow className="w-3.5 h-3.5" /> {t.perApp}
                </button>
              </div>

              <button
                onClick={refreshAudioMeta}
                className="p-1.5 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 transition cursor-pointer"
                title={t.refreshTitle}
              >
                <RefreshCw className="w-3.5 h-3.5" />
              </button>
            </div>

            {sourceMode === "system" ? (
              <select
                aria-label={t.sysGlobal}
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
                <option value="">{t.followDefault}</option>
                {devices.map((d) => (
                  <option key={d.index} value={d.index}>
                    {d.isDefault ? "★ " : ""}
                    {d.name} ({d.sampleRate} Hz)
                  </option>
                ))}
              </select>
            ) : apps.length > 0 ? (
              <select
                aria-label={t.perApp}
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
                {t.noApps}
              </div>
            )}
          </div>

          {/* Quality Preset & Local Options */}
          <div className="rounded-2xl bg-slate-900/90 border border-slate-800 p-3 flex flex-col gap-2">
            <div className="flex items-center justify-between text-xs">
              <span className="text-slate-300 font-medium">
                {lang === "zh" ? "Opus 音质" : "Opus quality"}
              </span>
              <span className="text-slate-400">{PRESETS.find((item) => item.id === preset)?.desc}</span>
            </div>
            <div className="presets grid grid-cols-3 gap-2">
              {PRESETS.map((p) => (
                <button
                  key={p.id}
                  aria-pressed={preset === p.id}
                  onClick={() => handleHotSwitchPreset(p.id)}
                  className={`rounded-xl border px-2.5 py-2 text-left transition cursor-pointer ${
                    preset === p.id
                      ? "bg-blue-500/15 border-blue-500 text-blue-200"
                      : "bg-slate-950 border-slate-800 text-slate-400 hover:border-slate-700"
                  }`}
                >
                  <div className="text-xs font-medium flex items-center justify-between">{t[p.label]}{preset === p.id && <Check size={15} />}</div>
                  <div className="text-[11px] mt-1 opacity-85">{p.desc}</div>
                </button>
              ))}
            </div>
          </div>

        </>}
        {page === "mic" && <>
          {/* Reverse Microphone Card (Phone -> PC) */}
          <div className="rounded-2xl bg-slate-900/90 border border-slate-800 p-4 flex flex-col gap-4">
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
                  <div className="text-sm font-semibold text-slate-100">
                    {t.reverseMic}
                  </div>
                  <div className="text-xs text-slate-400 break-words mt-1">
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
                className={`px-3 py-2 rounded-lg text-xs font-medium shrink-0 transition cursor-pointer ${
                  micStatus.running
                    ? "bg-rose-500/20 border border-rose-500/50 text-rose-200 hover:bg-rose-500/30"
                    : "bg-sky-500/15 hover:bg-sky-500/25 text-sky-200 border border-sky-500/40"
                }`}
              >
                {micStatus.running ? t.micStop : t.micStart}
              </button>
            </div>

            <select aria-label={t.micOutputDev}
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
              <div className="h-2.5 w-full rounded-full bg-slate-950 overflow-hidden">
                <div
                  className="h-full bg-gradient-to-r from-emerald-500 to-cyan-400 transition-all duration-100"
                  style={{ width: `${micStatus.muted ? 0 : micStatus.level}%` }}
                />
              </div>
            )}
          </div>

          <section className="mic-guide">
            <h2>{t.guide}</h2>
            <ol>{t.micSteps.map((step, index) => (
              <li key={step}><span>{index + 1}</span>{step}</li>
            ))}</ol>
          </section>
        </>}
        {page === "settings" && <>
          <section className="rounded-2xl settings-list p-4 text-sm">
            <h2>{t.windowBehavior}</h2>
            <label className="flex items-center gap-2 cursor-pointer">
              <input type="checkbox" checked={player.autoDock} onChange={event => player.setDock(event.target.checked)} />
              {t.dock}
            </label>
            {player.autoDock && <p className="text-xs text-slate-400 pt-2">{t.dockHint}</p>}
            <label className="flex items-center gap-2 cursor-pointer">
              <input type="checkbox" checked={player.miniOnMinimize} onChange={event => player.setMinimize(event.target.checked)} />
              {t.miniMinimize}
            </label>
          </section>
          {/* Daily Automation Options */}
          <div className="rounded-2xl bg-slate-900/90 border border-slate-800 settings-list p-4 text-sm text-slate-200">
            <h2>{t.automation}</h2>
            <label className="flex items-center gap-1.5 cursor-pointer">
              <input
                type="checkbox"
                checked={autoBoot}
                onChange={(e) => handleToggleAutoBoot(e.target.checked)}
                className="accent-blue-500"
              />
              {t.autoBoot}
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
              {t.autoStream}
            </label>
            <label className="flex items-center gap-1.5 cursor-pointer">
              <input
                type="checkbox"
                disabled={isRunning}
                checked={enableAdb}
                onChange={(e) => setEnableAdb(e.target.checked)}
                className="accent-blue-500"
              />
              {t.autoAdb}
            </label>
          </div>

          {/* Network and update settings */}
          <div className="rounded-2xl bg-slate-900/90 border border-slate-800 overflow-hidden">
            <h2 className="flex items-center gap-2 p-4">
              <Globe size={16} className="text-cyan-300" />{t.relayAdvanced}
            </h2>
            {isRunning && <p className="px-4 pb-3 text-xs text-amber-200">{t.stopToEdit}</p>}
            <div className="px-3.5 pb-3.5 pt-3 flex flex-col gap-2 text-xs border-t border-slate-800/80">
              <div className="grid grid-cols-3 gap-2">
                <div className="col-span-2">
                  <label htmlFor="relayUrl" className="text-[10px] text-slate-400 block mb-1">{t.relayAddr}</label>
                  <input
                    disabled={isRunning}
                    id="relayUrl"
                    value={relayUrl}
                    onChange={(e) => setRelayUrl(e.target.value)}
                    placeholder="wss://relay.example.com/ws"
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-50"
                  />
                </div>
                <div>
                  <label htmlFor="port" className="text-[10px] text-slate-400 block mb-1">{t.localPort}</label>
                  <input
                    disabled={isRunning}
                    type="number"
                    id="port"
                    value={port}
                    onChange={(e) => setPort(Number(e.target.value) || 19000)}
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-50"
                  />
                </div>
              </div>

              <div className="grid grid-cols-2 gap-2">
                <div>
                  <label htmlFor="roomId" className="text-[10px] text-slate-400 block mb-1">{t.roomCode}</label>
                  <div className="flex gap-1">
                    <input
                      disabled={isRunning}
                      id="roomId"
                      value={roomId}
                      onChange={(e) => setRoomId(e.target.value)}
                      className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs font-mono text-slate-100 disabled:opacity-50"
                    />
                    <button
                      disabled={isRunning}
                      onClick={() => setRoomId(randomRoomCode())}
                      className="px-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 cursor-pointer disabled:opacity-50"
                      title={t.randomRoom}
                    >
                      <Dices size={16} />
                    </button>
                  </div>
                </div>
                <div>
                  <label htmlFor="relayKey" className="text-[10px] text-slate-400 block mb-1">Access Key</label>
                  <input
                    disabled={isRunning}
                    type="password"
                    id="relayKey"
                    value={relayKey}
                    onChange={(e) => setRelayKey(e.target.value)}
                    placeholder="中继访问密钥"
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-50"
                  />
                </div>
              </div>

              <div>
                <label htmlFor="updateUrl" className="text-[10px] text-slate-400 block mb-1">{t.customUpdateUrl}</label>
                <div className="flex gap-1.5">
                  <input
                    id="updateUrl"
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
                    {checkingUpdate ? t.checking : t.checkUpdate}
                  </button>
                </div>
                {updateStatus && (
                  <p className="text-[10px] text-slate-400 mt-1">{updateStatus}</p>
                )}
              </div>
            </div>
          </div>

          <div className="flex items-center justify-center gap-2 text-[10px] text-slate-500 mt-auto pt-1">
            <span>{t.footerHotkeys(versionLabel)}</span>
          </div>
        </>}
      </div>
    </div>
  );
}
