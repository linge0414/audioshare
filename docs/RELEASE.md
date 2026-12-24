# 构建、签名与发布

## 验证改动

向 `main` 推送或提交 PR 会运行 [CI](../.github/workflows/ci.yml)。Windows 执行 Rust 工作区测试，Linux 测试跨平台模块和中继，前端使用锁文件安装并执行 TypeScript 与 Vite 构建，Android 从当前 Rust 源码编译三个 ABI 并执行单元测试任务和 Debug 构建。

在 Actions 中手动运行 [Release](../.github/workflows/release.yml) 可以演练 Windows、Linux 和 Android 发行构建。手动运行不读取签名密钥，不发布版本。Windows、Linux 文件和未签名 APK可在该次运行的 Artifacts 中下载。

## Android 签名

本地可在 `apps/android/keystore.properties` 配置 `storeFile`、`storePassword`、`keyAlias` 和 `keyPassword`。密钥文件路径相对于 `apps/android`。缺少配置时 `assembleRelease` 生成未签名 APK。对外发布必须沿用已有签名，否则用户无法覆盖安装。

本项目采用本地签名，GitHub Actions 无需接收 JKS、密码或别名。云端只核对公开的签名证书 SHA-256 指纹、包名和版本。派生项目应在 [publish.yml](../.github/workflows/publish.yml) 中使用自己的证书指纹。

## 发布新版本

1. 同步 `Cargo.toml`、`apps/pc-tauri/package.json`、`apps/pc-tauri/src-tauri/tauri.conf.json` 和 `apps/android/app/build.gradle.kts` 的版本号。递增 Android `versionCode`，执行 `cargo check -p audioshare-relay-server` 并提交更新后的 `Cargo.lock`。
2. 执行 `python .github/scripts/check-version.py`。确认 CI 通过后，从该提交创建新标签。以下命令以 0.4.2 为例，实际操作请换成新的版本号。

```bash
git tag -a v0.4.2 -m "AudioShare 0.4.2"
git push origin v0.4.2
```

3. 等待 Release 工作流通过并创建包含 Windows 与 Linux 文件的草稿。未签名 APK 仅存放在 Actions 的 `unsigned-android` 构建产物中。不要将它直接上传到 Releases。
4. 等待草稿创建完成。在已登录 GitHub CLI、配置好 Android 构建环境和本机签名的可信电脑上，检查草稿与工作区，保持 HEAD 对应发布标签。在仓库根目录执行一条命令：

```bash
python scripts/publish.py --publish
```

默认使用项目 Gradle Wrapper。若本地已有可信的 Gradle 8.11.1，可设置环境变量 `AUDIOSHARE_GRADLE` 指向其可执行文件。

脚本核对远程标签、工作区和草稿，在独立目录重编 JNI，使用本机 Gradle 签名并核对证书、包名、版本。它只上传签名后的 APK，再从 main 触发 [Publish signed release](../.github/workflows/publish.yml)。GitHub 复核附件与签名，生成 SHA-256 清单并公开草稿。省略 `--publish` 只生成本地包，位于 `target/local-release/audioshare-android.apk`。

若 APK 上传成功但发布工作流未启动，检查草稿后运行 `gh workflow run publish.yml --ref main -f tag=v0.4.2`，替换为实际标签。不要重复上传或手动发布未校验的草稿。

两端更新检测读取 GitHub 最新正式 Release。请保留安装包的 `-Setup.exe` 和 `.apk` 后缀。发布工作流只分发文件，不登录或重启任何中继服务器。
