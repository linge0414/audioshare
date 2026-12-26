# 构建、签名与发布

## 验证改动

向 `main` 推送或提交 PR 会运行 [CI](../.github/workflows/ci.yml)。Windows 执行 Rust 工作区测试，Linux 测试跨平台模块和中继，前端使用锁文件安装并执行 TypeScript 与 Vite 构建，Android 从当前 Rust 源码编译三个 ABI 并执行单元测试任务和 Debug 构建。

在 Actions 中手动运行 [Release](../.github/workflows/release.yml) 可以演练 Windows、Linux 和 Android 发行构建。手动运行不读取签名密钥，不发布版本。Windows、Linux 文件和未签名 APK 可在该次运行的 Artifacts 中下载。

## 发布新版本

1. 同步 `Cargo.toml`、`apps/pc-tauri/package.json`、`apps/pc-tauri/src-tauri/tauri.conf.json` 和 `apps/android/app/build.gradle.kts` 的版本号。递增 Android `versionCode`，执行 `cargo check -p audioshare-relay-server` 更新 `Cargo.lock`，再运行 `python .github/scripts/check-version.py`。
2. 将确认过的发布提交推到 `main`。核对工作流和依赖变更后，由管理员给该提交打标签。以下示例中的版本号需换成新版本。

```bash
git tag -a v0.8.5 -m "AudioShare 0.8.5"
git push origin v0.8.5
```

**推送标签即授权签名并公开发行，无需网页审批。** [Release](../.github/workflows/release.yml) 检查标签格式、保护状态、版本一致性和提交是否在 `main` 的历史中。测试及三个平台构建全部通过后，独立的签名任务使用 Android SDK 签名，不检出源代码、不运行 Gradle。随后 [Publish signed release](../.github/workflows/publish.yml) 验证包名、版本及正式证书，生成校验清单并逐一比对 GitHub 上的七项附件及 SHA-256，全部匹配才公开草稿。

## production 环境

- 在仓库 Rulesets 中为 `refs/tags/v*.*.*` 启用创建、更新、删除限制，仅允许管理员绕过。不要为来源不明的提交创建匹配标签，标签所指提交中的工作流可以请求环境密钥。
- 在 Settings → Environments → `production` 选择指定标签，仅添加 **Tag** 类型的 `v*.*.*`，不添加分支、等待时间或审批人。日常 CI、PR 和手动 Release 演练不使用此环境。
- 在该环境的 Secrets 中保存 `ANDROID_KEYSTORE_BASE64`（原签名库的单行 Base64）、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS` 和 `ANDROID_KEY_PASSWORD`。保留独立的加密备份，切勿把签名文件或口令提交到 Git。
- 派生项目需配置自己的受保护标签、签名环境和 [证书指纹](../.github/workflows/publish.yml)。

## 失败恢复

优先在原 Release 运行中选择 **Re-run failed jobs**，复用同一次构建的附件。已有文件只在摘要相同时复用，缺失的文件会补传。发现摘要冲突、多余附件、重复草稿或已公开版本时停止发布。不要移动标签或强行覆盖附件。

如草稿已具备六个完整的二进制附件，也可从 `main` 手动触发校验和公开流程。请先检查草稿和标签来源，再将示例标签替换成实际值。

```bash
gh workflow run publish.yml --ref main -f tag=v0.8.5
```

## 本地签名与旧版草稿

本地签名仅用于测试或恢复旧流程遗留的缺少 APK 的草稿。正常发版无需运行本机脚本。

本地可在 `apps/android/keystore.properties` 配置 `storeFile`、`storePassword`、`keyAlias` 和 `keyPassword`。密钥文件路径相对于 `apps/android`。缺少配置时 `assembleRelease` 生成未签名 APK。对外发布必须沿用已有签名，否则用户无法覆盖安装。

等待草稿创建完成。在已登录 GitHub CLI、配置好 Android 构建环境和本机签名的可信电脑上，检查草稿与工作区，保持 HEAD 对应发布标签。在仓库根目录执行一条命令：

```bash
python scripts/publish.py --publish
```

默认使用项目 Gradle Wrapper。若本地已有可信的 Gradle 8.11.1，可设置环境变量 `AUDIOSHARE_GRADLE` 指向其可执行文件。

脚本核对远程标签、工作区和草稿，在独立目录重编 JNI，使用本机 Gradle 签名并核对证书、包名、版本。它只上传签名后的 APK，再从 main 触发 [Publish signed release](../.github/workflows/publish.yml)。GitHub 复核附件与签名，生成 SHA-256 清单并公开草稿。省略 `--publish` 只生成本地包，位于 `target/local-release/audioshare-android.apk`。

两端更新检测读取 GitHub 最新正式 Release。请保留安装包的 `-Setup.exe` 和 `.apk` 后缀。发布工作流只分发文件，不登录或重启任何中继服务器。
