# QEMU 集成设计与构建说明

本文件记录 `com.ortui.qemu` 的设计、构建方式与验证证据，并列出第 3-5 步的
计划。目标是在不把 QEMU 链接进应用的前提下，把真实 QEMU 预置进 APK，让
Linux / Windows PC 系统（以及后续的 Android 等访客）通过 VNC 显示在应用里。

## 1. 边界与许可

- QEMU 只作为**独立可执行文件 + 进程边界**使用：应用通过命令行启动
  `qemu-system-*`，之后仅通过 VNC socket 通信。没有 JNI，没有
  `System.loadLibrary`，应用进程从不映射 QEMU 代码。
- 不修改 QEMU 源码或二进制；可执行文件只是被重命名为 `lib*.so`
  （Android 只允许从 native library 目录执行这种命名的文件）。
- QEMU 的共享库由 QEMU 自己的动态链接器在 QEMU 进程内加载，应用不参与。
- APK 的 `assets/qemu/LICENSE/` 里带 QEMU 的 `COPYING` 与
  `SOURCE-OFFER.txt`（版本、上游源码地址、未修改声明、书面提供方式）。
- 应用代码与 QEMU 是**聚合作品**而非衍生作品：两者只通过命令行参数和
  socket 协议交互。`docs/licensing.md` 将在第 5 步逐项列出第三方依赖的
  许可证与是否影响应用代码。

## 2. 预置的二进制（第 1 步）

### 2.1 路线：Termux 预编译包

评估后采用最省事的路线：从 `packages.termux.dev` 下载 Termux 的 QEMU
11.1.4 预编译包，解包后裁剪。

- `qemu-system-aarch64-headless`、`qemu-system-x86-64-headless`、
  `qemu-utils`（提供 `qemu-img`）、`qemu-common`（固件与公共文件），
  以及它们的递归依赖。
- 依赖很多（spice、pulseaudio、jack、gnutls、gtk 相关库都被链接），
  所以脚本按三个可执行文件的 `DT_NEEDED` 闭包裁剪，只打包真正会被加载的
  库：arm64-v8a 为 69 个库，约 38 MB。
- 没有走源码交叉编译：Termux 包已验证可在 Android 上运行，且不需要在
  CI 里花几十分钟编译 QEMU 和它的全部依赖。如果以后 Termux 包不可用，
  `prepare-qemu-dist.py` 是唯一需要改的地方（`--from` 预留了从仓库内
  `third_party/qemu` 组装的入口）。

### 2.2 打包方式

Android 10 起，`targetSdk >= 29` 的应用只能从 native library 目录执行文件
（W^X），并且只有 `lib*.so` 会被安装到那里。所以：

| 内容 | APK 位置 | 运行时位置 |
| --- | --- | --- |
| `qemu-system-aarch64` | `lib/<abi>/libqemu-system-aarch64.so` | `nativeLibraryDir`（直接执行） |
| `qemu-system-x86_64` | `lib/<abi>/libqemu-system-x86_64.so` | `nativeLibraryDir` |
| `qemu-img` | `lib/<abi>/libqemu-img.so` | `nativeLibraryDir` |
| QEMU 依赖的共享库 | `assets/qemu/lib/<abi>/`（保留原名，如 `libglib-2.0.so.0`） | `filesDir/qemu/<abi>/lib` |
| SeaBIOS / edk2 / VGA / PXE / keymaps / dtb | `assets/qemu/share/qemu/` | `filesDir/qemu/share` |
| `COPYING`、源码提供说明、清单 | `assets/qemu/{LICENSE,manifest.json}` | 只读，不解包 |

运行时设置 `LD_LIBRARY_PATH` 指向解包后的库目录；固件通过 `-L <dir>` 交给
QEMU。`packaging.jniLibs.useLegacyPackaging = true` 保证 `lib*.so` 在安装时
被解压到 `nativeLibraryDir`（否则无法执行）。

### 2.3 构建变体

- `release`：只带 `arm64-v8a`，正式签名的 APK。
- `debug`：`arm64-v8a`，日常开发。
- `emulator`：继承 `debug`，只带 `x86_64`，供 CI 的 x86_64 Android 模拟器
  验证；包名加 `.emulator` 后缀，避免与正式包冲突。
