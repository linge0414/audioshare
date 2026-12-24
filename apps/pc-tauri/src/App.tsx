import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { invoke } from "@tauri-apps/api/core";
import { openUrl } from "@tauri-apps/plugin-opener";
import { QRCodeSVG } from "qrcode.react";
import {
  Activity,
  AlertTriangle,
  AppWindow,
  ChevronDown,
  ChevronUp,
  Globe,
  Play,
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
}

interface HostStatus {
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

function randomRoomCode(): string {
  const chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  let out = "";
  for (let i = 0; i < 6; i++) {
    out += chars[Math.floor(Math.random() * chars.length)];
  }
  return out;
}

export default function App() {
  const [health, setHealth] = useState<AudioHealth | null>(null);
  const [devices, setDevices] = useState<AudioDevice[]>([]);
  const [apps, setApps] = useState<AudioApp[]>([]);
  const [status, setStatus] = useState<HostStatus | null>(null);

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
    } catch (e) {
      setErrorMsg(String(e));
    }
  }, [selectedLanIp, selectedPid]);

  useEffect(() => {
    refreshAudioMeta();
    invoke<boolean>("get_autostart").then(setAutoBoot).catch(() => {});
  }, [refreshAudioMeta]);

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
        const st = await invoke<HostStatus>("get_status");
        setStatus(st);
        if (!selectedLanIp && st.lanInterfaces.length > 0) {
          setSelectedLanIp(st.lanInterfaces[0].ip);
        }
      } catch {
        // ignore transient poll error
      }
    }, 1000);
    return () => clearInterval(timer);
  }, [selectedLanIp]);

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

  const activeIp = selectedLanIp || status?.lanInterfaces?.[0]?.ip || "127.0.0.1";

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

  return (
    <div className="min-h-screen bg-slate-950 text-slate-100 p-4 flex flex-col gap-3">
      {/* Header */}
      <div className="flex items-center justify-between">
        <div className="flex items-center gap-2.5">
          <div className="w-9 h-9 rounded-xl bg-gradient-to-br from-blue-500 to-cyan-400 flex items-center justify-center shadow-lg shadow-blue-500/20">
            <Activity className="w-5 h-5 text-white" />
          </div>
          <div>
            <h1 className="text-base font-semibold leading-tight">AudioShare</h1>
            <p className="text-[11px] text-slate-400">低延迟音频 · 端到端加密</p>
          </div>
        </div>

        <div className="flex items-center gap-1.5">
          {isRunning && (
            <button
              onClick={handleToggleMute}
              className={`p-2 rounded-xl border transition cursor-pointer ${
                status?.muted
                  ? "bg-amber-500/20 border-amber-500/50 text-amber-300"
                  : "bg-slate-900 border-slate-800 text-slate-300 hover:bg-slate-800"
              }`}
              title="静音 / 恢复声音 (Ctrl+Alt+M)"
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
                : "bg-blue-500 hover:bg-blue-400 text-white shadow-md shadow-blue-500/25"
            }`}
            title="全局快捷键: Ctrl+Alt+S"
          >
            {isRunning ? <Square className="w-3.5 h-3.5 fill-current" /> : <Play className="w-3.5 h-3.5 fill-current" />}
            {isRunning ? "停止推流" : "开始推流"}
          </button>
        </div>
      </div>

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

      {/* QR Pairing & Telemetry Card */}
      <div className="rounded-2xl bg-slate-900 border border-slate-800 p-3.5 flex gap-3.5 items-center">
        <div className="bg-white p-1 rounded-xl shrink-0">
          <QRCodeSVG value={pairUri} size={116} marginSize={4} level="M" />
        </div>
        <div className="flex-1 min-w-0 flex flex-col gap-1.5 text-xs">
          <div className="flex items-center gap-1.5">
            <span
              className={`w-2 h-2 rounded-full ${
                !isRunning
                  ? "bg-slate-600"
                  : status?.muted
                    ? "bg-amber-400"
                    : "bg-emerald-400 animate-pulse"
              }`}
            />
            <span className="font-medium text-slate-100 truncate">
              {isRunning
                ? status?.muted
                  ? `已静音 · ${totalClients} 台手机在线`
                  : `推流中 · ${totalClients} 台手机在线`
                : "手机端扫码即可一键连接"}
            </span>
          </div>

          <div className="flex items-center gap-1.5 text-slate-300">
            <Wifi className="w-3.5 h-3.5 text-sky-400 shrink-0" />
            {status && status.lanInterfaces.length > 1 ? (
              <select
                title={activeIp + ":" + port}
                value={activeIp}
                onChange={(e) => setSelectedLanIp(e.target.value)}
                className="bg-slate-800 border border-slate-700 rounded-md px-1.5 py-0.5 text-xs text-slate-100 flex-1 min-w-0 truncate"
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
                Key {status?.roomFingerprint} · {status?.bitrateKbps.toFixed(1)} kbps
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
                    : `中继: 在线 (${status.roomId})`
                  : "中继: 重连中..."}
              </span>
            </div>
          )}
        </div>
      </div>

      {/* Connected Clients List */}
      {isRunning && status && status.clients && status.clients.length > 0 && (
        <div className="rounded-2xl bg-slate-900 border border-slate-800 p-3 flex flex-col gap-1.5">
          <div className="text-[11px] font-medium text-slate-400 flex items-center gap-1.5">
            <Smartphone className="w-3.5 h-3.5 text-emerald-400" />
            已连接设备 ({status.clients.length})
          </div>
          {status.clients.map((c) => (
            <div
              key={c.id}
              className="flex items-center justify-between gap-2 bg-slate-950 border border-slate-800/80 rounded-xl px-2.5 py-1.5 text-xs"
            >
              <div className="min-w-0 flex-1">
                <div className="text-slate-100 truncate font-medium">{c.deviceName}</div>
                <div className="text-[11px] text-slate-400 truncate">
                  {c.channel} · {c.addr}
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
          ))}
        </div>
      )}

      {/* Audio Source Section */}
      <div className="rounded-2xl bg-slate-900 border border-slate-800 p-3.5 flex flex-col gap-2.5">
        <div className="flex items-center justify-between">
          <div className="flex gap-1.5 bg-slate-950 p-1 rounded-xl border border-slate-800">
            <button
              disabled={isRunning}
              onClick={() => setSourceMode("system")}
              className={`px-2.5 py-1 rounded-lg text-xs flex items-center gap-1.5 transition cursor-pointer disabled:opacity-75 ${
                sourceMode === "system" ? "bg-slate-800 text-white font-medium" : "text-slate-400 hover:text-slate-200"
              }`}
            >
              <Speaker className="w-3.5 h-3.5" /> 系统全局
            </button>
            <button
              disabled={isRunning}
              onClick={() => setSourceMode("app")}
              className={`px-2.5 py-1 rounded-lg text-xs flex items-center gap-1.5 transition cursor-pointer disabled:opacity-75 ${
                sourceMode === "app" ? "bg-slate-800 text-white font-medium" : "text-slate-400 hover:text-slate-200"
              }`}
            >
              <AppWindow className="w-3.5 h-3.5" /> 单应用采集
            </button>
          </div>

          <button
            onClick={refreshAudioMeta}
            className="p-1.5 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 transition cursor-pointer"
            title="刷新设备与应用列表"
          >
            <RefreshCw className="w-3.5 h-3.5" />
          </button>
        </div>

        {sourceMode === "system" ? (
          <select
            disabled={isRunning}
            value={selectedDevice === null ? "" : String(selectedDevice)}
            onChange={(e) => setSelectedDevice(e.target.value === "" ? null : Number(e.target.value))}
            className="w-full bg-slate-950 border border-slate-800 rounded-xl px-3 py-2 text-xs text-slate-100 disabled:opacity-75"
          >
            <option value="">跟随 Windows 默认输出设备</option>
            {devices.map((d) => (
              <option key={d.index} value={d.index}>
                {d.isDefault ? "★ " : ""}
                {d.name} ({d.sampleRate} Hz)
              </option>
            ))}
          </select>
        ) : apps.length > 0 ? (
          <select
            disabled={isRunning}
            value={selectedPid === null ? "" : String(selectedPid)}
            onChange={(e) => setSelectedPid(Number(e.target.value))}
            className="w-full bg-slate-950 border border-slate-800 rounded-xl px-3 py-2 text-xs text-slate-100 disabled:opacity-75"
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
            未发现活跃音频应用，请先在音乐/浏览器中播放声音后点右上角刷新。
          </div>
        )}
      </div>

      {/* Quality Preset & Local Options */}
      <div className="rounded-2xl bg-slate-900 border border-slate-800 p-3.5 flex flex-col gap-2.5">
        <div className="flex items-center justify-between text-xs">
          <span className="text-slate-300 font-medium">Opus 音质与延迟预设</span>
          <label className="flex items-center gap-1.5 text-slate-400 cursor-pointer">
            <input
              type="checkbox"
              disabled={isRunning}
              checked={enableAdb}
              onChange={(e) => setEnableAdb(e.target.checked)}
              className="accent-blue-500"
            />
            自动 USB 隧道
          </label>
        </div>
        <div className="grid grid-cols-3 gap-2">
          {PRESETS.map((p) => (
            <button
              key={p.id}
              disabled={isRunning}
              onClick={() => setPreset(p.id)}
              className={`rounded-xl border px-2.5 py-2 text-left transition cursor-pointer disabled:opacity-75 ${
                preset === p.id
                  ? "bg-blue-500/15 border-blue-500 text-blue-200"
                  : "bg-slate-950 border-slate-800 text-slate-400 hover:border-slate-700"
              }`}
            >
              <div className="text-xs font-medium">{p.label}</div>
              <div className="text-[11px] opacity-75">{p.desc}</div>
            </button>
          ))}
        </div>
      </div>

      {/* Daily Automation Options */}
      <div className="rounded-2xl bg-slate-900 border border-slate-800 px-3.5 py-2.5 flex items-center justify-between text-xs text-slate-300">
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
      <div className="rounded-2xl bg-slate-900 border border-slate-800 overflow-hidden">
        <button
          onClick={() => setShowRelay((v) => !v)}
          className="w-full px-3.5 py-2.5 flex items-center justify-between text-xs font-medium text-slate-300 hover:bg-slate-800/60 transition cursor-pointer"
        >
          <span className="flex items-center gap-1.5">
            <Globe className="w-3.5 h-3.5 text-violet-400" />
            公网中继与高级端口设置（选填）
          </span>
          {showRelay ? <ChevronUp className="w-4 h-4" /> : <ChevronDown className="w-4 h-4" />}
        </button>

        {showRelay && (
          <div className="px-3.5 pb-3.5 pt-1 flex flex-col gap-2 text-xs border-t border-slate-800/80">
            <div className="grid grid-cols-3 gap-2">
              <div className="col-span-2">
                <label className="text-[11px] text-slate-400 block mb-1">中继 WSS 地址</label>
                <input
                  disabled={isRunning}
                  value={relayUrl}
                  onChange={(e) => setRelayUrl(e.target.value)}
                  placeholder="wss://relay.example.com/ws"
                  className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-75"
                />
              </div>
              <div>
                <label className="text-[11px] text-slate-400 block mb-1">本地端口</label>
                <input
                  disabled={isRunning}
                  type="number"
                  value={port}
                  onChange={(e) => setPort(Number(e.target.value) || 19000)}
                  className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-75"
                />
              </div>
            </div>

            <div className="grid grid-cols-2 gap-2">
              <div>
                <label className="text-[11px] text-slate-400 block mb-1">房间号</label>
                <div className="flex gap-1">
                  <input
                    disabled={isRunning}
                    value={roomId}
                    onChange={(e) => setRoomId(e.target.value)}
                    className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs font-mono text-slate-100 disabled:opacity-75"
                  />
                  <button
                    disabled={isRunning}
                    onClick={() => setRoomId(randomRoomCode())}
                    className="px-2 rounded-lg bg-slate-800 hover:bg-slate-700 text-slate-300 cursor-pointer disabled:opacity-75"
                    title="随机房间号"
                  >
                    🎲
                  </button>
                </div>
              </div>
              <div>
                <label className="text-[11px] text-slate-400 block mb-1">Access Key</label>
                <input
                  disabled={isRunning}
                  type="password"
                  value={relayKey}
                  onChange={(e) => setRelayKey(e.target.value)}
                  placeholder="中继访问密钥"
                  className="w-full bg-slate-950 border border-slate-800 rounded-lg px-2.5 py-1.5 text-xs text-slate-100 disabled:opacity-75"
                />
              </div>
            </div>
          </div>
        )}
      </div>

      <p className="text-center text-[11px] text-slate-400 mt-auto">
        快捷键：Ctrl+Alt+M 静音 · Ctrl+Alt+S 推流 · 关闭窗口最小化至托盘
      </p>
    </div>
  );
}
