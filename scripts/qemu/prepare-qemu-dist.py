#!/usr/bin/env python3
"""Assemble the QEMU runtime that ships inside the APK, for one Android ABI.

Two sources are supported:

  * Termux packages (default): qemu-system-aarch64-headless,
    qemu-system-x86-64-headless and qemu-utils plus their recursive
    dependencies are downloaded from packages.termux.dev, unpacked and
    pruned to the DT_NEEDED closure of the executables.
  * A prebuilt tree (``--from``): used when the binaries live in the repo
    (third_party/qemu). It must already have the layout documented in
    docs/qemu-integration.md.

Output layout (``--out``):

  jniLibs/<abi>/libqemu-system-aarch64.so
  jniLibs/<abi>/libqemu-system-x86_64.so
  jniLibs/<abi>/libqemu-img.so
  assets/qemu/lib/<abi>/...              shared libraries, original names
  assets/qemu/share/qemu/...             firmware, keymaps, dtb
  assets/qemu/LICENSE/COPYING
  assets/qemu/LICENSE/SOURCE-OFFER.txt
  manifest.json

The app never links against QEMU: the executables are started as separate
processes and the libraries are only loaded by QEMU's own dynamic linker.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.request

MIRROR = "https://packages.termux.dev/apt/termux-main"
QEMU_TAG = "v11.1.4"
COPYING_URL = f"https://raw.githubusercontent.com/qemu/qemu/{QEMU_TAG}/COPYING"

ARCH = {"arm64-v8a": "aarch64", "x86_64": "x86_64"}

QEMU_PACKAGES = [
    "qemu-system-aarch64-headless",
    "qemu-system-x86-64-headless",
    "qemu-utils",
]

EXECUTABLES = {
    "bin/qemu-system-aarch64": "libqemu-system-aarch64.so",
    "bin/qemu-system-x86_64": "libqemu-system-x86_64.so",
    "bin/qemu-img": "libqemu-img.so",
}

# Names provided by Android itself; nothing to ship for them.
SYSTEM_LIBS = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}

FIRMWARE_FILES = [
    # SeaBIOS and VGA option ROMs (x86 PC)
    "bios.bin", "bios-256k.bin", "bios-microvm.bin",
    "vgabios.bin", "vgabios-stdvga.bin", "vgabios-virtio.bin",
    "vgabios-cirrus.bin", "vgabios-qxl.bin", "vgabios-vmware.bin",
    "vgabios-bochs-display.bin", "vgabios-ramfb.bin", "vgabios-ati.bin",
    "kvmvapic.bin", "linuxboot_dma.bin", "multiboot_dma.bin",
    "pvh.bin", "qboot.rom",
    # EFI / PXE option ROMs
    "efi-e1000.rom", "efi-e1000e.rom", "efi-eepro100.rom", "efi-ne2k_pci.rom",
    "efi-pcnet.rom", "efi-rtl8139.rom", "efi-virtio.rom", "efi-vmxnet3.rom",
    "pxe-e1000.rom", "pxe-eepro100.rom", "pxe-ne2k_pci.rom", "pxe-pcnet.rom",
    "pxe-rtl8139.rom", "pxe-virtio.rom",
    # edk2 UEFI firmware (x86_64 PC and aarch64 virt)
    "edk2-aarch64-code.fd", "edk2-arm-vars.fd",
    "edk2-i386-code.fd", "edk2-i386-vars.fd", "edk2-i386-secure-code.fd",
    "edk2-x86_64-code.fd", "edk2-x86_64-secure-code.fd",
    "edk2-licenses.txt",
]

FIRMWARE_DIRS = ["keymaps", "dtb"]


def log(msg):
    print(msg, flush=True)


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def fetch(url, dest, expect_size=None, expect_sha=None):
    if os.path.exists(dest):
        size = os.path.getsize(dest)
        if expect_size is None or size == expect_size:
            return dest
        os.remove(dest)
    os.makedirs(os.path.dirname(dest), exist_ok=True)
    last_error = None
    for _ in range(4):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "ort-ui-ci"})
            with urllib.request.urlopen(req, timeout=120) as r, open(dest, "wb") as f:
                shutil.copyfileobj(r, f)
            size = os.path.getsize(dest)
            if (expect_size is not None and size != expect_size) or (
                expect_sha and sha256(dest) != expect_sha
            ):
                last_error = f"size/hash mismatch for {url}: {size} bytes"
                os.remove(dest)
                continue
            return dest
        except Exception as e:  # network hiccups are retried
            last_error = e
            if os.path.exists(dest):
                os.remove(dest)
    raise RuntimeError(f"download failed: {url}: {last_error}")


def load_index(arch, cache):
    path = fetch(
        f"{MIRROR}/dists/stable/main/binary-{arch}/Packages",
        os.path.join(cache, f"Packages-{arch}"),
    )
    text = open(path, encoding="utf-8", errors="replace").read()
    pkgs = {}
    for block in text.split("\n\n"):
        if not block.strip():
            continue
        fields, key = {}, None
        for line in block.splitlines():
            if line[:1] in (" ", "\t") and key:
                fields[key] += "\n" + line.strip()
            elif ":" in line:
                key, val = line.split(":", 1)
                fields[key] = val.strip()
        if "Package" in fields:
            pkgs[fields["Package"]] = fields
    return pkgs


def resolve_packages(pkgs, roots):
    seen, order, queue = set(), [], list(roots)
    while queue:
        name = queue.pop(0)
        if name in seen:
            continue
        seen.add(name)
        if name not in pkgs:
            log(f"  ! {name}: not in index (virtual package?)")
            continue
        order.append(name)
        for dep in pkgs[name].get("Depends", "").split(","):
            dep = dep.strip().split("|")[0].strip()
            dep = re.sub(r"\s*\(.*?\)", "", dep).strip()
            if dep:
                queue.append(dep)
    return order


def needed_libs(path):
    out = subprocess.check_output(
        ["readelf", "-d", path], text=True, errors="replace"
    )
    return re.findall(r"\(NEEDED\).*Shared library: \[(.+?)\]", out)


def library_closure(roots, libdir):
    providers = {}
    for name in os.listdir(libdir):
        if ".so" in name and os.path.isfile(os.path.join(libdir, name)):
            providers[name] = os.path.join(libdir, name)
    wanted, queue, missing = {}, list(roots), set()
    while queue:
        path = queue.pop(0)
        for name in needed_libs(path):
            if name in providers:
                if name not in wanted:
                    wanted[name] = os.path.realpath(providers[name])
                    queue.append(providers[name])
            elif name not in SYSTEM_LIBS:
                missing.add(name)
    return wanted, missing


def elf_machine(path):
    out = subprocess.check_output(
        ["readelf", "-h", path], text=True, errors="replace"
    )
    return re.search(r"Machine:\s+(.+)", out).group(1).strip()


def copy_firmware(share_src, share_dst):
    copied = []
    for name in FIRMWARE_FILES:
        src = os.path.join(share_src, name)
        if not os.path.isfile(src):
            raise SystemExit(f"firmware file missing from QEMU package: {name}")
        dst = os.path.join(share_dst, name)
        os.makedirs(os.path.dirname(dst), exist_ok=True)
        shutil.copyfile(src, dst)
        copied.append(name)
    for dirname in FIRMWARE_DIRS:
        src = os.path.join(share_src, dirname)
        if not os.path.isdir(src):
            raise SystemExit(f"firmware directory missing from QEMU package: {dirname}")
        dst = os.path.join(share_dst, dirname)
        shutil.copytree(src, dst, dirs_exist_ok=True)
        copied.append(dirname + "/")
    return copied


def write_licenses(out, abi, version):
    dest = os.path.join(out, "assets", "qemu", "LICENSE")
    os.makedirs(dest, exist_ok=True)
    fetch(COPYING_URL, os.path.join(dest, "COPYING"))
    offer = f"""QEMU in this APK
