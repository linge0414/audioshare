use std::sync::mpsc::SyncSender;

use crate::CaptureError;

#[derive(Debug, Clone)]
pub struct AudioAppInfo {
    pub pid: u32,
    pub name: String,
    pub exe_path: String,
    pub is_active: bool,
}

pub struct ProcessLoopbackCapture {
    pub target_pid: u32,
    #[cfg(windows)]
    stop_flag: std::sync::Arc<std::sync::atomic::AtomicBool>,
    #[cfg(windows)]
    worker: Option<std::thread::JoinHandle<()>>,
}

impl Drop for ProcessLoopbackCapture {
    fn drop(&mut self) {
        #[cfg(windows)]
        {
            self.stop_flag
                .store(true, std::sync::atomic::Ordering::Relaxed);
            if let Some(handle) = self.worker.take() {
                let _ = handle.join();
            }
        }
    }
}

#[cfg(not(windows))]
pub fn list_active_audio_apps() -> Result<Vec<AudioAppInfo>, CaptureError> {
    Ok(Vec::new())
}

#[cfg(not(windows))]
pub fn start_process_loopback_capture_f32(
    _target_pid: u32,
    _frame_duration_ms: u16,
    _frame_tx: SyncSender<Vec<f32>>,
) -> Result<ProcessLoopbackCapture, CaptureError> {
    Err(CaptureError::ProcessLoopback(
        "Process Loopback is only supported on Windows 10 2004+".into(),
    ))
}

#[cfg(windows)]
pub fn list_active_audio_apps() -> Result<Vec<AudioAppInfo>, CaptureError> {
    use std::collections::HashMap;
    use windows::core::Interface;
    use windows::Win32::Media::Audio::{
        eMultimedia, eRender, AudioSessionStateActive, IAudioSessionControl2,
        IAudioSessionManager2, IMMDeviceEnumerator, MMDeviceEnumerator,
    };
    use windows::Win32::System::Com::{
        CoCreateInstance, CoInitializeEx, CoUninitialize, CLSCTX_ALL, COINIT_MULTITHREADED,
    };

    unsafe {
        let hr = CoInitializeEx(None, COINIT_MULTITHREADED);
        let should_uninit = hr.is_ok();

        let res = (|| -> Result<Vec<AudioAppInfo>, CaptureError> {
            let enumerator: IMMDeviceEnumerator =
                CoCreateInstance(&MMDeviceEnumerator, None, CLSCTX_ALL)
                    .map_err(|e| CaptureError::ProcessLoopback(format!("MMDeviceEnumerator: {e}")))?;

            let device = enumerator
                .GetDefaultAudioEndpoint(eRender, eMultimedia)
                .map_err(|_| CaptureError::NoOutputDevice)?;

            let manager: IAudioSessionManager2 = device
                .Activate(CLSCTX_ALL, None)
                .map_err(|e| CaptureError::ProcessLoopback(format!("IAudioSessionManager2: {e}")))?;

            let session_enum = manager
                .GetSessionEnumerator()
                .map_err(|e| CaptureError::ProcessLoopback(format!("GetSessionEnumerator: {e}")))?;

            let count = session_enum
                .GetCount()
                .map_err(|e| CaptureError::ProcessLoopback(format!("GetCount: {e}")))?;

            let mut by_pid: HashMap<u32, AudioAppInfo> = HashMap::new();
            for i in 0..count {
                let Ok(ctrl) = session_enum.GetSession(i) else {
                    continue;
                };
                let Ok(ctrl2) = ctrl.cast::<IAudioSessionControl2>() else {
                    continue;
                };
                let Ok(pid) = ctrl2.GetProcessId() else {
                    continue;
                };
                if pid == 0 {
                    continue;
                }
                let is_active = ctrl2
                    .GetState()
                    .map(|s| s == AudioSessionStateActive)
                    .unwrap_or(false);

                let (name, exe_path) = query_process_name(pid);
                by_pid
                    .entry(pid)
                    .and_modify(|existing| {
                        existing.is_active |= is_active;
                    })
                    .or_insert(AudioAppInfo {
                        pid,
                        name,
                        exe_path,
                        is_active,
                    });
            }

            let mut apps: Vec<AudioAppInfo> = by_pid.into_values().collect();
            apps.sort_by(|a, b| b.is_active.cmp(&a.is_active).then_with(|| a.name.cmp(&b.name)));
            Ok(apps)
        })();

        if should_uninit {
            CoUninitialize();
        }
        res
    }
}

