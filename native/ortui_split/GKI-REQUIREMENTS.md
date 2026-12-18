# 在真内核树上编模块，需要你给什么

模块是 out-of-tree 的 `.ko`，**光有 boot.img 不够**：编译要找头文件、要 `Module.symvers` 里的符号 CRC，缺一个就是 `unknown symbol` 或 `version magic` 不符。

## 最小可用组合（先跑通一台）

以 Android 14 为例（其它版本照 `gki/versions.json` 换分支）：

| 需要 | 从哪来 | 大概体积 | 用途 |
|---|---|---|---|
| `android14-6.1` 内核源码 | AOSP `kernel/common` 该分支的 tarball 或 `repo sync` | 源码 1.5–2 GB，tar.xz 约 180 MB | 编模块 |
| `Module.symvers` | 在该源码上完整 `make gki_defconfig && make` 一次 | 几 MB | 符号 CRC，缺它必失败 |
| `.config` | 你设备 `zcat /proc/config.gz`，或上面那次编译产物 | 200 KB | 对齐 `CONFIG_LOCALVERSION`/`MODVERSIONS`/页大小 |
| `/proc/version` 文本 | 设备上 `cat /proc/version` | 一行 | 确认 vermagic 里的 `-android14-6.1` 后缀 |

四样齐了，我可以直接在这台机器上编：没有源码树时才需要你在自己机器上编，把报错贴回来。

## 各版本要的源码分支

- Android 14：`android14-6.1`（6.1）
- Android 15：`android15-6.6`（6.6）
- Android 16：`android16-6.12`（6.12）
- Android 17：`android17-6.12`（6.12，非 LTS）
- Android 18 beta：`android18-6.18`（6.18）
- Android 10（phase 2）：`android10-4.19`（4.19）

## 只给分区文件时我能做什么

| 你给 | 我能确定 | 我不能确定 |
|---|---|---|
| `boot.img` / `vendor_boot.img` | 内核版本、页大小、是否 GKI、cmdline | 符号 CRC（编不了模块） |
| 上面的 img + `kernel.config` | 配置项是否满足（binderfs/cgroup/USER_NS） | 仍然编不了模块 |
| 源码树 + `Module.symvers` | 全部，能出 `.ko` | — |

## 你自己编（不想传源码时）

```bash
git clone --depth 1 -b android14-6.1 https://android.googlesource.com/kernel/common
cd common && make ARCH=arm64 gki_defconfig && make ARCH=arm64 LLVM=1 -j$(nproc)   # 产 Module.symvers
native/ortui_split/build-gki.sh 14 $PWD
```

编不过把 `make` 的报错原样贴回来，我按报错改 C 代码或 Kbuild。