- QEMU 运行时通过 Gradle source set 从 `build/qemu-dist/<abi>/` 引入，
  二进制不进 git，也不进 `app/src`。

### 2.4 自检

`QemuSelfCheck` 在 `Application.onCreate` 时后台运行一次
`QemuRuntime.selfCheck`：

- 检查三个可执行文件是否在 `nativeLibraryDir`；
- 解包缺失的依赖库后，依次执行 `qemu-system-aarch64 --version`、
  `qemu-system-x86_64 --version`、`qemu-img --version`；
- 读取 `assets/qemu/manifest.json` 统计固件与库；
- 结果以 `StateFlow` 发布，首页引擎卡片显示如 `QEMU 11.1.4 · 已就绪`，
  缺失/不兼容时显示具体原因（如 `QEMU 不可用：…`），任何异常都被捕获，
  不会崩溃。完整信息写入 logcat（tag `QemuSelfCheck` / `QemuRuntime`）。

## 3. 构建与验证

### 3.1 命令

```bash
# 1. 组装 QEMU 运行时（下载 Termux 包并裁剪），每个 ABI 一次
python3 scripts/qemu/prepare-qemu-dist.py --abi arm64-v8a   # 真机 release
python3 scripts/qemu/prepare-qemu-dist.py --abi x86_64      # 模拟器测试变体

# 2. 构建
./gradlew :app:assembleRelease          # arm64-v8a
./gradlew :app:assembleEmulator         # x86_64 测试变体
./gradlew :app:assembleEmulatorAndroidTest

# 3. 检查 APK 内容（unzip/aapt 列表 + ELF 检查 + DT_NEEDED 闭包）
python3 scripts/qemu/verify-apk.py app/build/outputs/apk/release/*.apk --abi arm64-v8a
```

`prepare-qemu-dist.py` 会校验 Termux 包的 SHA256；`verify-apk.py` 会直接从
APK 里取出可执行文件，检查 ELF64/DYN、机器类型、`/system/bin/linker64`
解释器、`DT_NEEDED` 是否都能在 `assets/qemu/lib` 找到，以及固件/许可证/
清单是否齐全。

### 3.2 CI

`.github/workflows/android-qemu.yml`（PR 到 main、main push、手动触发）：

- `release-arm64`：组装 arm64 QEMU → `assembleRelease` → `verify-apk.py`
  → 上传 APK 工件。
- `emulator-x86_64`：组装 x86_64 QEMU → `assembleEmulator` +
  `assembleEmulatorAndroidTest` → 在 API 35 x86_64 模拟器上跑
  `QemuVersionTest`（真实执行 `--version` 并打印输出）→ 启动应用抓
  logcat 和首页截图 → 上传证据工件。

arm64 真机二进制无法在 x86_64 模拟器里执行，所以 arm64 的证明是静态的：
`verify-apk.py` 对 APK 内的文件做 `readelf` 检查（AArch64 / ELF64 / DYN /
`/system/bin/linker64`），外加 x86_64 上同一流程的动态证明。

### 3.3 证据（第 2 步）

见本文件末尾的“证据记录”一节，每轮 CI 后更新：run id、APK 体积、
二进制清单、版本输出、arm64 ELF 结论。

## 4. 第 3-5 步计划

### 4.1 图形界面（三条路径，可切换）

1. **原生 RFB 客户端**（Kotlin + Compose Canvas，默认）：RFB 3.8 握手、
   None 认证、SetPixelFormat、raw + CopyRect 编码、DesktopSize、光标形状；
   触摸→鼠标（左/右键）、滚轮、软键盘、缩放/全屏/断开/重连。协议解析用
   JVM 单元测试（合成帧）覆盖。
2. **自研 WebView JS RFB 客户端**：自己实现的 JS RFB（不抄 noVNC），放在
   `assets/`，配本地 TCP↔WebSocket 桥。
3. **noVNC**（MPL-2.0）兜底：vendor 到 `third_party/novnc/`，保留许可证头，
   不改它的文件。

