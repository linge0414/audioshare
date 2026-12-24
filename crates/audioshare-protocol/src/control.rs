use serde::{Deserialize, Serialize};

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AudioCodec {
    Pcm16Le,
    Opus,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum AudioPreset {
    /// Video / lip-sync priority (10ms Opus, 96 kbps, ~20ms jitter target).
    LowLatency,
    /// Daily music & office listening (20ms Opus, 128 kbps, ~40ms jitter target).
    Balanced,
    /// Public relay / mobile network (20ms Opus, 64 kbps + FEC, ~100ms jitter target).
    RelaySaver,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
pub struct AudioStreamSpec {
    pub codec: AudioCodec,
    pub sample_rate: u32,
    pub channels: u16,
    pub frame_duration_ms: u16,
    pub bitrate_kbps: u16,
    pub fec: bool,
    pub target_jitter_ms: u16,
}

impl AudioStreamSpec {
    /// Validates and clamps a custom client-requested stream specification into safe ranges.
    /// - `sample_rate`: fixed at 48_000 Hz
    /// - `channels`: fixed at 2 (stereo)
    /// - `frame_duration_ms`: 5, 10, or 20 ms
    /// - `bitrate_kbps`: 32..=320 for Opus, 1536 for lossless PCM16LE
    /// - `target_jitter_ms`: 10..=3000 ms (up to 3 seconds for ultra-stable music playback)
    pub fn sanitized(self) -> Self {
        let frame_duration_ms = match self.frame_duration_ms {
            0..=7 => 5,
            8..=15 => 10,
            _ => 20,
        };
        let (bitrate_kbps, fec, actual_frame_ms) = match self.codec {
            AudioCodec::Opus => (self.bitrate_kbps.clamp(32, 320), self.fec, frame_duration_ms),
            // Keep PCM16LE at 5ms (960B) or 10ms (1920B) so UDP stays friendly; default to 5ms if 20ms (3840B) would bloat packets.
            AudioCodec::Pcm16Le => (1536, false, frame_duration_ms.min(10)),
        };
        Self {
            codec: self.codec,
            sample_rate: 48_000,
            channels: 2,
            frame_duration_ms: actual_frame_ms,
            bitrate_kbps,
            fec,
            target_jitter_ms: self.target_jitter_ms.clamp(10, 3000),
        }
    }
}

impl AudioPreset {
    pub const fn spec(self) -> AudioStreamSpec {
        match self {
            AudioPreset::LowLatency => AudioStreamSpec {
                codec: AudioCodec::Opus,
                sample_rate: 48_000,
                channels: 2,
                frame_duration_ms: 10,
                bitrate_kbps: 96,
                fec: false,
                target_jitter_ms: 20,
            },
            AudioPreset::Balanced => AudioStreamSpec {
                codec: AudioCodec::Opus,
                sample_rate: 48_000,
                channels: 2,
                frame_duration_ms: 20,
                bitrate_kbps: 128,
                fec: true,
                target_jitter_ms: 40,
            },
            AudioPreset::RelaySaver => AudioStreamSpec {
                codec: AudioCodec::Opus,
                sample_rate: 48_000,
                channels: 2,
                frame_duration_ms: 20,
                bitrate_kbps: 64,
                fec: true,
                target_jitter_ms: 100,
            },
        }
    }

    /// Raw PCM16LE 48kHz stereo 10ms spec (1920 bytes/packet, fits in a single Ethernet MTU?
    /// 480 samples * 2ch * 2B = 1920B; 5ms = 960B fits comfortably inside standard 1500B MTU!).
    pub const fn mvp_pcm_lan_spec() -> AudioStreamSpec {
        AudioStreamSpec {
            codec: AudioCodec::Pcm16Le,
            sample_rate: 48_000,
            channels: 2,
            frame_duration_ms: 5,
            bitrate_kbps: 1536,
            fec: false,
            target_jitter_ms: 20,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum P2pCandidateKind {
    Host,
    ServerReflexive,
    Relay,
}

/// Control plane messages carried over TCP (LAN/USB) or WSS (Relay).
/// Includes reserved P2P signaling variants for Milestone 5 hole punching.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ControlMessage {
    Hello {
        device_id: String,
        device_name: String,
        ed25519_pub_b64: String,
        protocol_version: u8,
        /// UDP port on which the client listens for LAN audio frames (if using LAN mode).
        udp_listen_port: Option<u16>,
    },
    Welcome {
        host_device_id: String,
        host_name: String,
        stream_id: u16,
        spec: AudioStreamSpec,
    },
    KeyExchange {
        x25519_pub_b64: String,
        encrypted_room_key_b64: Option<String>,
        key_id: u32,
    },
    StreamConfig {
        preset: AudioPreset,
        spec: AudioStreamSpec,
    },
    Heartbeat {
        client_time_ms: u64,
        lost_packets: u32,
        jitter_ms: u16,
        #[serde(default)]
        rtt_ms: Option<u32>,
    },
    HeartbeatAck {
        client_time_ms: u64,
        host_time_ms: u64,
    },
    /// Reserved for M5 P2P hole-punching over WSS signaling.
    P2pOffer {
        sdp_or_quic_params: String,
    },
    P2pAnswer {
        sdp_or_quic_params: String,
    },
    P2pCandidate {
        addr: String,
        kind: P2pCandidateKind,
    },
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sanitized_spec_clamps_custom_tuning_safely() {
        let extreme_opus = AudioStreamSpec {
            codec: AudioCodec::Opus,
            sample_rate: 44_100,
            channels: 1,
            frame_duration_ms: 5,
            bitrate_kbps: 999,
            fec: true,
            target_jitter_ms: 9000,
        }
        .sanitized();
        assert_eq!(extreme_opus.sample_rate, 48_000);
        assert_eq!(extreme_opus.channels, 2);
        assert_eq!(extreme_opus.frame_duration_ms, 5);
        assert_eq!(extreme_opus.bitrate_kbps, 320);
        assert_eq!(extreme_opus.target_jitter_ms, 3000);

        let lossless_pcm = AudioStreamSpec {
            codec: AudioCodec::Pcm16Le,
            sample_rate: 48_000,
            channels: 2,
            frame_duration_ms: 20,
            bitrate_kbps: 128,
            fec: true,
            target_jitter_ms: 800,
        }
        .sanitized();
        assert_eq!(lossless_pcm.frame_duration_ms, 10);
        assert_eq!(lossless_pcm.bitrate_kbps, 1536);
        assert!(!lossless_pcm.fec);
        assert_eq!(lossless_pcm.target_jitter_ms, 800);
    }

    #[test]
    fn control_message_json_roundtrip() {
        let msg = ControlMessage::Welcome {
            host_device_id: "pc-office-01".into(),
            host_name: "Office-PC".into(),
            stream_id: 1,
            spec: AudioPreset::Balanced.spec(),
        };
        let raw = serde_json::to_string(&msg).unwrap();
        let parsed: ControlMessage = serde_json::from_str(&raw).unwrap();
        assert_eq!(parsed, msg);
    }
}
