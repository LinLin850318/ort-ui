# Windows / PC 系统

ORT-UI 通过内置的 QEMU 运行时启动 PC 系统（Windows、Linux、FreeDOS 等）。
本文记录实现方式、已验证的证据和仍然存在的限制。

## 1. 导入

| 输入 | 处理 |
| --- | --- |
| `.iso` | 作为光盘挂载；ISO9660 主卷描述符被读取，用于识别 Windows / Linux / FreeDOS |
| `.img` / `.raw` | 作为 raw 磁盘直接使用 |
| `.qcow2` / `.qcow` | 作为 qcow2 磁盘直接使用 |
| `.vhd` / `.vhdx` / `.vmdk` / `.vdi` | 先用随包 `qemu-img convert -O qcow2` 转成 qcow2，再启动 |
| 只有 ISO、没有磁盘 | `qemu-img create -f qcow2` 创建稀疏安装盘：Windows 32 GiB，其它 16 GiB |

导入时保留原扩展名（`library/<id>/unpacked/disk.<ext>`），否则 ISO / VHD
会被误当成普通 raw 磁盘。压缩包里的 `.iso` / `.vhd` / `.vhdx` 也按镜像条目解出。

## 2. Windows ISO 识别

不依赖外部工具，直接解析 ISO9660：

- 主卷描述符（sector 16）的卷标，例如 `WIN11`、`CCCOMA_X64FRE_...`；
- 根目录条目：`SETUP.EXE`、`BOOTMGR`、`SOURCES`、`I386`；
- `SOURCES/` 目录里的 `INSTALL.WIM`、`INSTALL.ESD`、`INSTALL.SWM`、`BOOT.WIM`；
- El Torito 引导记录（判断是否可引导）。

命中后库条目标记为「Windows PC 系统」，界面显示
**实验性：纯 TCG 软件模拟，较慢**，并且 **不内置任何微软镜像**：用户自备
Windows ISO。Windows 使用 `-rtc base=localtime`，Linux 不强制。

## 3. QEMU 参数（x86_64 PC）

- 机器 `pc`（i440fx），CPU `max`，SMP 1-4，内存为设备内存的 1/3（1-4 GiB，
  Windows 至少 2 GiB）；
- 磁盘走 IDE（Windows 安装器自带 IDE 驱动，不需要 virtio 驱动）；
- 光驱 `-cdrom <iso>`，有 ISO 时 `-boot d`；
- 网卡 `e1000` + `-netdev user`；
- `qemu-xhci` + `usb-tablet`（触摸映射为绝对坐标）；
- `-vga std`（Windows 安装器兼容性最好）；
- `-vnc 127.0.0.1:<display>`，启动后 `QemuVncActivity` 自动连接并显示，
  原生 RFB → 自研 WebView RFB → noVNC 自动降级。

## 4. 验证状态

已验证（CI）：

- 见 `docs/qemu-integration.md` 的证据记录：x86_64 模拟器上
  `QemuPcPipelineTest`（`qemu-img` 创建 VHD → 转 qcow2 → `qemu-img info`；
  可引导 El Torito ISO 经 `QemuConfig.fromImage` 启动、自动建盘、挂光盘、
  `-boot d`，并由应用自己的 RFB 客户端收到非全黑画面）；
- Windows 目录布局的 ISO 在设备上被识别为 Windows 并生成 32 GiB 安装盘、
  `-rtc base=localtime` 与实验性提示（`QemuPcPipelineTest`）。

未验证：

- **真实 Windows 安装 / 桌面**：需要用户自备 Windows ISO，仓库不提交微软
  镜像。当前只证明了到「ISO 挂载、建盘、启动参数、VNC 画面」为止。
- Windows 11 通常还要求 TPM 2.0 / UEFI / Secure Boot，当前默认 SeaBIOS，
  可能需要在 ISO 里绕过检查或使用 Windows 10。
- USB 直通、显卡加速、音频都不支持；纯 TCG 很慢。
