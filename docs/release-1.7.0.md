# ORT-UI 1.7.0

## 修好的

- **厂商 ROM 导入失败「protobuf 长度越界」**：`payload.bin` 头部按 update_engine 的公开布局解析——`magic(4) version(8) manifest_size(8) [metadata_signature_size(4)] manifest signature data`。1.6.0 先读 manifest 再读签名长度，v2 包整段错位 4 字节，字段长度随即越界。现在长度按 64 位读取、越界报出偏移与剩余字节，metadata 末尾补零可容忍；单个 payload 失败不再中断整个包，其余分区照常解出并记录原因。
- **界面随系统深浅色**：`OrtTheme` 改为 `isSystemInDarkTheme()`，新增浅色/深色两套 palette（`LocalOrtPalette`），卡片、底栏、按钮、背景光晕、扫描线全部走主题；设备页新增「跟随系统 / 浅色 / 深色」三档并持久化。
- **底栏统一为 COUI**：删除旧的 `FusionDock`，只保留一个底栏 `LiquidDock`——COUI 胶囊 + 弹簧指示器，支持 AndroidLiquidGlass 的液态指针（水平拖动时指针跟手、按下微拉伸、松手吸附最近 Tab、镜头式径向高光）。
- **GSI 补文件**：镜像页「自动补文件」写入 fstab / 分区表 / cmdline / 最小 ramdisk（真实 newc cpio.gz），并从库内完整包或 Root 提取 boot.img；「手动补文件」用系统选择器导入 boot/vendor/system；补完重新规划并把缺件逐条列出。
- **iPadOS**：随包的 `libfwprep.so` 重新编译，`install` 新增 `-system`、`-cryptex|-no-cryptex`、`-devicetree`，可安装任意 iPadOS 固件目录（System/cryptex/DeviceTree 自动识别）。板级是否被 ikernel 支持，由首次启动日志判断。
- **平台能力逐项检查**：新增 `PlatformDoctor`，对 Android 17 GSI、HyperOS/ColorOS/One UI、OpenHarmony、Linux ISO、Windows ISO、Andarium/UML、iPadOS、macOS 逐条实测本机与镜像，缺什么写什么。

## 仍然拒绝的

- **macOS**：ikernel 只实现 iOS 用户空间，macOS 需要 XNU 的 macOS 配置、DriverKit 与 SEP，安装会写出不能启动的根目录，因此直接拒绝并说明。
- **QEMU**：本包未打包 `qemu-system-*`（arm64-v8a），Linux/Windows/OpenHarmony 只能做镜像检查与参数生成，能力页会显示「未打包」。
- **Andarium / UML**：Andarium 是 IPA 构建器、Kernarium 是 iOS 上的 UML 宿主，Android 宿主没有可直接执行的 UML 运行时。
