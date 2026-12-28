use audioshare_protocol::{AudioCodec, AudioStreamSpec};
use rusty_opus::{Application, OpusDecoder, OpusEncoder};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum CodecError {
    #[error("opus codec error: {0}")]
    Opus(String),
    #[error("invalid PCM frame length: expected {expected} samples, got {actual}")]
    InvalidFrameLen { expected: usize, actual: usize },
}

pub struct AudioFrameEncoder {
    spec: AudioStreamSpec,
    frame_samples: usize,
    opus: Option<OpusEncoder>,
    out_buf: Vec<u8>,
}

impl AudioFrameEncoder {
    pub fn new(spec: AudioStreamSpec) -> Result<Self, CodecError> {
        let frame_samples =
            (spec.sample_rate as usize * usize::from(spec.frame_duration_ms)) / 1000;
        let opus = match spec.codec {
            AudioCodec::Opus => {
                let app = if spec.frame_duration_ms <= 10 {
                    Application::RestrictedLowDelay
                } else {
                    Application::Audio
                };
                let mut enc = OpusEncoder::new(spec.sample_rate as i32, usize::from(spec.channels), app)
                    .map_err(|e| CodecError::Opus(format!("{e:?}")))?;
                enc.bitrate_bps = i32::from(spec.bitrate_kbps) * 1000;
                enc.complexity = 6;
                enc.use_inband_fec = spec.fec;
                Some(enc)
            }
            AudioCodec::Pcm16Le => None,
        };

        Ok(Self {
            spec,
            frame_samples,
            opus,
            out_buf: vec![0u8; 4096],
        })
    }

    pub(crate) fn set_opus_bitrate(&mut self, kbps: u16) {
        if let Some(enc) = &mut self.opus {
            enc.bitrate_bps = i32::from(kbps) * 1000;
        }
    }

    pub fn spec(&self) -> AudioStreamSpec {
        self.spec
    }

    pub fn frame_samples(&self) -> usize {
        self.frame_samples
    }

    /// Encodes one interleaved stereo `f32` frame (`frame_samples * channels` floats).
    pub fn encode_f32(&mut self, interleaved_f32: &[f32]) -> Result<Vec<u8>, CodecError> {
        let expected = self.frame_samples * usize::from(self.spec.channels);
        if interleaved_f32.len() != expected {
            return Err(CodecError::InvalidFrameLen {
                expected,
                actual: interleaved_f32.len(),
            });
        }

        match &mut self.opus {
            Some(enc) => {
                let len = enc
                    .encode(interleaved_f32, self.frame_samples, &mut self.out_buf)
                    .map_err(|e| CodecError::Opus(format!("{e:?}")))?;
                Ok(self.out_buf[..len].to_vec())
            }
            None => {
                let mut pcm = Vec::with_capacity(expected * 2);
                for &s in interleaved_f32 {
                    let v = (s.clamp(-1.0, 1.0) * i16::MAX as f32) as i16;
                    pcm.extend_from_slice(&v.to_le_bytes());
                }
                Ok(pcm)
            }
        }
    }
}

pub struct AudioFrameDecoder {
    spec: AudioStreamSpec,
    frame_samples: usize,
    opus: Option<OpusDecoder>,
}

impl AudioFrameDecoder {
    pub fn new(spec: AudioStreamSpec) -> Result<Self, CodecError> {
        let frame_samples =
            (spec.sample_rate as usize * usize::from(spec.frame_duration_ms)) / 1000;
        let opus = match spec.codec {
            AudioCodec::Opus => {
                let dec = OpusDecoder::new(spec.sample_rate as i32, usize::from(spec.channels))
                    .map_err(|e| CodecError::Opus(format!("{e:?}")))?;
                Some(dec)
            }
            AudioCodec::Pcm16Le => None,
        };
        Ok(Self {
            spec,
            frame_samples,
            opus,
        })
    }

    pub fn frame_samples(&self) -> usize {
        self.frame_samples
    }

    pub fn channels(&self) -> usize {
        usize::from(self.spec.channels)
    }

    /// Decodes a received packet into interleaved `f32` samples.
    pub fn decode_to_f32(&mut self, payload: &[u8], out_f32: &mut Vec<f32>) -> Result<(), CodecError> {
        let total_samples = self.frame_samples * self.channels();
        out_f32.resize(total_samples, 0.0);
        match &mut self.opus {
            Some(dec) => {
                let decoded = dec
                    .decode(payload, self.frame_samples, out_f32)
                    .map_err(|e| CodecError::Opus(format!("{e:?}")))?;
                out_f32.truncate(decoded * self.channels());
                Ok(())
            }
            None => {
                out_f32.clear();
                for chunk in payload.chunks_exact(2) {
                    let s = i16::from_le_bytes([chunk[0], chunk[1]]);
                    out_f32.push(s as f32 / 32768.0);
                }
                Ok(())
            }
        }
    }

