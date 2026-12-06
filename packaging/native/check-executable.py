#!/usr/bin/env python3
# Copyright 2026 Integrallis Software, LLC
# SPDX-License-Identifier: Apache-2.0
"""Checks that a native-image output is an executable, not a shared library (#409, #509).

Reads the file's own header instead of the text `file` prints, which differs between versions
(older ones describe a Linux PIE executable as a "shared object"):

- ELF: e_type ET_EXEC is an executable. ET_DYN is a position-independent executable when it has a
  PT_INTERP program header (a dynamic loader to start it) or its dynamic section sets DF_1_PIE
  (a static PIE); an ET_DYN with neither is a shared library.
- Mach-O (64-bit, either byte order): filetype MH_EXECUTE is an executable; MH_DYLIB and every
  other type are not. A universal (fat) file is an executable when every slice is.
- PE (Windows): a PE32+ image whose COFF characteristics set IMAGE_FILE_EXECUTABLE_IMAGE and not
  IMAGE_FILE_DLL is an executable; a DLL, a 32-bit image or an image not marked executable is not.

Exit 0 with one line saying what the file is; exit 1 with the reason otherwise.
"""
import struct
import sys

PT_INTERP = 3
PT_DYNAMIC = 2
DT_FLAGS_1 = 0x6FFFFFFB
DF_1_PIE = 0x08000000


def elf(data):
    if data[4] != 2:
        return False, "32-bit ELF: not the 64-bit image the build produces"
    end = "<" if data[5] == 1 else ">"
    e_type, = struct.unpack_from(end + "H", data, 16)
    e_phoff, = struct.unpack_from(end + "Q", data, 32)
    e_phentsize, e_phnum = struct.unpack_from(end + "HH", data, 54)
    interp = False
    pie_flag = False
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, = struct.unpack_from(end + "I", data, off)
        if p_type == PT_INTERP:
            interp = True
        elif p_type == PT_DYNAMIC:
            p_offset, = struct.unpack_from(end + "Q", data, off + 8)
            p_filesz, = struct.unpack_from(end + "Q", data, off + 32)
            for j in range(p_offset, p_offset + p_filesz, 16):
                tag, val = struct.unpack_from(end + "qQ", data, j)
                if tag == 0:
                    break
                if tag == DT_FLAGS_1 and val & DF_1_PIE:
                    pie_flag = True
    if e_type == 2:
        return True, "ELF ET_EXEC executable"
    if e_type == 3 and interp:
        return True, "ELF ET_DYN position-independent executable (PT_INTERP present)"
    if e_type == 3 and pie_flag:
        return True, "ELF ET_DYN static position-independent executable (DF_1_PIE)"
    if e_type == 3:
        return False, "ELF ET_DYN without PT_INTERP or DF_1_PIE: a shared library"
    return False, "ELF e_type %d: not an executable" % e_type


def macho(data):
    magic, = struct.unpack_from("<I", data, 0)
    end = "<" if magic == 0xFEEDFACF else ">"
    filetype, = struct.unpack_from(end + "I", data, 12)
    if filetype == 2:
        return True, "Mach-O MH_EXECUTE executable"
    if filetype == 6:
        return False, "Mach-O MH_DYLIB: a shared library"
    return False, "Mach-O filetype %d: not an executable" % filetype


def fat(data):
    magic, nfat = struct.unpack_from(">II", data, 0)
    wide = magic == 0xCAFEBABF
    whats = []
    for i in range(nfat):
        if wide:
            offset, = struct.unpack_from(">Q", data, 8 + i * 32 + 8)
        else:
            offset, = struct.unpack_from(">I", data, 8 + i * 20 + 8)
        if data[offset:offset + 4] not in (b"\xcf\xfa\xed\xfe", b"\xfe\xed\xfa\xcf"):
            return False, "universal file with a slice that is not 64-bit Mach-O"
        ok, what = macho(data[offset:])
        if not ok:
            return False, "universal file with a slice that is " + what
        whats.append(what)
    return bool(whats), "universal file, every slice " + (whats[0] if whats else "absent")


IMAGE_FILE_EXECUTABLE_IMAGE = 0x0002
IMAGE_FILE_DLL = 0x2000


def pe(data):
    e_lfanew, = struct.unpack_from("<I", data, 0x3C)
    if data[e_lfanew:e_lfanew + 4] != b"PE\0\0":
        return False, "MZ header without a PE signature"
    coff = e_lfanew + 4
    characteristics, = struct.unpack_from("<H", data, coff + 18)
    magic, = struct.unpack_from("<H", data, coff + 20)
    if magic != 0x20B:
        return False, "PE optional header magic 0x%x: not the 64-bit (PE32+) image the build produces" % magic
    if characteristics & IMAGE_FILE_DLL:
        return False, "PE32+ with IMAGE_FILE_DLL: a DLL"
    if not characteristics & IMAGE_FILE_EXECUTABLE_IMAGE:
        return False, "PE32+ without IMAGE_FILE_EXECUTABLE_IMAGE: not an executable"
    return True, "PE32+ executable image"


def main(path):
    with open(path, "rb") as f:
        data = f.read()
    if data[:4] == b"\x7fELF":
        ok, what = elf(data)
    elif data[:4] in (b"\xcf\xfa\xed\xfe", b"\xfe\xed\xfa\xcf"):
        ok, what = macho(data)
    elif data[:4] in (b"\xca\xfe\xba\xbe", b"\xca\xfe\xba\xbf"):
        ok, what = fat(data)
    elif data[:2] == b"MZ":
        ok, what = pe(data)
    else:
        ok, what = False, "neither ELF, 64-bit Mach-O nor PE (magic %s)" % data[:4].hex()
    print("%s: %s" % (path, what))
    return 0 if ok else 1


if __name__ == "__main__":
    if len(sys.argv) != 2:
        print("usage: check-executable.py FILE", file=sys.stderr)
        sys.exit(2)
    sys.exit(main(sys.argv[1]))
