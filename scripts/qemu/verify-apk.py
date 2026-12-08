#!/usr/bin/env python3
"""Verify that a built APK really contains the QEMU runtime for one ABI.

Checks, from the APK itself:
  * the three QEMU executables are in lib/<abi>/ and no other ABI is packaged;
  * each one is an ELF64 Android PIE for the expected machine;
  * every DT_NEEDED entry (except Android system libraries) has a matching
    shared library in assets/qemu/lib/<abi>/;
  * the firmware, licence files and manifest listed in
    assets/qemu/manifest.json are present.

Exit code 0 means every check passed; the report is printed to stdout.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import tempfile
import zipfile

ABI_MACHINE = {
    "arm64-v8a": "AArch64",
    "x86_64": "Advanced Micro Devices X86-64",
}
EXECUTABLES = [
    "libqemu-system-aarch64.so",
    "libqemu-system-x86_64.so",
    "libqemu-img.so",
]
SYSTEM_LIBS = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}
REQUIRED_FIRMWARE = [
    "bios.bin",
    "bios-256k.bin",
    "vgabios-stdvga.bin",
    "edk2-aarch64-code.fd",
    "edk2-x86_64-code.fd",
    "edk2-i386-code.fd",
    "keymaps/en-us",
]


class Checker:
    def __init__(self, apk, abi):
        self.apk = apk
        self.abi = abi
        self.errors = []
        self.notes = []

    def check(self, condition, message):
        if not condition:
            self.errors.append(message)
        return condition

    def run(self):
        self.notes.append(f"APK: {self.apk} ({os.path.getsize(self.apk)} bytes)")
        with zipfile.ZipFile(self.apk) as z:
            names = set(z.namelist())
            self.check_layout(names)
            with tempfile.TemporaryDirectory() as tmp:
                self.check_executables(z, names, tmp)
            self.check_manifest(z, names)
            self.check_firmware(z, names)
        return not self.errors

    def check_layout(self, names):
        abi_dirs = {n.split("/")[1] for n in names if n.startswith("lib/") and n.count("/") >= 2}
        self.check(
            abi_dirs == {self.abi},
            f"APK should only carry lib/{self.abi}, found: {sorted(abi_dirs)}",
        )
        for exe in EXECUTABLES:
            self.check(f"lib/{self.abi}/{exe}" in names, f"missing lib/{self.abi}/{exe}")
        self.notes.append(f"native executables: {len([n for n in names if n.startswith('lib/')])}")

    def check_executables(self, z, names, tmp):
        for exe in EXECUTABLES:
            entry = f"lib/{self.abi}/{exe}"
            if entry not in names:
                continue
            path = os.path.join(tmp, exe)
            with open(path, "wb") as f:
                f.write(z.read(entry))
            os.chmod(path, 0o755)
            header = subprocess.check_output(
                ["readelf", "-h", path], text=True, errors="replace"
            )
            machine = re.search(r"Machine:\s+(.+)", header).group(1).strip()
            elf_class = re.search(r"Class:\s+(\S+)", header).group(1)
            elf_type = re.search(r"Type:\s+(\S+)", header).group(1)
            interp = subprocess.check_output(
                ["readelf", "-l", path], text=True, errors="replace"
            )
            interp_line = re.search(r"interpreter: (.+?)\]", interp)
            self.check(machine == ABI_MACHINE[self.abi], f"{exe}: machine {machine}")
            self.check(elf_class == "ELF64", f"{exe}: class {elf_class}")
            self.check(elf_type == "DYN", f"{exe}: type {elf_type}")
            self.check(
                interp_line is not None and interp_line.group(1) == "/system/bin/linker64",
                f"{exe}: interpreter {interp_line.group(1) if interp_line else 'none'}",
            )
            dynamic = subprocess.check_output(
                ["readelf", "-d", path], text=True, errors="replace"
            )
            needed = re.findall(r"\(NEEDED\).*Shared library: \[(.+?)\]", dynamic)
            for lib in needed:
                if lib in SYSTEM_LIBS:
                    continue
                self.check(
                    f"assets/qemu/lib/{self.abi}/{lib}" in names,
                    f"{exe}: DT_NEEDED {lib} is not packaged in assets",
                )
            self.notes.append(
                f"{exe}: {machine}, ELF64 DYN, interpreter /system/bin/linker64, "
                f"{len(needed)} DT_NEEDED"
            )

    def check_manifest(self, z, names):
        entry = "assets/qemu/manifest.json"
        if not self.check(entry in names, "missing assets/qemu/manifest.json"):
            return
        manifest = json.loads(z.read(entry))
        self.notes.append(
            f"QEMU {manifest['qemu_version']} ({manifest['source']}, {manifest['abi']})"
        )
        for binary in manifest["binaries"]:
            self.check(binary["packaged"] in names, f"manifest binary {binary['packaged']}")
        for lib in manifest["libraries"]:
            self.check(
                f"assets/qemu/lib/{self.abi}/{lib['name']}" in names,
                f"manifest library {lib['name']}",
            )
        for firmware in manifest["firmware"]:
            self.check(
                f"assets/qemu/share/qemu/{firmware['name']}" in names,
                f"manifest firmware {firmware['name']}",
            )
        for lic in ["assets/qemu/LICENSE/COPYING", "assets/qemu/LICENSE/SOURCE-OFFER.txt"]:
            self.check(lic in names, f"missing {lic}")
        self.notes.append(
            f"manifest: {len(manifest['binaries'])} binaries, "
            f"{len(manifest['libraries'])} libraries, "
            f"{len(manifest['firmware'])} firmware files"
        )

    def check_firmware(self, z, names):
        for name in REQUIRED_FIRMWARE:
            self.check(
                f"assets/qemu/share/qemu/{name}" in names,
                f"missing firmware assets/qemu/share/qemu/{name}",
            )
        count = len([n for n in names if n.startswith("assets/qemu/share/qemu/")])
        self.notes.append(f"firmware assets: {count}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("apk")
    ap.add_argument("--abi", required=True, choices=sorted(ABI_MACHINE))
    args = ap.parse_args()
    checker = Checker(args.apk, args.abi)
    ok = checker.run()
    for note in checker.notes:
        print(f"  ok  {note}")
    for error in checker.errors:
        print(f"FAIL  {error}")
    print("RESULT:", "PASS" if ok else "FAIL")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
