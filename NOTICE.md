# NOTICE

本文件是**唯一的来源披露位置**：应用界面里不出现第三方名称与引用痕迹，来源、参考与授权说明全部集中在这里。这样既保持界面干净，也不至于把别人的东西写成自己的。

## 本项目

- 名称：ORT-UI（包名 `com.ortui.vm`）
- 公开仓库：https://github.com/LinLin850318/ort-ui
- 许可证：自有代码按组件分三档 —— 应用本体 AGPL-3.0-or-later（`LICENSE`）；客机/宿主侧独立程序 GPL-3.0-or-later（`LICENSE.GPL-3.0`）；供动态链接的客机库 LGPL-3.0-or-later（`LICENSE.LGPL-3.0`）。明细见 [docs/licensing.md](docs/licensing.md)。
- 运行时：容器/原生用户态路线（`native/andbox`、`native/guest`、`native/gfx`、`native/hal`）+ 自有面板（`app/src/main/java/dev/idroid/panel`）；QEMU 仅作显式兜底

## 参考与来源

### AndVM（andvm.cn）

- 参考对象：AndVM Android 客户端（用户提供的版本 0.0.11，约 173–181 MB）。
- 授权说明：仓库所有者声明已获得 AndVM 开发者授权，可对其方案进行参考、二次修改与分发。此声明由所有者负责，本仓库不代为背书。
- 实际使用方式：**只参考方案，不引入其二进制**。本仓库不包含 AndVM 的任何 `.so`、dex、assets、overlay APK 或其反编译产物。
- 参考到的方案与对应实现：

| AndVM 的做法 | 本仓库的实现 | 文件 |
| --- | --- | --- |
| 免 mount 读 ext4（自带 ext4 reader 源码包） | 独立编写的 Kotlin 只读 ext4：超级块 / 块组 / extent / 目录项 | `data/Ext4Reader.kt` |
| 读分区里的 build.prop、HDF 配置 | 独立编写的只读 EROFS + ext4 双通道读取 | `data/ErofsReader.kt`、`data/ImageContents.kt` |
| 按镜像内容而不是文件名判系统 | 头部 magic + 卷标 + 镜像内 build.prop | `data/ImageProbe.kt`、`data/RomImporter.kt` |
| ROM 市场（索引导航 + 下载 + 入库） | 自建索引协议（`{"entries":[…]}`）、直链下载、SHA-256 校验、多来源管理 | `data/RomMarket.kt`、`ui/MarketPage.kt` |
| 16 KB page 对齐检测 | ELF / boot 头对齐检查 | `qemu/ElfAlignment.kt`、`data/BootImage.kt` |

- 未沿用的部分及原因：容器运行时（`libandvm_andbox_net.so`、`guest_init`、`gfxstream_backend`、`composer_ranchu`、`*-hidl.zip`、状态栏/Wi‑Fi overlay APK）绑定的是 AndVM 自己的 andbox 容器框架与特定 Android 版本 ABI，本应用跑 QEMU，guest 侧设备是 virtio，无法加载这些二进制。等价能力走 virtio 路线实现，不做二进制拼接。
- 未做：从 AndVM APK 中提取其 ROM 市场的私有接口地址与鉴权。原因：那是混淆私有接口，抓取依赖其密钥、随时失效，且属于对其服务端的未公开使用。市场做成可配置索引，任何公开索引都能接入。


### iDroid（App 内 iOS 运行时）

- 上游：`github.com/tiann/iDroid`，作者 weishu（tiann）。本仓库合入其 v0.9 发布（2026-12-15 20:47），
  源码快照对齐上游 `433de58`（2026-12-15，面板层已由 Kotlin 迁到 Java）。
  早期合入的是 v0.6 预编译（源码 `bb5e85d`，2026-12-12）。
- 许可：上游源码头部为 `SPDX-License-Identifier: GPL-3.0-or-later`；本分发包含其源码与二进制，整体按 GPL-3.0-or-later 处理，源码随仓库提供。
- 合入内容：`dev.idroid.panel` 89 个 Java 类（v0.9）、13 个 arm64 native（含 Turnip `libvulkan_freedreno.so`、
  ikernel 13.0 MB）、`assets/{audio,audio-mac,camera,daemons,daemons-mac,gpu,gpu-mac,gpu-watch,share}`、
  上游 `res` 全量资源（含 `values-zh`/`values-b+zh+Hant`/`values-in`/`values-ja`/`values-ko`）。
- 改动：`R` 指向 `com.ortui.R`；`IosBridge`/`AppleInstall` 为本应用自写的适配层；
  `MainActivity` 去掉 LAUNCHER，由本应用 iOS 页显式启动。
- 本应用不附带 Apple 固件与 Apple 代码，固件由用户在设备上从 Apple 服务器下载。

### 其他

- Android GSI / GKI 版本与链接：Google 官方发布页。
- iOS 固件与设备树：Apple IPSW（`api.ipsw.me`），设备树取自固件中的 `DeviceTree.<board>.im4p`。
- OpenHarmony：开放原子基金会 / OpenHarmony 文档仓。
- QEMU：GPLv2，见 `third_party/qemu` 自带许可文件。

## 测试样本

- `app/src/test/resources/erofs-sample.img` 由 `tools/make_erofs_fixture.py` 按 EROFS on-disk 格式生成，不含任何第三方数据。
- ext4 测试用 `mke2fs` 现场造图，不落库。
- `app/src/main/assets/andbox/libEGL_angle.so`、`libGLESv2_angle.so`：ANGLE（BSD-3-Clause），取自 FCL-Team/FoldCraftLauncher 1.3.5.3 公开发布的 arm64 APK 内预编译库；上游 https://chromium.googlesource.com/angle/angle 。
