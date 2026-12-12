# ORT-UI 1.2.0（versionCode 8）

## iPad Pro：真实设备树

- 机型表的板号从猜测变成了真值：`iPad17,1` = `J817AP`（11 英寸 iPad Pro M5，Wi-Fi），`iPad17,3` = `J820AP`（13 英寸），`iPhone14,7` = `D27AP`。
- 新增「只下载设备树」：从 Apple 固件的 zip 里只取 `DeviceTree.<board>.im4p` 这一块。做法是先拉 zip 尾部的中央目录（range 请求），再按偏移只读取这一个成员，几 GB 的固件里只下载几百 KB。
- 新增 `DeviceTreeStore`：按板号命名（`DeviceTree.j817ap.im4p`）、校验 IM4P 头、写 `.part` 再改名，坏文件不落地；页面上直接显示「已安装 / 未安装 + 大小」。
- 这不是"假装支持"：设备树是 Apple 签名的二进制，不能内置进 APK（版权 + 必须从 IPSW 取），所以只能在运行时下载并校验。板号不对时内核会拒绝引导，因此文件名必须与机型一致。

## iOS 卡顿

- 刷新率拆开：GPU 路径 60 Hz，CPU 路径 30 Hz（CPU 每帧要整屏拷贝约 12 MB，60 Hz 约 700 MB/s，这是原来硬编码 30 的真实原因）。
- 显示模式不再低于 60 Hz：原来把 guest 的 30 Hz 直接当成屏幕模式请求，整块面板跟着变 30，触摸和滚动都发涩。现在 30 Hz 只作为 guest 的绘制预算。
- 新增刷新率选择（30 / 60 / 90 / 120），写进 `gpu.refresh`，下次进入 iOS 生效。

## iOS 联网

- 事实：iDroid 的 `libikernel.so` 没有 `--net` 参数，guest 与 app 在同一个网络命名空间里，缺的不是网卡而是解析配置。
- 新增 `GuestNetwork`：从 `ConnectivityManager` / `LinkProperties` 取宿主网络类型、DNS、网关，写进 guest 的 `private/var/run/resolv.conf`、`private/etc/resolv.conf`、`etc/resolv.conf` 与 `hosts`；`Kernel.boot()` 在启动 launchd 之前写一次。
- 页面新增「网络」区：宿主网络与 DNS、iOS 当前的 nameserver、「写入宿主 DNS」、「写入公共 DNS（1.1.1.1 / 8.8.8.8）」。
- 已知限制：Wi-Fi 开关仍显示 configd 的视图；运营商私有 DNS 在 guest 内不可达时用公共 DNS 兜底。

## 自编镜像被误判成开源鸿蒙

- 根因：`PackageInspector.detectOs()` 和 `RomImporter.kindFor()` 都把文件名/条目名里的 `ohos` / `harmony` 当成 OpenHarmony 证据，于是自编镜像被标记成 OpenHarmony，再被平台检查拒绝启动。
- 现在只认内容证据：`ohos.build`、`libohos`、`ohos.para`、`system/ohos`，或 `ro.ohos.*` / `ro.openharmony.*` 属性。名字不再参与判定。
- 新增 `ImageProbe`：直接读镜像头部——ext4（卷标）、erofs（卷标）、f2fs、Android sparse、动态分区 super、`ANDROID!` boot。导入页会显示「ext4（卷标 system）」这类真实描述，而不是只按扩展名。

## Windows / Linux 镜像

- Windows ARM64 不再是"不存在"：ISO 的 `/EFI/BOOT/bootaa64.efi` 决定架构，ARM64 介质走 `qemu-system-aarch64` 原生运行，x86_64 才走 TCG 模拟。
- Linux 发行版识别（Ubuntu / Debian / Fedora / Arch / Alpine / openSUSE / Kali / Rocky / NixOS / Deepin / openKylin 等 27 个），并从卷标与文件名识别 arm64 / x86_64。

## 界面

- GSI 版本列表默认折叠（标题右侧显示当前选择），iPhone 机型、iPadOS 机型、启动机型仍然默认折叠。
- 修 `PlatformDoctor` 缺 `"ipados"` 分支：SupportPage 里 iPadOS 行不再显示"未知平台"。
- 修 iPadOS 固件安装成功后状态不刷新（`firmwareRefresh` 未触发重算）。

## 仍然做不到的（不假装）

- OpenHarmony 标准系统镜像：通用 virt 机器没有板级 dtb 与 HDF 配置，仍无法在这里启动；识别与文件检查正确，启动不行。
- 真实设备树不随 APK 分发，必须联网从 Apple 取。
- iOS 联网依赖宿主 DNS 可达；guest 没有独立网卡，无法给 iOS 一个"自己的" Wi-Fi 接口。