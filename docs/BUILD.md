# 从源码构建

克隆后从仓库根目录开始。

Rust 工作区使用稳定版工具链，依赖版本由 `Cargo.lock` 固定。

## Windows 桌面端

准备 MSVC C++ 构建工具、WebView2、Rust、Node.js 24 和 pnpm 10。使用 PowerShell 执行：

```powershell
cargo test --workspace --locked
cd apps/pc-tauri
pnpm install --frozen-lockfile
pnpm tauri build
```

安装包位于 `target/release/bundle/nsis/`。开发时运行 `pnpm tauri dev`。

## Android

准备 JDK 17、Android SDK 35 和 NDK 27.3.13750724，将 `ANDROID_NDK_HOME` 指向 NDK 目录。以下为 Bash 命令，Windows 可使用 `gradlew.bat`。

```bash
rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
cargo install cargo-ndk --version 4.1.2 --locked
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o apps/android/app/src/main/jniLibs build --release --locked -p audioshare-android-ffi
cd apps/android
./gradlew assembleDebug
```

调试包位于 `apps/android/app/build/outputs/apk/debug/`。调试签名不能覆盖不同签名的正式版。修改 Rust 接收端后需重新构建 JNI 库。

## 命令行推流与中继

Windows 下运行 `cargo run --locked -p audioshare-pc-cli -- --help` 查看推流参数。中继配置见[部署说明](../apps/relay-server/README.md)。

## 核心测试与中继构建

```bash
cargo test --locked -p audioshare-protocol -p audioshare-crypto -p audioshare-p2p -p audioshare-core -p audioshare-relay-server
cargo build --locked --release -p audioshare-relay-server
```

## 代码导航

| 目录 | 主要职责 |
| --- | --- |
| [pc-tauri](../apps/pc-tauri) · [pc-cli](../apps/pc-cli) | Windows 桌面界面和命令行推流 |
| [android](../apps/android) · [android-ffi](../crates/audioshare-android-ffi) | Compose 界面、播放服务和 JNI |
| [core](../crates/audioshare-core) · [win-audio](../crates/audioshare-win-audio) | 采集、编解码、静音抑制、抖动缓冲和漂移补偿 |
| [protocol](../crates/audioshare-protocol) · [crypto](../crates/audioshare-crypto) | 音频帧、控制信令、密钥协商与音频载荷加密 |
| [p2p](../crates/audioshare-p2p) · [adb](../crates/audioshare-adb) · [relay-server](../apps/relay-server) | 打洞、USB 隧道与中继转发 |
