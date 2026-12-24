pub mod stun;

use std::net::SocketAddr;

use audioshare_protocol::P2pCandidateKind;
use serde::{Deserialize, Serialize};
use thiserror::Error;

/// 8-byte magic prefixes for UDP hole-punching control packets.
/// Starts with `'A'` (0x41), unambiguously distinct from `AudioFrame` version `0x01`.
pub const P2P_PING_MAGIC: &[u8; 8] = b"ASP2PPNG";
pub const P2P_PONG_MAGIC: &[u8; 8] = b"ASP2PPON";
pub const P2P_CTRL_LEN: usize = 8 + 8; // magic + 64-bit session token/nonce

#[derive(Debug, Error)]
pub enum P2pError {
    #[error("STUN IO error: {0}")]
    Io(#[from] std::io::Error),
    #[error("invalid STUN response")]
    InvalidStunResponse,
    #[error("STUN discovery timed out across all servers")]
    StunTimeout,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct P2pCandidate {
    pub addr: String,
    pub kind: P2pCandidateKind,
}

/// JSON payload serialized inside `ControlMessage::P2pOffer` / `P2pAnswer`.
#[derive(Debug, Clone, Serialize, Deserialize, PartialEq, Eq)]
pub struct P2pSignalPayload {
    /// 16-hex-char random token used to authenticate UDP PING/PONG packets on this session.
    pub token_hex: String,
    pub candidates: Vec<P2pCandidate>,
}

impl P2pSignalPayload {
    pub fn parse_token_bytes(&self) -> Option<[u8; 8]> {
        if self.token_hex.len() != 16 {
            return None;
        }
        let mut out = [0u8; 8];
        for i in 0..8 {
            out[i] = u8::from_str_radix(&self.token_hex[i * 2..i * 2 + 2], 16).ok()?;
        }
        Some(out)
    }

    pub fn parsed_addrs(&self) -> Vec<SocketAddr> {
        self.candidates
            .iter()
            .filter_map(|c| c.addr.parse::<SocketAddr>().ok())
            .collect()
    }
}

pub fn random_token_bytes() -> [u8; 8] {
    let mut b = [0u8; 8];
    rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut b);
    b
}

pub fn encode_token_hex(token: &[u8; 8]) -> String {
    let mut s = String::with_capacity(16);
    for byte in token {
        s.push_str(&format!("{byte:02x}"));
    }
    s
}

pub fn build_ping_packet(token: &[u8; 8]) -> [u8; P2P_CTRL_LEN] {
    let mut buf = [0u8; P2P_CTRL_LEN];
    buf[..8].copy_from_slice(P2P_PING_MAGIC);
    buf[8..16].copy_from_slice(token);
    buf
}

pub fn build_pong_packet(token: &[u8; 8]) -> [u8; P2P_CTRL_LEN] {
    let mut buf = [0u8; P2P_CTRL_LEN];
    buf[..8].copy_from_slice(P2P_PONG_MAGIC);
    buf[8..16].copy_from_slice(token);
    buf
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum P2pCtrlPacket {
    Ping([u8; 8]),
    Pong([u8; 8]),
}

pub fn parse_ctrl_packet(buf: &[u8]) -> Option<P2pCtrlPacket> {
    if buf.len() != P2P_CTRL_LEN {
        return None;
    }
    let mut token = [0u8; 8];
    token.copy_from_slice(&buf[8..16]);
    if &buf[..8] == P2P_PING_MAGIC {
        Some(P2pCtrlPacket::Ping(token))
    } else if &buf[..8] == P2P_PONG_MAGIC {
        Some(P2pCtrlPacket::Pong(token))
    } else {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ctrl_packet_roundtrip_and_disjoint_from_audio_frame() {
        let tok = random_token_bytes();
        let ping = build_ping_packet(&tok);
        let pong = build_pong_packet(&tok);
        assert_ne!(ping[0], audioshare_protocol::PROTOCOL_VERSION);
        assert_eq!(parse_ctrl_packet(&ping), Some(P2pCtrlPacket::Ping(tok)));
        assert_eq!(parse_ctrl_packet(&pong), Some(P2pCtrlPacket::Pong(tok)));
        assert_eq!(parse_ctrl_packet(&[0x01; 16]), None);
    }

    #[test]
    fn signal_payload_json_and_token_roundtrip() {
        let tok = [0x12, 0x34, 0xAB, 0xCD, 0x00, 0xFF, 0x56, 0x78];
        let payload = P2pSignalPayload {
            token_hex: encode_token_hex(&tok),
            candidates: vec![P2pCandidate {
                addr: "192.168.1.10:19000".into(),
                kind: P2pCandidateKind::Host,
            }],
        };
        let raw = serde_json::to_string(&payload).unwrap();
        let decoded: P2pSignalPayload = serde_json::from_str(&raw).unwrap();
        assert_eq!(decoded.parse_token_bytes(), Some(tok));
        assert_eq!(
            decoded.parsed_addrs(),
            vec!["192.168.1.10:19000".parse().unwrap()]
        );
    }
}
