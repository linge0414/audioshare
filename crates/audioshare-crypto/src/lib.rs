use audioshare_protocol::AudioFrameHeader;
use base64::engine::general_purpose::STANDARD as B64;
use base64::Engine;
use chacha20poly1305::aead::{Aead, KeyInit, Payload};
use chacha20poly1305::{ChaCha20Poly1305, Nonce};
use ed25519_dalek::{Signature, Signer, SigningKey, Verifier, VerifyingKey};
use hkdf::Hkdf;
use rand::rngs::OsRng;
use rand::RngCore;
use sha2::{Digest, Sha256};
use thiserror::Error;
use x25519_dalek::{PublicKey as X25519PublicKey, StaticSecret};

const HKDF_INFO_PAIRING: &[u8] = b"audioshare-v1-x25519-keywrap";
const KEYWRAP_NONCE_LEN: usize = 12;
pub const AEAD_TAG_LEN: usize = 16;

#[derive(Debug, Error)]
pub enum CryptoError {
    #[error("invalid base64 encoding: {0}")]
    InvalidBase64(String),
    #[error("invalid key length: expected {expected}, got {actual}")]
    InvalidKeyLength { expected: usize, actual: usize },
    #[error("invalid public key bytes")]
    InvalidPublicKey,
    #[error("invalid signature")]
    InvalidSignature,
    #[error("HKDF key derivation failed")]
    KeyDerivationFailed,
    #[error("AEAD encryption failed")]
    EncryptFailed,
    #[error("AEAD decryption or authentication failed")]
    DecryptFailed,
}

/// Persistent Ed25519 device identity used for host/client trust verification.
#[derive(Clone)]
pub struct DeviceIdentity {
    signing_key: SigningKey,
}

impl DeviceIdentity {
    pub fn generate() -> Self {
        let mut secret = [0u8; 32];
        OsRng.fill_bytes(&mut secret);
        Self {
            signing_key: SigningKey::from_bytes(&secret),
        }
    }

    pub fn from_secret_bytes(bytes: &[u8]) -> Result<Self, CryptoError> {
        let arr: [u8; 32] = bytes.try_into().map_err(|_| CryptoError::InvalidKeyLength {
            expected: 32,
            actual: bytes.len(),
        })?;
        Ok(Self {
            signing_key: SigningKey::from_bytes(&arr),
        })
    }

    pub fn secret_bytes(&self) -> [u8; 32] {
        self.signing_key.to_bytes()
    }

    pub fn public_key_bytes(&self) -> [u8; 32] {
        self.signing_key.verifying_key().to_bytes()
    }

    pub fn public_key_b64(&self) -> String {
        B64.encode(self.public_key_bytes())
    }

    /// Short 8-character hex fingerprint for user confirmation / UI display.
    pub fn fingerprint(&self) -> String {
        fingerprint_of_pubkey(&self.public_key_bytes())
    }

    pub fn sign(&self, message: &[u8]) -> [u8; 64] {
        self.signing_key.sign(message).to_bytes()
    }

    pub fn verify(pubkey_bytes: &[u8], message: &[u8], sig_bytes: &[u8]) -> Result<(), CryptoError> {
        let pk: [u8; 32] = pubkey_bytes
            .try_into()
            .map_err(|_| CryptoError::InvalidKeyLength {
                expected: 32,
                actual: pubkey_bytes.len(),
            })?;
        let sig_arr: [u8; 64] = sig_bytes
            .try_into()
            .map_err(|_| CryptoError::InvalidKeyLength {
                expected: 64,
                actual: sig_bytes.len(),
            })?;
        let vk = VerifyingKey::from_bytes(&pk).map_err(|_| CryptoError::InvalidPublicKey)?;
        let sig = Signature::from_bytes(&sig_arr);
        vk.verify(message, &sig)
            .map_err(|_| CryptoError::InvalidSignature)
    }
}

pub fn fingerprint_of_pubkey(pubkey: &[u8]) -> String {
    let hash = Sha256::digest(pubkey);
    format!(
        "{:02X}{:02X}-{:02X}{:02X}",
        hash[0], hash[1], hash[2], hash[3]
    )
}

/// Ephemeral X25519 keypair used per connection to derive a shared key-wrap secret.
pub struct KeyExchangeSession {
    secret: StaticSecret,
    public: X25519PublicKey,
}

impl KeyExchangeSession {
    pub fn generate() -> Self {
        let secret = StaticSecret::random_from_rng(OsRng);
        let public = X25519PublicKey::from(&secret);
        Self { secret, public }
    }

    pub fn public_key_bytes(&self) -> [u8; 32] {
        self.public.to_bytes()
    }

    pub fn public_key_b64(&self) -> String {
        B64.encode(self.public_key_bytes())
    }

    pub fn derive_wrap_key_from_b64(&self, peer_pub_b64: &str) -> Result<[u8; 32], CryptoError> {
        let raw = B64
            .decode(peer_pub_b64)
            .map_err(|e| CryptoError::InvalidBase64(e.to_string()))?;
        let arr: [u8; 32] = raw.try_into().map_err(|v: Vec<u8>| CryptoError::InvalidKeyLength {
            expected: 32,
            actual: v.len(),
        })?;
        self.derive_wrap_key(&arr)
    }

