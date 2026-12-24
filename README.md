# AudioShare

[![CI](https://github.com/linge0414/audioshare/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/linge0414/audioshare/actions/workflows/ci.yml)
[![MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)
[下载与版本记录](https://github.com/linge0414/audioshare/releases) · [自建中继](apps/relay-server/README.md) · [架构与协议](docs/ARCHITECTURE.md) · [构建与发布](docs/RELEASE.md)

**让 Android 手机播放 Windows 电脑的声音。** 可以收听整个系统，也可以只采集一个应用。耳机连在手机上时，电脑无需蓝牙。局域网和 USB 直连都不需要账号或公网服务器。

## 第一次收听

1. 在 [Releases](https://github.com/linge0414/audioshare/releases) 中选择同一版本的 Windows 程序和 Android APK。若尚无发布附件，按下方说明从源码构建。
2. 电脑和手机接入同一局域网。在电脑端选择「系统全局」或「单应用采集」，确认二维码旁的地址属于手机可访问的网卡，点击「开始推流」。
3. 在手机端点「扫码」，扫描电脑显示的二维码，选择「办公听歌」并开始收听。首次连接请允许相机和通知权限。
4. 在电脑上播放音频。手机显示「正在收听」后，可在统计页查看实际通道、码率、抖动和播放欠载。

> 配对二维码可能包含房间号和中继凭据。请勿把二维码、密钥或未脱敏的连接日志发到公开 Issue。

| 需要什么 | 选择 |
| --- | --- |
| 安装到 Windows x64 | `AudioShare-Setup.exe` |
| 直接运行桌面端 | `AudioShare.exe` |
| 安装到 Android 8.0 及以上 | `audioshare-android.apk` |
| 脚本推流 | `audioshare-pc-cli.exe`，运行时加 `--help` 查看参数 |
| 自建中继 | Linux x86_64 使用 `audioshare-relay-server`，Windows 使用同名 `.exe` |

下载后可以用 PowerShell 执行 `Get-FileHash .\AudioShare-Setup.exe -Algorithm SHA256`，与同一发布页的 `SHA256SUMS.txt` 核对。

## 选哪条通道？

| 场景 | 通道 | 设置 |
| --- | --- | --- |
| 电脑和手机在一起，想减少网络波动 | USB / TCP | 电脑安装 ADB，手机启用 USB 调试并授权这台电脑，打开自动隧道 |
| 家里或办公室的同一网络 | Wi-Fi / UDP | 选择正确的局域网 IP，默认使用 19000 端口，TCP 负责控制，UDP 传音频 |
| 不同网络或访客网络隔离 | WSS 中继 / P2P | 两端使用相同的中继地址、房间号和 Access Key，连接后尝试 UDP 打洞 |

自动选路按 USB、局域网、公网的顺序探测。公网模式下即使显示 P2P 直连，中继仍可用于信令。自建服务默认监听 19001，公网部署需要为 WebSocket 配置 TLS 和访问密钥，详见[中继部署说明](apps/relay-server/README.md)。

## 日常使用

- **电脑端**可从托盘切换音源，使用迷你悬浮窗或开启自动推流。`Ctrl+Alt+M` 切换静音，`Ctrl+Alt+S` 开始或停止推流。
- **手机端**可保存多台电脑，长按场景卡片调整 Opus 码率、帧长和缓冲。支持 PCM16、独立增益、耳机断开自动静音、锁屏控制、快捷磁贴和桌面小组件。
- **排查卡顿**时先用「办公听歌」作对照。播放缓冲显示当前排队时长和目标值，不能直接当作端到端延迟。若播放欠载持续增加，先增加缓冲，或换 USB 对比。跨网时优先尝试 Opus。
- **连接不上**时检查是否误选 VPN 或虚拟网卡，确认防火墙允许应用在可信网络通信。USB 模式可用 `adb devices` 检查授权。能连上但无声时，检查电脑采集源、手机媒体音量和耳机断开后的静音状态。

## 从源码构建

克隆后从仓库根目录开始。Rust 工作区使用稳定版工具链，依赖版本由 `Cargo.lock` 固定。

### Windows 桌面端

准备 MSVC C++ 构建工具、WebView2、Rust、Node.js 24 和 pnpm 10。使用 PowerShell 执行：

```powershell
cargo test --workspace --locked
cd apps/pc-tauri
pnpm install --frozen-lockfile
pnpm tauri build
```

安装包位于 `target/release/bundle/nsis/`。开发时运行 `pnpm tauri dev`。

### Android

准备 JDK 17、Android SDK 35 和 NDK 27.3.13750724，将 `ANDROID_NDK_HOME` 指向 NDK 目录。以下为 Bash 命令，Windows 可使用 `gradlew.bat`。

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o apps/android/app/src/main/jniLibs build --release --locked -p audioshare-android-ffi
cd apps/android
./gradlew assembleDebug
```

调试包位于 `apps/android/app/build/outputs/apk/debug/`。调试签名不能覆盖不同签名的正式版。修改 Rust 接收端后需重新构建 JNI 库。

### 中继与核心测试

```bash
cargo test --locked -p audioshare-protocol -p audioshare-crypto -p audioshare-p2p -p audioshare-core -p audioshare-relay-server
cargo build --locked --release -p audioshare-relay-server
```

## CI 与发布

每次向 main 推送或提交 PR 时，GitHub Actions 检查 Windows、Linux、前端与 Android。新版本标签触发构建并创建草稿。维护者在本机执行 `python scripts/publish.py --publish` 完成签名、上传和发布校验。签名库和口令留在本机。详见[发布指南](docs/RELEASE.md)。

## 代码导航

| 目录 | 主要职责 |
| --- | --- |
| [pc-tauri](apps/pc-tauri) · [pc-cli](apps/pc-cli) | Windows 桌面界面和命令行推流 |
| [android](apps/android) · [android-ffi](crates/audioshare-android-ffi) | Compose 界面、播放服务和 JNI |
| [core](crates/audioshare-core) · [win-audio](crates/audioshare-win-audio) | 采集、编解码、静音抑制、抖动缓冲和漂移补偿 |
| [protocol](crates/audioshare-protocol) · [crypto](crates/audioshare-crypto) | 音频帧、控制信令、密钥协商与音频载荷加密 |
| [p2p](crates/audioshare-p2p) · [adb](crates/audioshare-adb) · [relay-server](apps/relay-server) | 打洞、USB 隧道与中继转发 |

欢迎提交 [Issue](https://github.com/linge0414/audioshare/issues) 或 PR。反馈连接问题时请附两端版本、实际通道、复现步骤及脱敏后的统计数据。

本项目采用 [MIT 许可证](LICENSE)。
