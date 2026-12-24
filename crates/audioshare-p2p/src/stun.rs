use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, ToSocketAddrs, UdpSocket};
use std::time::Duration;

use crate::P2pError;

const STUN_MAGIC_COOKIE: u32 = 0x2112_A442;
const STUN_BINDING_REQUEST: u16 = 0x0001;
const STUN_BINDING_RESPONSE: u16 = 0x0101;
const ATTR_MAPPED_ADDRESS: u16 = 0x0001;
const ATTR_XOR_MAPPED_ADDRESS: u16 = 0x0020;

/// Public STUN servers ordered for reliability across mainland China & Taiwan/global networks.
pub const DEFAULT_STUN_SERVERS: &[&str] = &[
    "stun.miwifi.com:3478",
    "stun.cloudflare.com:3478",
    "stun.l.google.com:19302",
];

/// Builds a minimal RFC 5389 STUN Binding Request with a random 12-byte transaction ID.
pub fn build_binding_request(tx_id: &[u8; 12]) -> [u8; 20] {
    let mut buf = [0u8; 20];
    buf[0..2].copy_from_slice(&STUN_BINDING_REQUEST.to_be_bytes());
    buf[2..4].copy_from_slice(&0u16.to_be_bytes()); // message length = 0
    buf[4..8].copy_from_slice(&STUN_MAGIC_COOKIE.to_be_bytes());
    buf[8..20].copy_from_slice(tx_id);
    buf
}

/// Parses an RFC 5389 STUN Binding Success Response and extracts the public `SocketAddr`.
pub fn parse_binding_response(packet: &[u8], expected_tx_id: &[u8; 12]) -> Option<SocketAddr> {
    if packet.len() < 20 {
        return None;
    }
    let msg_type = u16::from_be_bytes([packet[0], packet[1]]);
    let msg_len = u16::from_be_bytes([packet[2], packet[3]]) as usize;
    let cookie = u32::from_be_bytes([packet[4], packet[5], packet[6], packet[7]]);
    if msg_type != STUN_BINDING_RESPONSE || cookie != STUN_MAGIC_COOKIE {
        return None;
    }
    if &packet[8..20] != expected_tx_id {
        return None;
    }
    let end = (20 + msg_len).min(packet.len());
    let mut offset = 20;
    let mut mapped_fallback: Option<SocketAddr> = None;

    while offset + 4 <= end {
        let attr_type = u16::from_be_bytes([packet[offset], packet[offset + 1]]);
        let attr_len = u16::from_be_bytes([packet[offset + 2], packet[offset + 3]]) as usize;
        offset += 4;
        if offset + attr_len > end {
            break;
        }
        let val = &packet[offset..offset + attr_len];
        match attr_type {
            ATTR_XOR_MAPPED_ADDRESS => {
                if let Some(addr) = parse_xor_mapped_addr(val, expected_tx_id) {
                    return Some(addr);
                }
            }
            ATTR_MAPPED_ADDRESS => {
                mapped_fallback = parse_mapped_addr(val);
            }
            _ => {}
        }
        // Attributes are padded to 4-byte boundaries.
        offset += (attr_len + 3) & !3;
    }

    mapped_fallback
}

fn parse_xor_mapped_addr(val: &[u8], tx_id: &[u8; 12]) -> Option<SocketAddr> {
    if val.len() < 8 {
        return None;
    }
    let family = val[1];
    let x_port = u16::from_be_bytes([val[2], val[3]]);
    let port = x_port ^ ((STUN_MAGIC_COOKIE >> 16) as u16);

    match family {
        0x01 => {
            let mut ip_bytes = [0u8; 4];
            let cookie_bytes = STUN_MAGIC_COOKIE.to_be_bytes();
            for i in 0..4 {
                ip_bytes[i] = val[4 + i] ^ cookie_bytes[i];
            }
            Some(SocketAddr::new(IpAddr::V4(Ipv4Addr::from(ip_bytes)), port))
        }
        0x02 if val.len() >= 20 => {
            let mut ip_bytes = [0u8; 16];
            let cookie_bytes = STUN_MAGIC_COOKIE.to_be_bytes();
            for i in 0..4 {
                ip_bytes[i] = val[4 + i] ^ cookie_bytes[i];
            }
            for i in 0..12 {
                ip_bytes[4 + i] = val[8 + i] ^ tx_id[i];
            }
            Some(SocketAddr::new(IpAddr::V6(Ipv6Addr::from(ip_bytes)), port))
        }
        _ => None,
    }
}

