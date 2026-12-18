# QEMU 集成设计与构建说明

本文件记录 `com.ortui.qemu` 的设计、构建方式与验证证据。目标是让 Linux /
Windows PC 系统（以及后续任何 VNC 访客）通过真实 QEMU 运行，并在应用内显示，
同时不把 QEMU 链接进应用。

## 1. 架构与边界

- QEMU 只作为**独立可执行文件 + 进程边界**使用：应用通过命令行启动
  `qemu-system-*`，只通过 VNC socket 通信。没有 JNI，没有 `System.loadLibrary`，
  应用进程从不映射 QEMU 代码。
- 不修改 QEMU 源码或二进制；可执行文件只是重命名为 `lib*.so`
  （Android 只允许从 native library 目录执行这种命名的文件）。
- QEMU 的共享库由 QEMU 自己的动态链接器在 QEMU 进程内加载。
- APK 的 `assets/qemu/LICENSE/` 带 QEMU 的 `COPYING` 与 `SOURCE-OFFER.txt`
  （版本、上游源码地址、未修改声明、书面提供方式）。
- 应用代码与 QEMU 是**聚合**而非衍生作品；详见 `docs/licensing.md`。

数据流：

```
RomImporter ──> SystemImage (disk/iso)
                    │
QemuConfig ──> QemuProcess ──> nativeLibraryDir/libqemu-system-*.so
                    │              （独立进程，LD_LIBRARY_PATH=解包后的库目录）
                    │
              -vnc 127.0.0.1:<port>
                    │
        ┌───────────┴────────────┐
   原生 RFB 客户端         TCP↔WebSocket 桥 ──> WebView（自研 JS RFB / noVNC）
```

## 2. 预置的二进制

### 2.1 来源：Termux 预编译包

从 `packages.termux.dev` 取 Termux 的 QEMU 11.1.4：`qemu-system-aarch64-headless`、
`qemu-system-x86-64-headless`、`qemu-utils`（`qemu-img`）、`qemu-common`
（固件）及递归依赖。脚本按三个可执行文件的 `DT_NEEDED` 闭包裁剪，
arm64-v8a 为 69 个库（约 38 MB）。没有走源码交叉编译：Termux 包已在
Android 上验证可用，且不用在 CI 编译 QEMU 和全部依赖。

### 2.2 打包方式

Android 10 起 `targetSdk >= 29` 的应用只能从 native library 目录执行文件
（W^X），且只有 `lib*.so` 会被安装到那里。

| 内容 | APK 位置 | 运行时 |
| --- | --- | --- |
| `qemu-system-aarch64` | `lib/<abi>/libqemu-system-aarch64.so` | `nativeLibraryDir`，直接执行 |
| `qemu-system-x86_64` | `lib/<abi>/libqemu-system-x86_64.so` | `nativeLibraryDir` |
| `qemu-img` | `lib/<abi>/libqemu-img.so` | `nativeLibraryDir` |
| 依赖库（保留原名） | `assets/qemu/lib/<abi>/` | `filesDir/qemu/<abi>/lib`（chmod 755） |
| SeaBIOS/edk2/VGA/PXE/keymaps/dtb | `assets/qemu/share/qemu/` | `filesDir/qemu/share/qemu`，用 `-L` 传入 |
| COPYING、源码提供说明、清单 | `assets/qemu/{LICENSE,manifest.json}` | 只读 |

`packaging.jniLibs.useLegacyPackaging = true` 保证安装时解压到
`nativeLibraryDir`。`QemuLocator` 负责定位、解包、chmod 与版本自检；
`QemuRuntime` 在解包目录写 `.ready` 版本标记，QEMU 升级后自动重新解包。

### 2.3 仓库内置与 CI 下载

- `third_party/qemu/arm64-v8a/` 已内置 arm64 运行时（GPL 目录，见其 README）。
- 构建优先使用 `third_party/qemu/<abi>/`；不存在时回退到
  `build/qemu-dist/<abi>/`（由 `scripts/qemu/prepare-qemu-dist.py` 生成）。
- `tools/fetch-qemu.sh [abi]` 重新生成 third_party 目录。
- x86_64 测试变体通常由 CI 现取（`third_party` 只内置 arm64）。

### 2.4 构建变体

- `release`：只带 `arm64-v8a`，正式签名。
- `debug`：`arm64-v8a`。
- `emulator`：继承 `debug`，只带 `x86_64`，包名 `.emulator` 后缀，供 CI 模拟器。
- `testBuildType = "emulator"`，instrumentation APK 只为该变体构建。

