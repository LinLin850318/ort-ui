# 内核适配与编译

这个目录放三样东西：内核配置片段、合并/编译脚本、宿主内核体检脚本。客机不预编译内核进 APK——kernel 由用户手上的 AOSP 或发行版源码编出来，这里负责把配置改对。

## 文件

- `fragments/android-guest.config`：Android 10–18 客机（arm64、4K 页）。virtio-blk/net/gpu/input/balloon/fs + vsock 全开，binderfs/ashmem/ION 原生，关掉 DEBUG_INFO、KALLSYMS、MAGIC_SYSRQ 这类只增体积的项。
- `fragments/linux-guest.config`：Debian/Ubuntu/Alpine 客机。`PREEMPT` + `HZ_1000` 换交互延迟，PV clock/KVM guest 打开，`MODULE_COMPRESS_ZSTD` 压模块。
- `fragments/host-engine.config`：宿主内核引擎（容器）要求宿主内核具备的项，用来体检设备，不是拿去编译。
- `merge_config.py`：把片段并进 `.config`，语义对齐内核自带 `merge_config.sh`（支持 `# CONFIG_X is not set`、同键冲突覆盖或 `--fail` 报错）。
- `build-kernel.sh`：`kernel/build-kernel.sh <内核源码> android|linux [输出目录]`，用 clang/LLVM 交叉编 `Image.gz`。
- `check-host-kernel.sh`：在设备上跑（adb shell），读 `/proc/config.gz`，逐项报告宿主内核缺什么。

## 编 Android 客机内核

```bash
kernel/build-kernel.sh ~/aosp/kernel/common android ./out-android
```

AOSP 10–18 的 `kernel/common` 用 `gki_defconfig` 作基底，片段叠在上面。编完必须再跑一次 `olddefconfig` 后的差异检查：依赖不满足的符号会被内核静默清掉，`merge_config.py` 打印的符号数与 `.config` 里的实际行数对不上就是被清了。

## 编 Linux 客机内核

```bash
CROSS_COMPILE=aarch64-linux-gnu- kernel/build-kernel.sh ~/linux linux ./out-linux
```

x86_64 客机把 `ARCH=arm64` 改成 `ARCH=x86_64`（脚本里一处），`PARAVIRT*`/`KVM_GUEST` 只在 x86 生效。

## Windows 客机

Windows 没有“我们自己编内核”这回事，适配点是驱动和引导参数：

1. **virtio 驱动**：`viostor`（系统盘）、`vioscsi`、`netkvm`、`balloon`、`viofs`、`vioserial` 六个必须进镜像，否则装到一半找不到磁盘。驱动来自 virtio-win，签名版可直接注入。
2. **注入方式**：离线挂载 `install.wim`（`dism /Mount-Image`），`dism /Add-Driver /Recurse` 把六个驱动目录加进 `Windows\System32\DriverStore`；`unattend.xml` 的 `Microsoft-Windows-PnpCustomizationsNonWinPE` 段落再声明一遍，保证首次启动就能加载。
3. **引导参数**：QEMU 侧 `-cpu host,hv_relaxed,hv_vapic,hv_spinlocks=0x1fff`；不要同时开 `hv_time` 与客机自己的 HPET，Windows 会走 HPET 计时导致卡顿。`-global kvm-pit.lost_tick_policy=discard` 避免长时间挂起后时钟跳变。
4. **自己编驱动**：virtio-win 源码 + WDK/VS，`build-drivers.bat` 出 `.sys`，测试签名需要 `bcdedit /set testsigning on`，正式分发走 EV 证书。这一步只能在 Windows 主机上做，脚本没法在 Linux 里替代。

## 性能项的取舍

| 项 | 客机 Android | 客机 Linux | 说明 |
|---|---|---|---|
| `CONFIG_HZ` | 250 | 1000 | Android 省电优先，桌面发行版交互优先 |
| `PREEMPT` | y | y | 两者都要，`PREEMPT_NONE` 在虚拟化下会放大调度抖动 |
| `CONFIG_KSM` | y | n | Android 多开同镜像时收益大，Linux 单机没必要 |
| `CONFIG_ZRAM` | y | 可选 | 内存小的设备上把 zram 当 swap，比 balloon 更有效 |
| `DEBUG_INFO` | n | n | 内核体积能差 3–4 倍，虚拟机里没人拿它调试 |

## 已知边界

- 片段只覆盖“跑得起来且不慢”的最小集合，厂商 BSP 的私有项（显示、充电、传感器）不在这里。
- `CONFIG_ANDROID_BINDERFS` 在 4.14 以前的树里没有，AOSP 10 用的是 `binder` 设备节点，片段里的 `BINDERFS=y` 会被清掉，属正常。
- Windows 驱动签名不能绕过，测试签名只在本机 `testsigning` 下有效。
