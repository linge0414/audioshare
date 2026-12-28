use std::collections::HashMap;
use std::net::{SocketAddr, ToSocketAddrs};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

use audioshare_adb::{spawn_adb_reverse_watcher, AdbTunnelHandle};
use audioshare_core::SenderPipeline;
use audioshare_crypto::{DeviceIdentity, KeyExchangeSession, RoomAudioKey};
use audioshare_p2p::stun::{build_binding_request, parse_binding_response, DEFAULT_STUN_SERVERS};
use audioshare_p2p::{
    build_ping_packet, build_pong_packet, parse_ctrl_packet, P2pCandidate, P2pCtrlPacket,
    P2pSignalPayload,
};
use audioshare_protocol::{
    AudioPreset, AudioStreamSpec, ControlMessage, P2pCandidateKind, RelayControlEnvelope,
    RelayEvent, RELAY_BINARY_AUDIO_TAG, RELAY_BINARY_MIC_TAG,
};
use crate::mic_rx::SharedMicSink;
use audioshare_win_audio::{
    start_loopback_capture_f32, start_process_loopback_capture_f32, AudioCaptureHandle,
};
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::{mpsc, oneshot, watch, RwLock};
use tokio_tungstenite::connect_async_with_config;
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};

const BASE_CAPTURE_MS: u16 = 5;

