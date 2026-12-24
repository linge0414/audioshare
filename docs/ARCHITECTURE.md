# AudioShare 技术架构与协议设计文档

> **目标**：将 Windows PC 的系统音频（全局或按应用）通过 **USB / Wi-Fi 局域网 / 自建公网中继** 低延迟、端到端加密传输到 Android 手机收听，解决办公室电脑无蓝牙、无音响及网络隔离场景下的听音痛点。

---

## 1. 总体架构

```mermaid
flowchart LR
    subgraph PC["Windows PC 端 (Rust + Tauri v2)"]
        UI["Tauri UI (React + TS + Tailwind)\n系统托盘 / 二维码 / 设备与进程选择"]
        CAP["WASAPI Loopback (全局)\nProcess Loopback (按应用)\n无声卡虚拟驱动检测引导"]
        ENC["Opus 编码 (单份)\nChaCha20-Poly1305 端到端加密"]
        TX["多通道发送器 (1-to-N)\nUSB TCP / LAN UDP / Relay WSS"]
        CAP --> ENC --> TX
        UI <--> CAP
        UI <--> TX
    end

    subgraph RELAY["自建公网中继 (Rust + Axum)"]
        WS["WSS (TLS 443)\nAccess Key 鉴权\n1-to-N 密文扇出\n预留 P2P 打洞信令面"]
    end

    subgraph ANDROID["Android 原生 App (Kotlin + Compose)"]
        CORE["共享 Rust Core (UniFFI / .so)\n自动选路: USB -> Wi-Fi -> Relay\nX25519 + E2EE 解密\n自适应 Jitter Buffer + Opus + 漂移微调"]
        PLAY["AudioTrack (Low Latency)\nForeground Service 锁屏保活\n通知栏媒体卡片 / AudioFocus 避让"]
        CORE --> PLAY
    end

    TX -- "① USB: adb reverse TCP" --> CORE
    TX -- "② Wi-Fi: LAN UDP + TCP信令" --> CORE
    TX -- "③ 公网: WSS 443 (1份上行)" --> WS
    WS -- "密文扇出 (N份下行)" --> CORE
```

### 核心设计原则
1. **一套 Rust 核心驱动全端**：协议解析、端到端加密、Opus 编解码、自适应 Jitter Buffer、时钟漂移补偿和多通道状态机统一收口在 Rust Workspace 中，PC 与 Android 共享，避免双端逻辑分叉。
2. **三通道自动选路与无感切换**：优先级固定为 `USB (adb reverse TCP) > Wi-Fi 局域网 (UDP) > 公网中继 (WSS 443)`；未来在 `Transport` trait 下新增 `P2pQuic`（复用 WSS 做信令）即可平滑接入打洞。
3. **1-to-N 零重复编码与零明文中继**：PC 端每帧只编一次 Opus、只加一次密；多人走公网中继时 PC 仅上传 1 份密文，由自建 Relay 扇出，中继全程不可解密音频。
4. **面向办公室网络环境设计**：
   - USB 走 `adb reverse` TCP 隧道，**不修改电脑默认网关、不偷跑手机流量**。
   - 公网中继走 **TLS 443 WSS**，穿透企业防火墙/HTTP 代理能力最强。
   - 自动检测 Windows 无活跃音频输出端点，弹窗引导一键安装轻量虚拟声卡并自动切换。

---

## 2. 技术栈选型

