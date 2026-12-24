use audioshare_crypto::{KeyExchangeSession, RoomAudioKey};
use audioshare_protocol::{AudioPreset, RELAY_BINARY_MIC_TAG};
use std::net::{SocketAddr, UdpSocket};
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::mpsc::{RecvTimeoutError, SyncSender};
use std::sync::{Arc, Mutex};
use std::time::Instant;
use std::time::{Duration, SystemTime, UNIX_EPOCH};

use audioshare_win_audio::{parse_mic_packet, start_mic_output};
use serde::Serialize;

#[derive(Debug, Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct MicStatusDto {
    pub running: bool,
    pub port: u16,
    pub device_name: String,
    pub active: bool,
    pub muted: bool,
    pub level: u8, // 0..100
    pub packets_received: u64,
    pub sender_addr: String,
}

pub type SharedMicSink = Arc<Mutex<Option<std::sync::mpsc::SyncSender<(String, Vec<u8>)>>>>;

pub fn new_shared_mic_sink() -> SharedMicSink {
    Arc::new(Mutex::new(None))
}

const FRAME: Duration = Duration::from_millis(20);
const IDLE: Duration = Duration::from_millis(500);
type Frame = (String, Vec<u8>);

// Independent LAN sessions use the same key wrapping and encrypted mic format as relay.
fn lan_loop(sock: UdpSocket, tx: SyncSender<Frame>, stop: Arc<AtomicBool>) {
    let mut cached = None::<(SocketAddr, String, String)>;
    let mut peer: Option<(SocketAddr, RoomAudioKey, Instant)> = None;
    let mut buf = [0u8; 1500];
    while !stop.load(Ordering::Acquire) {
        let (n, addr) = match sock.recv_from(&mut buf) {
            Ok(pair) => pair,
            Err(e)
                if matches!(
                    e.kind(),
                    std::io::ErrorKind::ConnectionReset
                        | std::io::ErrorKind::WouldBlock
                        | std::io::ErrorKind::TimedOut
                ) =>
            {
                continue
            }
            Err(_) => {
                stop.store(true, Ordering::Release);
                break;
            }
        };
        let data = &buf[..n];
        if let Some(pubkey) = data.strip_prefix(b"ASMK1") {
            if pubkey.len() != 44
                || peer
                    .as_ref()
                    .is_some_and(|(a, _, t)| *a != addr && t.elapsed() < IDLE)
            {
                continue;
            }
            let Ok(client) = std::str::from_utf8(pubkey) else {
                continue;
            };
            if let Some((from, public, reply)) = &cached {
                if *from == addr && public == client {
                    let _ = sock.send_to(reply.as_bytes(), addr);
                    continue;
                }
            }
            let kex = KeyExchangeSession::generate();
            let Ok(wrap) = kex.derive_wrap_key_from_b64(client) else {
                continue;
            };
            let key = RoomAudioKey::generate(1);
            let Ok(wrapped) = key.wrap_for_peer_b64(&wrap) else {
                continue;
            };
            let welcome = serde_json::json!({
                "pub": kex.public_key_b64(), "wrapped": wrapped, "spec": AudioPreset::Balanced.spec()
            });
            let reply = welcome.to_string();
            if sock.send_to(reply.as_bytes(), addr).is_ok() {
                cached = Some((addr, client.to_owned(), reply));
                peer = Some((addr, key, Instant::now()));
            }
            continue;
        }
        let Some((client, key, last)) = peer.as_mut() else {
            continue;
        };
        if *client != addr || data.first() != Some(&RELAY_BINARY_MIC_TAG) {
            continue;
        }
        if let Ok(raw) = key.open_mic_packet(&data[1..]) {
            *last = Instant::now();
            let _ = tx.try_send((format!("LAN E2EE {addr}"), raw));
        }
    }
}

#[derive(Default)]
struct Playout {
    next: Option<u32>,
    due: Option<Instant>,
    last: Option<Instant>,
    pending: std::collections::HashMap<u32, Vec<u8>>,
}

impl Playout {
    // Sequence starts at a random offset on each phone. Lock to the active
    // sequence window until idle, including during P2P <-> relay handoffs.
    fn accept(&mut self, raw: Vec<u8>, now: Instant) -> bool {
        if raw.len() != 972 || &raw[..6] != b"ASMIC1" || raw[11] != 24 {
            return false;
        }
        let seq = u32::from_be_bytes(raw[7..11].try_into().unwrap());
        if self.last.is_some_and(|t| now.duration_since(t) >= IDLE) {
            *self = Self::default();
        }
        let head = *self.next.get_or_insert(seq);
        let delta = seq.wrapping_sub(head);
        if delta > 64 || self.pending.contains_key(&seq) {
            return false;
        }
        self.last = Some(now);
        if raw[6] & 1 != 0 {
            self.pending.clear();
            self.next = Some(seq.wrapping_add(1));
            self.due = None;
            return true;
        }
        if delta >= 8 {
            self.pending.clear();
            self.next = Some(seq);
            self.due = None;
        }
        self.due.get_or_insert(now + FRAME * 2);
        self.pending.insert(seq, raw);
        true
    }

