# QEMU runtime (aggregated, GPLv2)

This directory contains the QEMU runtime that the ORT-UI app ships inside its
APK. It is an **aggregated** third-party work, not part of the application
source:

- QEMU is licensed under the GNU General Public License version 2; see
  [`COPYING`](COPYING) and [`SOURCE-OFFER.txt`](SOURCE-OFFER.txt).
- The application talks to QEMU only through its command line and a VNC
  socket. It never links against QEMU, never loads QEMU code into its own
  process, and contains no QEMU source code.
- QEMU is unmodified. The only change is that executables are named
  `lib*.so` because Android only executes files with that name from the
  native library directory.

## Layout

```
third_party/qemu/
  COPYING                     GPLv2 text
  SOURCE-OFFER.txt            version, upstream source, written offer
  arm64-v8a/
    jniLibs/arm64-v8a/        qemu-system-aarch64, qemu-system-x86_64, qemu-img
    assets/qemu/
      lib/arm64-v8a/          shared libraries these executables need
      share/qemu/             SeaBIOS, edk2, VGA/PXE ROMs, keymaps, dtb
      LICENSE/                COPYING + SOURCE-OFFER.txt shipped in the APK
      manifest.json           file list with sizes and sha256
```

`x86_64/` follows the same layout and is only needed for the CI emulator
variant. The binaries come from the Termux QEMU packages
(`qemu-system-aarch64-headless`, `qemu-system-x86-64-headless`, `qemu-utils`,
`qemu-common` and their dependencies), version 11.1.4.

## Regenerating

`tools/fetch-qemu.sh [abi]` downloads the Termux packages and rebuilds this
tree with `scripts/qemu/prepare-qemu-dist.py`. The build (`app/build.gradle.kts`)
prefers this directory and falls back to `build/qemu-dist/` when it is absent,
so CI without the committed binaries still works.

Individual files stay below the GitHub 100 MB limit (largest file: the edk2
aarch64 firmware, about 67 MB). Nothing is split or dropped silently; the
manifest lists every file.
