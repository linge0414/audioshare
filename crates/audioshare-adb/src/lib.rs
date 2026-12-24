use std::collections::HashSet;
use std::path::PathBuf;
use std::time::Duration;

use tokio::process::Command;
use tokio::sync::watch;
use tracing::{debug, info, warn};

/// Locates `adb` executable from PATH, `ANDROID_HOME`, or Windows default SDK directory.
pub fn find_adb_binary() -> Option<PathBuf> {
    let exe_name = if cfg!(windows) { "adb.exe" } else { "adb" };

    // 1. Check sibling directory next to running executable (portable bundle).
    if let Ok(curr_exe) = std::env::current_exe() {
        if let Some(dir) = curr_exe.parent() {
            let candidate = dir.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }

    // 2. Check ANDROID_HOME / ANDROID_SDK_ROOT.
    for var in ["ANDROID_HOME", "ANDROID_SDK_ROOT"] {
        if let Ok(sdk) = std::env::var(var) {
            let candidate = PathBuf::from(sdk).join("platform-tools").join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }

    // 3. Check standard Windows LocalAppData Android SDK path.
    #[cfg(windows)]
    if let Ok(local_app) = std::env::var("LOCALAPPDATA") {
        let candidate = PathBuf::from(local_app)
            .join("Android")
            .join("Sdk")
            .join("platform-tools")
            .join(exe_name);
        if candidate.is_file() {
            return Some(candidate);
        }
    }

    // 4. Fallback to PATH lookup.
    if let Ok(path_var) = std::env::var("PATH") {
        for dir in std::env::split_paths(&path_var) {
            let candidate = dir.join(exe_name);
            if candidate.is_file() {
                return Some(candidate);
            }
        }
    }

    None
}

/// Parses `adb devices` stdout and returns serials of authorized devices in `device` state.
pub fn parse_adb_devices(output: &str) -> Vec<String> {
    output
        .lines()
        .skip(1)
        .filter_map(|line| {
            let mut parts = line.split_whitespace();
            let serial = parts.next()?;
            let state = parts.next()?;
            if state == "device" {
                Some(serial.to_string())
            } else {
                None
            }
        })
        .collect()
}

pub struct AdbTunnelHandle {
    shutdown_tx: watch::Sender<bool>,
    pub adb_path: Option<PathBuf>,
}

impl AdbTunnelHandle {
    pub fn stop(&self) {
        let _ = self.shutdown_tx.send(true);
    }
}

impl Drop for AdbTunnelHandle {
    fn drop(&mut self) {
        self.stop();
    }
}

/// Spawns a background watcher that monitors USB Android devices and automatically establishes
/// `adb -s <serial> reverse tcp:<port> tcp:<port>` without modifying PC network routes.
pub fn spawn_adb_reverse_watcher(port: u16) -> AdbTunnelHandle {
    let (shutdown_tx, mut shutdown_rx) = watch::channel(false);
    let adb_path = find_adb_binary();

    let Some(adb) = adb_path.clone() else {
        info!("未检测到 adb，USB 自动隧道未启用（如需 USB 兜底请将 adb 放入 PATH 或程序同目录）");
        return AdbTunnelHandle {
            shutdown_tx,
            adb_path: None,
        };
    };

    info!(adb = %adb.display(), port, "USB ADB 自动隧道监听已启动");

    tokio::spawn(async move {
        let mut active_serials: HashSet<String> = HashSet::new();
        let mut ticker = tokio::time::interval(Duration::from_secs(2));

        loop {
            tokio::select! {
                _ = shutdown_rx.changed() => {
                    if *shutdown_rx.borrow() {
                        for serial in &active_serials {
                            let _ = remove_reverse(&adb, serial, port).await;
                        }
                        break;
                    }
                }
                _ = ticker.tick() => {
                    match list_connected_serials(&adb).await {
                        Ok(current) => {
                            let current_set: HashSet<String> = current.into_iter().collect();

                            // Setup reverse tunnel for newly attached USB devices.
                            for serial in current_set.difference(&active_serials) {
                                match setup_reverse(&adb, serial, port).await {
                                    Ok(()) => {
                                        info!(serial = %serial, port, "USB 手机已接入，自动建立 adb reverse 隧道成功");
                                    }
                                    Err(err) => {
                                        warn!(serial = %serial, error = %err, "建立 adb reverse 隧道失败");
                                    }
                                }
                            }

                            for removed in active_serials.difference(&current_set) {
                                info!(serial = %removed, "USB 手机已断开");
                            }

                            active_serials = current_set;
                        }
                        Err(err) => {
                            debug!(error = %err, "adb devices poll failed");
                        }
                    }
                }
            }
        }
    });

    AdbTunnelHandle {
        shutdown_tx,
        adb_path,
    }
}

#[cfg(windows)]
const CREATE_NO_WINDOW: u32 = 0x0800_0000;

fn adb_command(adb: &PathBuf) -> Command {
    let mut cmd = Command::new(adb);
    #[cfg(windows)]
    {
        cmd.creation_flags(CREATE_NO_WINDOW);
    }
    cmd
}

async fn list_connected_serials(adb: &PathBuf) -> Result<Vec<String>, String> {
    let output = adb_command(adb)
        .arg("devices")
        .output()
        .await
        .map_err(|e| e.to_string())?;
    if !output.status.success() {
        return Err(String::from_utf8_lossy(&output.stderr).to_string());
    }
    Ok(parse_adb_devices(&String::from_utf8_lossy(&output.stdout)))
}

async fn setup_reverse(adb: &PathBuf, serial: &str, port: u16) -> Result<(), String> {
    let spec = format!("tcp:{port}");
    let output = adb_command(adb)
        .args(["-s", serial, "reverse", &spec, &spec])
        .output()
        .await
        .map_err(|e| e.to_string())?;
    if !output.status.success() {
        return Err(String::from_utf8_lossy(&output.stderr).trim().to_string());
    }
    Ok(())
}

async fn remove_reverse(adb: &PathBuf, serial: &str, port: u16) -> Result<(), String> {
    let spec = format!("tcp:{port}");
    let _ = adb_command(adb)
        .args(["-s", serial, "reverse", "--remove", &spec])
        .output()
        .await;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_authorized_devices_only() {
        let sample = "\
List of devices attached
R5CT123456A\tdevice
emulator-5554\toffline
ABC987654\tunauthorized
PIXEL8PRO\tdevice
";
        assert_eq!(
            parse_adb_devices(sample),
            vec!["R5CT123456A".to_string(), "PIXEL8PRO".to_string()]
        );
    }
}