    fn pop(&mut self, now: Instant) -> Option<Vec<u8>> {
        let due = self.due?;
        if now < due {
            return None;
        }
        let seq = self.next?;
        self.next = Some(seq.wrapping_add(1));
        let frame = self.pending.remove(&seq);
        self.due = if self.pending.is_empty() {
            None
        } else {
            Some((due + FRAME).max(now))
        };
        // Output device supplies silence for a missing frame.
        frame
    }
}

pub struct MicReceiverHandle {
    port: u16,
    device_name: String,
    stop: Arc<AtomicBool>,
    muted: Arc<AtomicBool>,
    level: Arc<AtomicU8>,
    packets_received: Arc<AtomicU64>,
    last_packet_ms: Arc<AtomicU64>,
    sender_addr: Arc<Mutex<String>>,
    sink: SharedMicSink,
    threads: Mutex<Vec<std::thread::JoinHandle<()>>>,
}

impl MicReceiverHandle {
    pub fn start(
        port: u16,
        device_index: Option<usize>,
        sink: SharedMicSink,
    ) -> Result<Self, String> {
        let sock = UdpSocket::bind(format!("0.0.0.0:{port}"))
            .map_err(|e| format!("反向麦克风端口 {port} 绑定失败: {e}"))?;
        sock.set_read_timeout(Some(FRAME))
            .map_err(|e| e.to_string())?;

        let (init_tx, init_rx) = std::sync::mpsc::sync_channel::<Result<String, String>>(1);
        let (relay_tx, relay_rx) = std::sync::mpsc::sync_channel::<Frame>(8);
        let stop = Arc::new(AtomicBool::new(false));
        let muted = Arc::new(AtomicBool::new(false));
        let level = Arc::new(AtomicU8::new(0));
        let packets_received = Arc::new(AtomicU64::new(0));
        let last_packet_ms = Arc::new(AtomicU64::new(0));
        let sender_addr = Arc::new(Mutex::new(String::new()));

        let t_stop = stop.clone();
        let t_muted = muted.clone();
        let t_level = level.clone();
        let t_pkts = packets_received.clone();
        let t_last = last_packet_ms.clone();
        let t_addr = sender_addr.clone();

        // CPAL stays on its owner thread; LAN socket waits cannot delay relay/P2P.
        let audio = std::thread::spawn(move || {
            let output = match start_mic_output(device_index) {
                Ok(h) => {
                    let _ = init_tx.send(Ok(h.device_name.clone()));
                    h
                }
                Err(e) => {
                    let _ = init_tx.send(Err(e.to_string()));
                    return;
                }
            };

            let mut playout = Playout::default();
            while !t_stop.load(Ordering::Acquire) {
                let now = Instant::now();
                if let Some(raw) = playout.pop(now) {
                    if let Some(pkt) = parse_mic_packet(&raw) {
                        let power: f32 = pkt.samples_f32.iter().map(|s| s * s).sum();
                        let rms = (power / pkt.samples_f32.len() as f32).sqrt();
                        t_level.store((rms * 320.0).min(100.0) as u8, Ordering::Relaxed);
                        output.push_mono(&pkt.samples_f32, pkt.sample_rate);
                    }
                }
                let wait = playout
                    .due
                    .map_or(FRAME, |t| t.saturating_duration_since(Instant::now()));
                match relay_rx.recv_timeout(wait) {
                    Ok((label, raw)) => {
                        let muted = raw.get(6).is_some_and(|b| b & 1 != 0);
                        if !playout.accept(raw, Instant::now()) {
                            continue;
                        }
                        t_pkts.fetch_add(1, Ordering::Relaxed);
                        t_last.store(now_ms(), Ordering::Relaxed);
                        t_muted.store(muted, Ordering::Relaxed);
                        if let Ok(mut addr) = t_addr.lock() {
                            *addr = label;
                        }
                        if muted {
                            output.clear();
                            t_level.store(0, Ordering::Relaxed);
                        }
                    }
                    Err(RecvTimeoutError::Timeout) => {
                        if playout.pending.is_empty() {
                            t_level.store(0, Ordering::Relaxed);
                        }
                    }
                    Err(RecvTimeoutError::Disconnected) => break,
                }
            }
            drop(output);
        });

        let device_name = init_rx
            .recv()
            .map_err(|_| "反向麦克风音频线程意外退出".to_string())??;

        let lan_stop = stop.clone();
        let lan_tx = relay_tx.clone();
        let lan = std::thread::spawn(move || lan_loop(sock, lan_tx, lan_stop));
        if let Ok(mut g) = sink.lock() {
            *g = Some(relay_tx);
        }
        Ok(Self {
            threads: Mutex::new(vec![lan, audio]),
            port,
            device_name,
            stop,
            muted,
            level,
            packets_received,
            last_packet_ms,
            sender_addr,
            sink,
        })
    }

