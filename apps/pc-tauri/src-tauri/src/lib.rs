mod engine;
mod mic_rx;

use std::sync::Arc;

use audioshare_win_audio::{
    check_audio_health, list_active_audio_apps, list_output_devices, DEFAULT_MIC_PORT,
    VIRTUAL_AUDIO_DRIVER_URL,
};
use engine::{list_lan_interfaces, ActiveSession, HostStatusSnapshot, StartStreamConfig};
use mic_rx::{idle_mic_status, new_shared_mic_sink, MicReceiverHandle, MicStatusDto, SharedMicSink};
use serde::Serialize;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem, Submenu};
use tauri::tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent};
use tauri::{Emitter, Manager, State, WindowEvent};
use tokio::sync::Mutex;

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;
const AUTOSTART_REG_KEY: &str = r"HKCU\Software\Microsoft\Windows\CurrentVersion\Run";
const AUTOSTART_VALUE_NAME: &str = "AudioShare";

struct AppState {
    session: Arc<Mutex<Option<ActiveSession>>>,
    mic_session: Arc<Mutex<Option<MicReceiverHandle>>>,
    mic_sink: SharedMicSink,
    last_config: Arc<Mutex<Option<StartStreamConfig>>>,
    src_submenu: Arc<std::sync::Mutex<Option<Submenu<tauri::Wry>>>>,
}