fn parse_mapped_addr(val: &[u8]) -> Option<SocketAddr> {
    if val.len() < 8 {
        return None;
    }
    let family = val[1];
    let port = u16::from_be_bytes([val[2], val[3]]);
    match family {
        0x01 => Some(SocketAddr::new(
            IpAddr::V4(Ipv4Addr::new(val[4], val[5], val[6], val[7])),
            port,
        )),
        _ => None,
    }
}

/// Discovers the public NAT-mapped `SocketAddr` for the given bound UDP socket (blocking helper).
pub fn discover_public_addr_blocking(socket: &UdpSocket) -> Result<SocketAddr, P2pError> {
    let orig_timeout = socket.read_timeout().ok().flatten();
    let _ = socket.set_read_timeout(Some(Duration::from_millis(700)));

    let mut recv_buf = [0u8; 512];
    let mut found: Option<SocketAddr> = None;

    for server in DEFAULT_STUN_SERVERS {
        let Ok(addrs) = server.to_socket_addrs() else {
            continue;
        };
        let Some(server_addr) = addrs.into_iter().find(|a| a.is_ipv4()) else {
            continue;
        };

        let mut tx_id = [0u8; 12];
        rand::RngCore::fill_bytes(&mut rand::thread_rng(), &mut tx_id);
        let req = build_binding_request(&tx_id);

        if socket.send_to(&req, server_addr).is_err() {
            continue;
        }

        // Wait up to a few reads in case unrelated packets arrive on the shared socket.
        for _ in 0..4 {
            match socket.recv_from(&mut recv_buf) {
                Ok((len, _)) => {
                    if let Some(mapped) = parse_binding_response(&recv_buf[..len], &tx_id) {
                        found = Some(mapped);
                        break;
                    }
                }
                Err(_) => break,
            }
        }

        if found.is_some() {
            break;
        }
    }

    let _ = socket.set_read_timeout(orig_timeout);
    found.ok_or(P2pError::StunTimeout)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_xor_mapped_ipv4_stun_response() {
        let tx_id = [1u8, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12];
        let target_ip = Ipv4Addr::new(114, 114, 114, 114);
        let target_port: u16 = 54321;

        let mut pkt = Vec::new();
        pkt.extend_from_slice(&STUN_BINDING_RESPONSE.to_be_bytes());
        pkt.extend_from_slice(&12u16.to_be_bytes()); // attr header (4) + body (8)
        pkt.extend_from_slice(&STUN_MAGIC_COOKIE.to_be_bytes());
        pkt.extend_from_slice(&tx_id);
        // XOR-MAPPED-ADDRESS attribute
        pkt.extend_from_slice(&ATTR_XOR_MAPPED_ADDRESS.to_be_bytes());
        pkt.extend_from_slice(&8u16.to_be_bytes());
        pkt.push(0); // reserved
        pkt.push(0x01); // IPv4
        let x_port = target_port ^ ((STUN_MAGIC_COOKIE >> 16) as u16);
        pkt.extend_from_slice(&x_port.to_be_bytes());
        let ip_bytes = target_ip.octets();
        let cookie_bytes = STUN_MAGIC_COOKIE.to_be_bytes();
        for i in 0..4 {
            pkt.push(ip_bytes[i] ^ cookie_bytes[i]);
        }

        assert_eq!(
            parse_binding_response(&pkt, &tx_id),
            Some(SocketAddr::new(IpAddr::V4(target_ip), target_port))
        );
    }
}