#[derive(Debug, Clone, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StartStreamConfig {
    pub port: u16,
    pub source_mode: String, // "system" | "app"
    pub device_index: Option<usize>,
    pub target_pid: Option<u32>,
    pub preset: String, // "low_latency" | "balanced" | "relay_saver"
    pub enable_adb: bool,
    pub relay_url: String,
    pub room_id: String,
    pub relay_key: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct LanInterfaceInfo {
    pub name: String,
    pub ip: String,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ConnectedClientDto {
    pub id: String,
    pub device_name: String,
    pub channel: String,
    pub addr: String,
    pub quality: String, // "good" | "fair" | "poor"
    pub lost_packets: u32,
    pub jitter_ms: u16,
    pub rtt_ms: Option<u32>,
    pub idle_secs: u64,
}

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct HostStatusSnapshot {
    pub version: String,
    pub running: bool,
    pub muted: bool,
    pub source_desc: String,
    pub port: u16,
    pub lan_interfaces: Vec<LanInterfaceInfo>,
    pub adb_enabled: bool,
    pub relay_enabled: bool,
    pub relay_connected: bool,
    pub relay_url: String,
    pub room_id: String,
    pub relay_key: String,
    pub host_fingerprint: String,
    pub room_fingerprint: String,
    pub preset: String,
    pub local_clients: usize,
    pub relay_clients: usize,
    pub p2p_clients: usize,
    pub bitrate_kbps: f64,
    pub packets_sent: u64,
    pub clients: Vec<ConnectedClientDto>,
}

struct P2pPeerState {
    peer_id: String,
    remote_addr: Option<SocketAddr>,
    last_seen: Instant,
}

enum ClientTransport {
    LanUdp(SocketAddr),
    StreamTcp(mpsc::Sender<Arc<Vec<u8>>>),
}

struct ConnectedClient {
    device_name: String,
    addr: String,
    kick_tx: watch::Sender<bool>,
    transport: ClientTransport,
    lost_packets: AtomicU64,
    jitter_ms: AtomicU64,
    rtt_ms: AtomicU64,
    last_seen_ms: AtomicU64,
}

enum CaptureCommand {
    SwitchSource {
        source_mode: String,
        device_index: Option<usize>,
        target_pid: Option<u32>,
        reply: std::sync::mpsc::SyncSender<Result<String, String>>,
    },
    Stop,
}

struct SharedHostState {
    identity: DeviceIdentity,
    room_key: RoomAudioKey,
    stream_id: u16,
    spec: RwLock<AudioStreamSpec>,
    preset_name: RwLock<String>,
    clients: RwLock<HashMap<u64, ConnectedClient>>,
    feedback: audioshare_core::NetworkRate,
    p2p_peers: RwLock<HashMap<[u8; 8], P2pPeerState>>,
    pending_stun: RwLock<HashMap<[u8; 12], oneshot::Sender<SocketAddr>>>,
    cached_stun: RwLock<Option<(SocketAddr, Instant)>>,
    udp_socket: Arc<UdpSocket>,
    preset_tx: mpsc::Sender<AudioStreamSpec>,
    relay_clients: AtomicUsize,
    p2p_clients: AtomicUsize,
    relay_connected: AtomicBool,
    muted: AtomicBool,
    packets_sent: AtomicU64,
    bytes_sent: AtomicU64,
    bitrate_kbps_x10: AtomicU64,
    waveform: std::sync::Mutex<[u8; 20]>,
    mic_sink: SharedMicSink,
}

pub struct ActiveSession {
    source_desc: Arc<std::sync::Mutex<String>>,
    port: u16,
    adb_enabled: bool,
    relay_enabled: bool,
    relay_url: String,
    room_id: String,
    relay_key: String,
    state: Arc<SharedHostState>,
    shutdown_tx: watch::Sender<bool>,
    _adb: Option<AdbTunnelHandle>,
    /// Sends live source-switch or stop commands to the owning OS audio capture thread.
    capture_cmd_tx: std::sync::mpsc::SyncSender<CaptureCommand>,
}

impl ActiveSession {
    pub async fn start(cfg: StartStreamConfig, mic_sink: SharedMicSink) -> Result<Self, String> {
        let preset_enum = parse_preset(&cfg.preset);
        let initial_spec = preset_enum.spec();
        let capture_chunk_ms = initial_spec.frame_duration_ms.min(BASE_CAPTURE_MS);

        let tcp_addr: SocketAddr = format!("0.0.0.0:{}", cfg.port)
            .parse()
            .map_err(|e| format!("无效端口: {e}"))?;
        let tcp_listener = TcpListener::bind(tcp_addr)
            .await
            .map_err(|e| format!("端口 {} 绑定失败: {e}", cfg.port))?;
        let udp_socket = Arc::new(
            UdpSocket::bind("0.0.0.0:0")
                .await
                .map_err(|e| format!("UDP 绑定失败: {e}"))?,
        );

        let (audio_tx, audio_rx) = std::sync::mpsc::sync_channel::<Vec<f32>>(128);
        let (capture_init_tx, capture_init_rx) =
            std::sync::mpsc::sync_channel::<Result<String, String>>(1);
        let (capture_cmd_tx, capture_cmd_rx) = std::sync::mpsc::sync_channel::<CaptureCommand>(8);
        let cap_source_mode = cfg.source_mode.clone();
        let cap_device_index = cfg.device_index;
        let cap_target_pid = cfg.target_pid;
        let shared_source_desc = Arc::new(std::sync::Mutex::new(String::new()));
        let cap_source_desc = shared_source_desc.clone();
        let cap_audio_tx = audio_tx.clone();

        std::thread::spawn(move || {
            let open_capture = |mode: &str,
                                dev_idx: Option<usize>,
                                pid_opt: Option<u32>|
             -> Result<AudioCaptureHandle, String> {
                if mode == "app" {
                    match pid_opt {
                        Some(pid) => {
                            start_process_loopback_capture_f32(pid, capture_chunk_ms, cap_audio_tx.clone())
                                .map(AudioCaptureHandle::Process)
                                .map_err(|e| e.to_string())
                        }
                        None => Err("请选择要采集的目标应用".to_string()),
                    }
                } else {
                    start_loopback_capture_f32(dev_idx, capture_chunk_ms, cap_audio_tx.clone())
                        .map(AudioCaptureHandle::System)
                        .map_err(|e| e.to_string())
                }
            };

            match open_capture(&cap_source_mode, cap_device_index, cap_target_pid) {
                Ok(handle) => {
                    let desc = handle.source_description();
                    if let Ok(mut d) = cap_source_desc.lock() {
                        *d = desc.clone();
                    }
                    let _ = capture_init_tx.send(Ok(desc));

                    let mut follow_default = cap_source_mode == "system" && cap_device_index.is_none();
                    let mut handle_opt = Some(handle);
                    let mut current_default = if follow_default {
                        audioshare_win_audio::check_audio_health().default_device_name
                    } else {
                        None
                    };

                    // Keep `AudioCaptureHandle` alive on its owning OS thread until session stops.
                    // Supports live hot-switching and Windows default output device auto-follow.
                    loop {
                        match capture_cmd_rx.recv_timeout(Duration::from_secs(2)) {
                            Ok(CaptureCommand::Stop)
                            | Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => break,
                            Ok(CaptureCommand::SwitchSource {
                                source_mode,
                                device_index,
                                target_pid,
                                reply,
                            }) => {
                                let prev = handle_opt.take();
                                drop(prev);
                                match open_capture(&source_mode, device_index, target_pid) {
                                    Ok(new_handle) => {
                                        let new_desc = new_handle.source_description();
                                        if let Ok(mut d) = cap_source_desc.lock() {
                                            *d = new_desc.clone();
                                        }
                                        follow_default =
                                            source_mode == "system" && device_index.is_none();
                                        current_default = if follow_default {
                                            audioshare_win_audio::check_audio_health()
                                                .default_device_name
                                        } else {
                                            None
                                        };
                                        handle_opt = Some(new_handle);
                                        let _ = reply.send(Ok(new_desc));
                                    }
                                    Err(err) => {
                                        // Best-effort restore previous default device capture on switch failure.
                                        if let Ok(fallback) = open_capture("system", None, None) {
                                            let desc = fallback.source_description();
                                            if let Ok(mut d) = cap_source_desc.lock() {
                                                *d = desc;
                                            }
                                            follow_default = true;
                                            current_default =
                                                audioshare_win_audio::check_audio_health()
                                                    .default_device_name;
                                            handle_opt = Some(fallback);
                                        }
                                        let _ = reply.send(Err(err));
                                    }
                                }
                            }
                            Err(std::sync::mpsc::RecvTimeoutError::Timeout) => {
                                if !follow_default {
                                    continue;
                                }
                                let latest =
                                    audioshare_win_audio::check_audio_health().default_device_name;
                                if latest.is_some() && latest != current_default {
                                    info!(
                                        "Windows default output changed: {:?} -> {:?}, rebuilding loopback capture",
                                        current_default, latest
                                    );
                                    drop(handle_opt.take());
                                    match start_loopback_capture_f32(
                                        None,
                                        capture_chunk_ms,
                                        cap_audio_tx.clone(),
                                    ) {
                                        Ok(new_handle) => {
                                            let wrapped = AudioCaptureHandle::System(new_handle);
                                            let new_desc = wrapped.source_description();
                                            if let Ok(mut d) = cap_source_desc.lock() {
                                                *d = new_desc;
                                            }
                                            handle_opt = Some(wrapped);
                                            current_default = latest;
                                        }
                                        Err(e) => {
                                            warn!("failed to rebuild loopback capture after device switch: {e}");
                                        }
                                    }
                                }
                            }
                        }
                    }
                    drop(handle_opt);
                }
                Err(err) => {
                    let _ = capture_init_tx.send(Err(err));
                }
            }
        });
        drop(audio_tx);

        let _initial_source_desc = capture_init_rx
            .recv()
            .map_err(|_| "音频采集线程意外退出".to_string())??;

        let identity = DeviceIdentity::generate();
        let room_key = RoomAudioKey::generate(1);
        let (preset_tx, mut preset_rx) = mpsc::channel::<AudioStreamSpec>(8);
        let (shutdown_tx, shutdown_rx) = watch::channel(false);

        let state = Arc::new(SharedHostState {
            identity,
            room_key,
            stream_id: 1,
            spec: RwLock::new(initial_spec),
            preset_name: RwLock::new(cfg.preset.clone()),
            clients: RwLock::new(HashMap::new()),
            feedback: Default::default(),
            p2p_peers: RwLock::new(HashMap::new()),
            pending_stun: RwLock::new(HashMap::new()),
            cached_stun: RwLock::new(None),
            udp_socket: udp_socket.clone(),
            preset_tx,
            relay_clients: AtomicUsize::new(0),
            p2p_clients: AtomicUsize::new(0),
            relay_connected: AtomicBool::new(false),
            muted: AtomicBool::new(false),
            packets_sent: AtomicU64::new(0),
            bytes_sent: AtomicU64::new(0),
            bitrate_kbps_x10: AtomicU64::new(0),
            waveform: std::sync::Mutex::new([0u8; 20]),
            mic_sink,
        });

        // Background UDP demuxer: handles STUN responses + P2P hole-punch PING/PONG on shared socket.
        spawn_udp_demux_task(state.clone(), shutdown_rx.clone());
        // Lightweight LAN UDP auto-discovery responder & beacon (port 19002, zero secrets).
        spawn_lan_discovery_task(cfg.port, state.clone(), shutdown_rx.clone());

        let adb = if cfg.enable_adb {
            Some(spawn_adb_reverse_watcher(cfg.port))
        } else {
            None
        };
        let adb_enabled = adb
            .as_ref()
            .and_then(|w| w.adb_path.as_ref())
            .is_some();

        let relay_url = cfg.relay_url.trim().to_string();
        let room_id = if cfg.room_id.trim().is_empty() {
            state.identity.fingerprint().replace('-', "")
        } else {
            cfg.room_id.trim().to_string()
        };
        let relay_key = cfg.relay_key.trim().to_string();
        let relay_enabled = !relay_url.is_empty();

        let relay_audio_tx = if relay_enabled {
            let (tx, rx) = mpsc::channel::<Vec<u8>>(128);
            spawn_relay_task(
                relay_url.clone(),
                room_id.clone(),
                relay_key.clone(),
                state.clone(),
                rx,
                shutdown_rx.clone(),
            );
            Some(tx)
        } else {
            None
        };

        // Bridge blocking audio capture -> async encoder + fan-out.
        let (async_audio_tx, mut async_audio_rx) = mpsc::channel::<Vec<f32>>(128);
        std::thread::spawn(move || {
            while let Ok(chunk) = audio_rx.recv() {
                if async_audio_tx.blocking_send(chunk).is_err() {
                    break;
                }
            }
        });

        // Encoder + 1-to-N fan-out task.
        let fanout_state = state.clone();
        let fanout_udp = udp_socket.clone();
        let mut fanout_stop = shutdown_rx.clone();
        tokio::spawn(async move {
            let mut sender = SenderPipeline::new(
                fanout_state.stream_id,
                initial_spec,
                Some(fanout_state.room_key.clone()),
            )
            .expect("init SenderPipeline");
            let mut accum_f32: Vec<f32> = Vec::with_capacity(4096);

            loop {
                tokio::select! {
                    _ = fanout_stop.changed() => {
                        if *fanout_stop.borrow() { break; }
                    }
                    Some(new_spec) = preset_rx.recv() => {
                        fanout_state.feedback.reset();
                        if let Ok(s) = SenderPipeline::new(
                            fanout_state.stream_id,
                            new_spec,
                            Some(fanout_state.room_key.clone()),
                        ) {
                            sender = s;
                            accum_f32.clear();
                        }
                    }
                    maybe_chunk = async_audio_rx.recv() => {
                        let Some(chunk) = maybe_chunk else { break };
                        accum_f32.extend_from_slice(&chunk);
                        let needed = sender.frame_samples() * usize::from(sender.spec().channels);

                        while accum_f32.len() >= needed {
                            let frame_f32: Vec<f32> = accum_f32.drain(..needed).collect();
                            let is_muted = fanout_state.muted.load(Ordering::Relaxed);

                            // Update lightweight 20-bar real-time waveform envelope for desktop UI.
                            if let Ok(mut bars) = fanout_state.waveform.lock() {
                                if is_muted {
                                    for b in bars.iter_mut() {
                                        *b = b.saturating_sub(14);
                                    }
                                } else {
                                    let band_len = (frame_f32.len() / 20).max(1);
                                    for (idx, bar) in bars.iter_mut().enumerate() {
                                        let start = (idx * band_len).min(frame_f32.len());
                                        let end = ((idx + 1) * band_len).min(frame_f32.len());
                                        let sum_sq: f32 = frame_f32[start..end]
                                            .iter()
                                            .map(|s| s * s)
                                            .sum();
                                        let rms = if end > start {
                                            (sum_sq / (end - start) as f32).sqrt()
                                        } else {
                                            0.0
                                        };
                                        let level = (rms * 280.0).min(100.0) as u8;
                                        *bar = if level > *bar {
                                            level
                                        } else {
                                            ((*bar as f32 * 0.78) as u8).max(level)
                                        };
                                    }
                                }
                            }

                            if is_muted {
                                continue;
                            }

                            let clients_guard = fanout_state.clients.read().await;
                            let relay_cnt = fanout_state.relay_clients.load(Ordering::Relaxed);
                            let now = Instant::now();
                            let p2p_targets: Vec<SocketAddr> = fanout_state
                                .p2p_peers
                                .read()
                                .await
                                .values()
                                .filter_map(|p| {
                                    if now.duration_since(p.last_seen) < Duration::from_secs(10) {
                                        p.remote_addr
                                    } else {
                                        None
                                    }
                                })
                                .collect();
                            fanout_state
                                .p2p_clients
                                .store(p2p_targets.len(), Ordering::Relaxed);

                            if clients_guard.is_empty() && relay_cnt == 0 && p2p_targets.is_empty() {
                                continue;
                            }

                            sender.adapt_rate(&fanout_state.feedback, clients_guard.len() + relay_cnt.max(p2p_targets.len()));
                            let frame = match sender.encode_and_seal_or_dtx_f32(&frame_f32) {
                                Ok(Some(f)) => f,
                                Ok(None) => continue, // Silence DTX skipped
                                Err(_) => continue,
                            };

                            let udp_bytes = frame.to_bytes();
                            let mut tcp_cache: Option<Arc<Vec<u8>>> = None;

                            // Send directly to all verified P2P hole-punched peers.
                            for target in &p2p_targets {
                                if let Ok(n) = fanout_udp.send_to(&udp_bytes, target).await {
                                    fanout_state.packets_sent.fetch_add(1, Ordering::Relaxed);
                                    fanout_state.bytes_sent.fetch_add(n as u64, Ordering::Relaxed);
                                }
                            }

                            // Only upload to Relay WSS if at least one relay client hasn't upgraded to P2P.
                            if relay_cnt > p2p_targets.len() {
                                if let Some(tx) = &relay_audio_tx {
                                    let len = udp_bytes.len() as u64;
                                    if tx.try_send(udp_bytes.clone()).is_ok() {
                                        fanout_state.packets_sent.fetch_add(1, Ordering::Relaxed);
                                        fanout_state.bytes_sent.fetch_add(len, Ordering::Relaxed);
                                    }
                                }
                            }

                            for client in clients_guard.values() {
                                match &client.transport {
                                    ClientTransport::LanUdp(target) => {
                                        if let Ok(n) = fanout_udp.send_to(&udp_bytes, target).await {
                                            fanout_state.packets_sent.fetch_add(1, Ordering::Relaxed);
                                            fanout_state.bytes_sent.fetch_add(n as u64, Ordering::Relaxed);
                                        }
                                    }
                                    ClientTransport::StreamTcp(tx) => {
                                        let bytes = tcp_cache
                                            .get_or_insert_with(|| Arc::new(frame.to_tcp_framed_bytes()))
                                            .clone();
                                        let len = bytes.len() as u64;
                                        if tx.try_send(bytes).is_ok() {
                                            fanout_state.packets_sent.fetch_add(1, Ordering::Relaxed);
                                            fanout_state.bytes_sent.fetch_add(len, Ordering::Relaxed);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        });

        // Bitrate meter (every 1s).
        let meter_state = state.clone();
        let mut meter_stop = shutdown_rx.clone();
        tokio::spawn(async move {
            let mut ticker = tokio::time::interval(Duration::from_secs(1));
            let mut last_bytes = 0u64;
            loop {
                tokio::select! {
                    _ = meter_stop.changed() => {
                        if *meter_stop.borrow() { break; }
                    }
                    _ = ticker.tick() => {
                        let cur = meter_state.bytes_sent.load(Ordering::Relaxed);
                        let delta = cur.saturating_sub(last_bytes);
                        last_bytes = cur;
                        let kbps_x10 = (delta * 8 * 10) / 1000;
                        meter_state.bitrate_kbps_x10.store(kbps_x10, Ordering::Relaxed);
                    }
                }
            }
        });

        // TCP accept loop (LAN UDP negotiation + USB TCP audio stream).
        let accept_state = state.clone();
        let mut accept_stop = shutdown_rx.clone();
        tokio::spawn(async move {
            let next_id = AtomicU64::new(1);
            loop {
                tokio::select! {
                    _ = accept_stop.changed() => {
                        if *accept_stop.borrow() { break; }
                    }
                    res = tcp_listener.accept() => {
                        if let Ok((stream, peer_addr)) = res {
                            let client_id = next_id.fetch_add(1, Ordering::Relaxed);
                            let st = accept_state.clone();
                            let stop = accept_stop.clone();
                            tokio::spawn(async move {
                                let _ = handle_direct_client(client_id, stream, peer_addr, st.clone(), stop).await;
                                st.clients.write().await.remove(&client_id);
                            });
                        }
                    }
                }
            }
        });

        Ok(Self {
            source_desc: shared_source_desc,
            port: cfg.port,
            adb_enabled,
            relay_enabled,
            relay_url,
            room_id,
            relay_key,
            state,
            shutdown_tx,
            _adb: adb,
            capture_cmd_tx,
        })
    }

    pub async fn snapshot(&self) -> HostStatusSnapshot {
        let now = Instant::now();
        let now_epoch_ms = now_ms();
        let mut client_list = Vec::new();
        let local_clients_map = self.state.clients.read().await;
        let local_clients = local_clients_map.len();
        for (id, c) in local_clients_map.iter() {
            let channel = match &c.transport {
                ClientTransport::LanUdp(_) => "Wi-Fi UDP",
                ClientTransport::StreamTcp(_) => "USB / TCP",
            };
            let lost = c.lost_packets.load(Ordering::Relaxed) as u32;
            let jitter = c.jitter_ms.load(Ordering::Relaxed) as u16;
            let raw_rtt = c.rtt_ms.load(Ordering::Relaxed);
            let rtt_ms = if raw_rtt == u64::MAX {
                None
            } else {
                Some(raw_rtt as u32)
            };
            let seen_ms = c.last_seen_ms.load(Ordering::Relaxed);
            let idle_secs = now_epoch_ms.saturating_sub(seen_ms) / 1000;
            let quality = if idle_secs > 6 || jitter > 120 || rtt_ms.is_some_and(|r| r > 220) {
                "poor"
            } else if jitter > 45 || rtt_ms.is_some_and(|r| r > 90) {
                "fair"
            } else {
                "good"
            };
            client_list.push(ConnectedClientDto {
                id: format!("local:{id}"),
                device_name: c.device_name.clone(),
                channel: channel.to_string(),
                addr: c.addr.clone(),
                quality: quality.to_string(),
                lost_packets: lost,
                jitter_ms: jitter,
                rtt_ms,
                idle_secs,
            });
        }
        drop(local_clients_map);

        let p2p_map = self.state.p2p_peers.read().await;
        for (token, p) in p2p_map.iter() {
            if let Some(addr) = p.remote_addr {
                let idle_secs = now.duration_since(p.last_seen).as_secs();
                if idle_secs < 10 {
                    let quality = if idle_secs > 6 {
                        "poor"
                    } else if idle_secs > 3 {
                        "fair"
                    } else {
                        "good"
                    };
                    client_list.push(ConnectedClientDto {
                        id: format!("p2p:{}", audioshare_p2p::encode_token_hex(token)),
                        device_name: format!("手机 ({})", p.peer_id),
                        channel: "P2P 直连".to_string(),
                        addr: addr.to_string(),
                        quality: quality.to_string(),
                        lost_packets: 0,
                        jitter_ms: 0,
                        rtt_ms: None,
                        idle_secs,
                    });
                }
            }
        }
        drop(p2p_map);

        let preset = self.state.preset_name.read().await.clone();
        let source_desc = self
            .source_desc
            .lock()
            .map(|d| d.clone())
            .unwrap_or_default();
        HostStatusSnapshot {
            version: env!("CARGO_PKG_VERSION").to_string(),
            running: true,
            muted: self.state.muted.load(Ordering::Relaxed),
            source_desc,
            port: self.port,
            lan_interfaces: list_lan_interfaces(),
            adb_enabled: self.adb_enabled,
            relay_enabled: self.relay_enabled,
            relay_connected: self.state.relay_connected.load(Ordering::Relaxed),
            relay_url: self.relay_url.clone(),
            room_id: self.room_id.clone(),
            relay_key: self.relay_key.clone(),
            host_fingerprint: self.state.identity.fingerprint(),
            room_fingerprint: self.state.room_key.fingerprint(),
            preset,
            local_clients,
            relay_clients: self.state.relay_clients.load(Ordering::Relaxed),
            p2p_clients: self.state.p2p_clients.load(Ordering::Relaxed),
            bitrate_kbps: self.state.bitrate_kbps_x10.load(Ordering::Relaxed) as f64 / 10.0,
            packets_sent: self.state.packets_sent.load(Ordering::Relaxed),
            clients: client_list,
        }
    }

    pub async fn kick_client(&self, id: &str) {
        if let Some(raw_id) = id.strip_prefix("local:") {
            if let Ok(cid) = raw_id.parse::<u64>() {
                if let Some(removed) = self.state.clients.write().await.remove(&cid) {
                    let _ = removed.kick_tx.send(true);
                }
            }
        } else if let Some(hex_tok) = id.strip_prefix("p2p:") {
            self.state
                .p2p_peers
                .write()
                .await
                .retain(|tok, _| audioshare_p2p::encode_token_hex(tok) != hex_tok);
        }
    }

    pub fn waveform(&self) -> Vec<u8> {
        self.state
            .waveform
            .lock()
            .map(|b| b.to_vec())
            .unwrap_or_else(|_| vec![0u8; 20])
    }

    pub fn toggle_mute(&self) -> bool {
        let prev = self.state.muted.load(Ordering::Relaxed);
        let next = !prev;
        self.state.muted.store(next, Ordering::Relaxed);
        next
    }

    pub async fn switch_source(
        &self,
        source_mode: String,
        device_index: Option<usize>,
        target_pid: Option<u32>,
    ) -> Result<String, String> {
        let (reply_tx, reply_rx) = std::sync::mpsc::sync_channel::<Result<String, String>>(1);
        self.capture_cmd_tx
            .send(CaptureCommand::SwitchSource {
                source_mode,
                device_index,
                target_pid,
                reply: reply_tx,
            })
            .map_err(|_| "音频采集线程已退出".to_string())?;
        tokio::task::spawn_blocking(move || reply_rx.recv())
            .await
            .map_err(|e| e.to_string())?
            .map_err(|_| "等待切换音源响应失败".to_string())?
    }

    pub async fn switch_preset(&self, preset: String) -> Result<(), String> {
        let preset_enum = parse_preset(&preset);
        let new_spec = preset_enum.spec();
        *self.state.spec.write().await = new_spec;
        *self.state.preset_name.write().await = preset;
        let _ = self.state.preset_tx.send(new_spec).await;
        Ok(())
    }

    pub fn stop(&self) {
        let _ = self.capture_cmd_tx.try_send(CaptureCommand::Stop);
        let _ = self.shutdown_tx.send(true);
    }
}

impl Drop for ActiveSession {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn list_lan_interfaces() -> Vec<LanInterfaceInfo> {
    let mut out = Vec::new();
    if let Ok(ifaces) = local_ip_address::list_afinet_netifas() {
        for (name, ip) in ifaces {
            if ip.is_ipv4() && !ip.is_loopback() {
                out.push(LanInterfaceInfo {
                    name,
                    ip: ip.to_string(),
                });
            }
        }
    }
    // Prefer physical LAN subnets (192.168.*, 10.*, 172.*) and deprioritize virtual/VPN adapters.
    out.sort_by_key(|i| {
        let lower = i.name.to_lowercase();
        let is_virtual = lower.contains("vethernet")
            || lower.contains("wsl")
            || lower.contains("vmware")
            || lower.contains("virtual")
            || lower.contains("hyper-v")
            || lower.contains("docker")
            || lower.contains("clash")
            || lower.contains("mihomo")
            || lower.contains("meta")
            || lower.contains("tailscale")
            || lower.contains("zerotier")
            || lower.contains("tun")
            || lower.contains("tap")
            || lower.contains("vpn")
            || i.ip.starts_with("198.18.")
            || i.ip.starts_with("169.254.");
        let subnet_rank = if i.ip.starts_with("192.168.") {
            0
        } else if i.ip.starts_with("10.") {
            1
        } else {
            2
        };
        (if is_virtual { 1 } else { 0 }, subnet_rank)
    });
    out
}

fn parse_preset(name: &str) -> AudioPreset {
    match name {
        "low_latency" => AudioPreset::LowLatency,
        "relay_saver" => AudioPreset::RelaySaver,
        _ => AudioPreset::Balanced,
    }
}

fn preset_to_str(p: AudioPreset) -> &'static str {
    match p {
        AudioPreset::LowLatency => "low_latency",
        AudioPreset::Balanced => "balanced",
        AudioPreset::RelaySaver => "relay_saver",
    }
}

async fn handle_direct_client(
    client_id: u64,
    stream: TcpStream,
    peer_addr: SocketAddr,
    state: Arc<SharedHostState>,
    mut stop_rx: watch::Receiver<bool>,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let _ = stream.set_nodelay(true);
    let (reader, mut writer) = stream.into_split();
    let mut lines = BufReader::new(reader).lines();

    let Some(first_line) = lines.next_line().await? else {
        return Ok(());
    };
    let hello: ControlMessage = serde_json::from_str(&first_line)?;
    let (device_name, udp_listen_port) = match hello {
        ControlMessage::Hello {
            device_name,
            udp_listen_port,
            ..
        } => (device_name, udp_listen_port),
        _ => return Ok(()),
    };

    let current_spec = *state.spec.read().await;
    write_json_line(
        &mut writer,
        &ControlMessage::Welcome {
            host_device_id: state.identity.fingerprint(),
            host_name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-PC".into()),
            stream_id: state.stream_id,
            spec: current_spec,
        },
    )
    .await?;

    let Some(second_line) = lines.next_line().await? else {
        return Ok(());
    };
    let client_x25519_pub = match serde_json::from_str::<ControlMessage>(&second_line)? {
        ControlMessage::KeyExchange { x25519_pub_b64, .. } => x25519_pub_b64,
        _ => return Ok(()),
    };

    let host_kex = KeyExchangeSession::generate();
    let wrap_key = host_kex.derive_wrap_key_from_b64(&client_x25519_pub)?;
    let wrapped_room_key = state.room_key.wrap_for_peer_b64(&wrap_key)?;
    write_json_line(
        &mut writer,
        &ControlMessage::KeyExchange {
            x25519_pub_b64: host_kex.public_key_b64(),
            encrypted_room_key_b64: Some(wrapped_room_key),
            key_id: state.room_key.key_id(),
        },
    )
    .await?;

    if let Ok(Ok(Some(line))) =
        tokio::time::timeout(Duration::from_millis(2000), lines.next_line()).await
    {
        if let Ok(ControlMessage::StreamConfig { preset, spec }) =
            serde_json::from_str::<ControlMessage>(&line)
        {
            let new_spec = spec.sanitized();
            *state.spec.write().await = new_spec;
            *state.preset_name.write().await = preset_to_str(preset).to_string();
            let _ = state.preset_tx.send(new_spec).await;
            write_json_line(
                &mut writer,
                &ControlMessage::StreamConfig {
                    preset,
                    spec: new_spec,
                },
            )
            .await?;
        }
    }

    let (kick_tx, mut kick_rx) = watch::channel(false);

    if let Some(udp_port) = udp_listen_port {
        let udp_target = SocketAddr::new(peer_addr.ip(), udp_port);
        state.clients.write().await.insert(
            client_id,
            ConnectedClient {
                device_name,
                addr: udp_target.to_string(),
                kick_tx,
                transport: ClientTransport::LanUdp(udp_target),
                lost_packets: AtomicU64::new(0),
                jitter_ms: AtomicU64::new(0),
                rtt_ms: AtomicU64::new(u64::MAX),
                last_seen_ms: AtomicU64::new(now_ms()),
            },
        );

        loop {
            tokio::select! {
                _ = stop_rx.changed() => {
                    if *stop_rx.borrow() { break; }
                }
                _ = kick_rx.changed() => {
                    if *kick_rx.borrow() { break; }
                }
                line_res = lines.next_line() => {
                    let Ok(Some(line)) = line_res else { break };
                    if let Ok(ControlMessage::Heartbeat {
                        client_time_ms,
                        lost_packets,
                        jitter_ms,
                        rtt_ms,
                    }) = serde_json::from_str::<ControlMessage>(&line)
                    {
                        state.feedback.report(lost_packets, jitter_ms, state.spec.read().await.frame_duration_ms);
                        if let Some(c) = state.clients.read().await.get(&client_id) {
                            c.lost_packets.store(lost_packets as u64, Ordering::Relaxed);
                            c.jitter_ms.store(jitter_ms as u64, Ordering::Relaxed);
                            if let Some(r) = rtt_ms {
                                c.rtt_ms.store(r as u64, Ordering::Relaxed);
                            }
                            c.last_seen_ms.store(now_ms(), Ordering::Relaxed);
                        }
                        let _ = write_json_line(
                            &mut writer,
                            &ControlMessage::HeartbeatAck {
                                client_time_ms,
                                host_time_ms: now_ms(),
                            },
                        )
                        .await;
                    }
                }
            }
        }
    } else {
        let (tcp_tx, mut tcp_rx) = mpsc::channel::<Arc<Vec<u8>>>(128);
        state.clients.write().await.insert(
            client_id,
            ConnectedClient {
                device_name,
                addr: peer_addr.to_string(),
                kick_tx,
                transport: ClientTransport::StreamTcp(tcp_tx),
                lost_packets: AtomicU64::new(0),
                jitter_ms: AtomicU64::new(0),
                rtt_ms: AtomicU64::new(u64::MAX),
                last_seen_ms: AtomicU64::new(now_ms()),
            },
        );

        loop {
            tokio::select! {
                _ = stop_rx.changed() => {
                    if *stop_rx.borrow() { break; }
                }
                _ = kick_rx.changed() => {
                    if *kick_rx.borrow() { break; }
                }
                maybe_bytes = tcp_rx.recv() => {
                    let Some(bytes) = maybe_bytes else { break };
                    if writer.write_all(&bytes).await.is_err() {
                        break;
                    }
                }
            }
        }
    }

    Ok(())
}

fn spawn_relay_task(
    url: String,
    room: String,
    access_key: String,
    state: Arc<SharedHostState>,
    mut audio_rx: mpsc::Receiver<Vec<u8>>,
    mut stop_rx: watch::Receiver<bool>,
) {
    tokio::spawn(async move {
        let mut backoff = 2u64;
        loop {
            if *stop_rx.borrow() {
                break;
            }
            let base = url.trim_end_matches('/');
            let sep = if base.contains('?') { '&' } else { '?' };
            let mut ws_url = format!("{base}{sep}room={room}&role=host");
            if !access_key.is_empty() {
                ws_url.push_str("&token=");
                ws_url.push_str(&access_key);
            }

            match connect_async_with_config(&ws_url, None, true).await {
                Ok((ws_stream, _)) => {
                    backoff = 2;
                    state.relay_connected.store(true, Ordering::Relaxed);
                    info!(room = %room, "Tauri host connected to relay");
                    let (mut ws_sink, mut ws_stream) = ws_stream.split();
                    let (ctrl_tx, mut ctrl_rx) = mpsc::channel::<Message>(64);
                    while audio_rx.try_recv().is_ok() {}
                    let mut ping = tokio::time::interval(Duration::from_secs(25));

                    loop {
                        tokio::select! {
                            _ = stop_rx.changed() => {
                                if *stop_rx.borrow() { break; }
                            }
                            _ = ping.tick() => {
                                if ws_sink.send(Message::Ping(Vec::new())).await.is_err() { break; }
                            }
                            Some(m) = ctrl_rx.recv() => {
                                if ws_sink.send(m).await.is_err() { break; }
                            }
                            Some(frame_bytes) = audio_rx.recv() => {
                                if state.relay_clients.load(Ordering::Relaxed) == 0 {
                                    continue;
                                }
                                let mut tagged = Vec::with_capacity(1 + frame_bytes.len());
                                tagged.push(RELAY_BINARY_AUDIO_TAG);
                                tagged.extend_from_slice(&frame_bytes);
                                if ws_sink.send(Message::Binary(tagged)).await.is_err() { break; }
                            }
                            maybe_in = ws_stream.next() => {
                                match maybe_in {
                                    Some(Ok(Message::Text(text))) => {
                                        handle_relay_msg(&text, &state, &ctrl_tx).await;
                                    }
                                    Some(Ok(Message::Binary(data))) => {
                                        if data.first().copied() == Some(RELAY_BINARY_MIC_TAG) {
                                            if let Ok(plain) = state.room_key.open_mic_packet(&data[1..]) {
                                                if let Ok(g) = state.mic_sink.lock() {
                                                    if let Some(tx) = g.as_ref() {
                                                        let _ = tx.try_send(("Relay (E2EE)".to_string(), plain));
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    Some(Ok(Message::Ping(p))) => {
                                        let _ = ctrl_tx.try_send(Message::Pong(p));
                                    }
                                    Some(Ok(Message::Close(_))) | None | Some(Err(_)) => break,
                                    _ => {}
                                }
                            }
                        }
                    }

                    state.relay_connected.store(false, Ordering::Relaxed);
                    state.relay_clients.store(0, Ordering::Relaxed);
                }
                Err(e) => {
                    warn!(error = %e, "Relay connection failed");
                }
            }

            if *stop_rx.borrow() {
                break;
            }
            tokio::select! {
                _ = stop_rx.changed() => {
                    if *stop_rx.borrow() { break; }
                }
                _ = tokio::time::sleep(Duration::from_secs(backoff)) => {}
            }
            backoff = (backoff * 2).min(15);
        }
    });
}

async fn handle_relay_msg(
    text: &str,
    state: &Arc<SharedHostState>,
    ctrl_tx: &mpsc::Sender<Message>,
) {
    if let Ok(event) = serde_json::from_str::<RelayEvent>(text) {
        match event {
            RelayEvent::Joined { client_count, .. }
            | RelayEvent::ClientJoined { client_count, .. } => {
                state.relay_clients.store(client_count, Ordering::Relaxed);
            }
            RelayEvent::ClientLeft {
                client_id,
                client_count,
            } => {
                state.relay_clients.store(client_count, Ordering::Relaxed);
                state
                    .p2p_peers
                    .write()
                    .await
                    .retain(|_, p| p.peer_id != client_id);
            }
            _ => {}
        }
        return;
    }

    let Ok(env) = serde_json::from_str::<RelayControlEnvelope>(text) else {
        return;
    };
    let peer_id = env.from;

    let reply = match env.payload {
        ControlMessage::Hello { .. } => {
            let spec = *state.spec.read().await;
            Some(ControlMessage::Welcome {
                host_device_id: state.identity.fingerprint(),
                host_name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-PC".into()),
                stream_id: state.stream_id,
                spec,
            })
        }
        ControlMessage::KeyExchange { x25519_pub_b64, .. } => {
            let host_kex = KeyExchangeSession::generate();
            host_kex
                .derive_wrap_key_from_b64(&x25519_pub_b64)
                .and_then(|wk| state.room_key.wrap_for_peer_b64(&wk))
                .ok()
                .map(|wrapped| ControlMessage::KeyExchange {
                    x25519_pub_b64: host_kex.public_key_b64(),
                    encrypted_room_key_b64: Some(wrapped),
                    key_id: state.room_key.key_id(),
                })
        }
        ControlMessage::StreamConfig { preset, spec } => {
            let new_spec = spec.sanitized();
            *state.spec.write().await = new_spec;
            *state.preset_name.write().await = preset_to_str(preset).to_string();
            let _ = state.preset_tx.send(new_spec).await;
            Some(ControlMessage::StreamConfig {
                preset,
                spec: new_spec,
            })
        }
        ControlMessage::Heartbeat { client_time_ms, lost_packets, jitter_ms, .. } => {
            state.feedback.report(lost_packets, jitter_ms, state.spec.read().await.frame_duration_ms);
            Some(ControlMessage::HeartbeatAck {
                client_time_ms,
                host_time_ms: now_ms(),
            })
        }
        ControlMessage::P2pOffer { sdp_or_quic_params } => {
            if let Ok(offer) = serde_json::from_str::<P2pSignalPayload>(&sdp_or_quic_params) {
                if let Some(token) = offer.parse_token_bytes() {
                    let remote_candidates = offer.parsed_addrs();
                    let answer_payload = register_and_punch_p2p(
                        state.clone(),
                        peer_id.clone(),
                        token,
                        remote_candidates,
                    )
                    .await;
                    serde_json::to_string(&answer_payload)
                        .ok()
                        .map(|json| ControlMessage::P2pAnswer {
                            sdp_or_quic_params: json,
                        })
                } else {
                    None
                }
            } else {
                None
            }
        }
        _ => None,
    };

    if let Some(payload) = reply {
        if let Ok(json) = serde_json::to_string(&RelayControlEnvelope {
            to: peer_id,
            from: "host".into(),
            payload,
        }) {
            let _ = ctrl_tx.try_send(Message::Text(json));
        }
    }
}

async fn write_json_line(
    writer: &mut tokio::net::tcp::OwnedWriteHalf,
    msg: &ControlMessage,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let mut raw = serde_json::to_string(msg)?;
    raw.push('\n');
    writer.write_all(raw.as_bytes()).await?;
    writer.flush().await?;
    Ok(())
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn spawn_udp_demux_task(state: Arc<SharedHostState>, mut stop_rx: watch::Receiver<bool>) {
    tokio::spawn(async move {
        let mut buf = [0u8; 2048];
        loop {
            tokio::select! {
                _ = stop_rx.changed() => {
                    if *stop_rx.borrow() { break; }
                }
                res = state.udp_socket.recv_from(&mut buf) => {
                    let Ok((len, src)) = res else { continue };
                    let data = &buf[..len];

                    // Echo a timestamp only to an already verified audio endpoint.
                    // Distinct magic keeps these probes out of legacy NAT handshakes.
                    if len == 24 && data.starts_with(b"ASRTTPNG") {
                        let token: [u8; 8] = data[8..16].try_into().unwrap();
                        let valid = state.p2p_peers.read().await.get(&token)
                            .is_some_and(|peer| peer.remote_addr == Some(src)
                                && peer.last_seen.elapsed() < Duration::from_secs(10));
                        if valid {
                            let mut reply = [0u8; 24];
                            reply.copy_from_slice(data);
                            reply[..8].copy_from_slice(b"ASRTTPON");
                            let _ = state.udp_socket.send_to(&reply, src).await;
                        }
                        continue;
                    }

                    // 1. Check P2P hole-punch PING / PONG control packets.
                    if let Some(ctrl) = parse_ctrl_packet(data) {
                        match ctrl {
                            P2pCtrlPacket::Ping(token) => {
                                let mut peers = state.p2p_peers.write().await;
                                if let Some(peer) = peers.get_mut(&token) {
                                    let newly_verified = peer.remote_addr != Some(src);
                                    peer.remote_addr = Some(src);
                                    peer.last_seen = Instant::now();
                                    let pong = build_pong_packet(&token);
                                    let _ = state.udp_socket.send_to(&pong, src).await;
                                    if newly_verified {
                                        info!(peer_id = %peer.peer_id, %src, "P2P 直连打洞成功 (PING)");
                                    }
                                }
                            }
                            P2pCtrlPacket::Pong(token) => {
                                let mut peers = state.p2p_peers.write().await;
                                if let Some(peer) = peers.get_mut(&token) {
                                    let newly_verified = peer.remote_addr != Some(src);
                                    peer.remote_addr = Some(src);
                                    peer.last_seen = Instant::now();
                                    if newly_verified {
                                        info!(peer_id = %peer.peer_id, %src, "P2P 直连打洞成功 (PONG)");
                                    }
                                }
                            }
                        }
                        continue;
                    }

                    // 2. Check E2EE reverse-mic packet (tag 0x02) over verified P2P UDP pinhole.
                    if len > 29 && data[0] == RELAY_BINARY_MIC_TAG {
                        if let Ok(plain) = state.room_key.open_mic_packet(&data[1..]) {
                            if let Ok(g) = state.mic_sink.lock() {
                                if let Some(tx) = g.as_ref() {
                                    let _ = tx.try_send(("P2P (E2EE)".to_string(), plain));
                                }
                            }
                        }
                        continue;
                    }

                    // 3. Check pending STUN Binding Responses (tx_id at bytes 8..20).
                    if len >= 20 && data[0] == 0x01 && data[1] == 0x01 {
                        let mut tx_id = [0u8; 12];
                        tx_id.copy_from_slice(&data[8..20]);
                        let tx_opt = state.pending_stun.write().await.remove(&tx_id);
                        if let Some(tx) = tx_opt {
                            if let Some(mapped) = parse_binding_response(data, &tx_id) {
                                let _ = tx.send(mapped);
                            }
                        }
                    }
                }
            }
        }
    });
}

async fn discover_stun_addr(state: &Arc<SharedHostState>) -> Option<SocketAddr> {
    if let Some((addr, cached_at)) = *state.cached_stun.read().await {
        if cached_at.elapsed() < Duration::from_secs(20) {
            return Some(addr);
        }
    }

    for server in DEFAULT_STUN_SERVERS {
        let Ok(addrs) = server.to_socket_addrs() else {
            continue;
        };
        let Some(server_addr) = addrs.into_iter().find(|a| a.is_ipv4()) else {
            continue;
        };

        let mut tx_id = [0u8; 12];
        let now_nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .map(|d| d.as_nanos())
            .unwrap_or(0);
        tx_id[..8].copy_from_slice(&(now_nanos as u64).to_be_bytes());
        tx_id[8..12].copy_from_slice(&((now_nanos >> 64) as u32).to_be_bytes());

        let (tx, rx) = oneshot::channel();
        state.pending_stun.write().await.insert(tx_id, tx);
        let req = build_binding_request(&tx_id);
        let _ = state.udp_socket.send_to(&req, server_addr).await;

        if let Ok(Ok(mapped)) = tokio::time::timeout(Duration::from_millis(900), rx).await {
            *state.cached_stun.write().await = Some((mapped, Instant::now()));
            info!(%mapped, server, "STUN 发现 PC 公网地址成功");
            return Some(mapped);
        }
        state.pending_stun.write().await.remove(&tx_id);
    }

    warn!("STUN 探测全部超时，将继续使用局域网候选或回落中继");
    None
}

async fn register_and_punch_p2p(
    state: Arc<SharedHostState>,
    peer_id: String,
    token: [u8; 8],
    remote_candidates: Vec<SocketAddr>,
) -> P2pSignalPayload {
    // Register peer slot BEFORE sending answer or pings.
    state.p2p_peers.write().await.insert(
        token,
        P2pPeerState {
            peer_id: peer_id.clone(),
            remote_addr: None,
            last_seen: Instant::now(),
        },
    );

    let local_port = state
        .udp_socket
        .local_addr()
        .map(|a| a.port())
        .unwrap_or(0);

    let mut candidates = Vec::new();
    if let Some(public_addr) = discover_stun_addr(&state).await {
        candidates.push(P2pCandidate {
            addr: public_addr.to_string(),
            kind: P2pCandidateKind::ServerReflexive,
        });
    }
    for ifc in list_lan_interfaces() {
        if local_port > 0 {
            candidates.push(P2pCandidate {
                addr: format!("{}:{}", ifc.ip, local_port),
                kind: P2pCandidateKind::Host,
            });
        }
    }

    // Fire asynchronous UDP hole-punch bursts toward all client candidates.
    let punch_state = state.clone();
    tokio::spawn(async move {
        let ping = build_ping_packet(&token);
        for _ in 0..22 {
            // Stop bursting immediately once bidirectional P2P is verified.
            let verified = punch_state
                .p2p_peers
                .read()
                .await
                .get(&token)
                .map(|p| p.remote_addr.is_some())
                .unwrap_or(true);
            if verified {
                break;
            }
            for addr in &remote_candidates {
                let _ = punch_state.udp_socket.send_to(&ping, addr).await;
            }
            tokio::time::sleep(Duration::from_millis(160)).await;
        }
    });

    P2pSignalPayload {
        token_hex: audioshare_p2p::encode_token_hex(&token),
        candidates,
    }
}

const DISCOVERY_PORT: u16 = 19002;
const DISCOVERY_BEACON_PREFIX: &str = "ASDISC1\n";
const DISCOVERY_PROBE: &[u8] = b"ASDISCQ";

fn spawn_lan_discovery_task(
    stream_port: u16,
    state: Arc<SharedHostState>,
    mut stop_rx: watch::Receiver<bool>,
) {
    tokio::spawn(async move {
        let Ok(sock) = UdpSocket::bind(format!("0.0.0.0:{DISCOVERY_PORT}")).await else {
            return;
        };
        let _ = sock.set_broadcast(true);
        let bcast_addr: SocketAddr = format!("255.255.255.255:{DISCOVERY_PORT}")
            .parse()
            .expect("valid broadcast addr");
        let host_name = std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-PC".into());
        let mut ticker = tokio::time::interval(Duration::from_secs(2));
        let mut buf = [0u8; 512];

        loop {
            tokio::select! {
                _ = stop_rx.changed() => {
                    if *stop_rx.borrow() { break; }
                }
                _ = ticker.tick() => {
                    let preset = state.preset_name.read().await.clone();
                    let payload = serde_json::json!({
                        "host_name": host_name,
                        "port": stream_port,
                        "preset": preset,
                        "fingerprint": state.room_key.fingerprint(),
                    });
                    let mut pkt = Vec::with_capacity(128);
                    pkt.extend_from_slice(DISCOVERY_BEACON_PREFIX.as_bytes());
                    pkt.extend_from_slice(payload.to_string().as_bytes());
                    let _ = sock.send_to(&pkt, bcast_addr).await;
                }
                recv = sock.recv_from(&mut buf) => {
                    if let Ok((len, from)) = recv {
                        if buf[..len].starts_with(DISCOVERY_PROBE) {
                            let preset = state.preset_name.read().await.clone();
                            let payload = serde_json::json!({
                                "host_name": host_name,
                                "port": stream_port,
                                "preset": preset,
                                "fingerprint": state.room_key.fingerprint(),
                            });
                            let mut pkt = Vec::with_capacity(128);
                            pkt.extend_from_slice(DISCOVERY_BEACON_PREFIX.as_bytes());
                            pkt.extend_from_slice(payload.to_string().as_bytes());
                            let _ = sock.send_to(&pkt, from).await;
                        }
                    }
                }
            }
        }
    });
}
