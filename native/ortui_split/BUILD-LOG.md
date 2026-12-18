# 2026-12-13 真实编译记录（android14-6.1）

环境：Ubuntu 22.04、2 核 3 GB、NDK r27 clang、无 root（flex/bison 用 deb 解包到 `~/toolchain/local`）。

```bash
# 源码
curl -L -o android14-6.1.tar.gz \
  https://codeload.github.com/aosp-mirror/kernel_common/tar.gz/refs/heads/android14-6.1
tar xzf android14-6.1.tar.gz                     # 1.5 GB

export PATH=~/toolchain/local/usr/bin:${NDK}/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH
export BISON_PKGDATADIR=~/toolchain/local/usr/share/bison

make O=../out-6.1 ARCH=arm64 LLVM=1 CROSS_COMPILE=aarch64-linux-android- gki_defconfig
scripts/config --file ../out-6.1/.config -d DEBUG_INFO_BTF -d DEBUG_INFO_BTF_MODULES -d DEBUG_INFO_DWARF5
make O=../out-6.1 ARCH=arm64 LLVM=1 CROSS_COMPILE=aarch64-linux-android- olddefconfig
make O=../out-6.1 ARCH=arm64 LLVM=1 CROSS_COMPILE=aarch64-linux-android- -j2 modules_prepare

make O=../out-6.1 M=$PWD ARCH=arm64 LLVM=1 CROSS_COMPILE=aarch64-linux-android- \
     KBUILD_MODPOST_WARN=1 modules
```

结果：`ortui_split.ko` 291 KB，vermagic：

```
6.1.155 SMP preempt mod_unload modversions aarch64
```

## 三个卡点（真实存在，不是猜的）

1. **vermagic 带完整子版本**：6.1.155 与设备 6.1.x 的子版本不同就拒绝加载。必须用设备实际子版本对应的源码树，或者用同一棵树编。
2. **没有 `Module.symvers`**（只跑了 `modules_prepare`）：模块里 `__versions` 是空的，而 GKI 开了 `CONFIG_MODVERSIONS=y`，加载会报 `no symbol version for ...`。要拿到 symvers 必须完整编一次内核（`make -j2` 在本机约 1–2 小时）。
3. **`CONFIG_MODULE_SIG_PROTECT=y`**：零售 GKI 设备验签，自编模块要么用设备密钥签，要么解锁 bootloader 后关掉模块校验（`verity`/`vbmeta` 侧）。

## 结论

- 代码本身**能编过 6.1 头文件**，API 用法（cdev/class_create/device_create/call_usermodehelper）在真实内核树上成立。
- 距离“能 insmod”还差：同子版本源码树 + 完整 build 的 `Module.symvers` + 签名/解锁。
