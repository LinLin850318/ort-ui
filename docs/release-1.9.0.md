# ORT-UI 1.9.0

底栏改为 My Tools 同款液态玻璃实现；厂商 ROM 的 payload 解包不再卡在 system_ext。

## 底栏

- 直接移植 My Tools 的 `ui/liquid` 引擎（36 个文件）：`LiquidBottomTabs`、阻尼拖拽、药丸指示、背景折射/色散/高光、`LayerBackdrop`。
- `FluidBottomBar` 与 My Tools 参数一致：78 dp 高、水平 16 dp / 垂直 6 dp、22 dp 图标 + 10 sp 标签、3 dp 间距；五个页签沿用 DEVICE / IOS / LIBRARY / IMPORT / SUPPORT。
- 页面内容通过 `layerBackdrop` 录制，底栏实时采样背后内容；不支持 RenderEffect 的设备降为 96% 不透明底色。
- 删除 `CouiDock`。

## payload 解包（system_ext 卡住）

- ZERO 操作不再写零：分区先用 `setLength` 展开，未写区域本身就是空洞，读回为 0。system_ext 里数 GB 的零块此前是实实在在写盘，这是页面长时间不动的直接原因。
- 解包前按“分区大小 - 已存在文件”核算可用空间，不足直接报「存储空间不足：X 需要，Y 可用」，不再写到一半失败。
- 每个分区写完后落 `.img.done` 标记；重试时已完成分区直接跳过，不再重写数 GB。
- 操作数据区越界（`dataOffset + length` 超出 payload）立即报「payload 数据区不完整」，不进入无进展的读取。
- 写缓冲 4 MB → 8 MB，进度 64 MB → 16 MB 一报，单分区解包过程可见。

## iPadOS 从 Apple 拉取

- 新增 `IpadFirmware`：从 ipsw.me 的 Apple 官方目录索引取当前 iPadOS 版本，按 zip 尾部 EOCD / ZIP64 记录读中央目录，Range 请求只取 System、cryptex、DeviceTree 三个成员，支持 `.part` 续传。
- 下载后走 `AppleFirmware.installDownloaded` → `AppleInstall` → `fwprep`（`-system/-cryptex/-devicetree`）。
- iOS 页 iPadOS 模式下新增「从 Apple 拉取最新 iPadOS」按钮与进度行。

## 自研用户空间（Andarium 位）

- 新增 `Userland`：生成 `/init`、`/etc/init.d/rcS`、`/etc/ort/services`、passwd/group/hostname/resolv.conf/fstab、/proc /sys /dev /tmp；`bin/toybox` 存在时把常用命令链接到它。
- `Userland.start` 用 UML 内核 + hostfs root + `init=/init` + `con0=fd:0,fd:1` 启动，控制台直接接在进程 stdin/stdout 上，命令在虚拟机内执行。
- 缺少内核 / rootfs / shell 时 `probe` 明确列出缺件，不启动到 panic。

## macOS

- `MacRuntime.plans` 给出两条路径：原生 XNU（缺 macOS 配置、launchd 用户态、SEP 度量通道，恒不可用）与 Darling 兼容层（在自研 Linux 用户空间里装载 Mach-O）。
- `installDarling` 校验 `bin/darling` 后把前缀放入 `/usr/libexec/darling`；平台页与引擎区显示实际缺件。

## iOS 响应

- `PanelView.onFrame` 改双缓冲：像素先写入备用 Bitmap 再交换，`draw()` 不再与拷贝争锁。
- 绘制用 `post` 合并，一帧刷新最多一次绘制，多余的帧丢弃而不是排队。

## 存储

- 新增 `BlobStore`：按 SHA-256 内容寻址 + 引用计数，同一镜像只存一份；提供 `gc` 清理无引用 blob、`.part` 与空引用文件。

## 构建

- versionCode 13 / versionName 1.9.0，签名证书 SHA-256 `cccd3c6a…e33d` 不变。
- 单测 117 个全通过。
