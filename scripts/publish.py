"""在可信本机签名。默认仅构建，显式 --publish 才上传 APK 并触发发布。"""
import argparse
import json
import os
from pathlib import Path
import re
import shutil
import subprocess

ROOT = Path(__file__).resolve().parents[1]
ANDROID = ROOT / "apps/android"
REPO = "linge0414/audioshare"
OUT = ROOT / "target/local-release"


def output(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True, encoding="utf-8").strip()


def run(*args, cwd=ROOT):
    subprocess.run(args, cwd=cwd, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--publish", action="store_true", help="上传至对应标签的草稿并启动发布校验")
    options = parser.parse_args()
    run(os.sys.executable, ".github/scripts/check-version.py")
    version = json.loads((ROOT / "apps/pc-tauri/package.json").read_text(encoding="utf-8"))["version"]
    tag = "v" + version
    if not (ANDROID / "keystore.properties").is_file():
        raise SystemExit("缺少 apps/android/keystore.properties，停止签名。")
    if options.publish:
        if output("git", "status", "--porcelain"):
            raise SystemExit("工作区有改动，请先核对并清理。")
        head = output("git", "rev-parse", "HEAD")
        remote = output("gh", "api", f"repos/{REPO}/commits/{tag}", "--jq", ".sha")
        if head != remote:
            raise SystemExit("本机 HEAD 与远程标签不一致。")
        draft = json.loads(output("gh", "release", "view", tag, "-R", REPO, "--json", "isDraft,assets"))
        if not draft["isDraft"] or any(a["name"].endswith(".apk") for a in draft["assets"]):
            raise SystemExit("请确认目标仍为草稿且没有已上传的 APK。")
    sdk = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
               or Path.home() / "AppData/Local/Android/Sdk")
    os.environ["PATH"] += os.pathsep + str(Path.home() / ".cargo/bin")
    os.environ.setdefault("ANDROID_HOME", str(sdk))
    os.environ.setdefault("ANDROID_NDK_HOME", str(sdk / "ndk/27.3.13750724"))
    tools = sdk / "build-tools/35.0.0"
    jni = OUT / "jni"
    jni.mkdir(parents=True, exist_ok=True)
    run("cargo", "ndk", "-t", "arm64-v8a", "-t", "armeabi-v7a", "-t", "x86_64",
        "-o", jni, "build", "--release", "--locked", "-p", "audioshare-android-ffi")
    wrapper = ANDROID / ("gradlew.bat" if os.name == "nt" else "gradlew")
    gradle = os.environ.get("AUDIOSHARE_GRADLE") or wrapper
    run(gradle, "assembleRelease", f"-PaudioShareJniDir={jni}", cwd=ANDROID)
    built = ANDROID / "app/build/outputs/apk/release/app-release.apk"
    cert = output("java", "-jar", tools / "lib/apksigner.jar", "verify", "--print-certs", built)
    fingerprint = "ec51084ec29946127e72af385bbf3a8c5de58818fdc8ec41998ccfbefcdce328"
    if f"Signer #1 certificate SHA-256 digest: {fingerprint}" not in cert.splitlines():
        raise SystemExit("签名证书不匹配。")
    info = output(tools / ("aapt.exe" if os.name == "nt" else "aapt"), "dump", "badging", built)
    if not re.search(r"^package: name='com\.audioshare\.app' .*versionName='" + re.escape(version) + "'", info):
        raise SystemExit("包名或版本不匹配。")
    apk = OUT / "audioshare-android.apk"
    shutil.copyfile(built, apk)
    print(apk)
    if options.publish:
        run("gh", "release", "upload", tag, apk, "-R", REPO)
        run("gh", "workflow", "run", "publish.yml", "-R", REPO, "--ref", "main", "-f", f"tag={tag}")


if __name__ == "__main__":
    main()