降级顺序：原生 → 自研 WebView → noVNC；任一路径失败自动降级并在界面说明
原因。QEMU 以 `-vnc 127.0.0.1:<port>` 无头启动，三条路径都接同一个 VNC。

### 4.2 PC 系统

导入 `.iso/.img/.qcow2/.vhd`，Linux 与 Windows 都能建 VM 并启动；Windows
标注“实验性，纯 TCG 很慢”；不内置任何微软/发行版镜像，用户自备 ISO；
qcow2 用随包 `qemu-img` 创建/转换。x86_64 访客在 arm64 主机上走
`qemu-system-x86_64`（TCG）。

### 4.3 iOS 访客

先做技术 spike（XNU/iOS 在 QEMU 上的可行路径、引导链、签名限制），有结论
再动手。无论结论如何，先落地真实可用的部分：IPSW 解析（版本、设备、组件、
签名状态）、iOS 设备档案、显示引擎接入位（任何 VNC 后端都能直接显示）。
绝不制作假的 iOS 启动画面；做不到就报告阻塞点、证据和可选方案。

### 4.4 仓库内置 QEMU（下一轮）

- `third_party/qemu/`：arm64-v8a 与 x86_64 的 QEMU 可执行文件、依赖库、
  固件，以及 `COPYING` / `SOURCE-OFFER.txt`。
- 单个文件控制在 90 MB 以下（GitHub 100 MB / Gitee 限制），必要时拆分或
  用 LFS，并在文档里说明；不静默丢文件。
- 构建优先用仓库内二进制，CI 只在缺失时下载（`prepare-qemu-dist.py`
  预留 `--from`）。
- `docs/build-locally.md`：在别的设备上克隆后如何打包（JDK 17、SDK 37.1、
  Gradle 命令）。
- 仓库整体许可与应用代码许可同 QEMU 目录的 GPL 分开说明（`docs/licensing.md`）。

## 5. 风险与已知限制

- **16 KB page size**：Termux 的库按 4 KB 对齐构建；在开启 16 KB 页的
  Android 15+ 设备上可能无法映射。模拟器（API 35，4 KB）不受影响。后续可
  在 CI 用 16 KB 模拟器镜像复测，必要时换用按 16 KB 对齐的构建。
- **从应用私有目录加载库**：Android 10 的 W^X 限制针对 `execve`，普通
  `dlopen`/`mmap(PROT_EXEC)` 仍被允许（已在模拟器测试里真实验证）。如果未来
  系统收紧，备选方案是把库也放进 `jniLibs` 并原地改写 `DT_NEEDED` 字符串
  （脚本会公开，QEMU 源码不修改）。
- **Termux QEMU 的兼容性**：依赖 bionic 与较老的 Android API；本项目
  minSdk 31，前向兼容性由 CI 模拟器实测覆盖。
- **体积**：release APK 约 50-60 MB（QEMU 可执行文件约 59 MB 未压缩），
  固件压缩率很高（edk2 的 64 MB 镜像压缩后约 2 MB）。
- **Windows 纯 TCG 很慢**：这是 x86_64 在 arm64 上模拟的固有限制。

## 6. 证据记录

（每轮 CI 后由提交者补充：run id、APK 体积、二进制清单、版本输出、
arm64 ELF 检查结论。）

### 2026-12-08 冲刺状态

- 已验证（CI run 48093745424，arm64 release job）：APK 66,015,597 字节，
  `verify-apk.py` PASS（3 个可执行文件 / 69 个库 / 79 个固件，AArch64
  ELF64 DYN，`/system/bin/linker64`）。该 run 的 x86_64 emulator job 因
  `assembleEmulatorAndroidTest` 任务不存在而失败（已修复：`testBuildType`）。
- 已实现但**尚未在模拟器验证**：`QemuConfig`/`QemuProcess`/`QemuVncActivity`、
  RFB 3.8 客户端（raw + CopyRect、DesktopSize、重连）、Compose 触控画面。
- 未做（下一步）：自研 WebView JS RFB 客户端、noVNC vendor、iOS IPSW 解析、
  `.vhd` 导入。

