# ORT-UI 1.3.0（versionCode 9）

## OpenHarmony：virt 板级与 HDF 这一层

- 新增 `OhosVirt`：OHOS 标准系统不是 Android，没有 `boot.img`、没有 `androidboot.*`，靠 `kernel + rootfs + system/vendor`。识别按结构判定（内核 + rootfs + system，且没有 Android boot.img），名字只作辅助——和这轮"别拿文件名当证据"一致。
- 板级参数按 OHOS 的 qemu 目标对齐：`-machine virt,gic-version=3`、PL011 控制台、virtio-mmio 基址 `0x0a000000`，virtio-blk 的序列号就是分区名（`system` / `vendor` / `data`），并补上 `virtio-net-pci`（HDF 的 device_info 里有 virtio-net 节点，缺了它 guest 里根本不出现网卡）。
- 内核命令行：`console=ttyAMA0,115200 root=/dev/ram0 rw init=/init rootwait selinux=0 enforcing=0 ohos.boot.hardware=qemu hardware=qemu`。
- **HDF 不做伪造**：`.hcb` 是 `hc-gen` 从 `.hcs` 编译的二进制，只能来自 OHOS 自己的 `vendor.img`。平台检查把 vendor(HDF) 列成硬性要求，缺了就直接说缺，不假装能补。
- 因此：**能启动的前提是你手里有 OHOS 的 qemu 目标产物**（内核 + rootfs + 带 hdfconfig 的 vendor）。只有 `system.img` 的 OHOS 包仍然启动不了，这一点没有变。

## iOS：共享网卡（代理接入）

- 根因重申：`libikernel.so` 没有 `--net`，guest 与 app 同网络命名空间，configd 找不到任何接口，所以 Wi-Fi 开关永远打不开。
- 新增 `GuestProxy`：只监听 `127.0.0.1` 的 HTTP/HTTPS 代理，CONNECT 打洞 + 普通请求 forwarding，连接数上限 48，随 iOS 启动而启动、`killAll` 时随之停止。
- 新增 `IosNetwork`：在 guest 的 `private/var/preferences/SystemConfiguration/preferences.plist` 写一个以太网服务（en0），代理指向本机回环端口、DNS 取宿主解析器；写之前备份为 `.ort-backup`，可一键撤销。
- 页面「网络」区新增「接入共享网卡 / 撤销网卡」与实时状态（服务是否写入、代理端口、端口是否因重启变化）。
- 诚实边界：这给的是**可用的网络服务**，不是一块真实无线网卡。Wi-Fi 开关仍是 configd 的视图，没有接口就不会亮；`preferences.plist` 的写法按标准 SC 结构生成，但没在真机上验证过 configd 是否全盘接受，所以留了撤销。

## 同时保留

- 1.2.0 的全部内容：真实设备树下载与校验、iOS 60/30 Hz 拆分、镜像按头部识别、Windows ARM64 与 27 个 Linux 发行版识别、GSI 列表折叠。

## 测试

- 新增 `OhosVirtTest`：结构识别、缺 vendor 的如实报告、Android 包不被误收、virt cmdline 关键字、SC plist 结构。
- 全量单测通过，`assembleRelease` 通过。