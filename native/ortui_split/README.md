# ortui_split.ko

分裂内核引擎的宿主模块。当前实现：`/dev/ortui_split` 字符设备、per-VM 限额登记、
通过 `ortui-cg` 助手写 cgroup v2（`memory.max` / `cpu.max` / `pids.max`）。

## 编

```bash
make KDIR=~/aosp/kernel/common ARCH=arm64 CROSS_COMPILE=aarch64-linux-gnu-
```

模块签名随设备：GKI 设备要用对应 `vermagic` 的树编，或 `insmod` 前关掉强制签名。

## ABI

```c
struct ortui_limits {
    __u64 memory_max, cpu_quota, cpu_period;
    __u32 pids_max, vm_id;
};
ioctl(fd, ORTUI_IOC_CREATE,  &limits);  // 登记 + 写限额
ioctl(fd, ORTUI_IOC_DESTROY, &vm_id);
ioctl(fd, ORTUI_IOC_STAT,    &limits);  // 回填当前登记值
```

`pids_max` 传 0 时取 512；`cpu_period` 传 0 时取 100000us。

## 还没做

LSM 标签拦截、每 VM 独立 binderfs 实例、sidecar DMA 通路。代码里 `TODO(phase2)` 标了位置。
