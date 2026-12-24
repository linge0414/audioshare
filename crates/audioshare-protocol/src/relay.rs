use serde::{Deserialize, Serialize};

use crate::ControlMessage;

/// First byte prefix of WebSocket binary frames carrying an encrypted `AudioFrame` (Host -> Clients).
pub const RELAY_BINARY_AUDIO_TAG: u8 = 0x01;

/// First byte prefix of WebSocket binary frames carrying an E2EE reverse-mic packet (Client -> Host).
pub const RELAY_BINARY_MIC_TAG: u8 = 0x02;

/// Directed control-plane envelope routed through the Relay Server between Host and Clients.
/// Also routes future Milestone 5 P2P hole-punching signaling (`P2pOffer`, `P2pAnswer`, `P2pCandidate`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RelayControlEnvelope {
    /// Target peer: `"host"` or a specific relay-assigned `client_id`.
    pub to: String,
    /// Filled/verified by the relay server on delivery (`"host"` or sender `client_id`).
    #[serde(default)]
    pub from: String,
    pub payload: ControlMessage,
}

/// Server-generated lifecycle events delivered over WebSocket text frames.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "event", rename_all = "snake_case")]
pub enum RelayEvent {
    Joined {
        room: String,
        role: String,
        peer_id: String,
        host_online: bool,
        client_count: usize,
    },
    HostOnline,
    HostOffline,
    ClientJoined {
        client_id: String,
        client_count: usize,
    },
    ClientLeft {
        client_id: String,
        client_count: usize,
    },
    Error {
        message: String,
    },
}
