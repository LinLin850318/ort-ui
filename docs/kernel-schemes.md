# 分裂内核（Kestrel）：第三条内核路线

现有的两条路各有一个绕不过去的代价：QEMU 全虚拟化把每一条指令都过一遍模拟器，容器路线共享宿主内核、拿不到独立内核语义。第三条路不复用这两者的任何一层——**客机不跑内核，宿主内核只出机制，隔离与设备由模块 + sidecar 提供**。

## 三种路线对比

| | QEMU 全虚拟化 | 容器（宿主内核） | 分裂内核 |
|---|---|---|---|
| 客机内核 | 自带 Image.gz | 无 | 无 |
| syscall 处理 | 客机内核再下沉到宿主 | 直接宿主内核 | 直接宿主内核 |
| 隔离边界 | 虚拟机 | namespace + cgroup | 每 VM 独立 cgroup + binderfs + LSM 标签 |
| 设备 | virtio 全套模拟 | 直接宿主设备节点 | `ortui_split.ko` 导出的 sidecar 节点 |
| 快照 | 支持 | 不支持 | 不支持（用户空间状态用 CRIU 式冻结） |
| 典型开销 | 高 | 低 | 低于 QEMU，高于容器 |

和 gVisor 的关键差别：gVisor 在用户态重新实现一遍 syscall（Sentry），系统调用越重越慢；分裂内核不模拟 syscall，直接把客机 EL0 的调用落给宿主内核，代价是**必须同 ABI**（arm64 客机 ↔ arm64 宿主），跨架构根本不成立。所以这条路线只服务“Android 跑 Android / Android 跑 arm64 Linux”，x86 Windows 仍然只能走 QEMU。

## 四层结构

1. **客机用户空间**：原样 AOSP rootfs，`/init` 照旧拉起 servicemanager、zygote。不做任何二进制改写。
2. **libxok（薄 shim）**：只补三件宿主内核没有语义的东西——`binder` 的 per-VM 实例选择、`ashmem` 到 memfd 的映射、`/dev/ortui-*` 设备节点的 open 路由。其余 syscall 直通。
3. **`ortui_split.ko`**：内核模块。每个 VM 一份 cgroup v2 子树（memory.max / cpu.max / pids.max），一份 binderfs 挂载，一套 LSM 标签（客机进程不能写宿主路径），以及 seccomp 白名单的注入点。客机侧无法关闭这份白名单。
4. **sidecar 进程**：`gfxstream`（GPU 命令流直通宿主 GPU 驱动）、`audio.primary.ortui`（AudioTrack/AudioRecord 转发）、`camera.ortui`（Camera2 转发）。它们和客机通过 `ortui_split` 字符设备通信，协议沿用仓库里已有的 `hal/HalProtocol.kt`（OHAL 帧）。

## 启动契约

```kotlin
val plan = KernelPlanner.splitKernel(
    rootfs = "/data/vms/$id/root",
    vmId = id,
    memoryMb = 4096,
    cpus = 8,
    moduleReady = OrtuiSplitModule.detected()
)
if (!plan.runnable) show(plan.notes) // 通常是“未检测到 ortui_split.ko”
```

`BootPlan` 就是模块与 sidecar 的调用契约：`argv`、`modules`、`mounts`、cgroup 限额都在里面，`KernelSchemeTest` 锁死了三件事——没有 `-kernel`、每 VM 的 cgroup 路径不撞、没有模块时必须报告阻塞而不是假装能起。

## 实施阶段

- **阶段一（已做）**：方案、契约对象、单测、内核片段与体检脚本。UI 只展示，不谎称可运行。
- **阶段二**：写 `ortui_split.ko`（cgroup 子树 + binderfs + LSM 标签 + seccomp 注入），宿主侧需要 root 或专用系统签名；没有 root 的设备这条路线不成立。
- **阶段三**：libxok 的 binder/ashmem/dev 路由，先让一个最小 Android rootfs 的 `servicemanager` + `zygote` 起来。
- **阶段四**：三个 sidecar 接 `HalProtocol`，出图、出声、出相机帧。
- **阶段五**：用户空间冻结/恢复（CRIU 裁剪版），补上“运行态快照”这个 QEMU 独有的能力。

## 为什么不做第五种（unikernel / 直接跑 init）

unikernel 要求每个应用重新链接，Android APK 生态不接受；直接 `chroot` 跑 init 就是容器路线，没有独立语义。分裂内核是这两者之间唯一还站得住的位置：不模拟、不重链、不共享内核对象。
