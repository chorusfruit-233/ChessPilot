#!/usr/bin/env python3
"""Exercise a packaged promotion picker on a disposable x86_64 Android emulator.

Pass the supported 6.107.4 base APK and the matching Rive 11.16.3 AAR as
local files. No target app installation, network access or signing key needed.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import uuid
import zipfile


ROOT = Path(__file__).resolve().parents[1]
PROFILES = ROOT / "module/src/main/assets/dex-profiles.json"
RIVE_SHA256 = "8ac8c9ed3c3df942885fd2002ea6bb72855dcf1cbd51bd12f4186545130c27a3"


def verify(path, expected):
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != expected:
            raise ValueError(f"Unexpected file: {path.name}")


def prepare(args, folder):
    # This test executes reference classes. Accept only the reviewed pair.
    profile = next(entry for entry in json.loads(PROFILES.read_text(encoding="utf-8")).values()
                   if entry["appVersion"] == "6.107.4")
    verify(args.base, profile["baseSha256"])
    verify(args.rive, RIVE_SHA256)
    sdk = args.sdk
    android = sdk / "platforms/android-37.0/android.jar"
    build = sdk / "build-tools/36.0.0"
    with zipfile.ZipFile(args.base) as source, zipfile.ZipFile(folder / "dex.zip", "w") as dex:
        for name in source.namelist():
            if re.fullmatch(r"classes\d*\.dex", name):
                dex.writestr(name, source.read(name))
        (folder / "board.riv").write_bytes(source.read("res/raw/chess_db_050.riv"))
    subprocess.run([build / "zipalign", "4", folder / "dex.zip", folder / "reference.apk"], check=True)
    with zipfile.ZipFile(args.pilot) as pilot:
        (folder / "pilot.dex").write_bytes(pilot.read("classes.dex"))
    with zipfile.ZipFile(args.rive) as rive:
        for lib in ("libc++_shared.so", "librive-android.so"):
            (folder / lib).write_bytes(rive.read("jni/x86_64/" + lib))
        (folder / "classes.jar").write_bytes(rive.read("classes.jar"))

    for name, dest in (("RiveBoard", "board.dex"), ("PromotionProbe", "probe.dex")):
        out = folder / name
        out.mkdir()
        cp = os.pathsep.join(map(str, [android, folder / "classes.jar"]))
        subprocess.run(["javac", "--release", "8", "-proc:none", "-classpath", cp, "-d", out,
                        ROOT / "tools/android" / (name + ".java")], check=True)
        subprocess.run([build / "d8", "--min-api", "28", "--lib", android, "--output", out,
                        *out.glob("*.class")], check=True)
        (out / "classes.dex").rename(folder / dest)


def run(args, folder):
    adb = [str(args.sdk / "platform-tools/adb"), "-s", args.serial]

    def prop(name):
        return subprocess.check_output(adb + ["shell", "getprop", name], text=True).strip()

    if (prop("ro.kernel.qemu") != "1" or prop("ro.product.cpu.abi") != "x86_64"
            or int(prop("ro.build.version.sdk")) < 28):
        raise ValueError("Use a dedicated Android 9 or newer x86_64 emulator")
    prepare(args, folder)
    remote = "/data/local/tmp/promotion-" + uuid.uuid4().hex
    files = ("board.riv", "libc++_shared.so", "librive-android.so", "reference.apk",
             "pilot.dex", "probe.dex", "board.dex")
    subprocess.run(adb + ["shell", "mkdir", "-m", "700", remote], check=True)
    try:
        subprocess.run(adb + ["push", "-Z", *(folder / name for name in files), remote + "/"], check=True)
        subprocess.run(adb + ["shell", f"cd {remote} && chmod 0444 " + shlex.join(files)], check=True)
        command = [f"CLASSPATH={remote}/probe.dex:{remote}/pilot.dex",
                   "app_process", "/system/bin", "PromotionProbe", remote]
        subprocess.run(adb + ["shell", shlex.join(command)], check=True, timeout=7200)
    finally:
        subprocess.run(adb + ["shell", "rm", "-rf", remote], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pilot", type=Path, help="Built ChessPilot release APK")
    parser.add_argument("base", type=Path, help="6.107.4 (2510) base.apk")
    parser.add_argument("rive", type=Path, help="app.rive:rive-android:11.16.3 AAR")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--sdk", type=Path, default=os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT"))
    options = parser.parse_args()
    if not options.sdk:
        parser.error("Set ANDROID_HOME or pass --sdk")
    with tempfile.TemporaryDirectory() as temp:
        run(options, Path(temp))