## 3. 运行 QEMU

- `QemuConfig`：机器（x86 `pc` / arm `virt`）、CPU `max`、内存（设备内存/3，
  1024-4096 MB）、SMP、VNC 端口、磁盘/ISO、固件目录、串口日志。
  x86 磁盘用 IDE（Windows 安装器无需 virtio 驱动），arm 用 virtio-blk；
  加 `qemu-xhci` + `usb-tablet` 让触摸映射为绝对坐标。
- `QemuProcess`：`ProcessBuilder` 启动，`LD_LIBRARY_PATH` 指向解包库目录，
  输出逐行回调，退出码回调；`Handle.stop()` 终止进程。
- `QemuLocator`：定位可执行文件、解包库与固件、运行 `--version`。
- 缺文件/架构不符时抛 `QemuRuntimeException`，界面显示原因，不崩溃。

### PC 系统

- 导入：`.iso/.img/.qcow2/.vhd/.vhdx/.vmdk/.vdi/.raw`；单文件镜像保留原扩展名
  （`unpacked/disk.<ext>`），压缩包内的 `.iso/.vhd/.vhdx` 也按镜像条目解出。
- 建 VM：磁盘直接使用；`vhd/vhdx/vmdk/vdi/qcow` 用随包 `qemu-img convert -O qcow2`
  转换；只有 ISO 时用 `qemu-img create -f qcow2` 建稀疏安装盘（Windows 32 GiB，
  其它 16 GiB）。
- ISO 识别：`IsoInspector` 解析 ISO9660 主卷描述符（卷标）与根目录 / `SOURCES`
  目录特征（`SETUP.EXE`、`BOOTMGR`、`INSTALL.WIM/ESD/SWM`、`I386`、El Torito）。
- 启动：x86_64 QEMU，机器 `pc`，CPU `max`，IDE 磁盘，`-cdrom` 挂 ISO，有 ISO 时
  `-boot d`，`e1000` 网卡，`qemu-xhci` + `usb-tablet`，`-vga std`；Windows 额外
  `-rtc base=localtime`。目录里有 `vmlinuz`/`bzImage` + initramfs 时用
  `-kernel/-initrd/-append` 直接引导。
- 入口：系统库/导入页在有 QEMU 时直接打开 `QemuVncActivity`（否则回退文本控制台）；
  设备页的引擎卡片显示自检结果（如 `QEMU 11.1.4 · 已就绪`）。
- Windows：不内置任何微软镜像，用户自备 ISO；界面标注
  **实验性：纯 TCG 软件模拟，较慢**。真实 Windows 桌面安装未验证。
- 启动后在 `QemuVncActivity` 中自动连接本地 VNC 端口并显示画面。

详见 `docs/windows-pc.md`。

## 4. 显示（三条路径，自动降级）

降级顺序：**原生 RFB → 自研 WebView JS RFB → noVNC**，每次降级在界面顶部
显示原因。

1. **原生 RFB**（`RfbClient` + `VncScreen`，默认）：
   RFB 3.8 握手、None 认证、固定 32bpp 像素格式、raw + CopyRect 编码、
   DesktopSize（223 与 ExtendedDesktopSize -223）、自动重连；
   CursorShape（-239，像素 + mask）与 XCursor（-240，前景/背景色 + 位图 +
   透明 mask）在 Compose Canvas 上叠加渲染为本地光标，位置跟随 PointerEvent，
   零尺寸光标表示隐藏；
   Compose Canvas 渲染；拖动=左键、长按=右键、双指滚动=滚轮、
   `BasicTextField` 软键盘、全屏、断开。
2. **自研 WebView JS RFB**（`assets/qemu/webvnc/`，自己实现，不抄 noVNC）：
   `rfb.js` 完成同样的协议子集并渲染到 canvas；经 `VncWebSocketBridge`
   （本地 TCP↔WebSocket 桥，127.0.0.1）连接 QEMU。
3. **noVNC**（`third_party/novnc`，MPL-2.0，未修改）：同样经桥接，作为兜底。

协议解析有 JVM 单元测试：`RfbProtocolTest`（合成帧：raw、CopyRect、
DesktopSize、ExtendedDesktopSize、CursorShape、XCursor、Bell、CutText、
客户端消息）与 `PlistTest`（XML 与二进制 plist）。降级顺序与界面原因由
`VncDisplayFallbackTest` 覆盖（原生 → 自研 WebView → noVNC，noVNC 是终点）。
`QemuVncSmokeTest` 在模拟器里真实启动 QEMU（SeaBIOS + 手写引导扇区），
由原生 RFB 客户端接收画面并保存 PNG。

