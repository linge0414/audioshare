use std::collections::HashMap;
use std::sync::atomic::{AtomicI64, Ordering};
use std::sync::{Arc, Mutex, OnceLock};

use audioshare_core::{PullStatus, ReceiverPipeline};
use audioshare_crypto::{KeyExchangeSession, RoomAudioKey};
use audioshare_protocol::{AudioStreamSpec, PROTOCOL_VERSION, RELAY_BINARY_MIC_TAG};
use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{jboolean, jbyteArray, jint, jlong, jstring, JNI_FALSE, JNI_TRUE};
use jni::JNIEnv;
use serde::Serialize;

struct AndroidSession {
    kex: KeyExchangeSession,
    room_key: Option<RoomAudioKey>,
    pipeline: Option<ReceiverPipeline>,
    packet_scratch: Vec<i8>,
    pcm_scratch: Vec<u8>,
}

/// Safe `Arc`-backed session registry keyed by monotonic integer IDs.
/// Eliminates all raw-pointer use-after-free crashes when switching scenes concurrently
/// from OkHttp, P2P UDP, playout, and UI threads.
fn sessions() -> &'static Mutex<HashMap<jlong, Arc<Mutex<AndroidSession>>>> {
    static REGISTRY: OnceLock<Mutex<HashMap<jlong, Arc<Mutex<AndroidSession>>>>> = OnceLock::new();
    REGISTRY.get_or_init(|| Mutex::new(HashMap::new()))
}

fn next_session_id() -> jlong {
    static COUNTER: AtomicI64 = AtomicI64::new(1);
    COUNTER.fetch_add(1, Ordering::Relaxed)
}

fn get_session(handle: jlong) -> Option<Arc<Mutex<AndroidSession>>> {
    if handle <= 0 {
        return None;
    }
    sessions().lock().ok()?.get(&handle).cloned()
}

