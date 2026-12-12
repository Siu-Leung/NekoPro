#!/usr/bin/env python3
"""Verify all 64-bit native .so libraries in built APKs are 16 KB ELF page-aligned."""

import os
import struct
import sys
import zipfile

SIXTY_FOUR_BIT_APK_SUFFIXES = (
    "-arm64-v8a.apk",
    "-arm64-v8a-unsigned.apk",
    "-x86_64.apk",
    "-x86_64-unsigned.apk",
)


def main() -> None:
    if len(sys.argv) < 2:
        raise SystemExit(f"Usage: {sys.argv[0]} <apk1> [apk2 ...]")

    checked_64bit_apks = 0
    for apk_path in sys.argv[1:]:
        basename = os.path.basename(apk_path)
        if not basename.endswith(SIXTY_FOUR_BIT_APK_SUFFIXES):
            continue
        checked_64bit_apks += 1
        with zipfile.ZipFile(apk_path, "r") as zf:
            so_entries = [
                n for n in zf.namelist()
                if n.startswith(("lib/arm64-v8a/", "lib/x86_64/")) and n.endswith(".so")
            ]
            if not so_entries:
                raise SystemExit(f"No 64-bit native .so found in {apk_path}")
            for entry in so_entries:
                data = zf.read(entry)
                if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
                    raise SystemExit(f"Unexpected ELF header in {apk_path}:{entry}")
                e_phoff = struct.unpack_from("<Q", data, 32)[0]
                e_phentsize, e_phnum = struct.unpack_from("<HH", data, 54)
                load_count = 0
                for idx in range(e_phnum):
                    off = e_phoff + idx * e_phentsize
                    p_type, _flags, p_offset, p_vaddr, _paddr, _filesz, _memsz, p_align = (
                        struct.unpack_from("<IIQQQQQQ", data, off)
                    )
                    if p_type == 1:  # PT_LOAD
                        load_count += 1
                        if p_align < 0x4000 or (p_vaddr % 0x4000) != (p_offset % 0x4000):
                            raise SystemExit(
                                f"16 KB alignment check failed for {apk_path}:{entry} LOAD[{idx}]: "
                                f"p_align=0x{p_align:x}, p_offset=0x{p_offset:x}, p_vaddr=0x{p_vaddr:x}"
                            )
                if load_count == 0:
                    raise SystemExit(f"No PT_LOAD segments found in {apk_path}:{entry}")
                print(
                    f"Verified 16 KB ELF alignment ({load_count} PT_LOAD segments >= 0x4000): "
                    f"{apk_path}:{entry}"
                )
    if checked_64bit_apks != 2:
        raise SystemExit(
            f"Expected 2 64-bit APKs (arm64-v8a, x86_64), checked {checked_64bit_apks}"
        )


if __name__ == "__main__":
    main()
