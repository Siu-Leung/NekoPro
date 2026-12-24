#!/usr/bin/env python3
"""Scan compiled DEX bytecode in built APKs to ensure zero API 26+ java.nio.file calls in packaged classes."""

import os
import subprocess
import sys
import tempfile
import zipfile

APP_PREFIXES = ("'Lio/nekohasekai/", "'Lmoe/matsuri/", "'Lcom/github/shadowsocks/")
FORBIDDEN_TOKENS = (
    "java/nio/file/",
    "Ljava/io/File;.toPath:",
    "Ljava/util/Base64;",
)
MIN_EXPECTED_APP_CLASSES = 150


def verify_apk(dexdump_bin: str, apk_path: str) -> None:
    app_classes_scanned = 0
    total_classes_scanned = 0
    violations = []
    with zipfile.ZipFile(apk_path, "r") as zf, tempfile.TemporaryDirectory() as tmpdir:
        dex_entries = sorted(n for n in zf.namelist() if n.startswith("classes") and n.endswith(".dex"))
        if not dex_entries:
            raise SystemExit(f"No classes*.dex found inside {apk_path}")
        for dex_name in dex_entries:
            dex_file = os.path.join(tmpdir, dex_name)
            with open(dex_file, "wb") as out:
                out.write(zf.read(dex_name))
            proc = subprocess.run(
                [dexdump_bin, "-d", dex_file],
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                encoding="utf-8",
                errors="replace",
                check=True,
            )
            current_class = None
            for line in proc.stdout.splitlines():
                stripped = line.strip()
                if stripped.startswith("Class descriptor"):
                    _, _, desc = stripped.partition(":")
                    current_class = desc.strip()
                    total_classes_scanned += 1
                    if current_class.startswith(APP_PREFIXES):
                        app_classes_scanned += 1
                    continue
                if current_class is not None:
                    for token in FORBIDDEN_TOKENS:
                        if token in stripped:
                            violations.append(f"{apk_path}:{dex_name} [{current_class}] -> {stripped}")

    if app_classes_scanned < MIN_EXPECTED_APP_CLASSES:
        raise SystemExit(
            f"DEX audit sanity check failed for {apk_path}: scanned only {app_classes_scanned} app classes "
            f"(expected >= {MIN_EXPECTED_APP_CLASSES})"
        )
    if violations:
        sample = "\n".join(violations[:20])
        raise SystemExit(
            f"Found {len(violations)} forbidden API 26+ (java.nio.file / java.util.Base64) reference(s) in {apk_path}:\n{sample}"
        )
    print(f"Verified 0 API 26+ (java.nio.file / java.util.Base64) references across {total_classes_scanned} packaged classes in {apk_path}")


def main() -> None:
    if len(sys.argv) < 3:
        raise SystemExit(f"Usage: {sys.argv[0]} <dexdump-path> <apk1> [apk2 ...]")
    dexdump_bin = sys.argv[1]
    if not (os.path.isfile(dexdump_bin) and os.access(dexdump_bin, os.X_OK)):
        raise SystemExit(f"dexdump binary is not executable: {dexdump_bin}")
    for apk in sys.argv[2:]:
        verify_apk(dexdump_bin, apk)


if __name__ == "__main__":
    main()
