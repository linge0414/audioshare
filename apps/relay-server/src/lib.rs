use std::collections::HashMap;
use std::net::SocketAddr;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Arc;

use audioshare_protocol::{
    RelayControlEnvelope, RelayEvent, RELAY_BINARY_AUDIO_TAG, RELAY_BINARY_MIC_TAG,
};
use axum::extract::ws::{Message, WebSocket, WebSocketUpgrade};
use axum::extract::{ConnectInfo, Query, Request, State};
use axum::http::{HeaderMap, StatusCode};
use axum::response::{IntoResponse, Json};
use axum::routing::get;
use axum::Router;
use futures_util::{SinkExt, StreamExt};
use serde::{Deserialize, Serialize};
use tokio::sync::{mpsc, Notify, RwLock};
use tracing::{debug, info, warn};

const CHANNEL_CAPACITY: usize = 128;
pub const MAX_ROOMS: usize = 100;
pub const MAX_CLIENTS_PER_ROOM: usize = 16;
pub const MAX_CONNS_PER_IP: usize = 20;
pub const MAX_AUDIO_FRAME_BYTES: usize = 16 * 1024;
pub const MAX_CONTROL_TEXT_BYTES: usize = 8 * 1024;

#[derive(Clone)]
struct Peer {
    control: mpsc::Sender<Message>,
    audio: mpsc::Sender<Message>,
    stop: Arc<Notify>,
}

impl Peer {
    fn send_control(&self, message: Message) {
        if self.control.try_send(message).is_err() {
            warn!("Closing stalled relay peer after control queue failure");
            self.stop.notify_one();
        }
    }
}

#[derive(Default)]
struct Room {
    host: Option<Peer>,
    clients: HashMap<String, Peer>,
}

impl Room {
    fn owns_host(&self, peer: &Peer) -> bool {
        self.host
            .as_ref()
            .is_some_and(|h| h.control.same_channel(&peer.control))
    }
}

pub struct RelayState {
    access_key: Option<String>,
    rooms: RwLock<HashMap<String, Room>>,
    ip_conns: RwLock<HashMap<String, usize>>,
    next_peer_id: AtomicU64,
}

impl RelayState {
    pub fn new(access_key: Option<String>) -> Arc<Self> {
        let normalized = access_key.filter(|k| !k.trim().is_empty());
        Arc::new(Self {
            access_key: normalized,
            rooms: RwLock::new(HashMap::new()),
            ip_conns: RwLock::new(HashMap::new()),
            next_peer_id: AtomicU64::new(1),
        })
    }

    async fn try_acquire_ip(&self, ip: &str) -> bool {
        let mut map = self.ip_conns.write().await;
        let cnt = map.entry(ip.to_string()).or_insert(0);
        if *cnt >= MAX_CONNS_PER_IP {
            return false;
        }
        *cnt += 1;
        true
    }

    async fn release_ip(&self, ip: &str) {
        let mut map = self.ip_conns.write().await;
        if let Some(cnt) = map.get_mut(ip) {
            if *cnt <= 1 {
                map.remove(ip);
            } else {
                *cnt -= 1;
            }
        }
    }

    fn verify_access_key(&self, query_token: Option<&str>, headers: &HeaderMap) -> bool {
        let Some(expected) = &self.access_key else {
            return true;
        };

        let header_token = headers
            .get(axum::http::header::AUTHORIZATION)
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.strip_prefix("Bearer "));