    pub fn derive_wrap_key(&self, peer_pub_bytes: &[u8; 32]) -> Result<[u8; 32], CryptoError> {
        let peer_pub = X25519PublicKey::from(*peer_pub_bytes);
        let shared = self.secret.diffie_hellman(&peer_pub);
        let hk = Hkdf::<Sha256>::new(None, shared.as_bytes());
        let mut okm = [0u8; 32];
        hk.expand(HKDF_INFO_PAIRING, &mut okm)
            .map_err(|_| CryptoError::KeyDerivationFailed)?;
        Ok(okm)
    }
}

/// Symmetric ChaCha20-Poly1305 room audio key shared with all trusted peers in a 1-to-N session.
#[derive(Clone)]
pub struct RoomAudioKey {
    key_id: u32,
    key_bytes: [u8; 32],
    cipher: ChaCha20Poly1305,
}

impl RoomAudioKey {
    pub fn generate(key_id: u32) -> Self {
        let mut key_bytes = [0u8; 32];
        OsRng.fill_bytes(&mut key_bytes);
        Self::from_bytes(key_id, key_bytes)
    }

    pub fn from_bytes(key_id: u32, key_bytes: [u8; 32]) -> Self {
        let cipher = ChaCha20Poly1305::new(&key_bytes.into());
        Self {
            key_id,
            key_bytes,
            cipher,
        }
    }

    pub fn key_id(&self) -> u32 {
        self.key_id
    }

    pub fn fingerprint(&self) -> String {
        fingerprint_of_pubkey(&self.key_bytes)
    }

