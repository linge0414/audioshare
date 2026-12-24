# AudioShare

将 Windows PC 的系统音频（全局或指定单个应用）**低延迟、端到端加密**地无线传输到 Android 手机收听，专为办公室电脑无蓝牙、无音响或内网隔离环境设计。

当前统一版本：**`v0.4.0`**

---

## 核心特性

- **多通道自动选路与 P2P 打洞**：按 `USB (adb reverse TCP) → Wi-Fi 局域网 (UDP) → 公网中继 (WSS 443)` 自动探测连接，公网模式下自动尝试 STUN + UDP 打洞直连，断线自动快速重连，回到办公室连上 Wi-Fi 时经非侵入式探测后自动回切局域网。
- **端到端加密（E2EE）**：无需账号，扫码或房间号配对；采用 `Ed25519` 身份、`X25519 + HKDF-SHA256` 密钥协商、`ChaCha20-Poly1305` 逐帧 AEAD 加密（20B Header 作为 AAD）；中继服务只转发密文，全程无法解密音频。
- **低延迟与无损个性化调优**：支持纯 Rust `rusty-opus`（5/10/20ms 帧长、32～320 kbps、可选 FEC/PLC）与 **PCM16LE 无损直传（1536 kbps）**，缓冲延迟可调 `10ms ~ 3000ms`；配合静音 DTX 抑制、自适应 Jitter Buffer 与 ±300 ppm 时钟漂移补偿。
- **办公室实用体验**：
  - **PC 端（Tauri v2）**：自定义无边框标题栏、现代化深色界面、实时 20 段音频波形、可折叠二维码、每台手机连接质量（抖动/丢包状态）、迷你置顶悬浮窗、系统托盘动态切换音源、单实例保护、开机自启与打开自动推流、单应用独立采集（Process Loopback）、默认输出设备热插拔自动跟随。
  - **PC 全局快捷键**：`Ctrl+Alt+M` 一键静音/恢复（不断连、零流量），`Ctrl+Alt+S` 开始/停止推流。
  - **Android 端（Kotlin + Compose + Rust `.so`）**：统一矢量场景图标（兼容旧 Emoji）、动态音频频谱、独立接收增益（0%～200%）与手机媒体音量双滑块、浅色/深色/跟随系统 + 4 套主题色、独立「统计与详情」页（近 60 秒缓冲与抖动趋势折线图）、桌面快捷小组件与下拉快捷磁贴、优化锁屏媒体卡片、竖屏扫码、耳机断开自动静音防外放、音频焦点自动恢复与混音模式、多台 PC 历史配对记录、R8 瘦身正式签名。
- **GitHub Actions CI / 自动发版**：`push`/`PR` 自动跑跨平台测试与构建检查，推送 `v*` tag 自动打包 Windows、Linux 中继、Android APK 并生成 `SHA256SUMS.txt` 发布 Release。
- **轻量自建中继**：单二进制 `audioshare-relay-server`（Axum WebSocket），`control` / `audio` 双通道分离防阻塞，`Access Key` 鉴权，1-to-N 密文扇出。

---

## 架构概览

```text
Windows PC (Rust + Tauri v2)
  WASAPI / Process Loopback ─► Opus / PCM16LE ─► Silence DTX ─► ChaCha20-Poly1305
        ├── ① USB: adb reverse TCP
        ├── ② Wi-Fi LAN: UDP + TCP 控制信令
        ├── ③ P2P: STUN + UDP 打洞直连
        └── ④ 公网中继: WSS 443 (1份上行) ─► audioshare-relay-server (N份密文扇出)
                                                       │
Android App (Kotlin + Compose + JNI .so)               ▼
  自动选路 / changeRoute() ─► AEAD 解密 ─► 自适应 Jitter Buffer + PLC + 漂移微调 ─► AudioTrack
```

详细协议帧格式、加密设计与选型说明见 [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)。

---

## 快速开始

### 1. 环境要求
- **Rust**：1.80+（含 `cargo`）
- **Node.js & pnpm**：Node 20+、`pnpm` 9+（用于构建 `apps/pc-tauri`）
- **Android 构建**（如需重编 `.so` 与 APK）：Android SDK 35、NDK 27+、JDK 17+、`cargo-ndk` 及目标 `aarch64-linux-android` / `armv7-linux-androideabi` / `x86_64-linux-android`

### 2. 运行测试

```bash
cargo test --workspace
```

### 3. 构建 PC 端（Tauri v2 安装包）

```bash
cd apps/pc-tauri
pnpm install
pnpm tauri build
```

产物位于 `target/release/bundle/nsis/AudioShare_0.4.0_x64-setup.exe` 与 `target/release/audioshare-pc-tauri.exe`。

### 4. 构建 Android 端

```bash
# （可选）若修改了 Rust 核心，先重编 JNI .so
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -o apps/android/app/src/main/jniLibs \
  build --release -p audioshare-android-ffi

# 构建 APK（若存在 apps/android/keystore.properties 则使用正式签名，否则回退 Debug 签名）
cd apps/android
./gradlew assembleRelease
```

### 5. 部署自建公网中继

参考 [apps/relay-server/README.md](apps/relay-server/README.md)：

```bash
AUDIOSHARE_ACCESS_KEY="your-secret-key" ./audioshare-relay-server --bind 0.0.0.0:19001
```

生产环境推荐使用 Caddy 终结 TLS（`443` 端口反代 `127.0.0.1:19001`），仅放行 `443` / `80` 端口。

---

## 项目结构

```text
audioshare/
├── Cargo.toml                  # Rust Workspace 配置（统一版本 0.4.0）
├── docs/
│   └── ARCHITECTURE.md         # 架构与协议设计文档
├── crates/
│   ├── audioshare-protocol/    # 20B 二进制音频帧、控制与 P2P 信令协议
│   ├── audioshare-crypto/      # Ed25519 / X25519 / HKDF / ChaCha20-Poly1305
│   ├── audioshare-p2p/         # STUN 客户端与 UDP 打洞控制包
│   ├── audioshare-core/        # rusty-opus、静音 DTX、Jitter Buffer、漂移补偿
│   ├── audioshare-win-audio/   # Windows WASAPI Loopback & Process Loopback
│   ├── audioshare-adb/         # 静默 adb reverse 隧道维护
│   └── audioshare-android-ffi/ # 零 unsafe Arc 注册表 JNI 桥接层
└── apps/
    ├── pc-cli/                 # 命令行推流工具
    ├── pc-tauri/               # Windows 桌面端 (Tauri v2 + React + TS + Tailwind)
    ├── relay-server/           # 自建 WebSocket 公网中继服务
    └── android/                # Android 原生应用 (Kotlin + Jetpack Compose)
```

---

## 安全与签名说明

- **请勿提交签名密钥**：`apps/android/keystore.properties` 与 `*.jks` / `*.keystore` 已加入 `.gitignore`，请自行本地备份。
- **中继密钥**：不要将真实的 `AUDIOSHARE_ACCESS_KEY` 硬编码进代码或公开仓库。
- **零信任中继**：所有公网与局域网音频载荷均为端到端 AEAD 密文，中继服务器仅校验 `Access Key` 与转发字节流。

---

## License

MIT
