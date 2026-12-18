# ORT-UI v1.4.0

两线合并版本：GitHub `main`（v1.3.0 线：super.img 应用内拆分、OPPO `.ozip` 解密、
RFB 光标形状、显示兜底状态机、Windows/PC 系统管线、16 KB 静态对齐审计）与
Gitee `main`（COUI 改版 / fusion dock、iDroid iOS 引擎、Apple 平台矩阵、
GSI virtio 显示、Android 分区直启、单 APK 统一）合并为一条主线。

## 新增（来自 Gitee 线）

### 界面
- **COUI 改版**：导入、系统库、设备、兼容性、控制台页面统一为 COUI 组件与
  fusion dock 导航；深色科技感主题与薄荷绿强调色。
- **Apple 平台矩阵**：Apple 页展示各平台（iOS / iPadOS / macOS）支持等级，
  iOS 26+ 提供内置 iDroid 引擎入口；IPSW 仍只做版本与设备档案解析。

### 引擎
- **iDroid iOS 引擎**：内置 iDroid 用户空间与图形/音频桥接（预编译库），
  从 Apple 服务器下载固件并在支持的设备上运行；不支持的平台明确拒绝。
- **Android 分区直启**：`boot.img` 的 kernel/ramdisk + system/vendor/product/odm
  分区生成 fstab 与 `-append`，支持完整 AOSP/GSI 与厂商全量包；GSI 使用
  `virtio-vga` 提供 HWC/minigbm 需要的 DRM 显示。ARM64 启动显式加载包内
  edk2 UEFI 固件，缺少时明确报错。
- **单 APK 统一**：`main` 与 `qemu-engine` 两条构建线合并为同一个 APK，
  QEMU 可执行文件仍以 `lib*.so` 打包并在安装时解压到 nativeLibraryDir 以便执行。
- **GSI virtio 显示**：GSI 的 HWC 在 guest 初始化前不再只显示 QEMU 占位图。

## 新增（来自 GitHub 线，v1.3.0 起）

- `super.img` 应用内拆分（LP metadata、slot、sparse→raw、linear/zero extent）。
- OPPO `.ozip` 解密（`OPPOENCRYPT!`、公开密钥表、SHA-1 校验）。
- RFB 光标形状 CursorShape(-239) / XCursor(-240)，显示兜底状态机。
- Windows/PC 系统管线：ISO 识别、VHD/VHDX 转换、qemu-img 建盘、`-rtc localtime`。
- 16 KB 静态对齐审计与运行时页大小检测。

## 版本

- `versionName` **1.4.0**，`versionCode` **5**（v1.3.0 为 4）。

## 验证

- GitHub Actions：`Android QEMU APK` 与 `Android APK` 工作流在合并 PR 上全绿
  （run id 见 Release 正文）。
- JVM 单元测试：两条线的测试全部保留并通过，包括 `SuperImageTest`、
  `SuperImageParserTest`、`OzipDecryptorTest`、`PcImageTest`、`ElfAlignmentTest`、
  `AndroidBootPlanner` / `BootImageTest`、`RfbProtocolTest`、`QemuConfigTest`。
- Release APK：大小 / sha256 见 Release 正文（CI 产物）。

## 限制（未验证项）

- **16 KB 运行时**：ELF 静态对齐已审计（含 iDroid 预编译库，均为 `p_align=0x4000`）；
  真实 16 KB 页设备上的运行时验证仍未完成
  （CI 的 16 KB 模拟器受 TCG 性能/稳定性限制）。
- **Windows 真实桌面**：CI 只验证 ISO 挂载、建盘/转换、启动参数与 VNC 画面；
  真实 Windows 安装/桌面需要用户自备 ISO，未验证。
- **真实 `.ozip` 固件**：只用合成样本验证过；未知 key / 新版格式会明确失败。
- **GSI / 厂商全量包**：取决于 guest 内核、fstab、SELinux/vbmeta 与设备，失败会显示原因。
- **WebView 兜底**：CI 的 TCG 模拟器上 WebView 渲染进程会崩溃，webvnc / noVNC 路径保留真机测试。
- **Gitee 不跑 CI**：Gitee 上的合并结果与 GitHub 相同，但构建验证只在 GitHub Actions。