fn rebuild_tray_source_submenu(app: &tauri::AppHandle, submenu: &Submenu<tauri::Wry>) {
    if let Ok(existing) = submenu.items() {
        for item in existing {
            let _ = submenu.remove(&item);
        }
    }
    if let Ok(sys_item) =
        MenuItem::with_id(app, "src:system", "系统全局 (默认设备)", true, None::<&str>)
    {
        let _ = submenu.append(&sys_item);
    }
    if let Ok(active_apps) = list_active_audio_apps() {
        for a in active_apps.into_iter().take(8) {
            let id = format!("src:app:{}", a.pid);
            let tag = if a.is_active { "● " } else { "" };
            let label = format!("{tag}{} (PID {})", a.name, a.pid);
            if let Ok(item) = MenuItem::with_id(app, id, label, true, None::<&str>) {
                let _ = submenu.append(&item);
            }
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AudioHealthDto {
    has_output_device: bool,
    device_count: usize,
    default_device_name: Option<String>,
    virtual_driver_hint: Option<String>,
    virtual_driver_url: &'static str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AudioDeviceDto {
    index: usize,
    name: String,
    is_default: bool,
    sample_rate: u32,
    channels: u16,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AudioAppDto {
    pid: u32,
    name: String,
    is_active: bool,
}

#[tauri::command]
fn get_audio_health() -> AudioHealthDto {
    let h = check_audio_health();
    AudioHealthDto {
        has_output_device: h.has_output_device,
        device_count: h.device_count,
        default_device_name: h.default_device_name,
        virtual_driver_hint: h.virtual_driver_hint,
        virtual_driver_url: VIRTUAL_AUDIO_DRIVER_URL,
    }
}

#[tauri::command]
fn list_devices() -> Result<Vec<AudioDeviceDto>, String> {
    let list = list_output_devices().map_err(|e| e.to_string())?;
    Ok(list
        .into_iter()
        .map(|d| AudioDeviceDto {
            index: d.index,
            name: d.name,
            is_default: d.is_default,
            sample_rate: d.sample_rate,
            channels: d.channels,
        })
        .collect())
}

#[tauri::command]
fn list_audio_apps() -> Result<Vec<AudioAppDto>, String> {
    let list = list_active_audio_apps().map_err(|e| e.to_string())?;
    Ok(list
        .into_iter()
        .map(|a| AudioAppDto {
            pid: a.pid,
            name: a.name,
            is_active: a.is_active,
        })
        .collect())
}

#[tauri::command]
async fn start_streaming(
    config: StartStreamConfig,
    state: State<'_, AppState>,
) -> Result<HostStatusSnapshot, String> {
    *state.last_config.lock().await = Some(config.clone());
    let mut guard = state.session.lock().await;
    if let Some(prev) = guard.take() {
        prev.stop();
    }
    let session = ActiveSession::start(config, state.mic_sink.clone()).await?;
    let snap = session.snapshot().await;
    *guard = Some(session);
    Ok(snap)
}

#[tauri::command]
async fn stop_streaming(state: State<'_, AppState>) -> Result<HostStatusSnapshot, String> {
    let mut guard = state.session.lock().await;
    if let Some(prev) = guard.take() {
        prev.stop();
    }
    Ok(idle_snapshot())
}

#[tauri::command]
async fn switch_source(
    source_mode: String,
    device_index: Option<usize>,
    target_pid: Option<u32>,
    state: State<'_, AppState>,
) -> Result<HostStatusSnapshot, String> {
    if let Some(cfg) = state.last_config.lock().await.as_mut() {
        cfg.source_mode = source_mode.clone();
        cfg.device_index = device_index;
        cfg.target_pid = target_pid;
    }
    let guard = state.session.lock().await;
    if let Some(sess) = guard.as_ref() {
        sess.switch_source(source_mode, device_index, target_pid)
            .await?;
        Ok(sess.snapshot().await)
    } else {
        Ok(idle_snapshot())
    }
}

#[tauri::command]
async fn switch_preset(
    preset: String,
    state: State<'_, AppState>,
) -> Result<HostStatusSnapshot, String> {
    if let Some(cfg) = state.last_config.lock().await.as_mut() {
        cfg.preset = preset.clone();
    }
    let guard = state.session.lock().await;
    if let Some(sess) = guard.as_ref() {
        sess.switch_preset(preset).await?;
        Ok(sess.snapshot().await)
    } else {
        Ok(idle_snapshot())
    }
}

#[tauri::command]
async fn start_mic_receiver(
    port: Option<u16>,
    device_index: Option<usize>,
    state: State<'_, AppState>,
) -> Result<MicStatusDto, String> {
    let p = port.unwrap_or(DEFAULT_MIC_PORT);
    let mut guard = state.mic_session.lock().await;
    if let Some(prev) = guard.take() {
        prev.stop();
    }
    let handle = MicReceiverHandle::start(p, device_index, state.mic_sink.clone())?;
    let snap = handle.snapshot();
    *guard = Some(handle);
    Ok(snap)
}

#[tauri::command]
async fn stop_mic_receiver(state: State<'_, AppState>) -> Result<MicStatusDto, String> {
    if let Some(prev) = state.mic_session.lock().await.take() {
        prev.stop();
    }
    Ok(idle_mic_status(DEFAULT_MIC_PORT))
}

#[tauri::command]
async fn get_mic_status(state: State<'_, AppState>) -> Result<MicStatusDto, String> {
    let guard = state.mic_session.lock().await;
    Ok(match guard.as_ref() {
        Some(h) => h.snapshot(),
        None => idle_mic_status(DEFAULT_MIC_PORT),
    })
}

#[tauri::command]
fn refresh_tray_sources(app: tauri::AppHandle, state: State<'_, AppState>) {
    if let Ok(guard) = state.src_submenu.lock() {
        if let Some(sub) = guard.as_ref() {
            rebuild_tray_source_submenu(&app, sub);
        }
    }
}

#[tauri::command]
async fn kick_client(id: String, state: State<'_, AppState>) -> Result<(), String> {
    let guard = state.session.lock().await;
    if let Some(sess) = guard.as_ref() {
        sess.kick_client(&id).await;
    }
    Ok(())
}

#[tauri::command]
async fn toggle_mute(state: State<'_, AppState>) -> Result<bool, String> {
    let guard = state.session.lock().await;
    if let Some(sess) = guard.as_ref() {
        Ok(sess.toggle_mute())
    } else {
        Ok(false)
    }
}

#[tauri::command]
async fn get_waveform(state: State<'_, AppState>) -> Result<Vec<u8>, String> {
    let guard = state.session.lock().await;
    match guard.as_ref() {
        Some(sess) => Ok(sess.waveform()),
        None => Ok(vec![0u8; 20]),
    }
}

#[tauri::command]
async fn get_status(state: State<'_, AppState>) -> Result<HostStatusSnapshot, String> {
    let guard = state.session.lock().await;
    match guard.as_ref() {
        Some(sess) => Ok(sess.snapshot().await),
        None => Ok(idle_snapshot()),
    }
}

#[tauri::command]
fn get_autostart() -> bool {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        std::process::Command::new("reg")
            .args(["query", AUTOSTART_REG_KEY, "/v", AUTOSTART_VALUE_NAME])
            .creation_flags(CREATE_NO_WINDOW)
            .output()
            .map(|o| o.status.success())
            .unwrap_or(false)
    }
    #[cfg(not(windows))]
    {
        false
    }
}

#[tauri::command]
fn set_autostart(enabled: bool) -> Result<bool, String> {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        if enabled {
            let exe = std::env::current_exe().map_err(|e| e.to_string())?;
            let value = format!("\"{}\"", exe.display());
            let out = std::process::Command::new("reg")
                .args([
                    "add",
                    AUTOSTART_REG_KEY,
                    "/v",
                    AUTOSTART_VALUE_NAME,
                    "/t",
                    "REG_SZ",
                    "/d",
                    &value,
                    "/f",
                ])
                .creation_flags(CREATE_NO_WINDOW)
                .output()
                .map_err(|e| e.to_string())?;
            if !out.status.success() {
                return Err(String::from_utf8_lossy(&out.stderr).trim().to_string());
            }
            Ok(true)
        } else {
            let _ = std::process::Command::new("reg")
                .args(["delete", AUTOSTART_REG_KEY, "/v", AUTOSTART_VALUE_NAME, "/f"])
                .creation_flags(CREATE_NO_WINDOW)
                .output();
            Ok(false)
        }
    }
    #[cfg(not(windows))]
    {
        let _ = enabled;
        Ok(false)
    }
}

fn idle_snapshot() -> HostStatusSnapshot {
    HostStatusSnapshot {
        version: env!("CARGO_PKG_VERSION").to_string(),
        running: false,
        muted: false,
        source_desc: "未启动".into(),
        port: 19000,
        lan_interfaces: list_lan_interfaces(),
        adb_enabled: false,
        relay_enabled: false,
        relay_connected: false,
        relay_url: String::new(),
        room_id: String::new(),
        relay_key: String::new(),
        host_fingerprint: String::new(),
        room_fingerprint: String::new(),
        preset: "balanced".into(),
        local_clients: 0,
        relay_clients: 0,
        p2p_clients: 0,
        bitrate_kbps: 0.0,
        packets_sent: 0,
        clients: Vec::new(),
    }
}

// Called only after a title-bar drag, never during normal playback.
#[tauri::command]
fn window_drag_held() -> bool {
    #[cfg(windows)]
    {
        #[link(name = "user32")]
        extern "system" {
            fn GetAsyncKeyState(key: i32) -> i16;
        }
        // VK_LBUTTON and VK_RBUTTON also cover swapped mouse buttons.
        unsafe { GetAsyncKeyState(1) < 0 || GetAsyncKeyState(2) < 0 }
    }
    #[cfg(not(windows))]
    {
        false
    }
}

#[cfg(windows)]
fn acquire_single_instance_mutex() -> bool {
    extern "system" {
        fn CreateMutexW(
            lp_mutex_attributes: *mut core::ffi::c_void,
            b_initial_owner: i32,
            lp_name: *const u16,
        ) -> *mut core::ffi::c_void;
        fn GetLastError() -> u32;
    }
    const ERROR_ALREADY_EXISTS: u32 = 183;
    let name: Vec<u16> = "Global\\AudioShareDesktopSingleInstanceMutex\0"
        .encode_utf16()
        .collect();
    unsafe {
        let handle = CreateMutexW(std::ptr::null_mut(), 0, name.as_ptr());
        if handle.is_null() {
            return true;
        }
        // Intentionally leak mutex handle for process lifetime.
        GetLastError() != ERROR_ALREADY_EXISTS
    }
}

#[cfg(windows)]
fn spawn_global_hotkey_listener(
    session: Arc<Mutex<Option<ActiveSession>>>,
    mic_sink: SharedMicSink,
    last_config: Arc<Mutex<Option<StartStreamConfig>>>,
) {
    #[repr(C)]
    struct WinPoint {
        x: i32,
        y: i32,
    }
    #[repr(C)]
    struct WinMsg {
        hwnd: *mut core::ffi::c_void,
        message: u32,
        w_param: usize,
        l_param: isize,
        time: u32,
        pt: WinPoint,
    }
    #[link(name = "user32")]
    extern "system" {
        fn RegisterHotKey(
            hwnd: *mut core::ffi::c_void,
            id: i32,
            fs_modifiers: u32,
            vk: u32,
        ) -> i32;
        fn UnregisterHotKey(hwnd: *mut core::ffi::c_void, id: i32) -> i32;
        fn GetMessageW(
            lp_msg: *mut WinMsg,
            hwnd: *mut core::ffi::c_void,
            msg_filter_min: u32,
            msg_filter_max: u32,
        ) -> i32;
    }
    const WM_HOTKEY: u32 = 0x0312;
    const MOD_ALT: u32 = 0x0001;
    const MOD_CONTROL: u32 = 0x0002;
    const MOD_NOREPEAT: u32 = 0x4000;
    const VK_M: u32 = 0x4D;
    const VK_S: u32 = 0x53;
    const HK_MUTE: i32 = 1;
    const HK_TOGGLE: i32 = 2;

    std::thread::spawn(move || unsafe {
        let m_ok = RegisterHotKey(
            std::ptr::null_mut(),
            HK_MUTE,
            MOD_CONTROL | MOD_ALT | MOD_NOREPEAT,
            VK_M,
        ) != 0;
        let s_ok = RegisterHotKey(
            std::ptr::null_mut(),
            HK_TOGGLE,
            MOD_CONTROL | MOD_ALT | MOD_NOREPEAT,
            VK_S,
        ) != 0;
        if !m_ok && !s_ok {
            tracing::warn!("global hotkeys Ctrl+Alt+M / Ctrl+Alt+S unavailable (already in use)");
            return;
        }
        let mut msg = std::mem::zeroed::<WinMsg>();
        while GetMessageW(&mut msg, std::ptr::null_mut(), 0, 0) > 0 {
            if msg.message == WM_HOTKEY {
                match msg.w_param as i32 {
                    HK_MUTE => {
                        let sess = session.clone();
                        tauri::async_runtime::spawn(async move {
                            if let Some(active) = sess.lock().await.as_ref() {
                                let muted = active.toggle_mute();
                                tracing::info!("hotkey Ctrl+Alt+M -> muted={muted}");
                            }
                        });
                    }
                    HK_TOGGLE => {
                        let sess = session.clone();
                        let last = last_config.clone();
                        let sink = mic_sink.clone();
                        tauri::async_runtime::spawn(async move {
                            let mut guard = sess.lock().await;
                            if let Some(prev) = guard.take() {
                                prev.stop();
                                tracing::info!("hotkey Ctrl+Alt+S -> stopped");
                            } else if let Some(cfg) = last.lock().await.clone() {
                                if let Ok(active) = ActiveSession::start(cfg, sink).await {
                                    *guard = Some(active);
                                    tracing::info!("hotkey Ctrl+Alt+S -> started");
                                }
                            }
                        });
                    }
                    _ => {}
                }
            }
        }
        if m_ok {
            UnregisterHotKey(std::ptr::null_mut(), HK_MUTE);
        }
        if s_ok {
            UnregisterHotKey(std::ptr::null_mut(), HK_TOGGLE);
        }
    });
}

pub fn run() {
    #[cfg(windows)]
    if !acquire_single_instance_mutex() {
        // Prevent duplicate AudioShare processes from fighting over port 19000.
        return;
    }

    #[allow(deprecated)] // rustls ring provider is intentionally selected for minimal binary size
    let _ = rustls::crypto::ring::default_provider().install_default();
    tracing_subscriber::fmt()
        .with_env_filter(
            tracing_subscriber::EnvFilter::try_from_default_env()
                .unwrap_or_else(|_| "info".into()),
        )
        .init();

    tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .manage(AppState {
            session: Arc::new(Mutex::new(None)),
            mic_session: Arc::new(Mutex::new(None)),
            mic_sink: new_shared_mic_sink(),
            last_config: Arc::new(Mutex::new(None)),
            src_submenu: Arc::new(std::sync::Mutex::new(None)),
        })
        .setup(|app| {
            #[cfg(windows)]
            {
                let st = app.state::<AppState>();
                spawn_global_hotkey_listener(
                    st.session.clone(),
                    st.mic_sink.clone(),
                    st.last_config.clone(),
                );
            }
            let show_i = MenuItem::with_id(app, "show", "打开 AudioShare 面板", true, None::<&str>)?;
            let mute_i = MenuItem::with_id(
                app,
                "mute",
                "静音 / 恢复声音 (Ctrl+Alt+M)",
                true,
                None::<&str>,
            )?;
            let toggle_i = MenuItem::with_id(
                app,
                "toggle",
                "开始 / 停止推流 (Ctrl+Alt+S)",
                true,
                None::<&str>,
            )?;
            let src_menu = Submenu::new(app, "切换音频来源", true)?;
            rebuild_tray_source_submenu(app.handle(), &src_menu);
            if let Ok(mut g) = app.state::<AppState>().src_submenu.lock() {
                *g = Some(src_menu.clone());
            }
            let sep = PredefinedMenuItem::separator(app)?;
            let quit_i = MenuItem::with_id(app, "quit", "退出 AudioShare", true, None::<&str>)?;
            let menu = Menu::with_items(
                app,
                &[&show_i, &mute_i, &toggle_i, &src_menu, &sep, &quit_i],
            )?;

            let mut tray_builder = TrayIconBuilder::new()
                .menu(&menu)
                .tooltip(concat!("AudioShare v", env!("CARGO_PKG_VERSION"), " - 电脑音频无线分享"))
                .on_menu_event(|app, event| {
                    let eid = event.id.as_ref();
                    if eid == "src:system" || eid.starts_with("src:app:") {
                        let st = app.state::<AppState>();
                        let sess = st.session.clone();
                        let last = st.last_config.clone();
                        let is_sys = eid == "src:system";
                        let target_pid = eid.strip_prefix("src:app:").and_then(|s| s.parse::<u32>().ok());
                        let sink = st.mic_sink.clone();
                        tauri::async_runtime::spawn(async move {
                            let mut cfg = last.lock().await.clone().unwrap_or(StartStreamConfig {
                                port: 19000,
                                source_mode: "system".into(),
                                device_index: None,
                                target_pid: None,
                                preset: "balanced".into(),
                                enable_adb: true,
                                relay_url: String::new(),
                                room_id: String::new(),
                                relay_key: String::new(),
                            });
                            if is_sys {
                                cfg.source_mode = "system".into();
                                cfg.device_index = None;
                                cfg.target_pid = None;
                            } else if let Some(pid) = target_pid {
                                cfg.source_mode = "app".into();
                                cfg.target_pid = Some(pid);
                            }
                            *last.lock().await = Some(cfg.clone());
                            let mut guard = sess.lock().await;
                            if let Some(active) = guard.as_ref() {
                                let _ = active
                                    .switch_source(cfg.source_mode, cfg.device_index, cfg.target_pid)
                                    .await;
                            } else if let Ok(active) = ActiveSession::start(cfg, sink).await {
                                *guard = Some(active);
                            }
                        });
                        return;
                    }
                    match eid {
                    "show" => {
                        if let Some(win) = app.get_webview_window("main") {
                            let _ = win.show();
                            let _ = win.unminimize();
                            let _ = win.set_focus();
                            let _ = win.emit("restore-main", ());
                        }
                    }
                    "mute" => {
                        let st = app.state::<AppState>();
                        let sess = st.session.clone();
                        tauri::async_runtime::spawn(async move {
                            if let Some(active) = sess.lock().await.as_ref() {
                                active.toggle_mute();
                            }
                        });
                    }
                    "toggle" => {
                        let st = app.state::<AppState>();
                        let sess = st.session.clone();
                        let last = st.last_config.clone();
                        let sink = st.mic_sink.clone();
                        tauri::async_runtime::spawn(async move {
                            let mut guard = sess.lock().await;
                            if let Some(prev) = guard.take() {
                                prev.stop();
                            } else {
                                let cfg_opt = last.lock().await.clone();
                                if let Some(cfg) = cfg_opt {
                                    if let Ok(active) = ActiveSession::start(cfg, sink).await {
                                        *guard = Some(active);
                                    }
                                }
                            }
                        });
                    }
                    "quit" => {
                        let st = app.state::<AppState>();
                        let sess = st.session.clone();
                        let mic = st.mic_session.clone();
                        tauri::async_runtime::block_on(async move {
                            if let Some(prev) = sess.lock().await.take() {
                                prev.stop();
                            }
                            if let Some(prev) = mic.lock().await.take() {
                                prev.stop();
                            }
                        });
                        app.exit(0);
                    }
                    _ => {}
                }
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click {
                        button: MouseButton::Left,
                        button_state: MouseButtonState::Up,
                        ..
                    } = event
                    {
                        let app = tray.app_handle();
                        if let Some(win) = app.get_webview_window("main") {
                            if win.is_visible().unwrap_or(false)
                                && !win.is_minimized().unwrap_or(false)
                                && win.is_resizable().unwrap_or(true)
                            {
                                let _ = win.hide();
                            } else {
                                let _ = win.show();
                                let _ = win.unminimize();
                                let _ = win.set_focus();
                                let _ = win.emit("restore-main", ());
                            }
                        }
                    }
                });
            if let Some(icon) = app.default_window_icon() {
                tray_builder = tray_builder.icon(icon.clone());
            }
            let _ = tray_builder.build(app)?;
            Ok(())
        })
        .on_window_event(|window, event| {
            // Closing the window hides it to the system tray instead of killing audio streaming.
            if let WindowEvent::CloseRequested { api, .. } = event {
                let _ = window.hide();
                api.prevent_close();
            }
        })
        .invoke_handler(tauri::generate_handler![
            window_drag_held,
            get_audio_health,
            list_devices,
            list_audio_apps,
            start_streaming,
            stop_streaming,
            kick_client,
            switch_source,
            switch_preset,
            refresh_tray_sources,
            start_mic_receiver,
            stop_mic_receiver,
            get_mic_status,
            toggle_mute,
            get_waveform,
            get_status,
            get_autostart,
            set_autostart
        ])
        .run(tauri::generate_context!())
        .expect("error while running AudioShare Tauri application");
}
