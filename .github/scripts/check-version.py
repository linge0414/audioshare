"""校验发布版本，避免客户端更新检测与标签不一致。"""
import json
import os
import re
from pathlib import Path


def read(path):
    return Path(path).read_text(encoding="utf-8")


version = re.search(r'^version = "([^"]+)"', read("Cargo.toml"), re.M)[1]
versions = {
    "Cargo": version,
    "Android": re.search(r'versionName = "([^"]+)"', read("apps/android/app/build.gradle.kts"))[1],
    "Tauri": json.loads(read("apps/pc-tauri/src-tauri/tauri.conf.json"))["version"],
    "UI": json.loads(read("apps/pc-tauri/package.json"))["version"],
}
if os.getenv("GITHUB_REF_TYPE") == "tag":
    versions["tag"] = os.environ["GITHUB_REF_NAME"].removeprefix("v")
if not re.fullmatch(r"\d+\.\d+\.\d+", version) or len(set(versions.values())) != 1:
    raise SystemExit(f"版本不一致或格式错误 {versions}")
print(versions)
