# 许可证说明

## 本项目自有代码：AGPL-3.0 / GPL-3.0 / LGPL-3.0 三协议

ORT-UI 自有代码（`native/`、`app/src/main/java/com/ortui/` 等）按组件性质分三档授权，
各源文件首行的 `SPDX-License-Identifier` 标识为准，许可全文见仓库根目录：

| 许可证 | 全文文件 | 适用范围 | SPDX |
| --- | --- | --- | --- |
| GNU AGPL v3.0 或更新 | `LICENSE` | 应用本体：Android 客户端（Kotlin/Compose，`app/src/main/java/com/ortui/`） | `AGPL-3.0-or-later` |
| GNU GPL v3.0 或更新 | `LICENSE.GPL-3.0` | 客机/宿主侧独立程序与守护进程（`native/andbox/`、`native/guest/`、`native/gfx/` 下的可执行工具如 `sentry`、`selabel`、`ldcfg`、`gfxstreamd`、`mocomp`、`gapp`、`andbox_init` 等） | `GPL-3.0-or-later` |
| GNU LGPL v3.0 或更新 | `LICENSE.LGPL-3.0` | 供客机应用/进程动态链接的库（`libEGL.so`、`libGLESv2.so`、`libgfxenc.so`、`gralloc.ortui.so`、`hwcomposer.ortui.so`、`libbinder_broker.so`、`libcomposer.so`，对应源码 `native/gfx/{egl_soft,gles2_soft,gfxenc}.c`、`native/hal/{gralloc_ortui,hwcomposer_ortui,binder_broker,sf_bridge}.c`） | `LGPL-3.0-or-later` |

三份许可证互相兼容（AGPLv3 §13 允许与 GPLv3 组合，LGPLv3 为 GPLv3 的附加许可），
分发时请保留 `LICENSE`、`LICENSE.GPL-3.0`、`LICENSE.LGPL-3.0`、`NOTICE.md` 与本文件。
按 AGPLv3 要求，通过网络向他人提供修改版应用服务时，须向其提供对应源码。

公开代码托管：https://github.com/LinLin850318/ort-ui

### 密钥与本地配置

仓库不含签名密钥、口令或第三方平台写操作令牌：`MoYun.jks`、`local.properties`
已加入 `.gitignore`；签名口令与 `MARKET_TOKEN` 由本地 `local.properties` 或环境变量注入
`BuildConfig`，公开源码中令牌为空，市场管理写操作自动不可用。

---

## 第三方组件（各自许可证独立于本项目）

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

`libqemu-system-*.so` / `libqemu-img.so` 只是 Termux 的 QEMU 可执行文件改名
（Android 要求可执行文件位于 native library 目录且名为 `lib*.so`），内容未修改。

## QEMU 依赖的共享库（全部只在 QEMU 进程内加载）

这些库由 QEMU 自己的动态链接器加载，应用进程从不加载它们，所以**都不影响
应用代码**。许可证以 Termux 包的 `copyright` 元数据和各上游项目声明为准；
下表是主要项目，完整文件清单见
`third_party/qemu/arm64-v8a/assets/qemu/manifest.json`。

