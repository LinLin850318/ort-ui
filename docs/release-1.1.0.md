# ORT-UI 1.1.0

这一版只做三件事：列表收起来、设备树收窄、安卓 GSI 口径对齐。

## 列表折叠

`CollapsibleLabel` 把分区标题变成开关：右侧箭头指收起、向下指展开，标题后面跟条目数。

- Apple 页的「iPhone 机型」「iPadOS 机型」默认收起，点标题才展开。
- 设备页的「启动机型」默认收起，选中的机型仍在下方卡片里显示。
- 展开状态用 `rememberSaveable` 保存，切页回来不会自己弹开。

## 设备树收窄

`assets/qemu/ios/devices.json` 从 12 台降到 2 台：

| 标识 | 机型 | 芯片 | 状态 |
| --- | --- | --- | --- |
| iPhone14,7 | iPhone 14 | A15 Bionic | 已适配 |
| iPad17,1 | iPad Pro 2026（M5） | Apple M5 | 需设备树 |

机型表不再跟着 Apple 更新索引滚动，而是来自设备树本身（`IpadFirmware.treeModels`）：表里出现一台机器，就意味着内核能拿到那块板。固件版本仍然实时向 Apple 查。

## 删除 macOS

`ApplePlatform` 只剩 iOS 与 iPadOS：`MACOS` 枚举、`macos-26` 目标、`MacRuntime`（原生 XNU / Darling 两条路）、兼容页的 macOS 一行、IPSW 解析里的 `UniversalMac` 分类全部移除。UniversalMac 固件仍能被识别，但只会得到一条说明，不会再被当成可启动目标。

## 安卓 GSI 对齐 AndVM

- Android 17 的 GSI 已于 2026-06-18 发布（`CP2A.260605.012`，ARM64 / ARM64+GMS），版本表里从「尚未发布」改成真实条目，10–17 全部可选。
- GKI 内核线按官方分支修正：12→5.10、13→5.15、14→6.1、15→6.6、16→6.12、17→6.18。
- 导入页补一句口径：AOSP / LineageOS / PixelOS 这类通用 Android 语义的 ROM 都能直接导入，GSI 只给 system，boot 用机型的官方包。

## 验证

- `:app:compileReleaseKotlin` 通过。
- `:app:test` 116 个单测全过（含改过的 IPSW 平台判定）。
- `:app:assembleRelease` 出 arm64 签名包，versionCode 7 / versionName 1.1.0。

未做真机验收：折叠动画、iPad Pro 2026 的实际启动都还需要在设备上看。