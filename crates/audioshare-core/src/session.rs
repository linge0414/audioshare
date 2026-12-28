use audioshare_crypto::{CryptoError, RoomAudioKey, AEAD_TAG_LEN};
use audioshare_protocol::{
    AudioCodec, AudioFrame, AudioFrameHeader, AudioStreamSpec, FrameFlags, ProtocolError,
    PROTOCOL_VERSION,
};
use thiserror::Error;

use crate::codec::{AudioFrameDecoder, AudioFrameEncoder, CodecError};
use crate::drift::DriftCompensator;
use crate::jitter::{AdaptiveJitterBuffer, JitterMetrics, PopOutcome};

#[derive(Debug, Error)]
pub enum CoreError {
    #[error("protocol error: {0}")]
    Protocol(#[from] ProtocolError),
    #[error("crypto error: {0}")]
    Crypto(#[from] CryptoError),
    #[error("codec error: {0}")]
    Codec(#[from] CodecError),
    #[error("encrypted packet received before room audio key was configured")]
    MissingRoomKey,
    #[error("room key id mismatch: expected {expected}, got {actual}")]
    KeyIdMismatch { expected: u32, actual: u32 },
}

const SILENCE_PEAK_THRESHOLD: f32 = 0.0002; // ~ -74 dBFS

/// Host-side pipeline: encodes audio ONCE (Opus/PCM) and encrypts ONCE (ChaCha20-Poly1305)
/// for 1-to-N fan-out across LAN UDP, USB TCP, and Relay WSS.
pub struct SenderPipeline {
    stream_id: u16,
    spec: AudioStreamSpec,
    encoder: AudioFrameEncoder,
    room_key: Option<RoomAudioKey>,
    seq: u32,
    timestamp_samples: u32,
    dtx_seq: u32,
    silent_frames_run: u32,
    dtx_keepalive_counter: u32,
}

impl SenderPipeline {
    pub fn new(
        stream_id: u16,
        spec: AudioStreamSpec,
        room_key: Option<RoomAudioKey>,
    ) -> Result<Self, CoreError> {
        let encoder = AudioFrameEncoder::new(spec)?;
        Ok(Self {
            stream_id,
            spec,
            encoder,
            room_key,
            seq: 0,
            timestamp_samples: 0,
            dtx_seq: 0,
            silent_frames_run: 0,
            dtx_keepalive_counter: 0,
        })
    }

    pub fn frame_samples(&self) -> usize {
        self.encoder.frame_samples()
    }

    pub fn spec(&self) -> AudioStreamSpec {
        self.spec
    }

    /// Adjust in place to preserve codec state, frame counters and packet timing.
    pub fn adapt_rate(&mut self, feedback: &crate::NetworkRate, listeners: usize) {
        if self.spec.codec == AudioCodec::Opus {
            self.encoder.set_opus_bitrate(feedback.limit(self.spec.bitrate_kbps, listeners));
        }
    }

    pub fn is_encrypted(&self) -> bool {
        self.room_key.is_some()
    }

    /// Encodes and seals one frame, OR enters Silence DTX after ~1.2s of pure digital silence:
    /// returns `Ok(None)` for skipped silent frames and emits a tiny `SILENCE_DTX` keepalive
    /// frame roughly once per second so NAT pinholes & P2P stay alive at ~0.3 kbps.
    pub fn encode_and_seal_or_dtx_f32(
        &mut self,
        interleaved_f32: &[f32],
    ) -> Result<Option<AudioFrame>, CoreError> {
        let peak = interleaved_f32
            .iter()
            .fold(0.0f32, |acc, &s| acc.max(s.abs()));
        let frame_ms = u32::from(self.spec.frame_duration_ms.max(1));
        let silence_trigger_frames = (1200 / frame_ms).max(20);
        let keepalive_interval_frames = (1000 / frame_ms).max(20);

        if peak < SILENCE_PEAK_THRESHOLD {
            self.silent_frames_run = self.silent_frames_run.saturating_add(1);
            if self.silent_frames_run >= silence_trigger_frames {
                self.dtx_keepalive_counter = self.dtx_keepalive_counter.saturating_add(1);
                if self.dtx_keepalive_counter >= keepalive_interval_frames {
                    self.dtx_keepalive_counter = 0;
                    return Ok(Some(self.build_dtx_keepalive()?));
                }
                return Ok(None);
            }
        } else {
            self.silent_frames_run = 0;
            self.dtx_keepalive_counter = 0;
        }

        self.encode_and_seal_f32(interleaved_f32).map(Some)
    }

    fn build_dtx_keepalive(&mut self) -> Result<AudioFrame, CoreError> {
        let mut flag_bits = FrameFlags::SILENCE_DTX;
        if self.room_key.is_some() {
            flag_bits |= FrameFlags::ENCRYPTED;
        }
        // Use a disjoint `stream_id` and strictly monotonic `dtx_seq` so AEAD nonces
        // NEVER collide with audio frames or previous DTX keepalives.
        let dtx_stream_id = self.stream_id ^ 0x8000;
        let seq = self.dtx_seq;
        self.dtx_seq = self.dtx_seq.wrapping_add(1);
        let ts = self.timestamp_samples;
        let (key_id, payload) = match &self.room_key {
            Some(key) => {
                let header = AudioFrameHeader {
                    version: PROTOCOL_VERSION,
                    flags: FrameFlags::new(flag_bits),
                    stream_id: dtx_stream_id,
                    seq,
                    timestamp_samples: ts,
                    key_id: key.key_id(),
                    payload_len: AEAD_TAG_LEN as u16,
                    reserved: 0,
                };
                let sealed = key.seal_frame(&header, &[])?;
                (key.key_id(), sealed)
            }
            None => (0, Vec::new()),
        };
        Ok(AudioFrame::new(
            FrameFlags::new(flag_bits),
            dtx_stream_id,
            seq,
            ts,
            key_id,
            payload,
        )?)
    }

    pub fn encode_and_seal_f32(&mut self, interleaved_f32: &[f32]) -> Result<AudioFrame, CoreError> {
        let encoded = self.encoder.encode_f32(interleaved_f32)?;

        let mut flag_bits = 0u8;
        if self.spec.codec == AudioCodec::Opus {
            flag_bits |= FrameFlags::CODEC_OPUS;
        }
        if self.room_key.is_some() {
            flag_bits |= FrameFlags::ENCRYPTED;
        }

        let seq = self.seq;
        let ts = self.timestamp_samples;
        self.seq = self.seq.wrapping_add(1);
        self.timestamp_samples = self
            .timestamp_samples
            .wrapping_add(self.encoder.frame_samples() as u32);

        let (key_id, payload) = match &self.room_key {
            Some(key) => {
                let header = AudioFrameHeader {
                    version: PROTOCOL_VERSION,
                    flags: FrameFlags::new(flag_bits),
                    stream_id: self.stream_id,
                    seq,
                    timestamp_samples: ts,
                    key_id: key.key_id(),
                    payload_len: (encoded.len() + AEAD_TAG_LEN) as u16,
                    reserved: 0,
                };
                let sealed = key.seal_frame(&header, &encoded)?;
                (key.key_id(), sealed)
            }
            None => (0, encoded),
        };

        Ok(AudioFrame::new(
            FrameFlags::new(flag_bits),
            self.stream_id,
            seq,
            ts,
            key_id,
            payload,
        )?)
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PullStatus {
    /// Still priming jitter buffer (caller should sleep briefly or output silence).
    Waiting,
    /// Decoded PCM16LE frame ready in `out_pcm16`.
    AudioReady,
    /// Decoded via Opus PLC / FEC concealment.
    ConcealedReady,
}

#[derive(Debug, Clone, Copy, Default)]
pub struct PipelineMetrics {
    pub jitter: JitterMetrics,
    pub encrypted: bool,
    pub drift_ppm: i32,
    pub decrypt_errors: u64,
    pub decode_errors: u64,
}

/// Client-side pipeline: decodes wire frame -> E2EE decrypt -> AdaptiveJitterBuffer
/// -> Opus decode/FEC/PLC -> DriftCompensator -> PCM16LE bytes for AudioTrack.
pub struct ReceiverPipeline {
    room_key: Option<RoomAudioKey>,
    jitter: AdaptiveJitterBuffer,
    decoder: AudioFrameDecoder,
    drift: DriftCompensator,
    decoded_f32: Vec<f32>,
    adjusted_f32: Vec<f32>,
    decrypt_errors: u64,
    decode_errors: u64,
}

impl ReceiverPipeline {
    pub fn new(spec: AudioStreamSpec, room_key: Option<RoomAudioKey>) -> Result<Self, CoreError> {
        Self::new_with_mode(spec, room_key, false)
    }

    pub fn new_with_mode(
        spec: AudioStreamSpec,
        room_key: Option<RoomAudioKey>,
        ordered_stream: bool,
    ) -> Result<Self, CoreError> {
        let jitter =
            AdaptiveJitterBuffer::new_with_mode(spec.frame_duration_ms, spec.target_jitter_ms, ordered_stream);
        let decoder = AudioFrameDecoder::new(spec)?;
        Ok(Self {
            room_key,
            jitter,
            decoder,
            drift: DriftCompensator::new(),
            decoded_f32: Vec::with_capacity(2048),
            adjusted_f32: Vec::with_capacity(2048),
            decrypt_errors: 0,
            decode_errors: 0,
        })
    }

    pub fn set_room_key(&mut self, room_key: RoomAudioKey) {
        self.room_key = Some(room_key);
    }

    pub fn change_route(&mut self, target_ms: u16, ordered: bool) {
        self.jitter.change_route(target_ms, ordered);
        self.drift = DriftCompensator::new();
    }

    pub fn push_wire_packet(&mut self, raw: &[u8]) -> Result<(), CoreError> {
        let frame = AudioFrame::decode(raw)?;
        let payload = if frame.header.flags.is_encrypted() {
            let Some(key) = &self.room_key else {
                self.decrypt_errors += 1;
                return Err(CoreError::MissingRoomKey);
            };
            if frame.header.key_id != key.key_id() {
                self.decrypt_errors += 1;
                return Err(CoreError::KeyIdMismatch {
                    expected: key.key_id(),
                    actual: frame.header.key_id,
                });
            }
            match key.open_frame(&frame.header, &frame.payload) {
                Ok(plain) => plain,
                Err(e) => {
                    self.decrypt_errors += 1;
                    return Err(e.into());
                }
            }
        } else {
            frame.payload
        };

        // Authenticate/decrypt silence keepalive frames without feeding empty payload to Opus/jitter buffer.
        if frame.header.flags.is_silence() {
            return Ok(());
        }

        self.jitter.push(frame.header.seq, payload);
        Ok(())
    }

    /// Pulls the next PCM16LE stereo frame for AudioTrack playback.
    pub fn pull_pcm16_frame(&mut self, out_pcm16: &mut Vec<u8>) -> PullStatus {
        out_pcm16.clear();
        let outcome = self.jitter.pop();
        let status = match outcome {
            PopOutcome::Wait => return PullStatus::Waiting,
            PopOutcome::Packet(pkt) => {
                if self.decoder.decode_to_f32(&pkt, &mut self.decoded_f32).is_err() {
                    self.decode_errors += 1;
                    let _ = self.decoder.conceal_loss_to_f32(None, &mut self.decoded_f32);
                    PullStatus::ConcealedReady
                } else {
                    PullStatus::AudioReady
                }
            }
            PopOutcome::MissingWithNext(next_pkt) => {
                if self
                    .decoder
                    .conceal_loss_to_f32(Some(&next_pkt), &mut self.decoded_f32)
                    .is_err()
                {
                    self.decode_errors += 1;
                }
                PullStatus::ConcealedReady
            }
            PopOutcome::Lost => {
                if self
                    .decoder
                    .conceal_loss_to_f32(None, &mut self.decoded_f32)
                    .is_err()
                {
                    self.decode_errors += 1;
                }
                PullStatus::ConcealedReady
            }
        };

        if matches!(status, PullStatus::AudioReady) {
            let metrics = self.jitter.metrics();
            self.drift.update_timed(
                metrics.buffered_frames + 1,
                metrics.target_frames,
                metrics.frame_duration_ms,
            );
        }
        self.drift
            .process_stereo_f32(&self.decoded_f32, &mut self.adjusted_f32);

        out_pcm16.reserve(self.adjusted_f32.len() * 2);
        for &s in &self.adjusted_f32 {
            let v = (s.clamp(-1.0, 1.0) * i16::MAX as f32) as i16;
            out_pcm16.extend_from_slice(&v.to_le_bytes());
        }
        status
    }

    pub fn metrics(&self) -> PipelineMetrics {
        PipelineMetrics {
            jitter: self.jitter.metrics(),
            encrypted: self.room_key.is_some(),
            drift_ppm: self.drift.drift_ppm(),
            decrypt_errors: self.decrypt_errors,
            decode_errors: self.decode_errors,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use audioshare_protocol::AudioPreset;

    #[test]
    fn silence_dtx_suppresses_frames_and_emits_keepalive() {
        let spec = AudioPreset::Balanced.spec(); // 20ms -> 60 frames = 1.2s trigger, 50 frames = 1.0s keepalive
        let key = RoomAudioKey::generate(1);
        let mut sender = SenderPipeline::new(1, spec, Some(key.clone())).unwrap();
        let mut receiver = ReceiverPipeline::new(spec, Some(key)).unwrap();

        let silence = vec![0.0f32; sender.frame_samples() * 2];
        let mut emitted = 0usize;
        let mut dtx_count = 0usize;
        for _ in 0..150 {
            if let Some(frame) = sender.encode_and_seal_or_dtx_f32(&silence).unwrap() {
                emitted += 1;
                if frame.header.flags.is_silence() {
                    dtx_count += 1;
                }
                receiver.push_wire_packet(&frame.to_bytes()).unwrap();
            }
        }
        assert!(emitted < 65, "expected DTX to suppress most silent frames, emitted {emitted}");
        assert!(dtx_count >= 1, "expected at least one DTX keepalive");
        assert_eq!(receiver.metrics().decrypt_errors, 0);
        // Only the 59 pre-trigger frames enter jitter buffer; all post-trigger DTX frames are keepalive-only.
        assert_eq!(receiver.metrics().jitter.packets_received, 59);
    }

    #[test]
    fn end_to_end_encrypted_opus_sender_to_receiver_pipeline() {
        let spec = AudioPreset::Balanced.spec();
        let key = RoomAudioKey::generate(1);
        let mut sender = SenderPipeline::new(1, spec, Some(key.clone())).unwrap();
        let mut receiver = ReceiverPipeline::new(spec, Some(key)).unwrap();

        let total = sender.frame_samples() * 2;
        let frame_f32: Vec<f32> = (0..total).map(|i| ((i as f32) * 0.05).sin() * 0.3).collect();

        // Send 4 encrypted Opus frames, dropping frame #1 to test PLC/FEC!
        let mut wires = Vec::new();
        for _ in 0..4 {
            wires.push(sender.encode_and_seal_f32(&frame_f32).unwrap().to_bytes());
        }

        receiver.push_wire_packet(&wires[0]).unwrap();
        // drop wires[1]
        receiver.push_wire_packet(&wires[2]).unwrap();
        receiver.push_wire_packet(&wires[3]).unwrap();

        let mut pcm = Vec::new();
        assert_eq!(receiver.pull_pcm16_frame(&mut pcm), PullStatus::AudioReady);
        assert_eq!(pcm.len(), total * 2);

        assert_eq!(receiver.pull_pcm16_frame(&mut pcm), PullStatus::ConcealedReady);
        assert_eq!(pcm.len(), total * 2);

        assert_eq!(receiver.pull_pcm16_frame(&mut pcm), PullStatus::AudioReady);
        let m = receiver.metrics();
        assert!(m.encrypted);
        assert_eq!(m.jitter.packets_received, 3);
        assert_eq!(m.jitter.packets_lost, 1);
        assert_eq!(m.decrypt_errors, 0);
    }
}
