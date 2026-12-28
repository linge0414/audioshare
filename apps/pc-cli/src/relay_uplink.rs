use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::Arc;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use audioshare_crypto::KeyExchangeSession;
use audioshare_protocol::{
    ControlMessage, RelayControlEnvelope, RelayEvent, RELAY_BINARY_AUDIO_TAG,
};
use futures_util::{SinkExt, StreamExt};
use tokio::sync::mpsc;
use tokio_tungstenite::connect_async_with_config;
use tokio_tungstenite::tungstenite::Message;
use tracing::{info, warn};

use crate::HostState;

pub struct RelayConfig {
    pub url: String,
    pub room: String,
    pub access_key: Option<String>,
}

pub struct RelayUplink {
    pub audio_tx: mpsc::Sender<Vec<u8>>,
    pub client_count: Arc<AtomicUsize>,
}

/// Spawns a resilient outbound WSS/WS uplink to the self-hosted AudioShare Relay Server.
/// Automatically reconnects on network hiccups and handles per-client E2EE key exchange.
pub fn spawn_relay_uplink(cfg: RelayConfig, state: Arc<HostState>) -> RelayUplink {
    let (audio_tx, mut audio_rx) = mpsc::channel::<Vec<u8>>(128);
    let client_count = Arc::new(AtomicUsize::new(0));
    let task_client_count = client_count.clone();

    tokio::spawn(async move {
        let mut backoff_secs = 2u64;

        loop {
            let ws_url = build_host_ws_url(&cfg);
            info!(room = %cfg.room, url = %cfg.url, "正在连接公网中继服务器...");

            match connect_async_with_config(&ws_url, None, true).await {
                Ok((ws_stream, _)) => {
                    backoff_secs = 2;
                    info!(room = %cfg.room, "已连接到公网中继服务器 (Host Online)");

                    let (mut ws_sink, mut ws_stream) = ws_stream.split();
                    let (ctrl_tx, mut ctrl_rx) = mpsc::channel::<Message>(64);

                    // Drain any stale queued audio frames from while disconnected.
                    while audio_rx.try_recv().is_ok() {}

                    let mut ping_ticker = tokio::time::interval(Duration::from_secs(25));

                    loop {
                        tokio::select! {
                            _ = ping_ticker.tick() => {
                                if ws_sink.send(Message::Ping(Vec::new())).await.is_err() {
                                    break;
                                }
                            }
                            Some(ctrl_msg) = ctrl_rx.recv() => {
                                if ws_sink.send(ctrl_msg).await.is_err() {
                                    break;
                                }
                            }
                            Some(frame_bytes) = audio_rx.recv() => {
                                if task_client_count.load(Ordering::Relaxed) == 0 {
                                    continue;
                                }
                                let mut tagged = Vec::with_capacity(1 + frame_bytes.len());
                                tagged.push(RELAY_BINARY_AUDIO_TAG);
                                tagged.extend_from_slice(&frame_bytes);
                                if ws_sink.send(Message::Binary(tagged)).await.is_err() {
                                    break;
                                }
                            }
                            maybe_in = ws_stream.next() => {
                                match maybe_in {
                                    Some(Ok(Message::Text(text))) => {
                                        handle_relay_text(
                                            &text,
                                            &state,
                                            &task_client_count,
                                            &ctrl_tx,
                                        ).await;
                                    }
                                    Some(Ok(Message::Ping(p))) => {
                                        let _ = ctrl_tx.try_send(Message::Pong(p));
                                    }
                                    Some(Ok(Message::Close(_))) | None => break,
                                    Some(Err(err)) => {
                                        warn!(error = %err, "中继连接读取错误");
                                        break;
                                    }
                                    _ => {}
                                }
                            }
                        }
                    }

                    task_client_count.store(0, Ordering::Relaxed);
                    warn!("与公网中继服务器断开，{}秒后自动重连...", backoff_secs);
                }
                Err(err) => {
                    warn!(error = %err, "连接公网中继失败，{}秒后重试...", backoff_secs);
                }
            }

            tokio::time::sleep(Duration::from_secs(backoff_secs)).await;
            backoff_secs = (backoff_secs * 2).min(15);
        }
    });

    RelayUplink {
        audio_tx,
        client_count,
    }
}

