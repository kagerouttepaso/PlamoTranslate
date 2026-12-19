"""ビルド済みのPlay用AABを検査する。提出用署名と配信後の確認は別に行う。"""

import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile


ROOT = Path(__file__).resolve().parents[1]
ANDROID = "{http://schemas.android.com/apk/res/android}"
PACKAGE = "app.plamotranslate"


def check_bundle(aab, tools):
    print(f"{aab}  SHA-256 {hashlib.sha256(aab.read_bytes()).hexdigest()}", flush=True)
    bundletool = ["java", "-jar", tools / "bundletool.jar"]
    subprocess.run([*bundletool, "validate", f"--bundle={aab}"],
                   stdout=subprocess.DEVNULL, check=True)
    manifest = ET.fromstring(subprocess.check_output(
        [*bundletool, "dump", "manifest", f"--bundle={aab}"]))
    problems = []
    version = int(manifest.attrib[ANDROID + "versionCode"])
    if manifest.get("package") != PACKAGE:
        problems.append(f"アプリIDが {PACKAGE} と異なる")
    if version <= 58:
        problems.append("移行案内用APKのversionCode（58）を超えていない")
    for node in manifest.iter():
        name = node.get(ANDROID + "name", "")
        if node.tag.startswith("uses-permission") and name == "android.permission.REQUEST_INSTALL_PACKAGES":
            problems.append("APKのインストール権限が残っている")
        if node.get(ANDROID + "permission") == "android.permission.BIND_ACCESSIBILITY_SERVICE":
            problems.append(f"ユーザー補助サービスが残っている {name}")
        if node.tag == "receiver" and name.endswith(".update.InstallResultReceiver"):
            problems.append("GitHub版の更新結果を受け取るReceiverが残っている")

    with zipfile.ZipFile(aab) as archive:
        assets = ROOT / "app/src/main/assets"
        documents = {"PRIVACY.md": ROOT / "PRIVACY.md"}
        for source in (assets / "licenses").glob("*.txt"):
            documents[source.relative_to(assets).as_posix()] = source
        for name, source in documents.items():
            entry = f"base/assets/{name}"
            if entry not in archive.namelist() or archive.read(entry) != source.read_bytes():
                problems.append(f"{name} が未同梱か、作業ツリーの原文と異なる")
        dex = [n for n in archive.namelist() if "/dex/" in n and n.endswith(".dex")]
        if not dex:
            problems.append("DEXが見つからない")
        # 現行の非難読化ビルドで、GitHub専用クラスへの参照も検出する。
        for name in dex:
            data = archive.read(name)
            for cls in ("AppUpdater", "InstallResultReceiver"):
                if f"Lapp/plamotranslate/update/{cls};".encode() in data:
                    problems.append(f"{name} に {cls} が残っている")

    result = json.loads(subprocess.check_output(
        [tools / ("greenlight.exe" if os.name == "nt" else "greenlight"),
         "playscan", "--aab", aab, "--format", "json"]))
    print(f"versionCode={version}  targetSdk={result['target_sdk']}  native={result['native_lib_count']}")
    if result["archive_kind"] != "AAB" or result["package_name"] != manifest.get("package"):
        problems.append("Greenlightの解析結果がAABと一致しない")
    if not result["native_lib_count"]:
        problems.append("ネイティブライブラリを検査できていない")
    for finding in result["findings"] or []:
        message = f"{finding['severity']}  {finding['title']}"
        if finding["severity"] in ("CRITICAL", "HIGH"):
            problems.append(message)
        else:
            print(message)
    for problem in problems:
        print(f"NG  {problem}", file=sys.stderr)
    return int(bool(problems))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--tools", type=Path, required=True, help="bundletool.jar と greenlight のあるフォルダー")
    parser.add_argument("--aab", type=Path, default=ROOT / "app/build/outputs/bundle/playRelease/app-play-release.aab")
    args = parser.parse_args()
    try:
        sys.exit(check_bundle(args.aab.resolve(), args.tools.resolve()))
    except (OSError, subprocess.CalledProcessError, ValueError, KeyError, ET.ParseError, zipfile.BadZipFile) as e:
        sys.exit(f"検査を完了できませんでした。{e}")