#[derive(Serialize)]
struct MetricsDto {
    buffered_ms: u32,
    target_ms: u32,
    jitter_ms: f32,
    packets_received: u64,
    packets_lost: u64,
    plc_frames: u64,
    late_dropped: u64,
    overflow_dropped: u64,
    drift_ppm: i32,
    encrypted: bool,
    decrypt_errors: u64,
    decode_errors: u64,
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_coreVersion(
    env: JNIEnv,
    _class: JClass,
) -> jstring {
    let text = format!(
        "audioshare-core v{} (proto v{} · Opus + E2EE + JitterBuf)",
        env!("CARGO_PKG_VERSION"),
        PROTOCOL_VERSION
    );
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_createSession(
    _env: JNIEnv,
    _class: JClass,
) -> jlong {
    let id = next_session_id();
    let session = Arc::new(Mutex::new(AndroidSession {
        kex: KeyExchangeSession::generate(),
        room_key: None,
        pipeline: None,
        packet_scratch: Vec::new(),
        pcm_scratch: Vec::with_capacity(4096),
    }));
    if let Ok(mut map) = sessions().lock() {
        map.insert(id, session);
        id
    } else {
        0
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_destroySession(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
) {
    if let Ok(mut map) = sessions().lock() {
        map.remove(&handle);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_getClientX25519Pub(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let Some(session) = get_session(handle) else {
        return std::ptr::null_mut();
    };
    let pub_b64 = session
        .lock()
        .map(|s| s.kex.public_key_b64())
        .unwrap_or_default();
    match env.new_string(pub_b64) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Configures the ReceiverPipeline with stream spec + unwrapped E2EE RoomAudioKey.
/// Returns `"OK:<fingerprint>"` on success or `"ERR:<reason>"` on failure.
#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_configureSession(
    mut env: JNIEnv,
    _class: JClass,
    handle: jlong,
    spec_json: JString,
    peer_x25519_pub_b64: JString,
    wrapped_room_key_b64: JString,
    key_id: jint,
    ordered_stream: jboolean,
) -> jstring {
    let result = (|| -> Result<String, String> {
        let session = get_session(handle).ok_or_else(|| "session closed or invalid".to_string())?;
        let spec_str: String = env
            .get_string(&spec_json)
            .map_err(|e| e.to_string())?
            .into();
        let peer_pub: String = env
            .get_string(&peer_x25519_pub_b64)
            .map_err(|e| e.to_string())?
            .into();
        let wrapped_key: String = env
            .get_string(&wrapped_room_key_b64)
            .map_err(|e| e.to_string())?
            .into();

        let spec: AudioStreamSpec = serde_json::from_str(&spec_str).map_err(|e| e.to_string())?;
        let mut guard = session.lock().map_err(|_| "mutex poisoned".to_string())?;

        let (room_key, fp) = if !peer_pub.is_empty() && !wrapped_key.is_empty() {
            let wrap_key = guard
                .kex
                .derive_wrap_key_from_b64(&peer_pub)
                .map_err(|e| e.to_string())?;
            let rk = RoomAudioKey::unwrap_from_peer_b64(key_id as u32, &wrap_key, &wrapped_key)
                .map_err(|e| e.to_string())?;
            let fp = rk.fingerprint();
            (Some(rk), fp)
        } else {
            (None, "NONE".into())
        };

        let pipeline = ReceiverPipeline::new_with_mode(spec, room_key.clone(), ordered_stream == JNI_TRUE)
            .map_err(|e| e.to_string())?;
        guard.room_key = room_key;
        guard.pipeline = Some(pipeline);
        Ok(format!("OK:{fp}"))
    })();

    let out = match result {
        Ok(ok) => ok,
        Err(err) => format!("ERR:{err}"),
    };
    match env.new_string(out) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_encryptMicPacket(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    packet: JByteArray,
) -> jbyteArray {
    let Some(session) = get_session(handle) else {
        return std::ptr::null_mut();
    };
    let len = env.get_array_length(&packet).unwrap_or(0);
    if len <= 0 {
        return std::ptr::null_mut();
    }
    let Ok(guard) = session.lock() else {
        return std::ptr::null_mut();
    };
    let Some(room_key) = guard.room_key.as_ref() else {
        return std::ptr::null_mut();
    };
    let mut plain_i8 = vec![0i8; len as usize];
    if env.get_byte_array_region(&packet, 0, &mut plain_i8).is_err() {
        return std::ptr::null_mut();
    }
    let Ok(sealed) = room_key.seal_mic_packet(bytemuck::cast_slice(&plain_i8)) else {
        return std::ptr::null_mut();
    };
    let mut tagged = Vec::with_capacity(1 + sealed.len());
    tagged.push(RELAY_BINARY_MIC_TAG);
    tagged.extend_from_slice(&sealed);
    match env.byte_array_from_slice(&tagged) {
        Ok(arr) => arr.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_changeRoute(
    _env: JNIEnv,
    _class: JClass,
    handle: jlong,
    target_ms: jint,
    ordered: jboolean,
) {
    let Some(session) = get_session(handle) else { return };
    let Ok(mut guard) = session.lock() else { return };
    if let Some(pipeline) = guard.pipeline.as_mut() {
        pipeline.change_route(target_ms.clamp(10, 3000) as u16, ordered != JNI_FALSE);
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_pushPacket(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
    packet: JByteArray,
    length: jint,
) -> jboolean {
    if length <= 0 {
        return JNI_FALSE;
    }
    let Some(session) = get_session(handle) else {
        return JNI_FALSE;
    };
    if length > env.get_array_length(&packet).unwrap_or(0) {
        return JNI_FALSE;
    }
    let Ok(mut guard) = session.lock() else {
        return JNI_FALSE;
    };
    let AndroidSession { pipeline, packet_scratch, .. } = &mut *guard;
    let Some(pipeline) = pipeline.as_mut() else {
        return JNI_FALSE;
    };
    packet_scratch.resize(length as usize, 0);
    if env.get_byte_array_region(&packet, 0, packet_scratch).is_err() {
        return JNI_FALSE;
    }
    match pipeline.push_wire_packet(bytemuck::cast_slice(packet_scratch)) {
        Ok(()) => JNI_TRUE,
        Err(_) => JNI_FALSE,
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_pullPcmFrame(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jbyteArray {
    let Some(session) = get_session(handle) else {
        return std::ptr::null_mut();
    };
    let Ok(mut guard) = session.lock() else {
        return std::ptr::null_mut();
    };
    let AndroidSession {
        pipeline,
        pcm_scratch,
        ..
    } = &mut *guard;
    let Some(pipeline) = pipeline.as_mut() else {
        return std::ptr::null_mut();
    };
    match pipeline.pull_pcm16_frame(pcm_scratch) {
        PullStatus::Waiting => std::ptr::null_mut(),
        PullStatus::AudioReady | PullStatus::ConcealedReady => {
            match env.byte_array_from_slice(pcm_scratch) {
                Ok(arr) => arr.into_raw(),
                Err(_) => std::ptr::null_mut(),
            }
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_audioshare_app_core_NativeCore_getMetricsJson(
    env: JNIEnv,
    _class: JClass,
    handle: jlong,
) -> jstring {
    let Some(session) = get_session(handle) else {
        return std::ptr::null_mut();
    };
    let json = session
        .lock()
        .ok()
        .and_then(|g| g.pipeline.as_ref().map(|p| p.metrics()))
        .map(|m| {
            let dto = MetricsDto {
                buffered_ms: m.jitter.buffered_frames as u32 * u32::from(m.jitter.frame_duration_ms),
                target_ms: m.jitter.target_frames as u32 * u32::from(m.jitter.frame_duration_ms),
                jitter_ms: m.jitter.jitter_ms,
                packets_received: m.jitter.packets_received,
                packets_lost: m.jitter.packets_lost,
                plc_frames: m.jitter.plc_frames,
                late_dropped: m.jitter.late_dropped,
                overflow_dropped: m.jitter.overflow_dropped,
                drift_ppm: m.drift_ppm,
                encrypted: m.encrypted,
                decrypt_errors: m.decrypt_errors,
                decode_errors: m.decode_errors,
            };
            serde_json::to_string(&dto).unwrap_or_else(|_| "{}".into())
        })
        .unwrap_or_else(|| "{}".into());

    match env.new_string(json) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
