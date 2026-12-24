use std::collections::VecDeque;
use std::sync::{Arc, Mutex};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{SampleFormat, Stream, StreamConfig};
use tracing::{info, warn};

use crate::CaptureError;

pub const MIC_PACKET_MAGIC: &[u8; 6] = b"ASMIC1";
pub const MIC_HEADER_LEN: usize = 12;
pub const MIC_FLAG_MUTED: u8 = 0x01;
pub const DEFAULT_MIC_PORT: u16 = 19003;

#[derive(Debug, Clone, PartialEq)]
pub struct ParsedMicPacket {
    pub muted: bool,
    pub seq: u32,
    pub sample_rate: u32,
    pub samples_f32: Vec<f32>,
}

/// Parses an `ASMIC1` mono PCM16LE UDP packet sent by the Android reverse microphone uplink.
pub fn parse_mic_packet(buf: &[u8]) -> Option<ParsedMicPacket> {
    if buf.len() < MIC_HEADER_LEN || &buf[..6] != MIC_PACKET_MAGIC {
        return None;
    }
    let flags = buf[6];
    let seq = u32::from_be_bytes([buf[7], buf[8], buf[9], buf[10]]);
    let rate_khz = buf[11];
    if rate_khz == 0 || rate_khz > 96 {
        return None;
    }
    let pcm = &buf[MIC_HEADER_LEN..];
    if pcm.is_empty() || pcm.len() % 2 != 0 {
        return None;
    }
    let muted = (flags & MIC_FLAG_MUTED) != 0;
    let mut samples_f32 = Vec::with_capacity(pcm.len() / 2);
    if muted {
        samples_f32.resize(pcm.len() / 2, 0.0);
    } else {
        for chunk in pcm.chunks_exact(2) {
            let s = i16::from_le_bytes([chunk[0], chunk[1]]);
            samples_f32.push(s as f32 / 32768.0);
        }
    }
    Some(ParsedMicPacket {
        muted,
        seq,
        sample_rate: u32::from(rate_khz) * 1000,
        samples_f32,
    })
}

/// Linear mono resampler for matching phone mic rate (e.g. 24 kHz) to output device rate (e.g. 48 kHz).
pub fn resample_mono_linear(input: &[f32], src_rate: u32, dst_rate: u32) -> Vec<f32> {
    if input.is_empty() || src_rate == 0 || dst_rate == 0 || src_rate == dst_rate {
        return input.to_vec();
    }
    let ratio = src_rate as f64 / dst_rate as f64;
    let out_len = ((input.len() as f64 * dst_rate as f64) / src_rate as f64).round() as usize;
    let mut out = Vec::with_capacity(out_len);
    for i in 0..out_len {
        let pos = i as f64 * ratio;
        let idx = pos as usize;
        let frac = (pos - idx as f64) as f32;
        let a = input.get(idx).copied().unwrap_or(0.0);
        let b = input.get(idx + 1).copied().unwrap_or(a);
        out.push(a + (b - a) * frac);
    }
    out
}

pub struct MicOutputHandle {
    _stream: Stream,
    pub device_name: String,
    pub sample_rate: u32,
    queue: Arc<Mutex<VecDeque<f32>>>,
    max_samples: usize,
}

impl MicOutputHandle {
    pub fn clear(&self) {
        if let Ok(mut q) = self.queue.lock() { q.clear(); }
    }

    /// Pushes mono PCM samples (at `src_rate`) into the low-latency playback ring.
    pub fn push_mono(&self, samples: &[f32], src_rate: u32) {
        let converted = resample_mono_linear(samples, src_rate, self.sample_rate);
        if let Ok(mut q) = self.queue.lock() {
            for s in converted {
                q.push_back(s);
            }
            // Cap ring to ~160ms so latency stays tight even after Wi-Fi bursts.
            while q.len() > self.max_samples {
                q.pop_front();
            }
        }
    }
}

