# iOS 访客：技术结论与已落地部分

## 结论：现代 iOS 无法在 QEMU 中启动

这是 spike 的结论，不是猜测：

1. **引导链与签名**：iOS 的启动是 iBoot → LLB → iBoot → SEP → kernelcache。
   每一步都由 Apple 的签名与硬件（Secure Enclave、BootROM）校验，内核以加密
   签名的 `kernelcache` 分发，没有源码、没有可替换的引导器。
2. **没有机器模型**：QEMU 没有受支持的 iOS 目标，也没有 Apple SoC 的
   SEP / 中断控制器 / 显示 / 存储模型。开源项目 `qemu-ios` 只覆盖
   2011-2013 年前后的旧设备（iOS 5/6 时代），不能启动现代 iOS；Corellium
   是商业 ARM 虚拟化产品，不是 QEMU，也没有公开实现。
3. **法律限制**：Apple 的 EULA 不允许在非 Apple 硬件上运行 iOS；
   也不允许分发 iOS 镜像。本项目不内置、不下载任何 Apple 固件。
4. **没有"替代启动"**：iOS 模拟器（Xcode Simulator）运行的是为模拟器
   编译的 App，不是 iOS 系统本身，不能作为 QEMU 访客。

所以本项目**不做 iOS 启动**，也**绝不显示伪造的 iOS 启动画面**。

## 已经真实落地的部分

- **IPSW 解析**：`com.ortui.qemu.IpswParser` 读取用户自备的 `.ipsw`
  （zip 归档），解析 `BuildManifest.plist` / `SystemVersion.plist`
  （XML 与二进制 plist 都支持），给出产品版本、构建号、支持的设备标识、
  内核缓存与组件列表。
- **签名状态**：如实显示"未知（需要 Apple TSS 在线验证）"；如果归档里
  带有 SHSH 条目，则注明"包含本地 SHSH，仍需 TSS 验证"。不做假的"已签名"。
- **iOS 设备档案**：`com.ortui.qemu.IosDevices` + `assets/qemu/ios/devices.json`
  把 `iPhone15,2` 这类标识映射到设备名与芯片。
- **显示接入位**：显示层只消费 VNC 输出（`QemuVncActivity` 的原生 RFB /
  WebView JS RFB / noVNC 三条路径）。任何合法的 iOS 画面来源（例如用户
  自己设备上的远程 VNC）都能直接显示，不需要改显示引擎。

## 可选方案（都不在本项目实现）

- 真机越狱 + 真机使用；
- Apple 官方的 Xcode Simulator（只跑 App）；
- 远程访问自己的 Mac/iPhone；
- 关注未来的开源 Apple Silicon 虚拟化项目（目前没有能启动 iOS 的）。
