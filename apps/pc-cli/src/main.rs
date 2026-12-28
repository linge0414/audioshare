mod relay_uplink;

use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use audioshare_adb::spawn_adb_reverse_watcher;
use audioshare_core::SenderPipeline;
use audioshare_crypto::{DeviceIdentity, KeyExchangeSession, RoomAudioKey};
use audioshare_protocol::{AudioPreset, AudioStreamSpec, ControlMessage};
use audioshare_win_audio::{
    check_audio_health, list_active_audio_apps, list_output_devices, start_loopback_capture_f32,
    start_process_loopback_capture_f32, AudioCaptureHandle,
};
use clap::{Parser, ValueEnum};
use relay_uplink::{spawn_relay_uplink, RelayConfig};
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::net::{TcpListener, TcpStream, UdpSocket};
use tokio::sync::{mpsc, RwLock};
use tracing::{info, warn};

const DEFAULT_PORT: u16 = 19_000;
/// Base WASAPI capture chunk size (10ms = 480 stereo frames = 960 f32 samples).
/// Allows instant encoding of both 10ms (`LowLatency`) and 20ms (`Balanced`/`RelaySaver`) Opus frames.
const BASE_CAPTURE_MS: u16 = 5;

#[derive(Debug, Clone, Copy, ValueEnum)]
enum PresetArg {
    /// Opus 10ms, 96 kbps, ~20ms buffer (video / lip-sync).
    LowLatency,
    /// Opus 20ms, 128 kbps + FEC, ~40ms buffer (default daily listening).
    Balanced,
    /// Opus 20ms, 64 kbps + FEC, ~100ms buffer (weak Wi-Fi / relay).
    RelaySaver,
    /// Raw PCM16LE 48kHz stereo (LAN lossless debug mode).
    Pcm,
}

impl PresetArg {
    fn spec(self) -> AudioStreamSpec {
        match self {
            PresetArg::LowLatency => AudioPreset::LowLatency.spec(),
            PresetArg::Balanced => AudioPreset::Balanced.spec(),
            PresetArg::RelaySaver => AudioPreset::RelaySaver.spec(),
            PresetArg::Pcm => AudioPreset::mvp_pcm_lan_spec(),
        }
    }
}

#[derive(Debug, Parser)]
#[command(
    name = "audioshare-pc-cli",
    about = "AudioShare M2 Windows PC streamer (Opus + E2EE + Process Loopback)"
)]
struct Cli {
    /// TCP control & USB-tunnel listen port.
    #[arg(short, long, default_value_t = DEFAULT_PORT)]
    port: u16,

    /// Audio output device index for global capture (omit for Windows default output).
    #[arg(short, long)]
    device: Option<usize>,

    /// Capture only a single Windows app process tree by PID (Windows 10 2004+ Process Loopback).
    #[arg(long)]
    pid: Option<u32>,

    /// Audio quality / latency preset.
    #[arg(long, value_enum, default_value_t = PresetArg::Balanced)]
    preset: PresetArg,

    /// List available Windows audio output devices and exit.
    #[arg(long)]
    list_devices: bool,

    /// List currently running Windows applications with audio sessions and exit.
    #[arg(long)]
    list_apps: bool,

    /// Disable automatic USB `adb reverse` watcher.
    #[arg(long)]
    no_adb: bool,

    /// Optional self-hosted Relay WebSocket URL (e.g. wss://audio.example.com/ws).
    #[arg(long, env = "AUDIOSHARE_RELAY_URL")]
    relay: Option<String>,

    /// Relay room code (defaults to random 6-character code if --relay is set).
    #[arg(long, env = "AUDIOSHARE_ROOM")]
    room: Option<String>,

    /// Pre-shared Relay Access Key.
    #[arg(long, env = "AUDIOSHARE_ACCESS_KEY")]
    relay_key: Option<String>,
}

enum ClientTransport {
    LanUdp(SocketAddr),
    StreamTcp(mpsc::Sender<Vec<u8>>),
}

struct ConnectedClient {
    device_name: String,
    transport: ClientTransport,
}

