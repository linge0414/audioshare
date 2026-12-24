use thiserror::Error;

pub const PROTOCOL_VERSION: u8 = 0x01;
pub const AUDIO_FRAME_HEADER_LEN: usize = 20;
/// Maximum payload size per audio frame (fits comfortably inside LAN/USB frames;
/// 20ms of 48kHz stereo PCM16LE is 3840 bytes, Opus is typically 80-400 bytes).
pub const MAX_AUDIO_FRAME_LEN: usize = 8192;

#[derive(Debug, Error, PartialEq, Eq)]
pub enum ProtocolError {
    #[error("packet too short: expected at least {expected} bytes, got {actual}")]
    PacketTooShort { expected: usize, actual: usize },
    #[error("unsupported protocol version: {0}")]
    UnsupportedVersion(u8),
    #[error("payload length {0} exceeds maximum {MAX_AUDIO_FRAME_LEN}")]
    PayloadTooLarge(usize),
    #[error("payload length mismatch: header declares {declared} bytes, buffer has {actual}")]
    PayloadLengthMismatch { declared: usize, actual: usize },
}

/// Bitflags carried in `AudioFrameHeader.flags`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub struct FrameFlags(pub u8);

impl FrameFlags {
    pub const ENCRYPTED: u8 = 1 << 0;
    pub const CODEC_OPUS: u8 = 1 << 1;
    pub const SILENCE_DTX: u8 = 1 << 2;

    pub const fn new(bits: u8) -> Self {
        Self(bits)
    }

    pub const fn is_encrypted(self) -> bool {
        (self.0 & Self::ENCRYPTED) != 0
    }

    pub const fn is_opus(self) -> bool {
        (self.0 & Self::CODEC_OPUS) != 0
    }

    pub const fn is_silence(self) -> bool {
        (self.0 & Self::SILENCE_DTX) != 0
    }
}

/// 20-byte fixed header shared across UDP, USB TCP, and Relay WSS transports.
/// Also used verbatim as AEAD Associated Data (AAD) when `ENCRYPTED` flag is set.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AudioFrameHeader {
    pub version: u8,
    pub flags: FrameFlags,
    pub stream_id: u16,
    pub seq: u32,
    /// Monotonic sample counter (at 48kHz) for jitter buffer & drift tracking.
    pub timestamp_samples: u32,
    pub key_id: u32,
    pub payload_len: u16,
    pub reserved: u16,
}

impl AudioFrameHeader {
    pub fn to_bytes(&self) -> [u8; AUDIO_FRAME_HEADER_LEN] {
        let mut buf = [0u8; AUDIO_FRAME_HEADER_LEN];
        buf[0] = self.version;
        buf[1] = self.flags.0;
        buf[2..4].copy_from_slice(&self.stream_id.to_be_bytes());
        buf[4..8].copy_from_slice(&self.seq.to_be_bytes());
        buf[8..12].copy_from_slice(&self.timestamp_samples.to_be_bytes());
        buf[12..16].copy_from_slice(&self.key_id.to_be_bytes());
        buf[16..18].copy_from_slice(&self.payload_len.to_be_bytes());
        buf[18..20].copy_from_slice(&self.reserved.to_be_bytes());
        buf
    }

    pub fn from_bytes(buf: &[u8]) -> Result<Self, ProtocolError> {
        if buf.len() < AUDIO_FRAME_HEADER_LEN {
            return Err(ProtocolError::PacketTooShort {
                expected: AUDIO_FRAME_HEADER_LEN,
                actual: buf.len(),
            });
        }
        let version = buf[0];
        if version != PROTOCOL_VERSION {
            return Err(ProtocolError::UnsupportedVersion(version));
        }
        let payload_len = u16::from_be_bytes([buf[16], buf[17]]);
        if usize::from(payload_len) > MAX_AUDIO_FRAME_LEN {
            return Err(ProtocolError::PayloadTooLarge(usize::from(payload_len)));
        }
        Ok(Self {
            version,
            flags: FrameFlags(buf[1]),
            stream_id: u16::from_be_bytes([buf[2], buf[3]]),
            seq: u32::from_be_bytes([buf[4], buf[5], buf[6], buf[7]]),
            timestamp_samples: u32::from_be_bytes([buf[8], buf[9], buf[10], buf[11]]),
            key_id: u32::from_be_bytes([buf[12], buf[13], buf[14], buf[15]]),
            payload_len,
            reserved: u16::from_be_bytes([buf[18], buf[19]]),
        })
    }