    /// Packet Loss Concealment (PLC) or In-band FEC recovery when a packet is lost.
    pub fn conceal_loss_to_f32(
        &mut self,
        next_packet_for_fec: Option<&[u8]>,
        out_f32: &mut Vec<f32>,
    ) -> Result<(), CodecError> {
        let total_samples = self.frame_samples * self.channels();
        out_f32.resize(total_samples, 0.0);
        match &mut self.opus {
            Some(dec) => {
                let decoded = match next_packet_for_fec {
                    Some(next_pkt) if self.spec.fec => dec
                        .decode_fec(next_pkt, self.frame_samples, out_f32)
                        .map_err(|e| CodecError::Opus(format!("{e:?}")))?,
                    _ => dec
                        .decode(&[], self.frame_samples, out_f32)
                        .map_err(|e| CodecError::Opus(format!("{e:?}")))?,
                };
                out_f32.truncate(decoded * self.channels());
                Ok(())
            }
            None => {
                out_f32.fill(0.0);
                Ok(())
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use audioshare_protocol::AudioPreset;

    #[test]
    fn opus_encode_decode_and_plc_roundtrip() {
        for preset in [
            AudioPreset::LowLatency,
            AudioPreset::Balanced,
            AudioPreset::RelaySaver,
        ] {
            let spec = preset.spec();
            let mut enc = AudioFrameEncoder::new(spec).unwrap();
            let mut dec = AudioFrameDecoder::new(spec).unwrap();

            let total = enc.frame_samples() * 2;
            let mut input = Vec::with_capacity(total);
            for i in 0..enc.frame_samples() {
                let t = i as f32 / 48_000.0;
                let v = (2.0 * std::f32::consts::PI * 440.0 * t).sin() * 0.4;
                input.push(v);
                input.push(v);
            }

            let encoded = enc.encode_f32(&input).unwrap();
            assert!(!encoded.is_empty());
            assert!(encoded.len() < 600, "Opus packet unexpectedly large: {}", encoded.len());

            let mut decoded = Vec::new();
            dec.decode_to_f32(&encoded, &mut decoded).unwrap();
            assert_eq!(decoded.len(), total);

            let mut plc = Vec::new();
            dec.conceal_loss_to_f32(None, &mut plc).unwrap();
            assert_eq!(plc.len(), total);
        }
    }

    #[test]
    fn custom_5ms_gaming_opus_and_lossless_pcm_roundtrip() {
        let gaming = audioshare_protocol::AudioStreamSpec {
            codec: AudioCodec::Opus,
            sample_rate: 48_000,
            channels: 2,
            frame_duration_ms: 5,
            bitrate_kbps: 64,
            fec: false,
            target_jitter_ms: 10,
        }
        .sanitized();
        let mut g_enc = AudioFrameEncoder::new(gaming).unwrap();
        let mut g_dec = AudioFrameDecoder::new(gaming).unwrap();
        let g_in = vec![0.2f32; g_enc.frame_samples() * 2];
        let g_pkt = g_enc.encode_f32(&g_in).unwrap();
        let mut g_out = Vec::new();
        g_dec.decode_to_f32(&g_pkt, &mut g_out).unwrap();
        assert_eq!(g_out.len(), g_in.len());

        let lossless = audioshare_protocol::AudioStreamSpec {
            codec: AudioCodec::Pcm16Le,
            sample_rate: 48_000,
            channels: 2,
            frame_duration_ms: 5,
            bitrate_kbps: 1536,
            fec: false,
            target_jitter_ms: 800,
        }
        .sanitized();
        let mut l_enc = AudioFrameEncoder::new(lossless).unwrap();
        let mut l_dec = AudioFrameDecoder::new(lossless).unwrap();
        let l_in = vec![0.25f32; l_enc.frame_samples() * 2];
        let l_pkt = l_enc.encode_f32(&l_in).unwrap();
        assert_eq!(l_pkt.len(), 240 * 2 * 2); // 960 bytes, fits inside single UDP MTU
        let mut l_out = Vec::new();
        l_dec.decode_to_f32(&l_pkt, &mut l_out).unwrap();
        assert_eq!(l_out.len(), l_in.len());
    }
}
