# YouGuest

Android 上的 **Linux 用户空间**：同构 arm64，本机 CPU 直接执行，没有指令翻译、没有虚拟显卡、没有开机自检。

不是虚拟机。`arm64` 的手机跑 `arm64` 的 rootfs，PRoot 只把 `/usr/...` 这类路径重映射到应用私有目录，内核照常调度本机指令——所以点一下就是提示符，`apk add`、`gcc`、`python3`、`nginx` 都是原生速度。

界面：Jetpack Compose + [COUI-Kit](https://github.com/ItosEO/COUI-Kit) 17.0.0，深色科技感主题 + 薄荷绿强调色。五个页签：**桌面 / 终端 / 系统 / 宿主 / 兼容**。

桌面不是画面转发，是**自己写的一整套显示链路**：客机里 Xvfb 出画面 → x11vnc 按 `copyrect/hextile/raw` 编码 → 应用里自研 RFB 客户端解成 Bitmap 直接画 → 手指与键盘按同一协议回送。没有 QEMU、没有 noVNC、没有 WebView 壳。

## 为什么不用 QEMU

手机没有 KVM，QEMU 只能走 TCG：每条客机指令先翻译成宿主指令（几十倍开销），画面还要经 VNC 编码再解回来，中间任一环出问题就是黑屏，或卡在某个百分比。这条路在 Android 上能跑通，但"能跑"和"好用"是两件事。

换掉整条执行层之后，剩下的只有三样东西：一个静态 PRoot、一套 Alpine rootfs、一条常驻 shell。

## 架构

| 层 | 实现 | 说明 |
| --- | --- | --- |
| 执行 | `jniLibs/arm64-v8a/libproot.so` | PRoot 5.5.0 静态 aarch64，1.0 MB，随包分发 |
| 根文件系统 | `assets/native/alpine-minirootfs.tgz` | Alpine 3.20.3 minirootfs，3.9 MB，首次安装时解包 |
| 解包 | `native/TarExtractor` | 自写 ustar / GNU 长名解析 + GZIP；符号链接真建（`/bin/sh → busybox` 必须）、权限位照搬、硬链接延后补 |
| 运行时 | `native/ProotRuntime` | `-r root -0 --link2symlink -b /dev -b /proc -b /sys -w /root`，`PROOT_NO_SECCOMP=1` 防国产内核 SIGSYS |
| 会话 | `native/ShellSession` | 常驻 `/bin/sh`，每条命令后回传退出码与 cwd，输出按行着色 |
| 保活 | `native/GuestSessionService` | specialUse 前台服务 + `PARTIAL_WAKE_LOCK`，切走不被系统冻住 |
| 宿主直通 | `host/HostBridge` | 本地 HTTP（只监听 `127.0.0.1`），客机里 `yg` 或 `curl` 直接读电量、定位、传感器、剪贴板、装了什么应用、调音量、发通知、震动、开网址 |
| 画面 | `native/RfbClient` | 自研 RFB 3.8 客户端：None 认证、32bpp ARGB、Raw/Hextile/CopyRect/DesktopSize、双向剪贴板、指针与键盘注入 |
| 桌面 | `native/GuestScripts` → 客机 `/usr/local/bin/yg-desktop` | `install [light\|full]` 装 Xvfb + x11vnc + 窗口管理器；`start 1280x720` 起桌面；`status` 看进程 |

客机与 App 共用同一网络栈，所以 `127.0.0.1:7801` 在两边是同一个地方——不需要网关地址、不需要 9p、不需要装驱动。

## 宿主能给的

`/v1/host`、`/v1/battery`、`/v1/network`、`/v1/sensors`、`/v1/location`、`/v1/permissions`、`/v1/mapping`、`/v1/clipboard`、`/v1/notify`、`/v1/files`、`/v1/file`。每条都要带 `?token=`，token 每次启动重新生成，显示在"宿主"页。

客机里预装了 `yg`，不用记 token：

```sh
yg battery                 # 电量
yg clip 你好               # 写进手机剪贴板
yg notify 构建完成 用时 3 分钟
yg open https://example.com   # 用手机浏览器打开
yg ls inbox                # 看互传目录
yg put ./a.txt inbox/      # 把文件放进手机
```

也可以直接 curl：

```sh
curl 'http://127.0.0.1:7801/v1/battery?token=<token>'
curl -X POST -d 'text=hi' 'http://127.0.0.1:7801/v1/clipboard?token=<token>'
curl -T ./a.txt 'http://127.0.0.1:7801/v1/file?path=inbox/a.txt&token=<token>'
```

共享目录 `files/share` 用 `-b` 绑到客机 `/mnt/share`，直接 `ls /mnt/share`。

## 边界

- 只跑 **arm64 Linux**。x86 的 Windows 整机需要另一条路（box64 + Wine 跑单个应用），不属于这一版。
- 图形桌面靠客机里的 Xvfb + x11vnc（在「桌面」页一键装，装在客机内部，不进 APK）。
- 进程与网络和 App 共享、文件系统视图隔离——这是 PRoot 的语义，不是容器级隔离。

## 构建

```sh
./gradlew :app:assembleRelease
```

需要 JDK 17+、Android SDK（compileSdk 37 / minSdk 31）。签名口令从 `local.properties` 读，仓库不含密钥。

## 许可

- 应用本体：**AGPL-3.0-or-later**（`LICENSE`）
- PRoot：**GPL-2.0-or-later**（静态构建源码 <https://github.com/ysdragon/proot-static>，上游 <https://proot.gitlab.io/proot/>）
- Alpine Linux 及其软件包：各自许可，镜像内 `/usr/share/licenses`
- 第三方组件与来源披露：`NOTICE.md`

公开仓库：<https://github.com/LinLin850318/ort-ui> ｜ <https://gitee.com/Xie-2010/ort-ui>
