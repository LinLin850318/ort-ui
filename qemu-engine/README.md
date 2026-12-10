# QEMU engine payload

Every build copies what is in this directory into the APK (task `syncQemuEngine`). It is
empty in a clean checkout: the engine binaries are a cross-compiled QEMU for Android
(aarch64), which is not part of this repository and cannot be fetched at build time here.

Layout the task expects:

```
qemu-engine/
  arm64-v8a/
    libqemu-system-aarch64.so        # the executable, renamed lib*.so so Android may exec it
    libqemu-system-x86_64.so
    libqemu-img.so
    deps/                            # its shared libraries (glib, pixman, ...)
  share/qemu/                        # BIOS (edk2), keymaps, firmware
```

With the directory populated, `QemuLocator` finds the executables in the native library
directory, unpacks `assets/qemu/<abi>/lib` into `LD_LIBRARY_PATH`, and runs
`-version` before offering any system. With it empty, the capability page says
"QEMU 未打包" and Linux/Windows/OpenHarmony stay in prepare-only mode — no black screen.