    /// 12-byte unique AEAD nonce derived from `(stream_id, key_id, seq)`.
    pub fn aead_nonce(&self) -> [u8; 12] {
        let mut nonce = [0u8; 12];
        nonce[0..2].copy_from_slice(&self.stream_id.to_be_bytes());
        nonce[2..6].copy_from_slice(&self.key_id.to_be_bytes());
        nonce[6..10].copy_from_slice(&self.seq.to_be_bytes());
        nonce
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioFrame {
    pub header: AudioFrameHeader,
    pub payload: Vec<u8>,
}

impl AudioFrame {
    pub fn new(
        flags: FrameFlags,
        stream_id: u16,
        seq: u32,
        timestamp_samples: u32,
        key_id: u32,
        payload: Vec<u8>,
    ) -> Result<Self, ProtocolError> {
        if payload.len() > MAX_AUDIO_FRAME_LEN {
            return Err(ProtocolError::PayloadTooLarge(payload.len()));
        }
        let header = AudioFrameHeader {
            version: PROTOCOL_VERSION,
            flags,
            stream_id,
            seq,
            timestamp_samples,
            key_id,
            payload_len: payload.len() as u16,
            reserved: 0,
        };
        Ok(Self { header, payload })
    }

    pub fn encode(&self, out: &mut Vec<u8>) {
        out.reserve(AUDIO_FRAME_HEADER_LEN + self.payload.len());
        out.extend_from_slice(&self.header.to_bytes());
        out.extend_from_slice(&self.payload);
    }

    pub fn to_bytes(&self) -> Vec<u8> {
        let mut out = Vec::with_capacity(AUDIO_FRAME_HEADER_LEN + self.payload.len());
        self.encode(&mut out);
        out
    }

    /// Encodes frame with a 2-byte big-endian length prefix for stream transports (USB TCP).
    pub fn to_tcp_framed_bytes(&self) -> Vec<u8> {
        let frame_len = (AUDIO_FRAME_HEADER_LEN + self.payload.len()) as u16;
        let mut out = Vec::with_capacity(2 + usize::from(frame_len));
        out.extend_from_slice(&frame_len.to_be_bytes());
        self.encode(&mut out);
        out
    }

    pub fn decode(buf: &[u8]) -> Result<Self, ProtocolError> {
        let header = AudioFrameHeader::from_bytes(buf)?;
        let expected_total = AUDIO_FRAME_HEADER_LEN + usize::from(header.payload_len);
        if buf.len() < expected_total {
            return Err(ProtocolError::PayloadLengthMismatch {
                declared: usize::from(header.payload_len),
                actual: buf.len() - AUDIO_FRAME_HEADER_LEN,
            });
        }
        let payload = buf[AUDIO_FRAME_HEADER_LEN..expected_total].to_vec();
        Ok(Self { header, payload })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_audio_frame() {
        let payload = vec![1u8, 2, 3, 4, 5, 6, 7, 8];
        let frame = AudioFrame::new(
            FrameFlags::new(FrameFlags::CODEC_OPUS | FrameFlags::ENCRYPTED),
            42,
            1001,
            480_000,
            7,
            payload.clone(),
        )
        .unwrap();

        let bytes = frame.to_bytes();
        assert_eq!(bytes.len(), AUDIO_FRAME_HEADER_LEN + payload.len());

        let decoded = AudioFrame::decode(&bytes).unwrap();
        assert_eq!(decoded, frame);
        assert!(decoded.header.flags.is_opus());
        assert!(decoded.header.flags.is_encrypted());
        assert!(!decoded.header.flags.is_silence());
    }

    #[test]
    fn tcp_framing_prefixes_length() {
        let frame = AudioFrame::new(FrameFlags::default(), 1, 2, 3, 0, vec![0xAA; 16]).unwrap();
        let tcp_bytes = frame.to_tcp_framed_bytes();
        let declared_len = u16::from_be_bytes([tcp_bytes[0], tcp_bytes[1]]) as usize;
        assert_eq!(declared_len, AUDIO_FRAME_HEADER_LEN + 16);
        let decoded = AudioFrame::decode(&tcp_bytes[2..]).unwrap();
        assert_eq!(decoded, frame);
    }

    #[test]
    fn rejects_invalid_version_and_truncated_payload() {
        let mut bad = vec![0u8; AUDIO_FRAME_HEADER_LEN];
        bad[0] = 99;
        assert_eq!(
            AudioFrame::decode(&bad),
            Err(ProtocolError::UnsupportedVersion(99))
        );

        let frame = AudioFrame::new(FrameFlags::default(), 1, 1, 0, 0, vec![9u8; 32]).unwrap();
        let mut bytes = frame.to_bytes();
        bytes.truncate(AUDIO_FRAME_HEADER_LEN + 10);
        assert_eq!(
            AudioFrame::decode(&bytes),
            Err(ProtocolError::PayloadLengthMismatch {
                declared: 32,
                actual: 10
            })
        );
    }
}
