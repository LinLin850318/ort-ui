#!/usr/bin/env python3
"""Audit 16 KB page-size compatibility of the QEMU runtime inside an APK.

Checks every native ELF (the three QEMU executables in lib/<abi>/ and all
shared libraries in assets/qemu/lib/<abi>/):
  * every PT_LOAD has p_align >= page size (default 16384);
  * every PT_LOAD has p_offset congruent to p_vaddr modulo the page size;
and, for APK input, that stored (uncompressed) .so entries start at a
page-aligned zip data offset.

Usage:
  check-16kb.py app.apk --abi arm64-v8a
  check-16kb.py third_party/qemu/arm64-v8a          # audit a prebuilt tree

Exit code 0 only when every check passes.
"""

import argparse
import os
import struct
import sys
import zipfile

PT_LOAD = 1


def elf_loads(data):
    """Return (is64, [(p_offset, p_vaddr, p_align), ...]) or None if not ELF."""
    if len(data) < 52 or data[:4] != b"\x7fELF":
        return None
    is64 = data[4] == 2
    endian = "<" if data[5] == 1 else ">"
    if is64:
        phoff = struct.unpack_from(endian + "Q", data, 32)[0]
        phentsize = struct.unpack_from(endian + "H", data, 54)[0]
        phnum = struct.unpack_from(endian + "H", data, 56)[0]
    else:
        phoff = struct.unpack_from(endian + "I", data, 28)[0]
        phentsize = struct.unpack_from(endian + "H", data, 42)[0]
        phnum = struct.unpack_from(endian + "H", data, 44)[0]
    loads = []
    for index in range(phnum):
        base = phoff + index * phentsize
        if base + phentsize > len(data):
            break
        p_type = struct.unpack_from(endian + "I", data, base)[0]
        if p_type != PT_LOAD:
            continue
        if is64:
            p_offset = struct.unpack_from(endian + "Q", data, base + 8)[0]
            p_vaddr = struct.unpack_from(endian + "Q", data, base + 16)[0]
            p_align = struct.unpack_from(endian + "Q", data, base + 48)[0]
        else:
            p_offset = struct.unpack_from(endian + "I", data, base + 4)[0]
            p_vaddr = struct.unpack_from(endian + "I", data, base + 8)[0]
            p_align = struct.unpack_from(endian + "I", data, base + 28)[0]
        loads.append((p_offset, p_vaddr, p_align))
    return is64, loads


def check_elf(name, data, page):
    """Return (ok, message)."""
    parsed = elf_loads(data)
    if parsed is None:
        return False, f"{name}: not an ELF file"
    is64, loads = parsed
    if not loads:
        return False, f"{name}: no PT_LOAD segments"
    min_align = min(align for _, _, align in loads)
    bad_congruence = [
        (offset, vaddr, align)
        for offset, vaddr, align in loads
        if align and (vaddr - offset) % page != 0
    ]
    ok = min_align >= page and not bad_congruence
    detail = f"{name}: {'ELF64' if is64 else 'ELF32'} LOAD {len(loads)} 段, 最小 p_align=0x{min_align:x}"
    if min_align < page:
        detail += f" < 0x{page:x}"
    if bad_congruence:
        detail += f", {len(bad_congruence)} 段偏移与地址不同余"
    return ok, detail


def zip_data_offset(zf, info):
    with zf.fp if hasattr(zf, "fp") else open(zf.filename, "rb") as f:
        f.seek(info.header_offset)
        local = f.read(30)
        name_len = struct.unpack_from("<H", local, 26)[0]
        extra_len = struct.unpack_from("<H", local, 28)[0]
        return info.header_offset + 30 + name_len + extra_len


def audit_apk(path, abi, page):
    checked = 0
    execs = 0
    libs = 0
    failures = []
    stored = 0
    with zipfile.ZipFile(path) as zf:
        names = [n for n in zf.namelist()
                 if n.startswith(f"lib/{abi}/") or n.startswith(f"assets/qemu/lib/{abi}/")]
        for name in sorted(names):
            info = zf.getinfo(name)
            data = zf.read(name)
            if elf_loads(data) is None:
                continue
            checked += 1
            if name.startswith("lib/"):
                execs += 1
            else:
                libs += 1
            ok, message = check_elf(name, data, page)
            if not ok:
                failures.append(message)
            if info.compress_type == zipfile.ZIP_STORED:
                stored += 1
                offset = zip_data_offset(zf, info)
                if offset % page != 0:
                    failures.append(
                        f"{name}: zip data offset 0x{offset:x} 不是 {page // 1024} KB 对齐"
                    )
    if checked == 0:
        failures.append(f"{path}: 没有找到 lib/{abi}/ 或 assets/qemu/lib/{abi}/ 里的 ELF")
    print(f"APK: {path} (abi={abi}, page={page // 1024} KB)")
    print(f"  ELF: {checked} 个（{execs} 个可执行文件 + {libs} 个库），"
          f"{stored} 个 stored 条目检查 zip 对齐")
    for failure in failures:
        print(f"  FAIL {failure}")
    print("RESULT:", "PASS" if not failures else "FAIL")
    return not failures


def audit_tree(path, page):
    failures = []
    elf = 0
    alignments = {}
    for root, _, files in os.walk(path):
        for filename in sorted(files):
            full = os.path.join(root, filename)
            try:
                with open(full, "rb") as f:
                    data = f.read()
            except OSError as error:
                failures.append(f"{full}: {error}")
                continue
            if elf_loads(data) is None:
                continue
            elf += 1
            ok, message = check_elf(os.path.relpath(full, path), data, page)
            parsed = elf_loads(data)
            for _, _, align in parsed[1]:
                alignments[align] = alignments.get(align, 0) + 1
            if not ok:
                failures.append(message)
    print(f"目录: {path} (page={page // 1024} KB)")
    print(f"  ELF: {elf} 个，LOAD 对齐分布: " +
          ", ".join(f"0x{align:x}×{count}" for align, count in sorted(alignments.items())))
    for failure in failures:
        print(f"  FAIL {failure}")
    print("RESULT:", "PASS" if not failures else "FAIL")
    return not failures


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("path", help="APK 或预构建目录")
    parser.add_argument("--abi", default="arm64-v8a")
    parser.add_argument("--page-size", type=int, default=16384)
    args = parser.parse_args()
    if os.path.isdir(args.path):
        ok = audit_tree(args.path, args.page_size)
    elif zipfile.is_zipfile(args.path):
        ok = audit_apk(args.path, args.abi, args.page_size)
    else:
        print(f"not an APK or directory: {args.path}", file=sys.stderr)
        return 2
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
