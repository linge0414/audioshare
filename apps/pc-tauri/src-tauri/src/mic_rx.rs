use std::net::UdpSocket;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicU8, Ordering};
use std::sync::{Arc, Mutex};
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
}

impl MicReceiverHandle {
    pub fn start(port: u16, device_index: Option<usize>, sink: SharedMicSink) -> Result<Self, String> {
        let sock = UdpSocket::bind(format!("0.0.0.0:{port}"))
            .map_err(|e| format!("反向麦克风端口 {port} 绑定失败: {e}"))?;
        sock.set_read_timeout(Some(Duration::from_millis(80)))
            .map_err(|e| e.to_string())?;

        let (init_tx, init_rx) = std::sync::mpsc::sync_channel::<Result<String, String>>(1);
        let (relay_tx, relay_rx) = std::sync::mpsc::sync_channel::<(String, Vec<u8>)>(64);
        if let Ok(mut g) = sink.lock() {
            *g = Some(relay_tx);
        }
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

        // Dedicated OS thread owns both `cpal::Stream` (`!Send`) and blocking UDP socket.
        std::thread::spawn(move || {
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

            let handle_raw = |raw: &[u8], from_label: String| {
                let Some(pkt) = parse_mic_packet(raw) else {
                    return;
                };
                t_pkts.fetch_add(1, Ordering::Relaxed);
                t_last.store(now_ms(), Ordering::Relaxed);
                t_muted.store(pkt.muted, Ordering::Relaxed);
                if let Ok(mut addr) = t_addr.lock() {
                    *addr = from_label;
                }
                if pkt.muted {
                    t_level.store(0, Ordering::Relaxed);
                } else {
                    let sum_sq: f32 = pkt.samples_f32.iter().map(|s| s * s).sum();
                    let rms = if pkt.samples_f32.is_empty() {
                        0.0
                    } else {
                        (sum_sq / pkt.samples_f32.len() as f32).sqrt()
                    };
                    let lvl = (rms * 320.0).min(100.0) as u8;
                    t_level.store(lvl, Ordering::Relaxed);
                    output.push_mono(&pkt.samples_f32, pkt.sample_rate);
                }
            };

            let mut buf = [0u8; 4096];
            while !t_stop.load(Ordering::Relaxed) {
                // Drain any decrypted relay-mic packets first.
                while let Ok((label, raw)) = relay_rx.try_recv() {
                    handle_raw(&raw, label);
                }
                match sock.recv_from(&mut buf) {
                    Ok((len, from)) => {
                        handle_raw(&buf[..len], from.to_string());
                    }
                    Err(e)
                        if e.kind() == std::io::ErrorKind::WouldBlock
                            || e.kind() == std::io::ErrorKind::TimedOut =>
                    {
                        let prev = t_level.load(Ordering::Relaxed);
                        if prev > 0 {
                            t_level.store(prev.saturating_sub(10), Ordering::Relaxed);
                        }
                    }
                    Err(_) => break,
                }
            }
            drop(output);
        });

        let device_name = init_rx
            .recv()
            .map_err(|_| "反向麦克风音频线程意外退出".to_string())??;

        Ok(Self {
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
            running: true,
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
        self.stop.store(true, Ordering::Relaxed);
        if let Ok(mut g) = self.sink.lock() {
            *g = None;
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