| 模块 | 技术选型 | 说明 |
| :--- | :--- | :--- |
| **共享核心引擎** | Rust (`tokio`, `rusty-opus`, `chacha20poly1305`, `x25519-dalek`, `ed25519-dalek`) | 纯 Rust 编解码无 C/FFI 依赖、零 GC 抖动、跨平台复用 |
| **PC 音频采集** | Rust `cpal` + `windows` crate (WASAPI Loopback + Process Loopback) | 原生 Windows API，支持按应用独立捕获与默认设备热插拔跟随 |
| **PC 桌面界面** | Tauri v2 + React + TypeScript + Tailwind CSS | 系统托盘常驻、全局快捷键、二维码配对、在线客户端管理 |
| **USB 隧道管理** | Rust (`audioshare-adb`) 调用 `adb reverse` | 静默无窗口监测设备插拔并维护本地端口映射 |
| **P2P 打洞** | Rust (`audioshare-p2p`) + Kotlin `P2pHolePuncher` | RFC 5389 STUN + UDP 打洞直连，失败自动回落中继 |
| **公网中继服务** | Rust (`axum` + `tokio-tungstenite`) + Caddy TLS | `control`/`audio` 双通道分离防阻塞，单二进制 / Docker 部署 |
| **Android FFI** | `jni` (`Arc` 安全会话注册表) + `cargo-ndk` | 零 `unsafe` 指针，避免多线程切换场景闪退 |
| **Android App** | Kotlin + Jetpack Compose + `AudioTrack` + Foreground Service + TileService | 场景模式、200% 软件增益、耳机防外放、焦点恢复、快捷磁贴 |

---

## 3. 音频规格与预设档位

统一采集并重采样为 **48 kHz / Stereo (2ch) / 16-bit PCM (或 f32)** 送入 Opus 编码器：

| 预设档位 | 适用场景 | Opus 帧长 | 目标码率 | FEC 抗丢包 | 初始 Jitter Buffer | 预期端到端延迟 |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **低延迟 (`LowLatency`)** | 看视频 / 音画同步 | 10 ms | 96 kbps | 关闭（局域网/USB） | 20 ms | 25 ~ 45 ms |
| **均衡 (`Balanced`，默认)** | 日常听歌 / 办公 | 20 ms | 128 kbps | 自适应开启 | 40 ms | 45 ~ 70 ms |
| **省流 / 公网 (`RelaySaver`)** | 公网转发 / 弱网 | 20 ms | 64 kbps | 开启 (In-band FEC) | 80 ~ 120 ms | 100 ~ 200 ms |

### 抖动缓冲与时钟漂移补偿
- **自适应 Jitter Buffer**：按包序 (`seq`) 重排，基于滑动窗口估算网络抖动 `J` 动态调节目标水位 `target_ms = clamp(base + 2 * J, min, max)`；丢包时调用 Opus PLC 生成平滑补帧。
- **时钟漂移补偿 (Drift Compensation)**：持续追踪缓冲水位的长期均线趋势；当 PC 与手机晶振频偏导致水位持续偏移时，对解码后的 PCM 做 ±0.05% ~ ±0.1% 线性/Cubic 微幅重采样，避免长时间播放产生爆音或延迟累积。

---

## 4. 协议与安全设计

### 4.1 二进制音频帧格式（全通道统一）

音频帧固定 **20 字节 Header** + **密文 Payload** + **16 字节 AEAD Tag**：

```text
 0                   1                   2                   3
 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1 2 3 4 5 6 7 8 9 0 1
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|  Version (8)  |   Flags (8)   |         Stream ID (16)        |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                        Sequence Number (32)                   |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                     Timestamp (samples, 32)                   |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                         Key ID (32)                           |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|       Payload Length (16)     |         Reserved (16)         |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
|                                                               |
|     Encrypted Opus Payload (Payload Length bytes) + 16B Tag   |
|                                                               |
+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+-+
```

- `Version`：当前为 `0x01`。
- `Flags`：
  - `bit 0` (`0x01`): `ENCRYPTED`（生产环境恒为 1；M1 局域网纯验证原型可置 0 传明文 PCM/Opus）。
  - `bit 1` (`0x02`): `CODEC_OPUS`（1 = Opus，0 = Raw PCM16LE）。
  - `bit 2` (`0x04`): `SILENCE_DTX`（静音心跳包，PC 无声时低频发送以保活并省流）。
- `AEAD`：使用 `ChaCha20-Poly1305`，`AAD = 20B Header`，`Nonce = [stream_id(2B) || key_id(4B) || seq(4B) || 0x0000(2B)]`（12 字节唯一 Nonce，严格防重放）。
- **传输层分帧**：
  - **LAN UDP**：1 Datagram = 1 AudioFrame。
  - **USB TCP (`adb reverse`)**：`u16_be(frame_len) || AudioFrame`。
  - **Relay WSS**：1 WebSocket Binary Message = `0x01 (AudioFrame Type) || AudioFrame`。