两条 WebView 路径的验证边界：自研 JS 客户端由
`scripts/qemu/test-webvnc.js`（Node，合成 RFB 帧）验证协议与像素解码；
`VncWebViewSmokeTest` 可在真机上对真实 QEMU 强制加载两条 WebView 路径并断言
非黑画面，但 CI 的 TCG x86_64 模拟器上 WebView 渲染进程对任意页面（包括
`data:` 控制页）都会崩溃，所以这两条路径在 CI 里没有实机验证，见第 9 节。

## 5. iOS 访客

结论：现代 iOS 无法在 QEMU 中启动（引导链签名、无机器模型、法律限制）。
已落地：IPSW 解析（版本/构建/设备/组件/签名状态）、iOS 设备档案、
通用 VNC 显示接入位。详见 `docs/ios.md`。不做假的 iOS 启动画面。

## 6. 构建与验证

### 本地

见 `docs/build-locally.md`。常用命令：

```bash
python3 scripts/qemu/prepare-qemu-dist.py --abi x86_64   # 缺少 third_party 时
./gradlew :app:assembleRelease
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleEmulator :app:assembleEmulatorAndroidTest
python3 scripts/qemu/verify-apk.py app/build/outputs/apk/release/*.apk --abi arm64-v8a
```

`verify-apk.py` 从 APK 里取出可执行文件，检查 ELF64/DYN、机器类型、
`/system/bin/linker64`、`DT_NEEDED` 是否都在 `assets/qemu/lib` 里，
以及固件、许可证、清单是否齐全。

### CI

`.github/workflows/android-qemu.yml`（push、PR 到 main、手动）：

- `release-arm64`：单元测试 → 组装 QEMU → `assembleRelease` → 验证 APK →
  `check-16kb.py`（ELF LOAD 对齐 / zip 对齐）→ 上传。
- `emulator-x86_64`：组装 x86_64 QEMU → 构建 `emulator` 变体与 test APK →
  在 API 35 x86_64 模拟器（3 GiB data 分区、纯软件加速）上跑 instrumentation
  （版本、页大小 ELF 审计、VNC 画面、PC/Windows 管线）→ 启动应用抓自检日志和截图 → 上传证据。
- `emulator-16kb`（main push 或手动）：在真正的 16 KB 页镜像
  `system-images;android-35;google_apis_ps16k;x86_64` 上确认
  `getconf PAGE_SIZE` 为 16384，并运行 `PageSizeTest` + QEMU 版本测试。

arm64 真机二进制无法在 x86_64 模拟器执行，因此 arm64 的证明是静态的
（`readelf`：AArch64 ELF64 DYN + `/system/bin/linker64`），x86_64 走完整的
动态证明。

## 7. 与主分支的合并

本分支基于 ba4b2f9，已合并 origin/main（v1.1：Compose/COUI 重写、配置、导入、
打包检查）。合并时解决了 `app/build.gradle.kts`、`AndroidManifest.xml`、
`OrtApp.kt`、`RomImporter.kt` 的冲突，并把旧的 View 版
`ConsoleActivity`/`HomeFragment` 钩子迁移到新的 Compose 页面
（`MainActivity`、`ImportPage`、`DevicePage`）。QEMU 相关代码全部在
`com.ortui.qemu` 包内，不修改主分支的 UI 结构。

## 8. 证据记录

### 2026-12-09

- PC / Windows 管线（run 48343532686，x86_64 模拟器，分支
  `feat/windows-pc-16kb`）：`QemuPcPipelineTest` 3 项通过：
  1. `qemu-img create -f vpc` 创建 VHD → `qemu-img convert -O qcow2` →
     `qemu-img info` 确认 `file format: qcow2`；
  2. Windows 目录布局的 ISO 被识别为 Windows，生成 32 GiB 稀疏安装盘，
     参数含 `-cdrom`、`-boot d`、IDE 磁盘、`-rtc base=localtime` 与实验性提示；
  3. El Torito ISO 经 `QemuConfig.fromImage` 启动，应用自己的 RFB 客户端
     收到 **640×480 非全黑画面**（artifact `pc-vnc.png`）。
  `PageSizeTest`：设备页 4096，检查 **73 个 ELF**（3 个 QEMU 可执行文件 +
  69 个依赖库 + Compose 的 `libandroidx.graphics.path.so`），并额外断言
  全部满足 16 KB。