        let provided = header_token.or(query_token).unwrap_or("");
        constant_time_eq(expected.as_bytes(), provided.as_bytes())
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

#[derive(Debug, Deserialize)]
struct WsQuery {
    room: String,
    #[serde(default = "default_role")]
    role: String,
    token: Option<String>,
}

fn default_role() -> String {
    "client".to_string()
}

#[derive(Serialize)]
struct HealthResponse {
    status: &'static str,
    rooms: usize,
    clients: usize,
    auth_enabled: bool,
}

pub fn build_router(state: Arc<RelayState>) -> Router {
    Router::new()
        .route("/health", get(health_handler))
        .route("/ws", get(ws_handler))
        .with_state(state)
}

async fn health_handler(State(state): State<Arc<RelayState>>) -> Json<HealthResponse> {
    let rooms = state.rooms.read().await;
    let client_count: usize = rooms.values().map(|r| r.clients.len()).sum();
    Json(HealthResponse {
        status: "ok",
        rooms: rooms.len(),
        clients: client_count,
        auth_enabled: state.access_key.is_some(),
    })
}

fn extract_client_ip(headers: &HeaderMap, req_addr: Option<SocketAddr>) -> String {
    if let Some(v) = headers.get("x-real-ip").and_then(|v| v.to_str().ok()) {
        let trimmed = v.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    if let Some(v) = headers
        .get("x-forwarded-for")
        .and_then(|v| v.to_str().ok())
    {
        if let Some(first) = v.split(',').next().map(str::trim) {
            if !first.is_empty() {
                return first.to_string();
            }
        }
    }
    req_addr
        .map(|a| a.ip().to_string())
        .unwrap_or_else(|| "direct".to_string())
}

async fn ws_handler(
    ws: WebSocketUpgrade,
    Query(query): Query<WsQuery>,
    headers: HeaderMap,
    State(state): State<Arc<RelayState>>,
    req: Request,
) -> impl IntoResponse {
    if !state.verify_access_key(query.token.as_deref(), &headers) {
        warn!(room = %query.room, "Rejected unauthorized relay connection");
        return (StatusCode::UNAUTHORIZED, "Invalid or missing access key").into_response();
    }

    let room_id = query.room.trim().to_string();
    if room_id.is_empty() || room_id.len() > 64 {
        return (StatusCode::BAD_REQUEST, "Invalid room id").into_response();
    }

    let is_host = query.role.eq_ignore_ascii_case("host");
    let peer_addr = req.extensions().get::<ConnectInfo<SocketAddr>>().map(|c| c.0);
    let client_ip = extract_client_ip(&headers, peer_addr);

    if !state.try_acquire_ip(&client_ip).await {
        warn!(ip = %client_ip, "Rejected relay connection: per-IP limit exceeded");
        return (StatusCode::TOO_MANY_REQUESTS, "Too many connections from this IP").into_response();
    }

    {
        let rooms = state.rooms.read().await;
        if let Some(room) = rooms.get(&room_id) {
            if !is_host && room.clients.len() >= MAX_CLIENTS_PER_ROOM {
                drop(rooms);
                state.release_ip(&client_ip).await;
                return (StatusCode::TOO_MANY_REQUESTS, "Room client limit reached").into_response();
            }
        } else if rooms.len() >= MAX_ROOMS {
            drop(rooms);
            state.release_ip(&client_ip).await;
            return (StatusCode::SERVICE_UNAVAILABLE, "Relay room capacity reached").into_response();
        }
    }

    let state_for_sock = state.clone();
    ws.max_message_size(MAX_AUDIO_FRAME_BYTES)
        .on_upgrade(move |socket| async move {
            handle_socket(socket, state_for_sock.clone(), room_id, is_host).await;
            state_for_sock.release_ip(&client_ip).await;
        })
        .into_response()
}

async fn handle_socket(socket: WebSocket, state: Arc<RelayState>, room_id: String, is_host: bool) {
    let (mut ws_sink, mut ws_stream) = socket.split();
    let (control, mut out_rx) = mpsc::channel(32);
    let (audio, mut audio_rx) = mpsc::channel(CHANNEL_CAPACITY);
    let out_tx = Peer {
        control,
        audio,
        stop: Arc::new(Notify::new()),
    };

    let peer_id = if is_host {
        "host".to_string()
    } else {
        format!("c{}", state.next_peer_id.fetch_add(1, Ordering::Relaxed))
    };

    // Register peer into room.
    let (host_online, client_count) = {
        let mut rooms = state.rooms.write().await;
        let room = rooms.entry(room_id.clone()).or_default();
        if is_host {
            if let Some(old) = room.host.replace(out_tx.clone()) {
                old.stop.notify_one();
                // Existing clients need a new handshake with the replacement host.
                if let Ok(text) = serde_json::to_string(&RelayEvent::HostOffline) {
                    for tx in room.clients.values() {
                        tx.send_control(Message::Text(text.clone()));
                    }
                }
            }
            // Notify existing clients that host came online.
            if let Ok(text) = serde_json::to_string(&RelayEvent::HostOnline) {
                for tx in room.clients.values() {
                    tx.send_control(Message::Text(text.clone()));
                }
            }
            info!(room = %room_id, clients = room.clients.len(), "Host joined relay room");
        } else {
            room.clients.insert(peer_id.clone(), out_tx.clone());
            let count = room.clients.len();
            if let Some(host_tx) = &room.host {
                if let Ok(text) = serde_json::to_string(&RelayEvent::ClientJoined {
                    client_id: peer_id.clone(),
                    client_count: count,
                }) {
                    host_tx.send_control(Message::Text(text));
                }
            }
            info!(room = %room_id, client_id = %peer_id, clients = count, "Client joined relay room");
        }
        (room.host.is_some(), room.clients.len())
    };

    // Send Joined event to self.
    if let Ok(joined_json) = serde_json::to_string(&RelayEvent::Joined {
        room: room_id.clone(),
        role: if is_host {
            "host".into()
        } else {
            "client".into()
        },
        peer_id: peer_id.clone(),
        host_online,
        client_count,
    }) {
        out_tx.send_control(Message::Text(joined_json));
    }

    // Outbound writer task.
    let mut writer_task = tokio::spawn(async move {
        loop {
            let msg = tokio::select! {
                biased;
                Some(msg) = out_rx.recv() => msg,
                Some(msg) = audio_rx.recv() => msg,
                else => break,
            };
            if ws_sink.send(msg).await.is_err() {
                break;
            }
        }
    });

    // Inbound reader & router loop.
    loop {
        let msg = tokio::select! {
            biased;
            _ = out_tx.stop.notified() => break,
            _ = &mut writer_task => break,
            item = ws_stream.next() => match item { Some(Ok(msg)) => msg, _ => break },
        };
        match msg {
            Message::Binary(data) => {
                if data.len() > MAX_AUDIO_FRAME_BYTES {
                    continue;
                }
                let tag = data.first().copied();
                // Host -> Clients: fan-out encrypted downlink audio frames (tag = 0x01).
                if is_host && tag == Some(RELAY_BINARY_AUDIO_TAG) {
                    let rooms = state.rooms.read().await;
                    if let Some(room) = rooms.get(&room_id) {
                        if !room.owns_host(&out_tx) {
                            break;
                        }
                        for client_tx in room.clients.values() {
                            // Drop on backpressure so one slow mobile client never stalls others.
                            let _ = client_tx.audio.try_send(Message::Binary(data.clone()));
                        }
                    }
                } else if !is_host && tag == Some(RELAY_BINARY_MIC_TAG) {
                    // Client -> Host: forward encrypted reverse-mic uplink frame (tag = 0x02).
                    let rooms = state.rooms.read().await;
                    if let Some(room) = rooms.get(&room_id) {
                        if let Some(host_tx) = &room.host {
                            let _ = host_tx.audio.try_send(Message::Binary(data));
                        }
                    }
                }
            }
            Message::Text(text) => {
                if text.len() > MAX_CONTROL_TEXT_BYTES {
                    debug!(peer_id = %peer_id, len = text.len(), "Ignored oversized control frame");
                    continue;
                }
                // Directed control / X25519 KeyExchange / reserved P2P signaling envelope.
                match serde_json::from_str::<RelayControlEnvelope>(&text) {
                    Ok(mut env) => {
                        env.from = peer_id.clone();
                        let Ok(forwarded) = serde_json::to_string(&env) else {
                            continue;
                        };
                        let rooms = state.rooms.read().await;
                        if let Some(room) = rooms.get(&room_id) {
                            if is_host {
                                if !room.owns_host(&out_tx) {
                                    break;
                                }
                                if let Some(target_tx) = room.clients.get(&env.to) {
                                    target_tx.send_control(Message::Text(forwarded));
                                }
                            } else if env.to == "host" {
                                if let Some(host_tx) = &room.host {
                                    host_tx.send_control(Message::Text(forwarded));
                                }
                            }
                        }
                    }
                    Err(err) => {
                        debug!(peer_id = %peer_id, error = %err, "Ignored non-envelope text frame");
                    }
                }
            }
            Message::Ping(payload) => {
                out_tx.send_control(Message::Pong(payload));
            }
            Message::Close(_) => break,
            _ => {}
        }
    }

    writer_task.abort();

    // Cleanup on disconnect.
    let mut rooms = state.rooms.write().await;
    let should_remove = if let Some(room) = rooms.get_mut(&room_id) {
        if is_host {
            if !room.owns_host(&out_tx) {
                return;
            }
            room.host = None;
            if let Ok(text) = serde_json::to_string(&RelayEvent::HostOffline) {
                for tx in room.clients.values() {
                    tx.send_control(Message::Text(text.clone()));
                }
            }
            info!(room = %room_id, "Host left relay room");
        } else {
            room.clients.remove(&peer_id);
            let count = room.clients.len();
            if let Some(host_tx) = &room.host {
                if let Ok(text) = serde_json::to_string(&RelayEvent::ClientLeft {
                    client_id: peer_id.clone(),
                    client_count: count,
                }) {
                    host_tx.send_control(Message::Text(text));
                }
            }
            info!(room = %room_id, client_id = %peer_id, clients = count, "Client left relay room");
        }
        room.host.is_none() && room.clients.is_empty()
    } else {
        false
    };

    if should_remove {
        rooms.remove(&room_id);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use audioshare_protocol::ControlMessage;
    use tokio::net::TcpListener;
    use tokio_tungstenite::connect_async;
    use tokio_tungstenite::tungstenite::Message as TMsg;

    #[tokio::test]
    async fn relay_enforces_access_key_and_fans_out_1_to_n_audio_and_signaling() {
        let state = RelayState::new(Some("secret-token-123".into()));
        let app = build_router(state);
        let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
        let addr = listener.local_addr().unwrap();

        tokio::spawn(async move {
            axum::serve(listener, app).await.unwrap();
        });

        // 1. Unauthorized connection must be rejected.
        let bad_url = format!("ws://{addr}/ws?room=OFFICE1&role=host&token=wrong");
        assert!(connect_async(bad_url).await.is_err());

        // 2. Host + 2 Clients connect with valid token.
        let host_url = format!("ws://{addr}/ws?room=OFFICE1&role=host&token=secret-token-123");
        let client_url = format!("ws://{addr}/ws?room=OFFICE1&role=client&token=secret-token-123");

        let (mut host_ws, _) = connect_async(&host_url).await.unwrap();
        let _host_joined = host_ws.next().await.unwrap().unwrap();

        let (mut c1_ws, _) = connect_async(&client_url).await.unwrap();
        let c1_joined_txt = c1_ws.next().await.unwrap().unwrap().into_text().unwrap();
        let c1_id = match serde_json::from_str::<RelayEvent>(&c1_joined_txt).unwrap() {
            RelayEvent::Joined {
                peer_id,
                host_online,
                ..
            } => {
                assert!(host_online);
                peer_id
            }
            other => panic!("unexpected event: {other:?}"),
        };

        let (mut c2_ws, _) = connect_async(&client_url).await.unwrap();
        let _c2_joined = c2_ws.next().await.unwrap().unwrap();

        // Drain host's two ClientJoined notifications.
        let _ = host_ws.next().await.unwrap().unwrap();
        let _ = host_ws.next().await.unwrap().unwrap();

        // 3. Client 1 sends directed signaling envelope to host.
        let env = RelayControlEnvelope {
            to: "host".into(),
            from: String::new(),
            payload: ControlMessage::Heartbeat {
                client_time_ms: 999,
                lost_packets: 0,
                jitter_ms: 10,
                rtt_ms: Some(25),
            },
        };
        c1_ws
            .send(TMsg::Text(serde_json::to_string(&env).unwrap()))
            .await
            .unwrap();

        let received_by_host = host_ws.next().await.unwrap().unwrap().into_text().unwrap();
        let parsed: RelayControlEnvelope = serde_json::from_str(&received_by_host).unwrap();
        assert_eq!(parsed.from, c1_id);

        // 4. Host uploads ONE encrypted binary audio frame -> both clients receive it!
        let audio_blob = vec![RELAY_BINARY_AUDIO_TAG, 1, 2, 3, 4, 5, 6];
        host_ws
            .send(TMsg::Binary(audio_blob.clone()))
            .await
            .unwrap();

        let c1_bin = c1_ws.next().await.unwrap().unwrap().into_data();
        let c2_bin = c2_ws.next().await.unwrap().unwrap().into_data();
        assert_eq!(c1_bin, audio_blob);
        assert_eq!(c2_bin, audio_blob);

        // 5. Client 1 sends encrypted reverse-mic binary frame (tag 0x02) -> Host receives it!
        let mic_blob = vec![RELAY_BINARY_MIC_TAG, 9, 8, 7, 6, 5];
        c1_ws.send(TMsg::Binary(mic_blob.clone())).await.unwrap();
        let host_mic = host_ws.next().await.unwrap().unwrap().into_data();
        assert_eq!(host_mic, mic_blob);

        let (mut replacement, _) = connect_async(&host_url).await.unwrap();
        replacement.next().await.unwrap().unwrap();
        let _ = tokio::time::timeout(std::time::Duration::from_secs(2), host_ws.next())
            .await
            .expect("old host must be disconnected");
        c1_ws
            .send(TMsg::Text(serde_json::to_string(&env).unwrap()))
            .await
            .unwrap();
        let routed = tokio::time::timeout(std::time::Duration::from_secs(2), replacement.next())
            .await
            .unwrap()
            .unwrap()
            .unwrap()
            .into_text()
            .unwrap();
        assert_eq!(
            serde_json::from_str::<RelayControlEnvelope>(&routed)
                .unwrap()
                .from,
            c1_id
        );
    }

    #[tokio::test]
    async fn full_audio_queue_does_not_block_control() {
        let (audio, _rx) = mpsc::channel(1);
        let (control, mut messages) = mpsc::channel(1);
        let peer = Peer {
            audio,
            control,
            stop: Arc::new(Notify::new()),
        };
        peer.audio.try_send(Message::Binary(vec![1])).unwrap();
        peer.send_control(Message::Text("hello".into()));
        assert!(matches!(messages.try_recv(), Ok(Message::Text(_))));
    }

    #[tokio::test]
    async fn enforces_per_ip_connection_limit() {
        let state = RelayState::new(None);
        for _ in 0..MAX_CONNS_PER_IP {
            assert!(state.try_acquire_ip("1.2.3.4").await);
        }
        assert!(!state.try_acquire_ip("1.2.3.4").await);
        assert!(state.try_acquire_ip("5.6.7.8").await);
        state.release_ip("1.2.3.4").await;
        assert!(state.try_acquire_ip("1.2.3.4").await);
    }
}