async fn handle_relay_text(
    text: &str,
    state: &Arc<HostState>,
    client_count: &Arc<AtomicUsize>,
    ctrl_tx: &mpsc::Sender<Message>,
) {
    // 1. Check if it is a server lifecycle RelayEvent.
    if let Ok(event) = serde_json::from_str::<RelayEvent>(text) {
        match event {
            RelayEvent::Joined {
                client_count: c, ..
            } => {
                client_count.store(c, Ordering::Relaxed);
            }
            RelayEvent::ClientJoined {
                client_id,
                client_count: c,
            } => {
                client_count.store(c, Ordering::Relaxed);
                info!(client_id = %client_id, relay_clients = c, "手机已加入公网中继房间");
            }
            RelayEvent::ClientLeft {
                client_id,
                client_count: c,
            } => {
                client_count.store(c, Ordering::Relaxed);
                info!(client_id = %client_id, relay_clients = c, "手机已离开公网中继房间");
            }
            RelayEvent::Error { message } => {
                warn!(message = %message, "中继服务器返回错误");
            }
            _ => {}
        }
        return;
    }

    // 2. Otherwise handle directed RelayControlEnvelope from a client.
    let Ok(env) = serde_json::from_str::<RelayControlEnvelope>(text) else {
        return;
    };
    let peer_id = env.from;

    let reply_payload: Option<ControlMessage> = match env.payload {
        ControlMessage::Hello { device_name, .. } => {
            info!(peer_id = %peer_id, device = %device_name, "公网中继客户端握手 (Hello)");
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
            match host_kex
                .derive_wrap_key_from_b64(&x25519_pub_b64)
                .and_then(|wrap_key| state.room_key.wrap_for_peer_b64(&wrap_key))
            {
                Ok(wrapped) => {
                    info!(peer_id = %peer_id, "公网中继客户端完成 E2EE 密钥协商");
                    Some(ControlMessage::KeyExchange {
                        x25519_pub_b64: host_kex.public_key_b64(),
                        encrypted_room_key_b64: Some(wrapped),
                        key_id: state.room_key.key_id(),
                    })
                }
                Err(err) => {
                    warn!(peer_id = %peer_id, error = %err, "公网中继密钥协商失败");
                    None
                }
            }
        }
        ControlMessage::StreamConfig { preset, spec } => {
            let new_spec = spec.sanitized();
            *state.spec.write().await = new_spec;
            let _ = state.preset_tx.send(new_spec).await;
            Some(ControlMessage::StreamConfig {
                preset,
                spec: new_spec,
            })
        }
        ControlMessage::Heartbeat { client_time_ms, lost_packets, jitter_ms, .. } => {
            state.feedback.report(lost_packets, jitter_ms, state.spec.read().await.frame_duration_ms);
            let host_time_ms = SystemTime::now()
                .duration_since(UNIX_EPOCH)
                .map(|d| d.as_millis() as u64)
                .unwrap_or(0);
            Some(ControlMessage::HeartbeatAck {
                client_time_ms,
                host_time_ms,
            })
        }
        _ => None,
    };

    if let Some(payload) = reply_payload {
        let out_env = RelayControlEnvelope {
            to: peer_id,
            from: "host".into(),
            payload,
        };
        if let Ok(json) = serde_json::to_string(&out_env) {
            let _ = ctrl_tx.try_send(Message::Text(json));
        }
    }
}

fn build_host_ws_url(cfg: &RelayConfig) -> String {
    let base = cfg.url.trim_end_matches('/');
    let sep = if base.contains('?') { '&' } else { '?' };
    let mut url = format!("{base}{sep}room={}&role=host", cfg.room);
    if let Some(key) = &cfg.access_key {
        if !key.trim().is_empty() {
            url.push_str("&token=");
            url.push_str(key.trim());
        }
    }
    url
}