- 16 KB 静态审计：arm64-v8a 与 x86_64 各 **72 个 ELF、219 个 `PT_LOAD`**，
  `p_align` 全部为 `0x4000`；release APK 的 `check-16kb.py` 审计 PASS
  （run 48337182806 的 release job）。
- 本地沙箱补充（aarch64，非 Android）：`qemu-img` 实测 vpc / vhdx / vmdk /
  vdi → qcow2；`qemu-system-x86_64` 启动生成的 El Torito ISO，
  monitor `screendump` 得到 720×400 非全黑 VGA 画面。
- 16 KB 页模拟器（`google_apis_ps16k`，run 48379293885）：镜像确实以 16 KB 页
  启动（`getconf PAGE_SIZE` = 16384），但在没有 KVM 的 TCG 模拟器上系统服务
  不稳定（`pm` 报 `Can't find service: package`，应用进程无法 attach），
  instrumentation 未完成。日志里没有任何 linker / ELF 加载错误。运行时验证
  仍需真机或带 KVM 的环境，不再重试。

### 2026-12-08

**最终全绿 run：48156502184**（提交 b24cbfc，arm64 release + x86_64 模拟器两个 job 都通过）

x86_64 模拟器（API 31 default 镜像，纯 TCG）上的真实输出：

```
QemuVersionTest: qemu-system-x86_64 --version:
QemuVersionTest: QEMU emulator version 11.1.4
QemuVersionTest: qemu-img --version:
QemuVersionTest: qemu-img version 11.1.4
QemuVersionTest: qemu-system-aarch64 --version:
QemuVersionTest: QEMU emulator version 11.1.4
QemuSelfCheck: QEMU self check (ABI=x86_64)
QemuSelfCheck:   qemu-system-aarch64: QEMU emulator version 11.1.4
QemuSelfCheck:   qemu-system-x86_64: QEMU emulator version 11.1.4
QemuSelfCheck:   qemu-img: qemu-img version 11.1.4
QemuSelfCheck:   firmware: 79 files, 152960187 bytes (assets/qemu/share)
QemuSelfCheck:   shared libraries: 69
```

VNC 画面（真实 QEMU 输出，非占位图）：

- `docs/screenshots/qemu-vnc-boot.png`：SeaBIOS + 手写引导扇区，
  720x400（`QemuVncSmokeTest` 通过）。
- `docs/screenshots/qemu-vnc-linux.png`：Alpine Linux 内核 + initramfs
  启动到控制台，720x400，25 次画面更新（`QemuLinuxSmokeTest` 通过）。
- `docs/screenshots/qemu-selfcheck-home.png`：应用首页自检卡片。
- 两个 smoke test 共 128 s，`OK (2 tests)`。

已知小问题：原生 RFB 客户端偶尔在捕获画面后解析失步
（`unsupported RFB encoding 43176`），随后自动重连，不影响画面与测试；已记录。

- run 48101372387：arm64 release job 通过。APK **66,067,297 B**，
  artifact `ort-ui-qemu-release-arm64`；x86_64 构建与 APK 验证通过，
  模拟器启动因 runner 磁盘不足失败（已修复：清理磁盘 + 3 GiB AVD 分区）。
- run 48093745424：arm64 job 上 `verify-apk.py` PASS（3 个可执行文件、
  69 个库、79 个固件；AArch64 ELF64 DYN，`/system/bin/linker64`）；
  x86_64 job 因 `assembleEmulatorAndroidTest` 任务不存在失败（已修复）。