    pub fn snapshot(&self) -> MicStatusDto {
        let last = self.last_packet_ms.load(Ordering::Relaxed);
        let active = last > 0 && now_ms().saturating_sub(last) < 2500;
        let sender_addr = self
            .sender_addr
            .lock()
            .map(|s| s.clone())
            .unwrap_or_default();
        MicStatusDto {
            running: !self.stop.load(Ordering::Acquire),
            port: self.port,
            device_name: self.device_name.clone(),
            active,
            muted: self.muted.load(Ordering::Relaxed),
            level: if active {
                self.level.load(Ordering::Relaxed)
            } else {
                0
            },
            packets_received: self.packets_received.load(Ordering::Relaxed),
            sender_addr: if active { sender_addr } else { String::new() },
        }
    }

    pub fn stop(&self) {
        self.stop.store(true, Ordering::Release);
        if let Ok(mut g) = self.sink.lock() {
            *g = None;
        }
        if let Ok(mut threads) = self.threads.lock() {
            for worker in threads.drain(..) {
                let _ = worker.join();
            }
        }
    }
}

impl Drop for MicReceiverHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

pub fn idle_mic_status(port: u16) -> MicStatusDto {
    MicStatusDto {
        running: false,
        port,
        device_name: String::new(),
        active: false,
        muted: false,
        level: 0,
        packets_received: 0,
        sender_addr: String::new(),
    }
}

fn now_ms() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_millis() as u64
}

#[cfg(test)]
mod tests {
    use super::*;
    fn packet(seq: u32) -> Vec<u8> {
        let mut p = vec![0; 972];
        p[..6].copy_from_slice(b"ASMIC1");
        p[7..11].copy_from_slice(&seq.to_be_bytes());
        p[11] = 24;
        p
    }
    #[test]
    fn orders_and_deduplicates() {
        let mut q = Playout::default();
        let t = Instant::now();
        for i in [10, 12, 11] {
            assert!(q.accept(packet(i), t));
        }
        assert!(!q.accept(packet(11), t));
        assert!(q.pop(t + FRAME).is_none());
        for i in 0..3 {
            assert_eq!(q.pop(t + FRAME * (2 + i)), Some(packet(10 + i)));
        }
        assert!(!q.accept(packet(12), t + FRAME * 5));
    }
    #[test]
    fn wrap_mute_and_resume() {
        let mut q = Playout::default();
        let t = Instant::now();
        assert!(q.accept(packet(u32::MAX), t));
        let mut mute = packet(0);
        mute[6] = 1;
        assert!(q.accept(mute, t));
        assert!(q.pop(t + FRAME * 2).is_none());
        assert!(!q.accept(packet(900), t + FRAME * 3));
        assert!(q.accept(packet(900), t + IDLE));
    }
    #[test]
    fn encrypted_lan_roundtrip() {
        let bind = || UdpSocket::bind("127.0.0.1:0").unwrap();
        let server = bind();
        server.set_read_timeout(Some(FRAME)).unwrap();
        let addr = server.local_addr().unwrap();
        let client = bind();
        client.connect(addr).unwrap();
        client
            .set_read_timeout(Some(Duration::from_secs(2)))
            .unwrap();
        let (tx, rx) = std::sync::mpsc::sync_channel(4);
        let stop = Arc::new(AtomicBool::new(false));
        let flag = stop.clone();
        let worker = std::thread::spawn(move || lan_loop(server, tx, flag));
        let kex = KeyExchangeSession::generate();
        let hello = format!("ASMK1{}", kex.public_key_b64());
        let handshake = || {
            client.send(hello.as_bytes()).unwrap();
            let mut buf = [0; 1500];
            let n = client.recv(&mut buf).unwrap();
            serde_json::from_slice::<serde_json::Value>(&buf[..n]).unwrap()
        };
        let reply = handshake();
        assert_eq!(reply, handshake());
        let wrap = kex
            .derive_wrap_key_from_b64(reply["pub"].as_str().unwrap())
            .unwrap();
        let key = RoomAudioKey::unwrap_from_peer_b64(1, &wrap, reply["wrapped"].as_str().unwrap())
            .unwrap();
        client.send(&packet(1)).unwrap();
        let mut wire = vec![RELAY_BINARY_MIC_TAG];
        wire.extend(key.seal_mic_packet(&packet(2)).unwrap());
        client.send(&wire).unwrap();
        assert_eq!(
            rx.recv_timeout(Duration::from_secs(2)).unwrap().1,
            packet(2)
        );
        stop.store(true, Ordering::Release);
        worker.join().unwrap();
        UdpSocket::bind(addr).unwrap();
    }
}
