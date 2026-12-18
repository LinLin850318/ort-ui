# ORT-UI 1.5.0（versionCode 11）

## 本轮落地：不挂载读镜像

参考包的 `andvm-ext4-reader` 说明了一件事：安卓应用没有 mount 权限，想知道 `system.img` / `vendor.img` 里是什么，只能自己解文件系统。它用 libext2fs 做这件事；这里不搬它的二进制，按同样的结构自己写了一个 Kotlin 只读实现。

- `Ext4Reader`：超级块 → 块组描述符（含 64bit）→ inode 表 → extent 树 → 目录项，按路径查 inode、读文件、列目录。字段越界一律返回 null，不猜。
- `ImageContents`：从 `system.img` 读 `build.prop`，从 `vendor.img` 数 `etc/hdfconfig/*.hcb`。
- 接入点：
  - 导入时用镜像内部 `build.prop` 判 OS（`ro.ohos.*` → OHOS，`ro.build.version.sdk` → Android），不再只看文件名与 zip 条目。
  - 导入结果的备注里写"镜像内 build.prop：机型 · API"。
  - `OhosVirt` 用 `.hcb` 数量确认 HDF：0 个就直接列为"缺 vendor 里的 HDF 配置"，读不出来就说读不出来。

## 测试

- `Ext4ReaderTest`：用 `mke2fs` 造真镜像，断言块大小、按路径读 `system/build.prop`、列根目录、`hdfconfig` 计数为 2、空镜像为 0。没有 mke2fs 的机器跳过而不是假通过。
- 全量单测与 `assembleRelease` 通过。

## 与参考包的差异（不粉饰）

参考包是"容器 + HIDL 桥"路线（andbox、guest_init、gfxstream、SELinux 策略、EROFS、payload），本应用是"QEMU + boot.img/分区"路线。两者的可复用面如下：

| 参考包能力 | 本应用状态 |
| --- | --- |
| ext4 免挂载读取 | 已实现（Kotlin，本版） |
| EROFS 读取 | 未做：需要 EROFS 解析器，下一步 |
| payload.bin / OTA 解包 | 已有（`PayloadExtractor`） |
| 16 KB page 对齐 | 已有检测（boot 头 16K 分支） |
| Magisk / recovery 刷入 | 未做：需要恢复模式与分区写入 |
| ADB 直连 | 未做：需要 adbd 与端口转发 |
| 快照 / 暂停保存现场 | 已有 QEMU 侧基础，未做 UI |
| 悬浮窗运行 | 未做 |
| HIDL 桥（相机/音频/蓝牙） | 架构不同：QEMU 里走 virtio，不能套用其 .so |
| 状态栏 / Wi-Fi 兼容 overlay | 架构不同：那是容器内系统 overlay |