- 本地 JVM 测试：`PlistTest` + `RfbProtocolTest` 共 8 个测试全部通过。
- run 48121637767（合并 main 之后的完整代码）：
  - 注意：GitHub 的 ubuntu-latest runner 没有 KVM（日志明确
    "hardware acceleration is not available"），模拟器必须强制 TCG：
    设置 `ANDROID_I_WANT_MY_TCG=yes`，否则新版 emulator 直接拒绝
    `-accel off`。因此模拟器启动很慢，boot timeout 设为 1800s。
  - arm64 release job 全绿。APK **64,027,131 B**，`verify-apk.py` PASS。
    `lib/arm64-v8a/`：`libqemu-system-aarch64.so` 30,957,984 B、
    `libqemu-system-x86_64.so` 26,264,664 B、`libqemu-img.so` 1,812,752 B
    （另有 Compose 的 `libandroidx.graphics.path.so` 9,952 B）。
    三者均为 AArch64 ELF64 DYN，解释器 `/system/bin/linker64`；
    `DT_NEEDED` 31/31/12 项，`libc++_shared/glib/pixman/...` 都在
    `assets/qemu/lib/arm64-v8a/` 里；VNC 支持已编入二进制
    （字符串 `vnc_display_connect`、`vnc-server-tls`、`query-vnc-servers`）。
  - `assets/qemu/share/qemu/`：79 个固件文件（SeaBIOS、edk2、VGA/PXE、
    keymaps、dtb）。
  - x86_64 emulator job：构建与 APK 验证通过，模拟器在纯 TCG 下启动
    （API 31 default 镜像约 5 分钟），`QemuVersionTest` 4/4 通过，
    启动自检输出 `QEMU emulator version 11.1.4`（三个二进制）。
  - 已知问题：`-vnc` 的参数是 display 号（TCP 端口 = 5900 + N），早期代码
    直接把随机端口当 display 号，VNC 连不上；已修复（`QemuConfigTest` 覆盖）。
    Linux smoke test 的内核/initramfs 传输也已改为本地优先 + 测试内下载兜底。

### 2026-12-09

- 分支 `openchamber/rfb-display`（RFB 光标 + WebView 兜底路径验证）：
  - run 48315626208 / 48325618246 / 48333044443 / 48340669472：release job
    （JVM 单元测试、Node webvnc 测试、`assembleRelease`）全部通过。
  - x86_64 emulator job：QEMU VNC 冒烟测试通过（`vnc-smoke.png` 非黑）；
    WebView 在 TCG 模拟器上无法驱动：第一轮渲染进程崩溃把应用进程一起拖垮，
    加 `onRenderProcessGone` 与软件层后两条 WebView 路径仍 `didCrash=true`，
    最后连 `data:` 控制页也反复崩溃，确认是 WebView 在该模拟器上的限制，
    不是页面代码问题。所以 WebView 路径不在 CI 运行，
    `VncWebViewSmokeTest` 留给真机。
  - 本地（无可用 aapt2 的 aarch64 沙箱）：`RfbProtocolTest` +
    `VncDisplayFallbackTest` 共 19 个纯 JVM 测试通过；
    `node scripts/qemu/test-webvnc.js` 通过；main + androidTest 全部源码用
    Kotlin 2.4.20 编译器对缓存依赖做类型检查通过。

## 9. 风险与未验证项

- **16 KB page size**：本线 QEMU 两个 ABI 的全部 72 个 ELF、219 个 `PT_LOAD`
  都是 16 KB 对齐（`p_align=0x4000`）；APK 打包对齐由 CI 的 `check-16kb.py`
  检查，真实 16 KB 页模拟器（`google_apis_ps16k`）的验证结果见第 8 节。运行时
  仍会检测设备页大小，不兼容时给出明确错误而不是崩溃。详见
  `docs/16kb-page-size.md`。iDroid 附带的预编译库静态检查同样为
  `p_align=0x4000`；4 KB 页模拟器不受影响。
- **从应用私有目录加载库**：W^X 限制针对 `execve`，普通 `dlopen` 仍被允许
  （模拟器实测为准）。若未来收紧，备选是把库放进 `jniLibs` 并原地改写
  `DT_NEEDED`（脚本公开，QEMU 源码不修改）。
- **Windows 实验性**：纯 TCG 很慢；ISO 挂载、建盘、启动参数与 VNC 画面已在
  CI 用可引导 ISO 验证，但真实 Windows 安装/桌面未验证（用户需自备 Windows ISO）。
  详见 `docs/windows-pc.md`。
- **iOS**：QEMU 不启动 iOS；iOS 26+ 由内置 iDroid 页面运行，`.ipsw` 只做解析与档案（`docs/ios.md`）。
- **WebView 两条兜底路径**：CI 的 TCG x86_64 模拟器上 WebView 渲染进程必崩
  （`onRenderProcessGone`，`didCrash=true`；连 `data:` 控制页也崩，见第 8 节），
  因此 instrumentation 无法驱动 webvnc / noVNC 路径。CI 只保留 Node 测试
  （`scripts/qemu/test-webvnc.js`，覆盖自研 JS 客户端的握手、ServerInit、
  raw 像素与下一次请求）；noVNC 兜底没有自动化验证，真机上可用
  `VncWebViewSmokeTest` 检查两条路径是否真的画出非黑画面。
