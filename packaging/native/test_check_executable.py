#!/usr/bin/env python3
# Copyright 2026 Integrallis Software, LLC
# SPDX-License-Identifier: Apache-2.0
"""Tests for check-executable.py on synthetic headers: each format's executable passes and its shared
library fails, so the check cannot pass a library on any platform the release builds (#509).

    python3 packaging/native/test_check_executable.py
"""
import importlib.util
import os
import struct
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("check_executable", os.path.join(HERE, "check-executable.py"))
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)


def elf(e_type, interp):
    header = bytearray(64)
    header[0:4] = b"\x7fELF"
    header[4], header[5] = 2, 1
    struct.pack_into("<H", header, 16, e_type)
    struct.pack_into("<Q", header, 32, 64)
    struct.pack_into("<HH", header, 54, 56, 1)
    ph = bytearray(56)
    struct.pack_into("<I", ph, 0, 3 if interp else 1)
    return bytes(header + ph)


def macho(filetype):
    data = bytearray(32)
    struct.pack_into("<II", data, 0, 0xFEEDFACF, 0x0100000C)
    struct.pack_into("<I", data, 12, filetype)
    return bytes(data)


def pe(characteristics, magic=0x20B):
    data = bytearray(0x200)
    data[0:2] = b"MZ"
    struct.pack_into("<I", data, 0x3C, 0x80)
    data[0x80:0x84] = b"PE\0\0"
    struct.pack_into("<H", data, 0x84, 0x8664)          # machine: x86-64
    struct.pack_into("<H", data, 0x84 + 16, 240)        # size of optional header
    struct.pack_into("<H", data, 0x84 + 18, characteristics)
    struct.pack_into("<H", data, 0x98, magic)           # optional header magic
    return bytes(data)


CASES = [
    ("ELF ET_EXEC", elf(2, False), 0),
    ("ELF PIE with PT_INTERP", elf(3, True), 0),
    ("ELF shared library", elf(3, False), 1),
    ("Mach-O executable", macho(2), 0),
    ("Mach-O dylib", macho(6), 1),
    ("PE32+ executable", pe(0x0022), 0),
    ("PE32+ DLL", pe(0x2022), 1),
    ("PE without the executable-image flag", pe(0x0020), 1),
    ("32-bit PE", pe(0x0102, magic=0x10B), 1),
    ("unknown format", b"\x00" * 64, 1),
]


def main():
    failures = 0
    with tempfile.TemporaryDirectory() as work:
        for label, data, expected in CASES:
            path = os.path.join(work, "f")
            with open(path, "wb") as f:
                f.write(data)
            got = check.main(path)
            if got != expected:
                print("FAIL: %s: exit %d, expected %d" % (label, got, expected))
                failures += 1
    if failures:
        sys.exit(1)
    print("check-executable: %d cases ok" % len(CASES))


if __name__ == "__main__":
    main()
