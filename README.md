# ORT-UI

Android 上的系统镜像虚拟机前端：导入、识别、解包、管理各类系统镜像，并通过内置的 QEMU 运行时启动 Android / Linux / Windows 等系统，用 VNC 在应用内显示画面。

界面使用 Jetpack Compose + [COUI-Kit](https://github.com/ItosEO/COUI-Kit) 17.0.0，深色科技感主题与薄荷绿强调色。

## 截图

| 设备 | 系统库 |
| --- | --- |
| ![设备页](docs/screenshots/01-device.png) | ![系统库](docs/screenshots/02-library.png) |
| **导入** | **兼容性** |
| ![导入页](docs/screenshots/03-import.png) | ![兼容性](docs/screenshots/04-support.png) |

## 功能

- **设备**：本机 Android 版本、ABI、内存、存储、KVM 状态；QEMU 自检状态；从机型配置中选择设备档案，启动厂商风格的模拟启动日志。
- **系统库**：查看已导入镜像的类型、大小、架构、SHA-256、可启动镜像路径与机型匹配结果；启动或删除。
- **导入**：选择安装包后自动体检、验证、解包并转成可启动镜像；支持导入自己的机型配置 txt；提供手动机型验证。
- **兼容性**：支持范围、Magisk / LSPosed 说明、iOS 爱思助手指引、OpenHarmony 说明与已知限制。
- **控制台**：启动 / 停止、实时日志、复制 QEMU 命令；模拟输出与真实 QEMU 输出分开标注。
- **虚拟机画面**：QEMU 以 `-vnc 127.0.0.1:<port>` 运行，应用通过 VNC socket 显示画面（原生 RFB 客户端 → 自研 WebView RFB → noVNC 兜底，失败自动降级并显示原因）。

### 安装包识别与验证

| 类型 | 识别内容 |
| --- | --- |
| 卡刷包 zip | `META-INF/com/google/android/updater-script`、`update-binary`、`payload.bin`、`system.new.dat(.br)` + `system.transfer.list`、`system.img` / `boot.img` |
| 线刷包 | `.tgz` / `.tar` / `.tar.md5` / zip，内含 `flash-all.sh`/`bat`、`images/*.img`、`super.img`、`boot.img`、`vbmeta.img` 等 |
| A/B OTA | `payload.bin` + `payload_properties.txt`，解析 manifest 并解出分区 |
| 单文件镜像 | `.img` / `.bin` / `.qcow2` / `.iso` / `.raw` / `.vmdk` / `.vhd` / `.vhdx` / `.vdi` |
| iOS | `.ipsw`：解析固件与设备档案，给出爱思助手（i4Tools）获取/导出步骤，**不做启动/虚拟化** |
| OPPO 加密包 | `.ozip`：识别 `OPPOENCRYPT!` 头，用内置公开密钥做 AES-128-ECB 解密后继续解包；外层 zip 的逐文件加密打包会明确说明不支持 |

自动验证会读取包内 `build.prop`、`META-INF/com/android/metadata` 的 pre-build/post-build 指纹、`updater-script` 里的机型断言、线刷包 `flash-all` 内容以及文件名/大小，再与机型配置规则比对，给出「匹配到哪台机型 / 未匹配」、命中字段与缺失字段。

### 解包与镜像转换

- `payload.bin`：解析 update_engine manifest，提取 `system.img` / `vendor.img` / `boot.img` 等分区（只支持可离线还原的操作，依赖旧分区的操作会明确说明）。
- `system.new.dat(.br)` + `system.transfer.list`：重建 raw `system.img`（支持 brotli）。
- `super.img`（动态分区超级镜像，raw 或 sparse）：在应用内解析 LP metadata（geometry、分区表、extent 表、slot），把每个逻辑分区按 linear extent 导出为 raw `.img`（zero extent 填零），不需要 `lpunpack`；损坏或不支持的 metadata 会给出明确原因。
- OPPO `.ozip`：识别 `OPPOENCRYPT!` 头，尝试公开的 AES-128-ECB 密钥，解密出 zip / boot / vbmeta 等镜像后继续常规解包；密钥不匹配或版本不支持时会明确报错，不会伪造成功。
- Android sparse 镜像自动转 raw；识别 ext4（`0xEF53`）、f2fs、Android boot（`ANDROID!`）。
- 解包结果写入应用私有目录 `library/<id>/unpacked/`，库条目记录可启动镜像。
- `qcow2` 只在设备存在 `qemu-img` 时转换；没有则保留原文件（QEMU 原生支持 qcow2）。不会伪造 qcow2。

## 机型配置

权威配置在公开仓库（App 启动时实时拉取）：

- GitHub：<https://github.com/LinLin850318/ort-ui-config>
- Gitee 镜像：<https://gitee.com/Xie-2010/ort-ui-config>

拉取顺序：**GitHub raw → Gitee raw → 本地 ETag 缓存 → APK 内置 assets 快照**。界面显示当前来源与更新时间，并提供「立即刷新」。离线或拉取失败不会影响使用；单个文件失败不影响其它文件。

格式为 ini 风格 UTF-8 文本（`[device]` 分段、`key=value`、`#` 注释、`*` 通配符），详见 [config/README.txt](config/README.txt)。仓库内 `config/` 是构建时打进 APK 的内置快照；用户也可以在导入页选择自己的 txt，追加或覆盖到应用私有目录。

当前内置配置覆盖：小米/红米、OPPO/一加/真我、开源鸿蒙 OpenHarmony 的示例设备。数据来源与检索日期写在各文件头部注释中。

## 支持范围与限制

- 最低 **Android 12（API 31）**；APK `targetSdk 37`（Android 17），arm64-v8a。
- 可运行：Linux、Windows（实验性）、Android 镜像（完整可引导的 AOSP / GSI / LineageOS）、完整磁盘镜像。
- 厂商 ROM：卡刷包 / 线刷包可以识别、验证和解包；能否真正启动取决于镜像、内核、设备与 QEMU 支持。
- **Windows：纯 TCG 软件模拟，速度很慢**，仅作体验；不内置微软镜像，请自备 Windows ISO（`.iso`）。VHD/VHDX 会先转成 qcow2。
- **16 KB page size**：内置 QEMU 运行时的全部 ELF 均按 16 KB 对齐，运行时也会检测设备页大小；详见 [docs/16kb-page-size.md](docs/16kb-page-size.md)。
- **iOS：只做 IPSW 解析与设备档案，不启动、不做虚拟化**。`.ipsw` 的获取/导出用爱思助手（i4Tools）。
- **OpenHarmony**：支持开源鸿蒙标准系统镜像（`.img` / `.bin`），如 RK3568 / DAYU200 开发板镜像；这是 OpenHarmony，不是华为手机上的鸿蒙系统。
- OPPO `.ozip`：支持 `OPPOENCRYPT!` 单文件格式（用公开密钥解密）；外层 zip、逐文件加密的打包方式不支持。`super.img` 会在应用内解析并拆分，不需要 `lpunpack`。
- 虚拟机内是完整系统镜像，不是直接安装手机 APK。

## 构建

环境：JDK 17、Android SDK `platforms;android-37.1`、`build-tools;37.0.0`。

```bash
# 单元测试（JVM）
./gradlew :app:test

# 签名 release APK（arm64-v8a，内含 QEMU 运行时）
./gradlew :app:assembleRelease
```

签名使用仓库根目录的 `MoYun.jks`（口令在 `app/build.gradle.kts` 的 signingConfig 中）。CI 在 GitHub Actions 的 `ubuntu-latest` 上安装 SDK 37.1 后构建，产物名 `ort-ui-apk`；`Android QEMU APK` 工作流另外验证 APK 内的 QEMU 二进制、固件与许可证。

QEMU 运行时说明见 [docs/qemu-integration.md](docs/qemu-integration.md)、[docs/build-locally.md](docs/build-locally.md)、[third_party/qemu/README.md](third_party/qemu/README.md)；Windows / PC 系统见 [docs/windows-pc.md](docs/windows-pc.md)，16 KB 页见 [docs/16kb-page-size.md](docs/16kb-page-size.md)。

## 下载

- GitHub Releases：<https://github.com/LinLin850318/ort-ui/releases>
- Gitee 发行版：<https://gitee.com/Xie-2010/ort-ui/releases>

## Magisk / LSPosed

建议使用已预置 Magisk（root）与 LSPosed（LSP）的原生 Android 镜像，或在可写系统中自行刷入。模拟启动日志会展示 Magisk overlay 挂载与 LSPosed hook 阶段，但那只是模拟输出，不会让应用真的获得 root。

## 许可与第三方

- 应用代码：见仓库作者声明。应用只通过命令行与 VNC socket 使用 QEMU，不链接、不加载 QEMU 代码。
- QEMU：GNU GPL v2，作为独立可执行文件聚合分发。QEMU 11.1.4 源码：<https://download.qemu.org/qemu-11.1.4.tar.xz>（Git：<https://gitlab.com/qemu-project/qemu>）。许可证与书面提供说明见 `third_party/qemu/COPYING`、`third_party/qemu/SOURCE-OFFER.txt`，完整第三方清单见 [docs/licensing.md](docs/licensing.md)。
- noVNC：MPL-2.0，见 `third_party/novnc/LICENSE.txt`。
- COUI-Kit：MPL-2.0。
- Apache Commons Compress：Apache-2.0；Brotli dec：MIT；XZ for Java：公有领域。