#[cfg(windows)]
fn query_process_name(pid: u32) -> (String, String) {
    use windows::core::PWSTR;
    use windows::Win32::Foundation::CloseHandle;
    use windows::Win32::System::Threading::{
        OpenProcess, QueryFullProcessImageNameW, PROCESS_NAME_WIN32,
        PROCESS_QUERY_LIMITED_INFORMATION,
    };

    unsafe {
        let Ok(handle) = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid) else {
            return (format!("PID {pid}"), String::new());
        };
        let mut buf = [0u16; 1024];
        let mut len = buf.len() as u32;
        let ok = QueryFullProcessImageNameW(
            handle,
            PROCESS_NAME_WIN32,
            PWSTR(buf.as_mut_ptr()),
            &mut len,
        );
        let _ = CloseHandle(handle);

        if ok.is_ok() && len > 0 {
            let full = String::from_utf16_lossy(&buf[..len as usize]);
            let name = std::path::Path::new(&full)
                .file_name()
                .and_then(|s| s.to_str())
                .unwrap_or(&full)
                .to_string();
            (name, full)
        } else {
            (format!("PID {pid}"), String::new())
        }
    }
}

/// Captures audio exclusively from `target_pid` (and its child process tree) via Windows 10 2004+
/// `VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK`, emitting 48kHz stereo `f32` frames.
#[cfg(windows)]
pub fn start_process_loopback_capture_f32(
    target_pid: u32,
    frame_duration_ms: u16,
    frame_tx: SyncSender<Vec<f32>>,
) -> Result<ProcessLoopbackCapture, CaptureError> {
    use std::mem::size_of;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::{mpsc, Arc, Mutex};
    use tracing::{info, warn};
    use windows::core::{implement, Interface, HRESULT, PROPVARIANT};
    use windows::Win32::Foundation::{CloseHandle, WAIT_OBJECT_0};
    use windows::Win32::Media::Audio::{
        ActivateAudioInterfaceAsync, IActivateAudioInterfaceAsyncOperation,
        IActivateAudioInterfaceCompletionHandler, IActivateAudioInterfaceCompletionHandler_Impl,
        IAudioCaptureClient, IAudioClient, AUDCLNT_BUFFERFLAGS_SILENT, AUDCLNT_SHAREMODE_SHARED,
        AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM, AUDCLNT_STREAMFLAGS_EVENTCALLBACK,
        AUDCLNT_STREAMFLAGS_LOOPBACK, AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
        AUDIOCLIENT_ACTIVATION_PARAMS, AUDIOCLIENT_ACTIVATION_PARAMS_0,
        AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK, AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS,
        PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE,
        VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK, WAVEFORMATEX,
    };
    use windows::Win32::System::Com::{CoInitializeEx, CoUninitialize, BLOB, COINIT_MULTITHREADED};
    use windows::Win32::System::Threading::{CreateEventW, WaitForSingleObject};
    use windows::Win32::System::Variant::VT_BLOB;

    const WAVE_FORMAT_IEEE_FLOAT: u16 = 3;

    /// Stack-backed `VT_BLOB` PROPVARIANT layout matching Windows ABI without calling `PropVariantClear`.
    #[repr(C)]
    struct BlobPropVariant {
        vt: u16,
        reserved1: u16,
        reserved2: u16,
        reserved3: u16,
        blob: BLOB,
    }

    #[implement(IActivateAudioInterfaceCompletionHandler)]
    struct ActivationHandler {
        tx: Mutex<Option<mpsc::SyncSender<Result<IAudioClient, windows::core::Error>>>>,
    }

    impl IActivateAudioInterfaceCompletionHandler_Impl for ActivationHandler_Impl {
        fn ActivateCompleted(
            &self,
            activateoperation: Option<&IActivateAudioInterfaceAsyncOperation>,
        ) -> windows::core::Result<()> {
            let result = (|| -> Result<IAudioClient, windows::core::Error> {
                let op = activateoperation.ok_or_else(windows::core::Error::from_win32)?;
                let mut activate_hr = HRESULT(0);
                let mut activated = None;
                unsafe { op.GetActivateResult(&mut activate_hr, &mut activated)? };
                activate_hr.ok()?;
                let unk = activated.ok_or_else(windows::core::Error::from_win32)?;
                unk.cast::<IAudioClient>()
            })();

            if let Ok(mut guard) = self.tx.lock() {
                if let Some(tx) = guard.take() {
                    let _ = tx.send(result);
                }
            }
            Ok(())
        }
    }

    let stop_flag = Arc::new(AtomicBool::new(false));
    let worker_stop = stop_flag.clone();
    let (init_tx, init_rx) = mpsc::sync_channel::<Result<(), CaptureError>>(1);

    let worker = std::thread::spawn(move || unsafe {
        let hr = CoInitializeEx(None, COINIT_MULTITHREADED);
        let should_uninit = hr.is_ok();

        let setup_res = (|| -> Result<(IAudioClient, IAudioCaptureClient, windows::Win32::Foundation::HANDLE), CaptureError> {
            let mut params = AUDIOCLIENT_ACTIVATION_PARAMS {
                ActivationType: AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK,
                Anonymous: AUDIOCLIENT_ACTIVATION_PARAMS_0 {
                    ProcessLoopbackParams: AUDIOCLIENT_PROCESS_LOOPBACK_PARAMS {
                        TargetProcessId: target_pid,
                        ProcessLoopbackMode: PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE,
                    },
                },
            };

            debug_assert_eq!(size_of::<BlobPropVariant>(), size_of::<PROPVARIANT>());
            let prop = BlobPropVariant {
                vt: VT_BLOB.0,
                reserved1: 0,
                reserved2: 0,
                reserved3: 0,
                blob: BLOB {
                    cbSize: size_of::<AUDIOCLIENT_ACTIVATION_PARAMS>() as u32,
                    pBlobData: (&mut params as *mut AUDIOCLIENT_ACTIVATION_PARAMS).cast::<u8>(),
                },
            };

            let (act_tx, act_rx) = mpsc::sync_channel(1);
            let handler: IActivateAudioInterfaceCompletionHandler = ActivationHandler {
                tx: Mutex::new(Some(act_tx)),
            }
            .into();

            let _op = ActivateAudioInterfaceAsync(
                VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
                &IAudioClient::IID,
                Some((&prop as *const BlobPropVariant).cast::<PROPVARIANT>()),
                &handler,
            )
            .map_err(|e| CaptureError::ProcessLoopback(format!("ActivateAudioInterfaceAsync: {e}")))?;

            let client = act_rx
                .recv_timeout(std::time::Duration::from_secs(5))
                .map_err(|_| CaptureError::ProcessLoopback("activation timed out".into()))?
                .map_err(|e| CaptureError::ProcessLoopback(format!("activation result: {e}")))?;

            let channels: u16 = crate::TARGET_CHANNELS;
            let sample_rate: u32 = crate::TARGET_SAMPLE_RATE;
            let bits_per_sample: u16 = 32;
            let block_align = channels * (bits_per_sample / 8);
            let wfx = WAVEFORMATEX {
                wFormatTag: WAVE_FORMAT_IEEE_FLOAT,
                nChannels: channels,
                nSamplesPerSec: sample_rate,
                nAvgBytesPerSec: sample_rate * u32::from(block_align),
                nBlockAlign: block_align,
                wBitsPerSample: bits_per_sample,
                cbSize: 0,
            };

            let stream_flags = AUDCLNT_STREAMFLAGS_LOOPBACK
                | AUDCLNT_STREAMFLAGS_EVENTCALLBACK
                | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM
                | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY;

            // 40ms WASAPI engine buffer (100-ns units).
            client
                .Initialize(
                    AUDCLNT_SHAREMODE_SHARED,
                    stream_flags,
                    400_000,
                    0,
                    &wfx,
                    None,
                )
                .map_err(|e| CaptureError::ProcessLoopback(format!("IAudioClient::Initialize: {e}")))?;

            let event = CreateEventW(None, false, false, None)
                .map_err(|e| CaptureError::ProcessLoopback(format!("CreateEventW: {e}")))?;
            client
                .SetEventHandle(event)
                .map_err(|e| CaptureError::ProcessLoopback(format!("SetEventHandle: {e}")))?;

            let capture: IAudioCaptureClient = client
                .GetService()
                .map_err(|e| CaptureError::ProcessLoopback(format!("GetService: {e}")))?;

            client
                .Start()
                .map_err(|e| CaptureError::ProcessLoopback(format!("IAudioClient::Start: {e}")))?;

            Ok((client, capture, event))
        })();

        match setup_res {
            Err(e) => {
                let _ = init_tx.send(Err(e));
            }
            Ok((client, capture, event)) => {
                info!(target_pid, frame_duration_ms, "Process Loopback capture active");
                let _ = init_tx.send(Ok(()));

                let frames_per_packet =
                    (crate::TARGET_SAMPLE_RATE as usize * usize::from(frame_duration_ms)) / 1000;
                let floats_per_packet = frames_per_packet * usize::from(crate::TARGET_CHANNELS);
                let mut accum: Vec<f32> = Vec::with_capacity(floats_per_packet * 2);

                while !worker_stop.load(Ordering::Relaxed) {
                    let wait = WaitForSingleObject(event, 100);
                    if wait != WAIT_OBJECT_0 {
                        continue;
                    }

                    loop {
                        let Ok(next_len) = capture.GetNextPacketSize() else {
                            break;
                        };
                        if next_len == 0 {
                            break;
                        }

                        let mut data_ptr = std::ptr::null_mut();
                        let mut num_frames = 0u32;
                        let mut flags = 0u32;
                        if capture
                            .GetBuffer(&mut data_ptr, &mut num_frames, &mut flags, None, None)
                            .is_err()
                        {
                            break;
                        }

                        let float_count = num_frames as usize * usize::from(crate::TARGET_CHANNELS);
                        if (flags & AUDCLNT_BUFFERFLAGS_SILENT.0 as u32) != 0 || data_ptr.is_null() {
                            accum.resize(accum.len() + float_count, 0.0);
                        } else {
                            let slice = std::slice::from_raw_parts(
                                data_ptr.cast::<f32>(),
                                float_count,
                            );
                            accum.extend_from_slice(slice);
                        }

                        let _ = capture.ReleaseBuffer(num_frames);

                        while accum.len() >= floats_per_packet {
                            let pkt: Vec<f32> = accum.drain(..floats_per_packet).collect();
                            let _ = frame_tx.try_send(pkt);
                        }
                    }
                }

                if let Err(e) = client.Stop() {
                    warn!(error = %e, "Error stopping Process Loopback client");
                }
                let _ = CloseHandle(event);
            }
        }

        if should_uninit {
            CoUninitialize();
        }
    });

    init_rx
        .recv()
        .map_err(|_| CaptureError::ProcessLoopback("capture thread terminated unexpectedly".into()))??;

    Ok(ProcessLoopbackCapture {
        target_pid,
        stop_flag,
        worker: Some(worker),
    })
}