pub(crate) struct HostState {
    pub(crate) identity: DeviceIdentity,
    pub(crate) room_key: RoomAudioKey,
    pub(crate) stream_id: u16,
    pub(crate) spec: RwLock<AudioStreamSpec>,
    clients: RwLock<HashMap<u64, ConnectedClient>>,
    feedback: audioshare_core::NetworkRate,
    /// Signals the encoder loop to rebuild `SenderPipeline` when a client requests a new preset.
    pub(crate) preset_tx: mpsc::Sender<AudioStreamSpec>,
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    #[allow(deprecated)] // rustls ring provider is intentionally selected for minimal binary size
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "info".into()),
        )
        .init();

    let cli = Cli::parse();

    let health = check_audio_health();
    if !health.has_output_device {
        eprintln!(
            "[ERROR] {}\n按回车键退出...",
            health.virtual_driver_hint.unwrap_or_default()
        );
        let mut s = String::new();
        let _ = std::io::stdin().read_line(&mut s);
        return Ok(());
    }

    if cli.list_devices {
        let devices = list_output_devices()?;
        println!("=== 可用音频输出设备 ===");
        for d in &devices {
            let marker = if d.is_default { "*" } else { " " };
            println!(
                "  [{marker}] #{}: {} ({} Hz, {} ch)",
                d.index, d.name, d.sample_rate, d.channels
            );
        }
        return Ok(());
    }

    if cli.list_apps {
        let apps = list_active_audio_apps()?;
        println!("=== 当前有音频会话的应用（可用于 --pid 按应用采集）===");
        if apps.is_empty() {
            println!("  (暂无活跃音频应用，请先在音乐/视频软件中播放声音)");
        } else {
            for app in apps {
                let tag = if app.is_active { "播放中" } else { "空闲  " };
                println!("  [{tag}] PID {:<6}  {}", app.pid, app.name);
            }
        }
        return Ok(());
    }

    let initial_spec = cli.preset.spec();
    let capture_chunk_ms = if initial_spec.frame_duration_ms < BASE_CAPTURE_MS {
        initial_spec.frame_duration_ms
    } else {
        BASE_CAPTURE_MS
    };

    let identity = DeviceIdentity::generate();
    let room_key = RoomAudioKey::generate(1);
    let stream_id: u16 = 1;

    let (preset_tx, mut preset_rx) = mpsc::channel::<AudioStreamSpec>(8);
    let state = Arc::new(HostState {
        identity,
        room_key: room_key.clone(),
        stream_id,
        spec: RwLock::new(initial_spec),
        clients: RwLock::new(HashMap::new()),
        feedback: Default::default(),
        preset_tx,
    });

    let tcp_addr: SocketAddr = format!("0.0.0.0:{}", cli.port).parse()?;
    let tcp_listener = TcpListener::bind(tcp_addr).await?;
    let udp_socket = Arc::new(UdpSocket::bind("0.0.0.0:0").await?);

    // Start either Process Loopback (single app) or Global WASAPI Loopback.
    let (audio_tx, audio_rx) = std::sync::mpsc::sync_channel::<Vec<f32>>(128);
    let capture = match cli.pid {
        Some(pid) => AudioCaptureHandle::Process(start_process_loopback_capture_f32(
            pid,
            capture_chunk_ms,
            audio_tx,
        )?),
        None => AudioCaptureHandle::System(start_loopback_capture_f32(
            cli.device,
            capture_chunk_ms,
            audio_tx,
        )?),
    };

    // Start automatic USB `adb reverse` watcher (unless disabled).
    let _adb_watcher = if cli.no_adb {
        None
    } else {
        Some(spawn_adb_reverse_watcher(cli.port))
    };

    // Start optional self-hosted public Relay uplink.
    let relay_room = cli
        .room
        .clone()
        .unwrap_or_else(|| state.identity.fingerprint().replace('-', ""));
    let relay_uplink = cli.relay.clone().map(|url| {
        spawn_relay_uplink(
            RelayConfig {
                url,
                room: relay_room.clone(),
                access_key: cli.relay_key.clone(),
            },
            state.clone(),
        )
    });

    print_connection_banner(
        cli.port,
        &capture.source_description(),
        initial_spec,
        &state.identity.fingerprint(),
        &state.room_key.fingerprint(),
        _adb_watcher.as_ref().and_then(|w| w.adb_path.as_ref()).is_some(),
        cli.relay.as_deref().map(|u| (u, relay_room.as_str())),
    );

    let next_client_id = Arc::new(AtomicU64::new(1));
    let packets_sent = Arc::new(AtomicU64::new(0));
    let bytes_sent = Arc::new(AtomicU64::new(0));

    // Bridge blocking audio callback into async encoder + fan-out loop.
    let (async_audio_tx, mut async_audio_rx) = mpsc::channel::<Vec<f32>>(128);
    std::thread::spawn(move || {
        while let Ok(chunk) = audio_rx.recv() {
            if async_audio_tx.blocking_send(chunk).is_err() {
                break;
            }
        }
    });

    let fanout_state = state.clone();
    let fanout_udp = udp_socket.clone();
    let fanout_pkts = packets_sent.clone();
    let fanout_bytes = bytes_sent.clone();
    let fanout_relay_tx = relay_uplink.as_ref().map(|r| r.audio_tx.clone());
    let fanout_relay_clients = relay_uplink.as_ref().map(|r| r.client_count.clone());
    tokio::spawn(async move {
        let mut sender = SenderPipeline::new(
            fanout_state.stream_id,
            initial_spec,
            Some(fanout_state.room_key.clone()),
        )
        .expect("failed to init SenderPipeline");
        let mut accum_f32: Vec<f32> = Vec::with_capacity(4096);

        loop {
            tokio::select! {
                Some(new_spec) = preset_rx.recv() => {
                    fanout_state.feedback.reset();
                    match SenderPipeline::new(
                        fanout_state.stream_id,
                        new_spec,
                        Some(fanout_state.room_key.clone()),
                    ) {
                        Ok(new_sender) => {
                            sender = new_sender;
                            accum_f32.clear();
                            info!(
                                codec = ?new_spec.codec,
                                frame_ms = new_spec.frame_duration_ms,
                                bitrate_kbps = new_spec.bitrate_kbps,
                                fec = new_spec.fec,
                                "Switched active audio stream preset"
                            );
                        }
                        Err(err) => warn!(error = %err, "Failed to switch preset"),
                    }
                }
                maybe_chunk = async_audio_rx.recv() => {
                    let Some(chunk) = maybe_chunk else { break };
                    accum_f32.extend_from_slice(&chunk);
                    let needed_floats = sender.frame_samples() * usize::from(sender.spec().channels);

                    while accum_f32.len() >= needed_floats {
                        let frame_f32: Vec<f32> = accum_f32.drain(..needed_floats).collect();

                        let clients_guard = fanout_state.clients.read().await;
                        let relay_count = fanout_relay_clients
                            .as_ref()
                            .map(|c| c.load(Ordering::Relaxed))
                            .unwrap_or(0);
                        if clients_guard.is_empty() && relay_count == 0 {
                            continue;
                        }

                        sender.adapt_rate(&fanout_state.feedback, clients_guard.len() + relay_count);
                        let frame = match sender.encode_and_seal_or_dtx_f32(&frame_f32) {
                            Ok(Some(f)) => f,
                            Ok(None) => continue, // Silence DTX skipped
                            Err(err) => {
                                warn!(error = %err, "Encode/seal failed");
                                continue;
                            }
                        };

                        let udp_bytes = frame.to_bytes();
                        let mut tcp_bytes_cache: Option<Vec<u8>> = None;

                        // Fan out 1 encrypted stream to Relay (Relay broadcasts to N mobile peers).
                        if relay_count > 0 {
                            if let Some(relay_tx) = &fanout_relay_tx {
                                let len = udp_bytes.len() as u64;
                                if relay_tx.try_send(udp_bytes.clone()).is_ok() {
                                    fanout_pkts.fetch_add(1, Ordering::Relaxed);
                                    fanout_bytes.fetch_add(len, Ordering::Relaxed);
                                }
                            }
                        }

                        for client in clients_guard.values() {
                            match &client.transport {
                                ClientTransport::LanUdp(target) => {
                                    if let Ok(n) = fanout_udp.send_to(&udp_bytes, target).await {
                                        fanout_pkts.fetch_add(1, Ordering::Relaxed);
                                        fanout_bytes.fetch_add(n as u64, Ordering::Relaxed);
                                    }
                                }
                                ClientTransport::StreamTcp(tx) => {
                                    let bytes = tcp_bytes_cache
                                        .get_or_insert_with(|| frame.to_tcp_framed_bytes())
                                        .clone();
                                    let len = bytes.len() as u64;
                                    if tx.try_send(bytes).is_ok() {
                                        fanout_pkts.fetch_add(1, Ordering::Relaxed);
                                        fanout_bytes.fetch_add(len, Ordering::Relaxed);
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    });

    // Periodic telemetry logger.
    let stats_state = state.clone();
    let stats_pkts = packets_sent.clone();
    let stats_bytes = bytes_sent.clone();
    let stats_relay_clients = relay_uplink.as_ref().map(|r| r.client_count.clone());
    tokio::spawn(async move {
        let mut ticker = tokio::time::interval(Duration::from_secs(5));
        let mut last_pkts = 0u64;
        let mut last_bytes = 0u64;
        loop {
            ticker.tick().await;
            let local_count = stats_state.clients.read().await.len();
            let relay_count = stats_relay_clients
                .as_ref()
                .map(|c| c.load(Ordering::Relaxed))
                .unwrap_or(0);
            let total_count = local_count + relay_count;
            let cur_pkts = stats_pkts.load(Ordering::Relaxed);
            let cur_bytes = stats_bytes.load(Ordering::Relaxed);
            let delta_pkts = cur_pkts - last_pkts;
            let delta_bytes = cur_bytes - last_bytes;
            last_pkts = cur_pkts;
            last_bytes = cur_bytes;
            if total_count > 0 || delta_pkts > 0 {
                let kbps = (delta_bytes as f64 * 8.0) / 5000.0;
                info!(
                    local_clients = local_count,
                    relay_clients = relay_count,
                    pkts_5s = delta_pkts,
                    kbps = format!("{kbps:.1}"),
                    "E2EE Opus streaming stats"
                );
            }
        }
    });

    loop {
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {
                info!("Shutting down AudioShare PC CLI");
                break;
            }
            accept_res = tcp_listener.accept() => {
                match accept_res {
                    Ok((stream, peer_addr)) => {
                        let client_id = next_client_id.fetch_add(1, Ordering::Relaxed);
                        let state = state.clone();
                        tokio::spawn(async move {
                            if let Err(err) = handle_client(client_id, stream, peer_addr, state.clone()).await {
                                warn!(client_id, %peer_addr, error = %err, "Client session ended with error");
                            }
                            if let Some(removed) = state.clients.write().await.remove(&client_id) {
                                info!(client_id, device = %removed.device_name, "Client disconnected");
                            }
                        });
                    }
                    Err(err) => warn!(error = %err, "TCP accept error"),
                }
            }
        }
    }

    drop(capture);
    Ok(())
}

async fn handle_client(
    client_id: u64,
    stream: TcpStream,
    peer_addr: SocketAddr,
    state: Arc<HostState>,
) -> Result<(), Box<dyn std::error::Error + Send + Sync>> {
    let _ = stream.set_nodelay(true);
    let (reader, mut writer) = stream.into_split();
    let mut lines = BufReader::new(reader).lines();

    // 1. Receive Hello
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
        other => return Err(format!("expected Hello, got {other:?}").into()),
    };

    // 2. Send Welcome with active stream spec
    let current_spec = *state.spec.read().await;
    let welcome = ControlMessage::Welcome {
        host_device_id: state.identity.fingerprint(),
        host_name: std::env::var("COMPUTERNAME").unwrap_or_else(|_| "Windows-PC".into()),
        stream_id: state.stream_id,
        spec: current_spec,
    };
    write_json_line(&mut writer, &welcome).await?;

    // 3. Receive client X25519 KeyExchange (and optional StreamConfig before entering binary stream)
    let Some(second_line) = lines.next_line().await? else {
        return Ok(());
    };
    let kex_msg: ControlMessage = serde_json::from_str(&second_line)?;
    let client_x25519_pub = match kex_msg {
        ControlMessage::KeyExchange { x25519_pub_b64, .. } => x25519_pub_b64,
        other => return Err(format!("expected KeyExchange, got {other:?}").into()),
    };

    // 4. Derive wrap key & send encrypted RoomAudioKey back to client
    let host_kex = KeyExchangeSession::generate();
    let wrap_key = host_kex.derive_wrap_key_from_b64(&client_x25519_pub)?;
    let wrapped_room_key = state.room_key.wrap_for_peer_b64(&wrap_key)?;
    let kex_reply = ControlMessage::KeyExchange {
        x25519_pub_b64: host_kex.public_key_b64(),
        encrypted_room_key_b64: Some(wrapped_room_key),
        key_id: state.room_key.key_id(),
    };
    write_json_line(&mut writer, &kex_reply).await?;

    // 5. Optional preset negotiation right before streaming begins.
    if let Ok(Ok(Some(line))) =
        tokio::time::timeout(Duration::from_millis(2000), lines.next_line()).await
    {
        if let Ok(ControlMessage::StreamConfig { preset, spec }) =
            serde_json::from_str::<ControlMessage>(&line)
        {
            let new_spec = spec.sanitized();
            *state.spec.write().await = new_spec;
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

    if let Some(udp_port) = udp_listen_port {
        let udp_target = SocketAddr::new(peer_addr.ip(), udp_port);
        info!(client_id, device = %device_name, %udp_target, "Client authenticated (E2EE LAN UDP)");
        state.clients.write().await.insert(
            client_id,
            ConnectedClient {
                device_name,
                transport: ClientTransport::LanUdp(udp_target),
            },
        );

        while let Some(line) = lines.next_line().await? {
            if let Ok(msg) = serde_json::from_str::<ControlMessage>(&line) {
                match msg {
                    ControlMessage::Heartbeat { client_time_ms, lost_packets, jitter_ms, .. } => {
                        state.feedback.report(lost_packets, jitter_ms, state.spec.read().await.frame_duration_ms);
                        write_json_line(
                            &mut writer,
                            &ControlMessage::HeartbeatAck {
                                client_time_ms,
                                host_time_ms: now_ms(),
                            },
                        )
                        .await?;
                    }
                    ControlMessage::StreamConfig { preset, spec } => {
                        let new_spec = spec.sanitized();
                        *state.spec.write().await = new_spec;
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
                    _ => {}
                }
            }
        }
    } else {
        let (tcp_tx, mut tcp_rx) = mpsc::channel::<Vec<u8>>(128);
        info!(client_id, device = %device_name, %peer_addr, "Client authenticated (E2EE USB/TCP)");
        state.clients.write().await.insert(
            client_id,
            ConnectedClient {
                device_name,
                transport: ClientTransport::StreamTcp(tcp_tx),
            },
        );

        while let Some(frame_bytes) = tcp_rx.recv().await {
            if writer.write_all(&frame_bytes).await.is_err() {
                break;
            }
        }
    }

    Ok(())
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

fn print_connection_banner(
    port: u16,
    source_desc: &str,
    spec: AudioStreamSpec,
    host_fp: &str,
    room_fp: &str,
    adb_enabled: bool,
    relay_info: Option<(&str, &str)>,
) {
    println!("\n=== AudioShare PC 服务端已启动 (M3: 三通道全通 + E2EE Opus) ===");
    println!("  音频源: {source_desc}");
    println!(
        "  编码档位: {:?} | {} Hz | {}ms 帧 | {} kbps | FEC={}",
        spec.codec, spec.sample_rate, spec.frame_duration_ms, spec.bitrate_kbps, spec.fec
    );
    println!("  安全加密: X25519 + ChaCha20-Poly1305 (Host={host_fp} | Key={room_fp})");
    println!(
        "  ① USB 自动隧道: {}",
        if adb_enabled {
            "已开启（插入手机自动执行 adb reverse）"
        } else {
            "未启用（未检测到 adb 或已通过 --no-adb 关闭）"
        }
    );
    if let Ok(ifaces) = local_ip_address::list_afinet_netifas() {
        for (name, ip) in ifaces {
            if ip.is_ipv4() && !ip.is_loopback() {
                println!("  ② Wi-Fi/局域网地址: {ip}:{port}  ({name})");
            }
        }
    }
    match relay_info {
        Some((url, room)) => {
            println!("  ③ 公网中继: {url}  |  房间号: {room}");
        }
        None => {
            println!("  ③ 公网中继: 未配置（可传 --relay wss://... --room CODE --relay-key KEY）");
        }
    }
    println!("  按应用采集: audioshare-pc-cli.exe --list-apps  然后  --pid <PID>");
    println!("  按 Ctrl+C 停止推流\n");
}