| 库文件 | 项目 | 许可证（上游声明） | 影响应用代码 |
| --- | --- | --- | --- |
| libglib-2.0 / libgio-2.0 / libgobject-2.0 / libgmodule-2.0 | GLib | LGPL-2.1-or-later | 否 |
| libpixman-1 | Pixman | MIT | 否 |
| libgnutls | GnuTLS | LGPL-2.1-or-later | 否 |
| libnettle / libhogweed | Nettle | LGPL-3.0-or-later（旧版 GPL-2.0+） | 否 |
| libgmp | GMP | LGPL-3.0-or-later 或 GPL-2.0 | 否 |
| libz | zlib | Zlib | 否 |
| libzstd | Zstandard | BSD-3-Clause 或 GPL-2.0 | 否 |
| libpng16 | libpng | libpng-2.0 | 否 |
| libjpeg | libjpeg-turbo | IJG / BSD-3-Clause | 否 |
| liblzo2 | LZO | GPL-2.0-or-later | 否 |
| libspice-server | SPICE | LGPL-2.1-or-later | 否 |
| libasound | ALSA lib | LGPL-2.1-or-later | 否 |
| libpulse / libpulsecommon | PulseAudio | LGPL-2.1-or-later | 否 |
| libjack | JACK | LGPL-2.1-or-later | 否 |
| libcurl | curl | curl license（MIT 类） | 否 |
| libssh | libssh | LGPL-2.1-or-later | 否 |
| libbz2 | bzip2 | bzip2-1.0.6（BSD 类） | 否 |
| libusb-1.0 | libusb | LGPL-2.1-or-later | 否 |
| libusbredirparser | usbredir | LGPL-2.1-or-later | 否 |
| libc++_shared | LLVM libc++ | Apache-2.0 WITH LLVM-exception | 否 |
| libiconv | GNU libiconv | LGPL-2.1-or-later | 否 |
| libncursesw | ncurses | MIT 类（X11） | 否 |
| libfdt | libfdt (dtc) | BSD-2-Clause 或 GPL-2.0 | 否 |
| libdw / libelf | elfutils | GPL-2.0-or-later 带例外 / LGPL（见上游） | 否 |
| libcrypto / libssl | OpenSSL | Apache-2.0 | 否 |
| libdb-18.1 | Berkeley DB | Sleepycat | 否 |
| libdbus-1 | D-Bus | AFL-2.1 或 GPL-2.0（见上游） | 否 |
| libffi | libffi | MIT | 否 |
| libgstreamer / libgst* | GStreamer | LGPL-2.0-or-later | 否 |
| liborc-0.4 | Orc | BSD-3-Clause | 否 |
| libFLAC | FLAC | BSD-3-Clause | 否 |
| libogg / libvorbis / libvorbisenc | Xiph | BSD-3-Clause | 否 |
| libopus | Opus | BSD-3-Clause | 否 |
| libmpg123 | mpg123 | LGPL-2.1-or-later | 否 |
| libmp3lame | LAME | LGPL-2.0-or-later | 否 |
| libsamplerate | libsamplerate | BSD-2-Clause | 否 |
| libsndfile | libsndfile | LGPL-2.1-or-later | 否 |
| libslirp | libslirp | BSD-3-Clause | 否 |
| libpcre2-8 | PCRE2 | BSD-3-Clause | 否 |
| libp11-kit | p11-kit | BSD-3-Clause | 否 |
| libtasn1 | libtasn1 | LGPL-2.1-or-later | 否 |
| libidn2 | libidn2 | LGPL-3.0-or-later | 否 |
| libunistring | libunistring | LGPL-3.0-or-later | 否 |
| libnghttp2 / libnghttp3 / libngtcp2* | nghttp2/3, ngtcp2 | MIT | 否 |
| libsasl2 | Cyrus SASL | BSD 类 | 否 |
| liblz4 | lz4 | BSD-2-Clause | 否 |
| liblzma | xz | 0BSD / public domain | 否 |
| libandroid-support / -shmem / -execinfo / -sysv-semaphore, libargp | Termux 支持库 | Apache-2.0 / LGPL（见上游） | 否 |

## noVNC（MPL-2.0）

| 项 | 内容 |
| --- | --- |
| 组件 | noVNC 1.7.0（`third_party/novnc`，未修改） |
| 许可证 | Mozilla Public License 2.0（`third_party/novnc/LICENSE.txt`） |
| 使用方式 | 作为静态 Web 资源在 WebView 中加载，经本地 TCP↔WebSocket 桥连接 QEMU VNC |

MPL-2.0 是文件级 copyleft：只覆盖 noVNC 自己的文件。我们没有修改它们，
应用代码也不包含 noVNC 代码，因此应用代码不受 MPL 约束。

## OZIP 解密（算法与密钥参考）

| 项 | 内容 |
| --- | --- |
| 参考实现 | <https://github.com/bkerler/oppo_ozip_decrypt>（B. Kerler，MIT）与公开的 OZIP 格式说明 |
| 使用方式 | 在 Kotlin 中实现同样的 AES-128-ECB 块解密，并收录公开的候选密钥用于试解 |
| 影响应用代码 | 否：没有拷贝其代码，只使用了公开的格式知识与密钥常量；应用代码仍为 `com.ortui.*` 自己的实现 |

## 应用依赖

| 组件 | 用途 | 许可证 |
| --- | --- | --- |
| COUI（io.github.itoseo:coui） | Compose UI 组件 | MPL-2.0（Maven POM 声明） |
| AndroidX（core、activity-compose） | 平台支持 | Apache-2.0 |
| Kotlin / kotlinx-coroutines | 语言与协程 | Apache-2.0 |
| commons-compress / brotli / xz | 解包 | Apache-2.0 / BSD 类 / 0BSD-Public Domain |
| Gradle / AGP | 构建 | Apache-2.0 |
| WebView / Chromium | 系统组件，不随 APK 分发 | 系统提供 |

## 应用代码

`com.ortui.*`（`third_party/` 之外的 Kotlin、XML、脚本）是本项目自己的代码，
不是 QEMU 或 noVNC 的衍生作品，不受 GPLv2 / MPL-2.0 约束。
