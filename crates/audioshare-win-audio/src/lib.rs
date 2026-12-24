pub mod mic_output;
pub mod process_loopback;
pub mod resampler;

use std::sync::mpsc::SyncSender;

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use cpal::{SampleFormat, Stream, StreamConfig};
use thiserror::Error;
use tracing::{info, warn};

pub use mic_output::{
    parse_mic_packet, start_mic_output, MicOutputHandle, DEFAULT_MIC_PORT,
};
pub use process_loopback::{
    list_active_audio_apps, start_process_loopback_capture_f32, AudioAppInfo,
    ProcessLoopbackCapture,
};

use crate::resampler::LinearStereoResampler;

pub const TARGET_SAMPLE_RATE: u32 = 48_000;
pub const TARGET_CHANNELS: u16 = 2;

/// Guidance URL for users whose office PC has no physical audio output endpoint.
pub const VIRTUAL_AUDIO_DRIVER_URL: &str = "https://vb-audio.com/Cable/";

#[derive(Debug, Error)]
pub enum CaptureError {
    #[error("no active audio output device found (hint: install a virtual audio driver such as VB-Cable: {VIRTUAL_AUDIO_DRIVER_URL})")]
    NoOutputDevice,
    #[error("output device index {0} out of range")]
    InvalidDeviceIndex(usize),
    #[error("failed to query audio devices: {0}")]
    DeviceEnum(String),
    #[error("failed to get default audio config: {0}")]
    DefaultConfig(String),
    #[error("unsupported sample format: {0:?}")]
    UnsupportedFormat(SampleFormat),
    #[error("failed to build WASAPI loopback stream: {0}")]
    BuildStream(String),
    #[error("failed to start WASAPI loopback stream: {0}")]
    PlayStream(String),
    #[error("process loopback error: {0}")]
    ProcessLoopback(String),
}

#[derive(Debug, Clone)]
pub struct AudioDeviceInfo {
    pub index: usize,
    pub name: String,
    pub is_default: bool,
    pub sample_rate: u32,
    pub channels: u16,
}

#[derive(Debug, Clone)]
pub struct AudioHealthReport {
    pub has_output_device: bool,
    pub device_count: usize,
    pub default_device_name: Option<String>,
    pub virtual_driver_hint: Option<String>,
}

/// Checks whether Windows has an active audio playback endpoint and returns guidance if missing.
pub fn check_audio_health() -> AudioHealthReport {
    match list_output_devices() {
        Ok(devices) if !devices.is_empty() => {
            let default_name = devices
                .iter()
                .find(|d| d.is_default)
                .or_else(|| devices.first())
                .map(|d| d.name.clone());
            AudioHealthReport {
                has_output_device: true,
                device_count: devices.len(),
                default_device_name: default_name,
                virtual_driver_hint: None,
            }
        }
        _ => AudioHealthReport {
            has_output_device: false,
            device_count: 0,
            default_device_name: None,
            virtual_driver_hint: Some(format!(
                "未检测到可用音频输出设备。若电脑未接音响/耳机，请安装轻量虚拟声卡（如 VB-Cable: {VIRTUAL_AUDIO_DRIVER_URL}）后重启。"
            )),
        },
    }
}

/// Enumerates active audio output endpoints that can be tapped via WASAPI Loopback.
pub fn list_output_devices() -> Result<Vec<AudioDeviceInfo>, CaptureError> {
    let host = cpal::default_host();
    let default_name = host.default_output_device().and_then(|d| d.name().ok());

    let devices = host
        .output_devices()
        .map_err(|e| CaptureError::DeviceEnum(e.to_string()))?;

    let mut result = Vec::new();
    for (idx, device) in devices.enumerate() {
        let name = device
            .name()
            .unwrap_or_else(|_| format!("Audio Output #{idx}"));
        let is_default = default_name.as_deref() == Some(name.as_str());
        if let Ok(cfg) = device.default_output_config() {
            result.push(AudioDeviceInfo {
                index: idx,
                name,
                is_default,
                sample_rate: cfg.sample_rate().0,
                channels: cfg.channels(),
            });
        }
    }
    Ok(result)
}