/// Opens a Windows output device (choose `CABLE Input` to expose a real mic via VB-Cable,
/// or default speakers for self-monitoring) to play incoming Android reverse-mic audio.
pub fn start_mic_output(device_index: Option<usize>) -> Result<MicOutputHandle, CaptureError> {
    let host = cpal::default_host();
    let device = match device_index {
        Some(idx) => host
            .output_devices()
            .map_err(|e| CaptureError::DeviceEnum(e.to_string()))?
            .nth(idx)
            .ok_or(CaptureError::InvalidDeviceIndex(idx))?,
        None => host
            .default_output_device()
            .ok_or(CaptureError::NoOutputDevice)?,
    };

    let device_name = device
        .name()
        .unwrap_or_else(|_| "Audio Output".to_string());
    let supported = device
        .default_output_config()
        .map_err(|e| CaptureError::DefaultConfig(e.to_string()))?;
    let sample_rate = supported.sample_rate().0;
    let channels = supported.channels() as usize;
    let sample_format = supported.sample_format();
    let config: StreamConfig = supported.into();

    let max_samples = (sample_rate as usize * 160) / 1000;
    let queue: Arc<Mutex<VecDeque<f32>>> =
        Arc::new(Mutex::new(VecDeque::with_capacity(max_samples)));
    let cb_queue = queue.clone();
    let err_fn = |err| warn!(error = %err, "Reverse mic output stream error");

    info!(
        device = %device_name,
        sample_rate,
        channels,
        ?sample_format,
        "Starting reverse mic playback output"
    );

    let stream = match sample_format {
        SampleFormat::F32 => {
            let q = cb_queue;
            device
                .build_output_stream(
                    &config,
                    move |data: &mut [f32], _| {
                        let mut guard = match q.lock() {
                            Ok(g) => g,
                            Err(_) => {
                                data.fill(0.0);
                                return;
                            }
                        };
                        for frame in data.chunks_mut(channels) {
                            let s = guard.pop_front().unwrap_or(0.0);
                            for ch in frame {
                                *ch = s;
                            }
                        }
                    },
                    err_fn,
                    None,
                )
                .map_err(|e| CaptureError::BuildStream(e.to_string()))?
        }
        SampleFormat::I16 => {
            let q = cb_queue;
            device
                .build_output_stream(
                    &config,
                    move |data: &mut [i16], _| {
                        let mut guard = match q.lock() {
                            Ok(g) => g,
                            Err(_) => {
                                data.fill(0);
                                return;
                            }
                        };
                        for frame in data.chunks_mut(channels) {
                            let s = guard.pop_front().unwrap_or(0.0).clamp(-1.0, 1.0);
                            let v = (s * 32767.0) as i16;
                            for ch in frame {
                                *ch = v;
                            }
                        }
                    },
                    err_fn,
                    None,
                )
                .map_err(|e| CaptureError::BuildStream(e.to_string()))?
        }
        SampleFormat::U16 => {
            let q = cb_queue;
            device
                .build_output_stream(
                    &config,
                    move |data: &mut [u16], _| {
                        let mut guard = match q.lock() {
                            Ok(g) => g,
                            Err(_) => {
                                data.fill(32768);
                                return;
                            }
                        };
                        for frame in data.chunks_mut(channels) {
                            let s = guard.pop_front().unwrap_or(0.0).clamp(-1.0, 1.0);
                            let v = (s * 32767.0 + 32768.0) as u16;
                            for ch in frame {
                                *ch = v;
                            }
                        }
                    },
                    err_fn,
                    None,
                )
                .map_err(|e| CaptureError::BuildStream(e.to_string()))?
        }
        other => return Err(CaptureError::UnsupportedFormat(other)),
    };

    stream
        .play()
        .map_err(|e| CaptureError::PlayStream(e.to_string()))?;

    Ok(MicOutputHandle {
        _stream: stream,
        device_name,
        sample_rate,
        queue,
        max_samples,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_valid_mic_packet_and_rejects_bad_magic() {
        let mut pkt = Vec::new();
        pkt.extend_from_slice(MIC_PACKET_MAGIC);
        pkt.push(0); // unmuted
        pkt.extend_from_slice(&42u32.to_be_bytes());
        pkt.push(24); // 24 kHz
        pkt.extend_from_slice(&16384i16.to_le_bytes());
        pkt.extend_from_slice(&(-16384i16).to_le_bytes());

        let parsed = parse_mic_packet(&pkt).expect("valid packet");
        assert!(!parsed.muted);
        assert_eq!(parsed.seq, 42);
        assert_eq!(parsed.sample_rate, 24_000);
        assert_eq!(parsed.samples_f32.len(), 2);
        assert!((parsed.samples_f32[0] - 0.5).abs() < 0.001);
        assert!((parsed.samples_f32[1] + 0.5).abs() < 0.001);

        assert!(parse_mic_packet(b"BADHDR12345678").is_none());
    }

    #[test]
    fn resamples_mono_24k_to_48k() {
        let src = vec![0.0f32, 0.5, 1.0, 0.5];
        let out = resample_mono_linear(&src, 24_000, 48_000);
        assert_eq!(out.len(), 8);
    }
}
