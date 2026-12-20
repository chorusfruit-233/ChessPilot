#!/usr/bin/env python3
"""Check the known and unrecognized-DEX paths of a built APK on an Android test device.

Requires adb, JDK 21, build-tools 36.0.0, android-37.0 and a local, supported
target base.apk. Runs app_process as the shell user. No root, installation,
signing material or access to either application's data is required.
"""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import tempfile
import uuid
import zipfile

ROOT = Path(__file__).resolve().parents[1]
PROFILES = ROOT / "module/src/main/assets/dex-profiles.json"
GROUPS = ("classes", "methods", "fields", "promotion")


def target_dexes(source, folder):
    """Adding the probe DEX changes the fingerprint, without editing any DEX."""
    with zipfile.ZipFile(source) as apk:
        entries = sorted((f for f in apk.infolist() if re.fullmatch(r"classes\d*\.dex", f.filename)),
                         key=lambda f: f.filename)
        index = "\n".join(f"{f.filename}:{f.file_size}:{f.CRC}" for f in entries)
        key = hashlib.sha256(index.encode()).hexdigest()
        expected = json.loads(PROFILES.read_text(encoding="utf-8")).get(key)
        if not expected:
            raise ValueError("Provide a supported base.apk with a known profile as the test oracle")
        with zipfile.ZipFile(folder / "known.apk", "w") as target:
            for entry in entries:
                target.writestr(entry.filename, apk.read(entry))
    shutil.copyfile(folder / "known.apk", folder / "unknown.apk")
    with zipfile.ZipFile(folder / "unknown.apk", "a") as target:
        new = len(entries) + 1
        while f"classes{new}.dex" in target.namelist():
            new += 1
        target.write(folder / "classes.dex", f"classes{new}.dex")
    return expected


def verify(output, expected, origin):
    scan = origin != "内置"
    if "Origin " + origin not in output.splitlines():
        raise RuntimeError("Expected " + origin + " in probe output:\n" + output[-3000:])
    row = next((line for line in output.splitlines() if line.startswith("Profile ")), None)
    if row is None:
        raise RuntimeError(output[-3000:])
    actual = json.loads(row[len("Profile "):])
    for group in GROUPS:
        reference = expected.get(group, {}).copy()
        if scan and group == "fields" and "miniSessionClock" not in reference:
            # Original profiles used miniSessionEnd's declaring class and field z.
            # The runtime scanner also identifies the clock's concrete type.
            owner = expected["methods"]["miniSessionEnd"].split("->")[0]
            clock = actual[group].get("miniSessionClock", "")
            if not clock.startswith(f"{owner}->z:L"):
                raise ValueError(f"Unexpected legacy clock field {clock!r}")
            reference["miniSessionClock"] = clock
        found = actual.get(group, {})
        if found != reference:
            keys = sorted(k for k in set(found) | set(reference) if found.get(k) != reference.get(k))
            raise ValueError(f"{group} profile mismatch in {keys}")
    duration = next(line for line in output.splitlines() if line.startswith("Elapsed ms "))
    print(origin, duration, "verified", ", ".join(f"{len(actual.get(k, {}))} {k}" for k in GROUPS), flush=True)


def run(args, folder):
    sdk = Path(args.sdk)
    android = sdk / "platforms/android-37.0/android.jar"
    adb = [str(sdk / "platform-tools/adb")] + (["-s", args.serial] if args.serial else [])
    abi = subprocess.check_output(adb + ["shell", "getprop", "ro.product.cpu.abi"], text=True).strip()
    if abi not in ("arm64-v8a", "x86_64"):
        raise ValueError(f"Unsupported test device architecture {abi}")
    subprocess.run(["javac", "--release", "8", "-proc:none", "-classpath", android, "-d", folder,
                    ROOT / "tools/android/RemapProbe.java"], check=True)
    subprocess.run([sdk / "build-tools/36.0.0/d8", "--min-api", "27", "--lib", android,
                    "--output", folder, folder / "RemapProbe.class"], check=True)
    expected = target_dexes(args.base, folder)
    print("Checking", expected["appVersion"], "on", abi, flush=True)
    with zipfile.ZipFile(args.pilot) as apk:
        (folder / "pilot.dex").write_bytes(apk.read("classes.dex"))
    with zipfile.ZipFile(args.dexkit_aar or args.pilot) as lib:
        prefix = "jni" if args.dexkit_aar else "lib"
        (folder / "libdexkit.so").write_bytes(lib.read(f"{prefix}/{abi}/libdexkit.so"))
    remote = "/data/local/tmp/pilot-" + uuid.uuid4().hex
    files = ("pilot.dex", "classes.dex", "known.apk", "unknown.apk", "libdexkit.so")
    subprocess.run(adb + ["shell", "mkdir", "-m", "700", remote], check=True)
    try:
        subprocess.run(adb + ["push", "-Z", *(folder / name for name in files), remote + "/"], check=True)
        subprocess.run(adb + ["shell", f"cd {remote} && chmod 0444 " + shlex.join(files)], check=True)
        for origin in ("内置", "DexKit 扫描", "DexKit 缓存"):
            kind = "known" if origin == "内置" else "unknown"
            inputs = [f"{remote}/{kind}.apk", remote]
            if origin == "DexKit 扫描":
                inputs.append(remote)
            command = [f"CLASSPATH={remote}/classes.dex:{remote}/pilot.dex",
                       "app_process", "/system/bin", "RemapProbe"] + inputs
            result = subprocess.check_output(adb + ["shell", shlex.join(command)], text=True, timeout=600)
            verify(result, expected, origin)
    finally:
        subprocess.run(adb + ["shell", "rm", "-rf", remote], check=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("pilot", type=Path, help="Built unified ChessPilot APK")
    parser.add_argument("base", type=Path, help="Supported target base.apk")
    parser.add_argument("--serial", help="adb device serial")
    parser.add_argument("--sdk", default=os.getenv("ANDROID_HOME") or os.getenv("ANDROID_SDK_ROOT"))
    parser.add_argument("--dexkit-aar", type=Path,
                        help="Matching DexKit AAR with the emulator ABI, for x86_64 tests only")
    options = parser.parse_args()
    if not options.sdk:
        parser.error("Set ANDROID_HOME or pass --sdk")
    with tempfile.TemporaryDirectory() as temp:
        run(options, Path(temp))
