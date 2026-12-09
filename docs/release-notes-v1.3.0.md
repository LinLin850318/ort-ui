# ORT-UI v1.3.0

## 新增

### 系统镜像解包
- **`super.img` 应用内拆分**：解析 Android LP metadata（geometry、分区表、extent 表、metadata slot），支持 10.0 / 10.1 / 10.2、主备 metadata、`_a`/`_b` 后缀与 raw / sparse super，把每个逻辑分区导出为 raw `.img`，不再需要 `lpunpack`。损坏或不支持的 metadata 会给出明确错误。
- **OPPO `.ozip` 解密**：识别 `OPPOENCRYPT!` 头，用公开候选 AES-128 密钥试解并按 0x4010 块解密，校验头部 SHA-1 后继续常规解包；外层 zip / 逐文件加密（mode 2）与未知密钥明确报错。

### 显示
- **RFB 光标形状**：原生客户端支持 CursorShape（-239）与 XCursor（-240）伪编码，叠加本地光标、处理 hotspot、零尺寸隐藏与损坏尺寸上限。
- **显示兜底状态机**：原生 RFB → 自研 WebView RFB → noVNC 的顺序与界面原因文本抽成 `VncDisplayFallback`，并处理 WebView 渲染进程崩溃。

### Windows / PC 系统
- 导入 `.iso / .img / .qcow2 / .vhd / .vhdx / .vmdk / .vdi`，单文件镜像保留原扩展名。
- **Windows ISO 自动识别**：按 ISO9660 卷标与目录特征（`SETUP.EXE`、`BOOTMGR`、`SOURCES/INSTALL.WIM|ESD|SWM`、`I386`、El Torito）。
- **qemu-img 建盘 / 转换**：`.vhd/.vhdx/.vmdk/.vdi` 自动转 qcow2；只有 ISO 时自动创建稀疏安装盘（Windows 32 GiB，其它 16 GiB）。
- **PC 参数**：`pc` 机器、IDE 磁盘、`-cdrom` + `-boot d`、`e1000` 网卡、`qemu-xhci` + `usb-tablet`、`-vga std`，Windows 使用 `-rtc base=localtime`；启动后自动连接 VNC。
- 界面标注 Windows 为 **实验性：纯 TCG 软件模拟，较慢**。不内置任何微软镜像，ISO 由用户自备。

### 16 KB page size
- **静态审计**：QEMU 运行时全部 ELF 的 `PT_LOAD` 都是 `p_align=0x4000`（16 KB）且偏移/地址同余：arm64-v8a 与 x86_64 各 72 个 ELF、219 个段；release APK 内 73 个 ELF（含 Compose 库）通过 CI 审计。
- **运行时检测**：读取设备页大小，启动 QEMU / qemu-img 前逐个检查可执行文件与依赖库；不兼容时给出明确错误，自检与设备页显示页大小状态。
- **CI 审计**：`check-16kb.py` 检查 APK 内全部 ELF；4 KB 模拟器上的 `PageSizeTest` 对 73 个 ELF 断言满足 16 KB。
- **16 KB 模拟器**：`google_apis_ps16k` 镜像确实以 16 KB 页启动（`PAGE_SIZE=16384`），但无 KVM 的 TCG 模拟器上系统服务不稳定，应用进程无法 attach，instrumentation 未完成；没有出现 linker/ELF 错误。真机 16 KB 运行时验证仍未完成。

## 验证

- JVM 单元测试（CI）：全部通过，新增 `PcImageTest`、`ElfAlignmentTest`、`UnpackFormatsTest`、`VncDisplayFallbackTest`、`SuperImageTest`、`OzipDecryptorTest` 等。
- x86_64 模拟器（CI）：QEMU 版本 / 固件 / VNC 画面；**PC 管线**（qemu-img 创建 VHD 并转 qcow2、Windows ISO 配置、可引导 ISO 启动并收到 VNC 画面）；页大小审计（73 个 ELF，并断言满足 16 KB）。
- Release APK：`ORT-UI v1.3.0`，64,131,415 字节，
  sha256 `5e6126a72bdacb8842018a66242c73bf3193b462fd530fb02e4c03d0896c6dc7`
  （GitHub Actions run 48379293885 的 `ort-ui-qemu-release-arm64` 产物）。

## 限制

- **Windows 真实安装 / 桌面未验证**：需要用户自备 Windows ISO；Windows 11 还需要 UEFI / TPM 绕过。
- **iOS**：仍然只做 IPSW 解析与设备档案，不做虚拟化。
- **WebView 兜底路径**：CI 的 TCG 模拟器上 WebView 渲染进程会崩溃，webvnc / noVNC 两条路径保留真机测试（`VncWebViewSmokeTest`）。
- **`.ozip`**：只支持 `OPPOENCRYPT!` 单文件格式；没有真实固件样本，只在合成样本上验证。
- **16 KB 页设备**：二进制与打包已审计为 16 KB 兼容；真机（或带 KVM 的环境）上的最终运行验证尚未完成，CI 的 16 KB 模拟器受 TCG 性能/稳定性限制。
