# 构建、签名与发布

## 验证改动

向 `main` 推送或提交 PR 会运行 [CI](../.github/workflows/ci.yml)。Windows 执行 Rust 工作区测试，Linux 测试跨平台模块和中继，前端使用锁文件安装并执行 TypeScript 与 Vite 构建，Android 从当前 Rust 源码编译三个 ABI 并执行单元测试任务和 Debug 构建。

在 Actions 中手动运行 [Release](../.github/workflows/release.yml) 可以演练 Windows、Linux 和 Android 发行构建。手动运行不读取签名密钥，不发布版本。Windows 与 Linux 文件可在该次运行的 Artifacts 中下载。

## Android 签名

本地可在 `apps/android/keystore.properties` 配置 `storeFile`、`storePassword`、`keyAlias` 和 `keyPassword`。密钥文件路径相对于 `apps/android`。缺少配置时 `assembleRelease` 生成未签名 APK。对外发布必须沿用已有签名，否则用户无法覆盖安装。

如使用 GitHub 自动签名，在仓库 Settings → Secrets and variables → Actions 添加以下四个 **Secrets**。不要将值写进工作流、Issue、提交历史或普通 Variables。

| 名称 | 内容 |
| --- | --- |
| `ANDROID_KEYSTORE_BASE64` | JKS 文件的 Base64 编码，按私钥保管 |
| `ANDROID_STORE_PASSWORD` | 密钥库口令 |
| `ANDROID_KEY_ALIAS` | 原有签名别名 |
| `ANDROID_KEY_PASSWORD` | 对应私钥口令 |

标签构建先生成未签名 APK，再单独执行对齐、签名和验证。缺少任一项则停止发布。普通 PR 不需要签名材料。建议限制发布标签的创建权限，并审核涉及工作流的变更。

## 发布新版本

1. 同步 `Cargo.toml`、`apps/pc-tauri/package.json`、`apps/pc-tauri/src-tauri/tauri.conf.json` 和 `apps/android/app/build.gradle.kts` 的版本号。递增 Android `versionCode`，执行 `cargo check -p audioshare-relay-server` 并提交更新后的 `Cargo.lock`。
2. 执行 `python .github/scripts/check-version.py`，确认 CI 和手动演练通过。检查签名密钥是否齐全。
3. 从通过验证的提交创建新的 `v主版本.次版本.修订号` 标签并推送。例如版本升至 0.4.2 后执行 `git tag -a v0.4.2 -m "AudioShare 0.4.2"` 和 `git push origin v0.4.2`。不要移动已发布标签。
4. 工作流在所有检查通过后发布 Windows 桌面版、安装包、CLI、Windows 和 Linux 中继、签名 APK 以及 SHA-256 清单。检查 Releases 页面并核对 APK 签名。两端更新检测读取 GitHub 最新正式 Release，请保留安装包的 `-Setup.exe` 和 `.apk` 后缀。

发布工作流只分发文件，不登录或重启任何中继服务器。若分发失败，先检查对应平台日志；不要用调试包替代正式包。
