# 第三方组件与许可证

本仓库同时包含应用代码和聚合的第三方运行时。两者许可证**彼此独立**：
第三方目录里的许可证不会传染到应用代码。

## QEMU（GPLv2，聚合而非衍生）

| 项 | 内容 |
| --- | --- |
| 组件 | QEMU 11.1.4（Termux 构建，未修改） |
| 许可证 | GNU GPL v2（`third_party/qemu/COPYING`） |
| 存放 | `third_party/qemu/`（二进制 + 固件 + 许可证），打包进 APK 的 `assets/qemu/` 与 `lib/<abi>/` |
| 与应用的关系 | 独立可执行文件，进程边界；应用只用命令行参数和 VNC socket 通信 |

应用代码里没有 QEMU 源码，没有 JNI，没有链接 QEMU。APK 里 QEMU 是独立的
程序与数据，和 `com.ortui.*` 的应用代码构成**聚合**（mere aggregation），
不是衍生作品，因此 GPLv2 不约束应用代码。QEMU 的 `COPYING` 与
`SOURCE-OFFER.txt` 随 APK 放在 `assets/qemu/LICENSE/`。

QEMU 自身依赖的库（glib、pixman、gnutls、nettle、gmp、zlib、libpng、
libjpeg-turbo、libc++、spice-server、pulseaudio、jack、alsa、curl、zstd、
libssh、libusb、bz2 等）都由 QEMU 的进程加载，同样与应用代码隔离。它们
各自的许可证（LGPL-2.1+、MIT、BSD、Apache-2.0 with LLVM exception 等）以
各项目上游声明为准，完整列表见 `third_party/qemu/arm64-v8a/assets/qemu/manifest.json`
和各 Termux 包的 `copyright` 元数据。

## noVNC（MPL-2.0）

| 项 | 内容 |
| --- | --- |
| 组件 | noVNC 1.7.0（`third_party/novnc`，未修改） |
| 许可证 | Mozilla Public License 2.0（`third_party/novnc/LICENSE.txt`） |
| 使用方式 | 作为静态 Web 资源在 WebView 中加载，经本地 TCP↔WebSocket 桥连接 QEMU VNC |

MPL-2.0 是文件级 copyleft：只覆盖 noVNC 自己的文件。我们没有修改它们，
应用代码也不包含 noVNC 代码，因此应用代码不受 MPL 约束。

## 应用依赖

| 组件 | 用途 | 许可证 |
| --- | --- | --- |
| COUI（io.github.itoseo:coui） | Compose UI 组件 | MPL-2.0（Maven POM 声明） |
| AndroidX（core、appcompat、activity、fragment、lifecycle、recyclerview、documentfile） | 平台支持 | Apache-2.0 |
| Material Components | View 组件 | Apache-2.0 |
| Kotlin / kotlinx-coroutines | 语言与协程 | Apache-2.0 |
| Gradle / AGP | 构建 | Apache-2.0 |
| WebView / Chromium | 系统组件，不随 APK 分发 | 系统提供 |

## 应用代码

`com.ortui.*`（`third_party/` 之外的 Kotlin、XML、脚本）是本项目自己的代码，
不是 QEMU 或 noVNC 的衍生作品，不受 GPLv2 / MPL-2.0 约束。