### 4.2 控制信令与 P2P 预留

控制信令在 LAN/USB 走同一 TCP 连接（长度前缀 + JSON/CBOR），在公网复用同一条 WSS 文本/二进制信道：

- `Hello / Auth`：携带设备 ID、Ed25519 身份公钥与签名挑战，完成设备信任校验。
- `KeyExchange`：首次扫码配对通过 X25519 派生共享密钥，PC 将当前会话的 `Room Audio Key` 加密下发给已信任手机。
- `StreamConfig`：协商音质档位（采样率、声道、帧长、码率）、切换全局/应用音频源、状态心跳（RTT / 丢包率）。
- **预留 P2P 扩展信令**（M5 启用）：
  - `P2pOffer { candidates, quic_cert_hash }`
  - `P2pAnswer { candidates, quic_cert_hash }`
  - `P2pCandidate { addr, kind }`

### 4.3 配对、1-to-N 扇出与中继防盗用
1. **二维码载荷（`audioshare://pair?...`）**：包含 `pc_device_id`、`pc_ed25519_pub`、临时一次性 `pair_code`、`lan_addrs`、`relay_url`、`room_id`、`relay_access_key`（加密或按需下发）。
2. **中继服务器鉴权**：客户端连接 `wss://<domain>/ws?room=<id>` 时在 Header/首帧携带 `Access Key`（HMAC 签名或预共享 Token），防止公网带宽被陌生人滥用。
3. **1-to-N 扇出**：同一 `room_id` 下允许 1 个 Host（PC）和多个 Client（手机）；Host 推送二进制加密音频帧，Relay 内存零拷贝广播给房间内所有已连接 Client。

---

## 5. Monorepo 目录结构

```text
audioshare/
├── Cargo.toml                        # Rust Workspace 根配置（v0.3.2）
├── README.md                         # 快速开始与功能说明
├── docs/
│   └── ARCHITECTURE.md               # 本文档
├── crates/
│   ├── audioshare-protocol/          # 二进制音频帧、信令类型、编解码与单元测试
│   ├── audioshare-crypto/            # Ed25519 / X25519 / ChaCha20-Poly1305
│   ├── audioshare-p2p/               # RFC 5389 STUN 与 UDP 打洞控制包
│   ├── audioshare-core/              # rusty-opus、静音 DTX、Jitter Buffer、漂移补偿
│   ├── audioshare-win-audio/         # Windows WASAPI Loopback & Process Loopback
│   ├── audioshare-adb/               # 静默 adb reverse 隧道维护
│   └── audioshare-android-ffi/       # 零 unsafe Arc 注册表 JNI 桥接层
└── apps/
    ├── pc-cli/                       # Windows 命令行推流工具
    ├── pc-tauri/                     # Tauri v2 + React + TS + Tailwind PC 客户端
    ├── relay-server/                 # 自建 WebSocket 公网中继服务器
    └── android/                      # Android 原生 App (Kotlin + Compose)
```

---

## 6. 里程碑状态

- ✅ **Milestone 1（最小闭环 MVP）**：Rust Workspace、协议帧、WASAPI Loopback、CLI 推流、Android 接收播放闭环。
- ✅ **Milestone 2（核心音频与安全引擎）**：`rusty-opus` 编解码、PCM16LE 无损、静音 DTX、自适应 Jitter Buffer、±300 ppm 漂移补偿、E2EE 加密、Process Loopback 与无声卡引导。
- ✅ **Milestone 3（三通道全通与公网中继）**：静默 `adb reverse`、`audioshare-relay-server`（WSS 443 + `Access Key` + 双通道防阻塞 + 1-to-N 密文扇出）、自动选路与网络切换重连。
- ✅ **Milestone 4（产品级 UI 与日常体验）**：PC 托盘/快捷键/热插拔跟随/客户端管理；Android 场景模式、竖屏扫码、耳机防外放、快捷磁贴、焦点恢复与混音模式、200% 软件增益、多台 PC 历史、R8 正式签名。
- ✅ **Milestone 5（P2P 打洞演进）**：STUN + UDP P2P 打洞直连与动态 `changeRoute()` 切流（P2P 启用 PLC/FEC，回落中继恢复有序缓冲）。