    /// Encrypts an audio payload using the 20-byte `AudioFrameHeader` as AEAD AAD.
    /// Note: caller must set `header.payload_len` to `plaintext.len() + AEAD_TAG_LEN`
    /// BEFORE calling `seal_frame` so AAD matches wire bytes identically on both sides!
    pub fn seal_frame(
        &self,
        header: &AudioFrameHeader,
        plaintext: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        let nonce_bytes = header.aead_nonce();
        let nonce = Nonce::from_slice(&nonce_bytes);
        let aad = header.to_bytes();
        self.cipher
            .encrypt(
                nonce,
                Payload {
                    msg: plaintext,
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::EncryptFailed)
    }

    /// Decrypts and authenticates an encrypted audio payload against its 20-byte wire header.
    pub fn open_frame(
        &self,
        header: &AudioFrameHeader,
        ciphertext: &[u8],
    ) -> Result<Vec<u8>, CryptoError> {
        let nonce_bytes = header.aead_nonce();
        let nonce = Nonce::from_slice(&nonce_bytes);
        let aad = header.to_bytes();
        self.cipher
            .decrypt(
                nonce,
                Payload {
                    msg: ciphertext,
                    aad: &aad,
                },
            )
            .map_err(|_| CryptoError::DecryptFailed)
    }

    /// Wraps this RoomAudioKey for a specific peer using their X25519-derived wrap key.
    pub fn wrap_for_peer_b64(&self, wrap_key: &[u8; 32]) -> Result<String, CryptoError> {
        let cipher = ChaCha20Poly1305::new(wrap_key.into());
        let mut nonce_bytes = [0u8; KEYWRAP_NONCE_LEN];
        OsRng.fill_bytes(&mut nonce_bytes);
        let nonce = Nonce::from_slice(&nonce_bytes);
        let ciphertext = cipher
            .encrypt(nonce, self.key_bytes.as_ref())
            .map_err(|_| CryptoError::EncryptFailed)?;
        let mut out = Vec::with_capacity(KEYWRAP_NONCE_LEN + ciphertext.len());
        out.extend_from_slice(&nonce_bytes);
        out.extend_from_slice(&ciphertext);
        Ok(B64.encode(out))
    }

    /// Unwraps a RoomAudioKey received from the PC host.
    pub fn unwrap_from_peer_b64(
        key_id: u32,
        wrap_key: &[u8; 32],
        wrapped_b64: &str,
    ) -> Result<Self, CryptoError> {
        let raw = B64
            .decode(wrapped_b64)
            .map_err(|e| CryptoError::InvalidBase64(e.to_string()))?;
        if raw.len() < KEYWRAP_NONCE_LEN + 32 + AEAD_TAG_LEN {
            return Err(CryptoError::DecryptFailed);
        }
        let (nonce_bytes, ciphertext) = raw.split_at(KEYWRAP_NONCE_LEN);
        let cipher = ChaCha20Poly1305::new(wrap_key.into());
        let plaintext = cipher
            .decrypt(Nonce::from_slice(nonce_bytes), ciphertext)
            .map_err(|_| CryptoError::DecryptFailed)?;
        let key_bytes: [u8; 32] = plaintext
            .try_into()
            .map_err(|_| CryptoError::DecryptFailed)?;
        Ok(Self::from_bytes(key_id, key_bytes))
    }

    /// Encrypts an `ASMIC1` reverse-mic packet for uplink over Relay WSS.
    /// Uses a random 12-byte nonce + fixed AAD `"ASMIC1-E2EE"` so nonces never collide
    /// with downlink audio frames or across multiple phones.
    /// Output layout: `[nonce (12B) || ciphertext || tag (16B)]`.
    pub fn seal_mic_packet(&self, plaintext: &[u8]) -> Result<Vec<u8>, CryptoError> {
        let cipher = ChaCha20Poly1305::new((&self.key_bytes).into());
        let mut nonce_bytes = [0u8; KEYWRAP_NONCE_LEN];
        OsRng.fill_bytes(&mut nonce_bytes);
        let ciphertext = cipher
            .encrypt(
                Nonce::from_slice(&nonce_bytes),
                Payload {
                    msg: plaintext,
                    aad: b"ASMIC1-E2EE",
                },
            )
            .map_err(|_| CryptoError::EncryptFailed)?;
        let mut out = Vec::with_capacity(KEYWRAP_NONCE_LEN + ciphertext.len());
        out.extend_from_slice(&nonce_bytes);
        out.extend_from_slice(&ciphertext);
        Ok(out)
    }

    /// Decrypts a reverse-mic packet sealed with `seal_mic_packet`.
    pub fn open_mic_packet(&self, sealed: &[u8]) -> Result<Vec<u8>, CryptoError> {
        if sealed.len() < KEYWRAP_NONCE_LEN + AEAD_TAG_LEN {
            return Err(CryptoError::DecryptFailed);
        }
        let (nonce_bytes, ciphertext) = sealed.split_at(KEYWRAP_NONCE_LEN);
        let cipher = ChaCha20Poly1305::new((&self.key_bytes).into());
        cipher
            .decrypt(
                Nonce::from_slice(nonce_bytes),
                Payload {
                    msg: ciphertext,
                    aad: b"ASMIC1-E2EE",
                },
            )
            .map_err(|_| CryptoError::DecryptFailed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use audioshare_protocol::{AudioFrame, FrameFlags, PROTOCOL_VERSION};

    #[test]
    fn x25519_key_wrap_and_e2ee_frame_roundtrip() {
        let pc_kex = KeyExchangeSession::generate();
        let phone_kex = KeyExchangeSession::generate();

        let pc_wrap = pc_kex
            .derive_wrap_key_from_b64(&phone_kex.public_key_b64())
            .unwrap();
        let phone_wrap = phone_kex
            .derive_wrap_key_from_b64(&pc_kex.public_key_b64())
            .unwrap();
        assert_eq!(pc_wrap, phone_wrap);

        let pc_room_key = RoomAudioKey::generate(7);
        let wrapped = pc_room_key.wrap_for_peer_b64(&pc_wrap).unwrap();
        let phone_room_key = RoomAudioKey::unwrap_from_peer_b64(7, &phone_wrap, &wrapped).unwrap();

        let plaintext = b"opus-encoded-audio-frame-bytes";
        let header = AudioFrameHeader {
            version: PROTOCOL_VERSION,
            flags: FrameFlags::new(FrameFlags::ENCRYPTED | FrameFlags::CODEC_OPUS),
            stream_id: 1,
            seq: 42,
            timestamp_samples: 960 * 42,
            key_id: pc_room_key.key_id(),
            payload_len: (plaintext.len() + AEAD_TAG_LEN) as u16,
            reserved: 0,
        };

        let ciphertext = pc_room_key.seal_frame(&header, plaintext).unwrap();
        let wire = AudioFrame {
            header,
            payload: ciphertext,
        }
        .to_bytes();

        let decoded = AudioFrame::decode(&wire).unwrap();
        let decrypted = phone_room_key
            .open_frame(&decoded.header, &decoded.payload)
            .unwrap();
        assert_eq!(decrypted, plaintext);

        // Tampering with header seq must fail AEAD authentication.
        let mut tampered = decoded.header;
        tampered.seq += 1;
        assert!(phone_room_key.open_frame(&tampered, &decoded.payload).is_err());
    }

    #[test]
    fn ed25519_identity_sign_and_verify() {
        let id = DeviceIdentity::generate();
        let msg = b"audioshare-challenge-123";
        let sig = id.sign(msg);
        DeviceIdentity::verify(&id.public_key_bytes(), msg, &sig).unwrap();
        assert!(DeviceIdentity::verify(&id.public_key_bytes(), b"wrong", &sig).is_err());
    }

    #[test]
    fn mic_packet_e2ee_roundtrip_and_tamper_rejected() {
        let key = RoomAudioKey::generate(3);
        let plain = b"ASMIC1\x00\x00\x00\x00\x01\x18hello-mic";
        let mut sealed = key.seal_mic_packet(plain).unwrap();
        assert_eq!(key.open_mic_packet(&sealed).unwrap(), plain);

        let last = sealed.len() - 1;
        sealed[last] ^= 0xFF;
        assert!(key.open_mic_packet(&sealed).is_err());

        let wrong_key = RoomAudioKey::generate(4);
        assert!(wrong_key.open_mic_packet(&key.seal_mic_packet(plain).unwrap()).is_err());
    }
}