/// Unified capture handle for either global WASAPI Loopback or per-app Process Loopback.
pub enum AudioCaptureHandle {
    System(LoopbackCapture),
    Process(ProcessLoopbackCapture),
}

impl AudioCaptureHandle {
    pub fn source_description(&self) -> String {
        match self {
            AudioCaptureHandle::System(c) => format!("系统全局: {}", c.device_name),
            AudioCaptureHandle::Process(c) => format!("应用进程 PID {}", c.target_pid),
        }
    }
}

/// Active loopback capture handle. Dropping this stops audio capture.
pub struct LoopbackCapture {
    _stream: Stream,
    pub device_name: String,
    pub source_sample_rate: u32,
    pub source_channels: u16,
}

/// Starts capturing system audio via WASAPI Loopback, converting to 48kHz stereo `f32`
/// and emitting fixed-size frames (`frame_duration_ms`, e.g. 20ms = 960 stereo frames = 1920 floats).
pub fn start_loopback_capture_f32(
    device_index: Option<usize>,
    frame_duration_ms: u16,
    frame_tx: SyncSender<Vec<f32>>,
) -> Result<LoopbackCapture, CaptureError> {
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
        .unwrap_or_else(|_| "Default Output".to_string());
    let supported_config = device
        .default_output_config()
        .map_err(|e| CaptureError::DefaultConfig(e.to_string()))?;

    let sample_format = supported_config.sample_format();
    let config: StreamConfig = supported_config.into();
    let src_rate = config.sample_rate.0;
    let src_channels = config.channels;

    info!(
        device = %device_name,
        src_rate,
        src_channels,
        ?sample_format,
        target_rate = TARGET_SAMPLE_RATE,
        frame_duration_ms,
        "Starting WASAPI loopback capture (f32)"
    );

    let frames_per_packet =
        (TARGET_SAMPLE_RATE as usize * usize::from(frame_duration_ms)) / 1000;
    let floats_per_packet = frames_per_packet * usize::from(TARGET_CHANNELS);

    let mut resampler = LinearStereoResampler::new(src_rate, TARGET_SAMPLE_RATE, src_channels);
    let mut f32_accum: Vec<f32> = Vec::with_capacity(floats_per_packet * 2);

    let err_fn = |err| {
        warn!(error = %err, "WASAPI loopback stream error");
    };

    let mut emit_stereo_f32 = move |samples: &[f32]| {
        resampler.push_interleaved_f32(samples, |l, r| {
            f32_accum.push(l);
            f32_accum.push(r);

            if f32_accum.len() >= floats_per_packet {
                let packet: Vec<f32> = f32_accum.drain(..floats_per_packet).collect();
                let _ = frame_tx.try_send(packet);
            }
        });
    };

    let stream = match sample_format {
        SampleFormat::F32 => device
            .build_input_stream(
                &config,
                move |data: &[f32], _| emit_stereo_f32(data),
                err_fn,
                None,
            )
            .map_err(|e| CaptureError::BuildStream(e.to_string()))?,
        SampleFormat::I16 => {
            let mut scratch = Vec::with_capacity(4096);
            device
                .build_input_stream(
                    &config,
                    move |data: &[i16], _| {
                        scratch.clear();
                        scratch.extend(data.iter().map(|&s| s as f32 / 32768.0));
                        emit_stereo_f32(&scratch);
                    },
                    err_fn,
                    None,
                )
                .map_err(|e| CaptureError::BuildStream(e.to_string()))?
        }
        SampleFormat::U16 => {
            let mut scratch = Vec::with_capacity(4096);
            device
                .build_input_stream(
                    &config,
                    move |data: &[u16], _| {
                        scratch.clear();
                        scratch.extend(data.iter().map(|&s| (s as f32 - 32768.0) / 32768.0));
                        emit_stereo_f32(&scratch);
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

    Ok(LoopbackCapture {
        _stream: stream,
        device_name,
        source_sample_rate: src_rate,
        source_channels: src_channels,
    })
}
