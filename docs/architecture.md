# 执行层：PRoot 原生用户空间

## 为什么不虚拟化

虚拟化的前提是能把客机指令高效翻译成宿主指令。手机上：

- 没有 KVM（非 root 拿不到 `/dev/kvm`），QEMU 只能 TCG；
- TCG 每执行一条客机指令要经过译码 → 中间码 → 宿主码，实测几十倍开销；
- 画面还得从虚拟显卡读出来、编码、经 VNC 传到界面再解码。

三层叠加的结果就是"开机几分钟""卡在 22%""黑屏"。这不是调参能解决的，是路线本身的问题。

## 现在的做法

客机与宿主**同为 arm64**，于是不需要翻译：

```
App 进程
 └─ PRoot（ptrace 拦截路径类 syscall）
     ├─ /usr/bin/apk → filesDir/guest/alpine/usr/bin/apk
     ├─ execve 时把 ELF 装进内存（不经内核 exec，所以 rootfs 内无需可执行权限）
     └─ 指令由本机 CPU 直接执行
```

PRoot 只做三件事：把 rootfs 内的绝对路径重定向到应用私有目录、伪造 `root` 身份、绑定 `/dev` `/proc` `/sys`。没有指令翻译、没有虚拟硬件、没有 VNC。

## 关键约束与对策

| 约束 | 对策 |
| --- | --- |
| Android 10+ 禁止在 app 数据目录 exec | PRoot 放在 `jniLibs`，安装后位于 `nativeLibraryDir`（`libproot.so`），可 exec |
| 部分 ROM 的 seccomp 让 PRoot 加速路径报 SIGSYS | `PROOT_NO_SECCOMP=1` |
| rootfs 里大量符号链接（`/bin/sh → busybox`） | `TarExtractor` 用 `Os.symlink` 真建；硬链接目标可能后到，先记下来解完补 |
| 权限位（`/bin/busybox` 必须 0755） | 解包时照搬 tar 头里的 mode，`Os.chmod` |
| 宿主桥只在 loopback 监听 | 客机与 App 同网络栈，客机里 `127.0.0.1` 就是它 |
| 后台被冻 | `GuestSessionService`（specialUse 前台服务）+ `PARTIAL_WAKE_LOCK` |

## 数据布局

```
filesDir/
├── guest/
│   ├── index.json          已安装 rootfs 索引
│   └── alpine/             一套 rootfs（Alpine 3.20.3）
├── bridge/inbox|outbox     与客机互传文件
└── share/                  绑定到客机 /mnt/share
```

## 自检

"兼容"页给出的是实测结果，不是声明：PRoot 是否存在、能否执行、`--version` 输出、跑 `uname -m` 是否通过、`/etc/resolv.conf` 内容、各目录占用。

## 已知限制

- 只支持 arm64 Linux 用户空间；x86 Windows 需要 box64 + Wine，另一条路线，未实现。
- 无图形桌面；需要的话在客机里自己装 X server 与 VNC。
- 进程与网络和 App 共享，隔离强度低于容器。

## 图形：为什么不是转发别人的画面

- **不做 WebView + noVNC**：noVNC 是 MPL-2.0 的整包前端，且要经浏览器引擎渲染，输入延迟与键盘处理都不受控。
- **不做 X 服务器内置**：在 Kotlin 里实现 X11 协议服务端是另一个量级的工程，收益不明显。
- **实际做法**：客机内 `Xvfb` 提供 X 服务器、`x11vnc` 把帧缓冲编码成 RFB，应用里是**自己写的 RFB 客户端**（`native/RfbClient.kt`）。

客户端只做必须的部分：

| 环节 | 实现 |
| --- | --- |
| 握手 | RFB 3.8，安全类型 None（x11vnc 以 `-nopw` 只听 loopback）；SecurityResult 用 1.5 秒超时探测，兼容不回该消息的服务端 |
| 像素格式 | 请求 32bpp / depth 24 / 小端 / R=16,G=8,B=0 → 直接落进 `ARGB_8888`，不做逐像素转换 |
| 编码 | Raw、Hextile（16×16 + 背景/前景 + 子矩形）、CopyRect、DesktopSize；服务端被 `-encodings copyrect,hextile,raw` 约束，不会发来没实现的东西 |
| 绘制 | IntArray 帧缓冲 → 脏矩形 `Bitmap.setPixels` → Compose `drawImage`，等比适配屏幕 |
| 输入 | PointerEvent（含滚轮 button 4/5）、KeyEvent（Android 键值 → X keysym）、ClientCutText 双向剪贴板 |

## 客机内部件（不进 APK）

「桌面」页的一键安装会在客机里执行 `yg-desktop install`，用 `apk` 装 `xorg-server-xvfb`、`x11vnc`、`xterm`、以及窗口管理器（IceWM 轻量 / Xfce4 全套，失败自动降级 fluxbox → jwm → 只有 xterm）。这些是客机里的软件，许可各自独立（x11vnc GPL-2.0、X.Org MIT、IceWM LGPL、Xfce GPL/LGPL），不随 APK 分发。