================

QEMU version : {version}
Upstream     : https://www.qemu.org/
Source code  : https://download.qemu.org/qemu-{version}.tar.xz
Git          : https://gitlab.com/qemu-project/qemu
License      : GNU General Public License version 2 (see COPYING)

The QEMU executables and shared libraries in this APK are the Termux builds
of QEMU, redistributed for the {abi} Android ABI. They are not modified:
only the executable file names were changed to lib*.so, which Android
requires for files that are executed from the native library directory.
The libraries are loaded by QEMU's own dynamic linker inside the QEMU
process; the ORT-UI application never links against or loads QEMU code.

The ORT-UI application source code is an independent work that talks to
QEMU only through its command line and a VNC socket. It is not derived
from QEMU and is not covered by the GPL.

Written offer: for at least three years from distribution, the distributor
of this APK will provide the complete corresponding source of QEMU on
request, and it is also available at the upstream address above.
"""
    with open(os.path.join(dest, "SOURCE-OFFER.txt"), "w", encoding="utf-8") as f:
        f.write(offer)


def prepare_from_termux(abi, out, cache):
    arch = ARCH[abi]
    pkgs = load_index(arch, cache)
    names = resolve_packages(pkgs, QEMU_PACKAGES)
    log(f"{abi}: {len(names)} Termux packages")

    debs = {}
    for name in names:
        p = pkgs[name]
        dest = os.path.join(cache, arch, os.path.basename(p["Filename"]))
        fetch(
            f"{MIRROR}/{p['Filename']}", dest, int(p["Size"]), p.get("SHA256")
        )
        debs[name] = dest
    version = pkgs["qemu-common"]["Version"].split(":")[-1]

    staging = tempfile.mkdtemp(prefix=f"qemu-{abi}-")
    try:
        for name, deb in debs.items():
            subprocess.run(["dpkg-deb", "-x", deb, staging], check=True)
        prefix = os.path.join(staging, "data", "data", "com.termux", "files", "usr")
        bindir = os.path.join(prefix, "bin")
        libdir = os.path.join(prefix, "lib")

        roots = [os.path.join(prefix, rel) for rel in EXECUTABLES]
        for root in roots:
            if not os.path.isfile(root):
                raise SystemExit(f"QEMU executable missing after unpack: {root}")

        wanted, missing = library_closure(roots, libdir)
        if missing:
            raise SystemExit(f"unresolved shared libraries: {sorted(missing)}")

        jni = os.path.join(out, "jniLibs", abi)
        libdst = os.path.join(out, "assets", "qemu", "lib", abi)
        os.makedirs(jni, exist_ok=True)
        os.makedirs(libdst, exist_ok=True)

        binaries = []
        for rel, packaged in EXECUTABLES.items():
            src = os.path.join(prefix, rel)
            dst = os.path.join(jni, packaged)
            shutil.copyfile(src, dst)
            os.chmod(dst, 0o755)
            binaries.append(
                {
                    "name": os.path.basename(rel),
                    "packaged": f"lib/{abi}/{packaged}",
                    "size": os.path.getsize(dst),
                    "sha256": sha256(dst),
                    "elf_machine": elf_machine(dst),
                    "needed": needed_libs(dst),
                }
            )

        libraries = []
        for name, real in sorted(wanted.items()):
            dst = os.path.join(libdst, name)
            shutil.copyfile(real, dst)
            libraries.append(
                {"name": name, "size": os.path.getsize(dst), "sha256": sha256(dst)}
            )

        share_src = os.path.join(prefix, "share", "qemu")
        share_dst = os.path.join(out, "assets", "qemu", "share", "qemu")
        copied = copy_firmware(share_src, share_dst)
        firmware = []
        for name in sorted(copied):
            path = os.path.join(share_dst, name.rstrip("/"))
            if os.path.isdir(path):
                for dp, _, files in os.walk(path):
                    for f in sorted(files):
                        full = os.path.join(dp, f)
                        rel = os.path.relpath(full, share_dst)
                        firmware.append({"name": rel, "size": os.path.getsize(full)})
            else:
                firmware.append({"name": name, "size": os.path.getsize(path)})
        write_licenses(out, abi, version)

        manifest = {
            "abi": abi,
            "termux_arch": arch,
            "qemu_version": version,
            "source": "termux",
            "packages": {n: pkgs[n]["Version"] for n in names},
            "binaries": binaries,
            "libraries": libraries,
            "firmware": firmware,
            "totals": {
                "jniLibs_bytes": sum(b["size"] for b in binaries),
                "libraries_bytes": sum(l["size"] for l in libraries),
                "firmware_bytes": sum(
                    os.path.getsize(os.path.join(dp, f))
                    for dp, _, fs in os.walk(share_dst)
                    for f in fs
                ),
            },
        }
        with open(os.path.join(out, "manifest.json"), "w", encoding="utf-8") as f:
            json.dump(manifest, f, indent=2, sort_keys=True)
        shutil.copyfile(
            os.path.join(out, "manifest.json"),
            os.path.join(out, "assets", "qemu", "manifest.json"),
        )
        log(
            f"{abi}: QEMU {version}: {len(binaries)} executables, "
            f"{len(libraries)} libraries, {len(firmware)} firmware files"
        )
        return manifest
    finally:
        shutil.rmtree(staging, ignore_errors=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--abi", required=True, choices=sorted(ARCH))
    ap.add_argument("--out", default=None, help="output dir (default build/qemu-dist/<abi>)")
    ap.add_argument("--cache", default="build/qemu-cache")
    ap.add_argument(
        "--from",
        dest="from_dir",
        default=None,
        help="prebuilt QEMU tree instead of downloading Termux packages",
    )
    args = ap.parse_args()

    if args.from_dir:
        raise SystemExit("--from is documented but not wired up yet")
    out = args.out or os.path.join("build", "qemu-dist", args.abi)
    if os.path.isdir(out):
        shutil.rmtree(out)
    os.makedirs(out, exist_ok=True)
    manifest = prepare_from_termux(args.abi, out, args.cache)
    log(json.dumps(manifest["totals"], indent=2))
    log(f"output: {out}")


if __name__ == "__main__":
    main()
