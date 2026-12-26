# YouGuest

Android 上的 **PC 用户空间**：一部 arm64 手机里跑一套完整的 **x86_64 Ubuntu 24.04 桌面**，离线、随包装好、点一下就开机。

不是虚拟机，没有 KVM，也没有把整个 QEMU 塞进来。执行层只有两个静态二进制：`libproot.so`（路径重映射）
和 `libbox64.so`（x86_64 → arm64 动态重编译）。PRoot 把客机的 `/usr`、`/etc` 折进应用私有目录，
Box64 用**自己的加载器 mmap** 把客机里的 x86_64 程序读进来翻译执行——全程不需要 `execve` 一个
x86 文件，也就绕开了 Android 对应用目录执行的拦截。

界面：Jetpack Compose + Material 3，深色科技感 + 薄荷绿强调色，底栏是液态玻璃胶囊（MoYun 工具箱同款）。
五个页签：**系统 / 应用 / 桌面 / 终端 / 设置**。

桌面不是画面转发，是**自己写的一整套显示链路**：客机里 Xvfb 出画面 → x11vnc 按 `zrle/hextile/copyrect/raw`
编码 → 应用里自研 RFB 客户端解成 Bitmap 直接画 → 手指与键盘按同一协议回送。没有 QEMU、没有 noVNC、没有 WebView 壳。

## 为什么客机从 arm64 换成了 x86_64

原本的设计是"同构最省"：arm64 手机跑 arm64 rootfs，本机 CPU 直接执行，零翻译。理论上更快，
在这台机器上（Android 17 / 内核 6.1.157）却是**零可用**。真机自检给出的原文是：

```
/data/user/0/com.ortui.vm/files/yg/busybox        → exit=159   ← 128+31，SIGSYS
/data/app/~~dVoJ.../lib/arm64/libygsh.so          → exit=127 · applet not found
```

第一行是判决书：`exit=159` 不是"没有执行权限"（那是 13），而是进程**刚起来就被 seccomp 打死**。
targetSdk 降到 28 的兼容域在这台机器上已经不生效，任何从应用私有目录 `execve` 的客机程序都这样死，
换权限、换路径、换解包器都救不回来。第二行反而给出了出口：`applet not found` 是 busybox **自己在说话**
——它跑起来了，只是 `argv[0]` 叫 `libygsh.so`，说明 **`/data/app/.../lib/arm64/` 下的执行是允许的**。

PRoot 和 Box64 正好都住在那里。所以客机换成 x86_64 + Box64：翻译的代价换来一条真能起机的路。
代价也写在明处：x86 程序要过一层 JIT，比原生慢一截；换来的是"点一下真能看到桌面"。

## 架构

| 层 | 实现 | 说明 |
| --- | --- | --- |
| 路径重映射 | `jniLibs/arm64-v8a/libproot.so` | PRoot 5.1.107-youguest 静态 aarch64，728 KB；住 `lib/` 目录，exec 不被拦 |
| 指令转换 | `jniLibs/arm64-v8a/libbox64.so` | Box64 静态 aarch64，22.5 MB；`proot -q` 前缀到每次 exec，自带 x86_64 加载器 |
| 根文件系统 | `assets/native/alpine-minirootfs.tgz`（文件名沿用，内容为 Ubuntu 24.04 amd64 桌面） | 内置 88 MB gz / 解开 235 MB：Xvfb + x11vnc + IceWM + xterm + DejaVu 字体 + ca-certificates，**离线可开机** |
| 其他发行版 | `native/RootfsStore` | Debian / Kali / Fedora / openSUSE / Rocky / Arch / 国产发行版，在线装、事务式 |
| 解包 | `native/TarExtractor` | 自写 ustar / GNU 长名解析 + GZIP；符号链接真建、权限位照搬、硬链接延后补 |
| 运行时 | `native/ProotRuntime` | `-r root -0 --link2symlink -b /dev -b /proc -b /sys -w /root`，`PROOT_NO_SECCOMP=1` |
| 会话 | `native/ShellSession` | 常驻 shell：有引擎时用**客机自己的** `/bin/sh`，无引擎时才用内置 arm64 busybox |
| 保活 | `native/GuestSessionService` | specialUse 前台服务 + `PARTIAL_WAKE_LOCK`，切走不被系统冻住 |
| 宿主直通 | `host/HostBridge` | 本地 HTTP（只监听 `127.0.0.1`），客机里 `yg` 或 `curl` 直接读电量、定位、传感器、剪贴板、装了什么应用、调音量、发通知、震动、开网址 |
| 画面 | `native/RfbClient` | 自研 RFB 3.8 客户端：None 认证、32bpp ARGB、**ZRLE**/Hextile/Raw/CopyRect/DesktopSize、双向剪贴板、指针与键盘注入 |
| 桌面 | `native/GuestScripts` → 客机 `/usr/local/bin/yg-desktop` | `install` 先查图形栈是否已在（内置版直接跳过下载），`start <分辨率> <dpi>` 起桌面，`restart`/`status`/`logs` |
| 安装 | `native/RootfsStore` | 事务式：解到 `.staging-*`，验过 `/bin/sh` 才原子换上；失败只删半成品，原系统不动 |
| 体检 | `native/GuestDiagnostics` | 进客机跑一条脚本，逐项真值（指令集、/tmp 可写、包管理器、软件源、DNS、桥往返、桌面三件套）并给修复动作 |
| 日志 | `data/CrashGuard` | 未捕获异常落盘；事件日志；一键导出到系统「下载」目录 |

客机与 App 共用同一网络栈，所以 `127.0.0.1:7801` 在两边是同一个地方——不需要网关地址、不需要 9p、不需要装驱动。

## 宿主能给的

`/v1/health`（客机里的 `yg ping` 打这个，回 JSON 就说明整条链路通了）、`/v1/host`、`/v1/battery`、
`/v1/network`、`/v1/sensors`、`/v1/location`、`/v1/permissions`、`/v1/mapping`、`/v1/clipboard`、
`/v1/notify`、`/v1/files`、`/v1/file`。每条都要带 `?token=`，token 每次启动重新生成，显示在「宿主」页。

客机里预装了 `yg`，不用记 token：

```sh
yg battery                    # 电量
yg clip 你好                  # 写进手机剪贴板
yg notify 构建完成 用时 3 分钟
yg open https://example.com    # 用手机浏览器打开
yg ls inbox                   # 看互传目录
yg put ./a.txt inbox/         # 把文件放进手机
```

共享目录 `files/share` 用 `-b` 绑到客机 `/mnt/share`，直接 `ls /mnt/share`。

## 边界

- 真机验证的只有一台：Android 17 / 内核 6.1.157 / arm64。别的机型上 seccomp 策略可能更松，arm64 客机
  或许能直接跑，但代码里不再为此冒险——一律走引擎路线。
- x86_64 桌面是**翻译执行**。能开机、能开窗、能操作，但不要拿它跑编译或视频，那是另一个量级。
- 内置的是 Ubuntu 24.04 amd64 **桌面最小集**（Xvfb + x11vnc + IceWM + xterm），不是 GNOME。
- 进程与网络和 App 共享、文件系统视图隔离——这是 PRoot 的语义，不是容器级隔离。
- Windows 10/11 整机不在这一版：那是 QEMU 整机虚拟化，用户已明确不要。Windows 应用走 Wine 前缀（`兼容` 链路）。

## 构建

```sh
./gradlew :app:assembleRelease --offline -g /path/to/gradle-home
```

需要 JDK 17+、Android SDK（compileSdk 37 / minSdk 28 / targetSdk 28）。签名口令从 `local.properties` 读，仓库不含密钥。

## 许可

- 应用本体：**AGPL-3.0-or-later**（`LICENSE`）
- PRoot：**GPL-2.0-or-later**（静态构建源码 <https://github.com/ysdragon/proot-static>，上游 <https://proot.gitlab.io/proot/>）
- Box64：**MIT**（<https://github.com/ptitSeb/box64>）
- Ubuntu 24.04 及其软件包：各自许可，镜像内 `/usr/share/doc/*/copyright`
- 第三方组件与来源披露：`NOTICE.md`

公开仓库：<https://github.com/LinLin850318/ort-ui> ｜ <https://gitee.com/Xie-2010/ort-ui>
更新服务：<https://github.com/LinLin850318/youguest-release> ｜ <https://gitee.com/Xie-2010/MoYun-UpdateService>

## vc164–vc173：从"装得上"到"第一次真能起客机"

这一段是整个项目的分水岭，写清楚它值得占一节。

**vc164**：客机里 `yg` 工具把包管理器写死成 `apk`，在 Ubuntu/Debian/Fedora 上一律报"装不上 curl，检查网络"。
加 `pkg_install_quiet()` 按 `apk / apt-get / pacman / dnf / zypper` 分派，`yg turbo` 同步。

**vc165**：「宿主」页与真机对齐，多发行版安装、桌面三件套、桥往返全部在真机走通一遍。

**vc166–vc171：连续四版在同一个假设上打转。**
假设是"targetSdk 29+ 禁止 exec 应用 home 目录，降到 28 就好"。于是：targetSdk 37 → 28；
内置静态 busybox 真写进 rootfs 再复制到 `files/yg/busybox`；加宿主侧 exec 自测；甚至把自测原文
直接显示在首页红条上。四版都装上了，四版都起不了客机。

**vc171 的首页红条给了判决书**（原文见上一节）：`exit=159 = SIGSYS`。私有目录这条路是内核层面封死的，
不是权限位问题——`canExecute()` 返回 true 也没用，SELinux/seccomp 拦掉时它照样说是。

**vc172：换架构。** 客机改成 x86_64 Ubuntu 24.04 + Box64，内置 88 MB 桌面 rootfs（解开 235 MB）。
Box64 用 mmap 读客机的 x86_64 程序，不需要 execve 私有目录任何文件。这套镜像在本机 x86 proot 里
实跑过：`Xvfb :7` + `icewm-session` + `x11vnc -rfbport 5907`，宿主侧探测 5907 OPEN。

**vc173：修掉换架构后必然踩的两个坑。**
一是 `shellArgv()` 还在返回 arm64 的 `/ygsh/busybox`，而 Box64 只认 x86_64 ELF，把 arm64 busybox
喂给它只会 `not an x86 binary`；改为有引擎时一律用客机自己的 `/bin/sh`。
二是首页红条在"arm64 死、x86 活"的情况下仍然报红；改为只要 APK 带 `libbox64.so` 就不报，
红条只在两条路都没了时出现。

## 0.0.1 (vc140) 这一轮修了什么

这一版不是加功能，是把"能不能稳定跑起来"这条线一个环一个环按死。

**执行层**
- `PROOT_TMP_DIR` 指到应用缓存目录。Android 上没有可写的 `/tmp`，PRoot 默认往那儿落临时文件，落不下去就静默退出——这是"一启动就没了、没有任何输出"的真正原因。
- `--kernel-release=6.8.0-youguest`：客机里 `uname -r` 不再露出 Android 的 5.x，少一堆没必要的兼容分支。
- 额外绑 `/dev/shm`，`/tmp` 与 `/tmp/.X11-unix` 由安装器直接建成 1777。
- 退出时清残留：按 `/proc/*/cmdline` 找还指着这套 rootfs 的进程，逐个送 SIGKILL，换系统不会再抢目录。

**安装层**
- 事务式安装：`.staging-*` → 校验 `/bin/sh`、`/etc`、文件数 → 原子改名；失败只删半成品。原来的系统一个字节都不动。
- 装之前查剩余空间，不够就直接说"还差多少 MB"，不装到一半炸。
- 索引文件保留，目录被删掉的条目自动剔除；上次崩在半路的 staging/trash 一小时后自动清。

**诊断层**
- 「兼容」页不再是一堆"应该没问题"，而是 16 项真值：aarch64、`/tmp` 可写、apk、DNS、apk 源、yg、宿主桥 HTTP 往返、Xvfb/x11vnc/WM、剩余空间。每项失败都给下一步动作。
- 崩溃与事件日志落盘，可一键导出到系统「下载/YouGuest/」。

**画面层（自研 RFB 客户端）**
- 修 `SetColourMapEntries` 少读 5 字节导致的整条流错位（表现为花屏后断线）。
- 修 `ServerCutText` 异常长度不读数据导致的错位。
- 矩形越界（改窗口尺寸的瞬间）不再崩，改为把数据读掉并丢弃。
- 滚轮方向按 RFB 语义纠正（mask 8 上滚 / 16 下滚）。
- 掉线自动重连两次；工具条加「状态」「日志」「重连」「全屏」；桌面在跑时屏幕常亮。
- 用户主动断开后不会被"贴心"地自动连回去（自动连接只做一次）。

**包名核对**
Xvfb 在 Alpine v3.20 aarch64 的真实包名是 `xvfb`（community，725 KB，xorg-server 源），不是 `xorg-server-xvfb`；字体是 `font-dejavu`、`font-wqy-zenhei`（9 MB）、`font-noto-cjk`（75 MB，仅全套模式）。脚本按真实索引改过，装桌面不再赌运气。

**宿主桥**
- 新增 `/v1/health`；`yg ping` 一条命令判断"客机 → 桥"通不通。
- 桥写入 `/etc/youguest.env` 的时机修了两处：reload 前后各写一次，启动即可用。

**保活**
- Android 14 起 `startForeground` 必须显式给类型，specialUse 已显式传入，否则直接抛。
- 会话结束时前台服务自动收掉；通知不会赖着不走。
- 「兼容」页加了"允许发通知""移出省电限制"两个直达入口。


## 0.0.1 (vc141) 这一轮：把"稳定能跑"抬到"用起来像台电脑"

**画面：换成 ZRLE**
- RFB 客户端实现 ZRLE（zlib + 64×64 tile 的四种编码：raw / solid / packed palette / plain RLE）。
- zlib 流按 RFC 6143 在整条连接上连续，所以 inflater 复用；碰上每个矩形重置流的服务端会自动换新流重解。
- 空白桌面实测：1920 KB 的 Raw 画面压到 670 B。真实桌面通常还剩 5%–15% 的流量，loopback 上也少一截拷贝。
- 这套解码是拿真实 TigerVNC 服务端逐像素比对过的（480000 个像素 0 差异），不是"写完就上"。

**系统：多发行版一键装**
- Ubuntu 24.04 LTS base arm64（阿里云 ubuntu-cdimage，29.9 MB，实测地址有效）。
- Arch Linux ARM aarch64（中科大 archlinuxarm 镜像）。
- 内置 Alpine 仍在，不联网也能三秒装好。
- 软件源按发行版写：Ubuntu 走 `ubuntu-ports` 的 deb822 `ubuntu.sources`；Debian 走 `sources.list`；Arch 写 `pacman.d/mirrorlist` 并把签名策略降到 Optional（PRoot 里没有熵跑 `pacman-key --init`）。
- apt 在 PRoot 里的两个坑先堵掉：`APT::Sandbox::User "root"`（rootfs 里没有 `_apt` 用户）+ 一个空的 dpkg status。
- `yg-desktop install` 自动认 apk / apt / pacman，包名逐个对应（`xvfb`、`xorg-server-xvfb`、`fonts-wqy-zenhei`、`wqy-zenhei`…）。

**桌面：分辨率和 DPI 跟着手机走**
- 默认用手机自身分辨率与 `densityDpi` 起 Xvfb，桌面不再被拉伸；也可以切回 1024×768 / 1280×720 等固定档。
- Xfce 的合成器在软件渲染下会让拖窗口发滞，启动时直接关掉。

**操作：按触屏习惯来**
- 长按 600ms = 右键菜单，不用先切「右键模式」。
- 双指上下拖 = 滚轮；三指轻点 = 中键。
- Ctrl / Alt / Win 改成锁存：点一下按住、再点一下松开，配软键盘能真的打出 `Ctrl+C`。
- 特殊键行加 Home / End / PgUp / PgDn / Del，可横向滑动。
- 手机 ↔ 客机剪贴板双向同步：手机复制 1.2 秒内进客机，客机复制立刻进手机。
- 工具条显示实际流量（帧数 + KB），卡不卡有数可看。

## 0.0.1 (vc142) 这一轮：国产发行版真的能装、能跑

**deepin / openKylin 一键装：自己讲 Registry 协议**
- 这两个系统**不发** arm64 rootfs 压缩包，只发整机镜像。所以新增了 `OciImage`：匿名取 token → 拿 index → 挑 `arm64` → 逐层流式解包，边下边解，不落临时 tar。
- 镜像层是**叠**出来的：后一层带 `.wh.` 白化条目表示"删掉下层这个文件"。TarExtractor 现在按 OCI 语义处理 `.wh.<name>` 与 `.wh..wh..opq`（整目录重置），否则删掉的文件会从旧层复活。
- 顺手补了 PAX 扩展头（type `x`）的 `path=` 解析：长路径和中文 locale 文件名不会被截到 100 字节。
- 主机回退顺序：`registry-1.docker.io` → `dockerproxy.net` → `docker.m.daocloud.io`，国内网络下直连超时也能装。
- 实测（2026-12）：`linuxdeepin/deepin:arm64` 单层 91 MB → Deepin 25（crimson）；`openkylin/openkylin:2.0` 46 MB（nile）、`3.0` 34 MB（huanghe），两层。
- 解包对拍：把 Kotlin 的解包逻辑逐行翻成 Python，真拉镜像解开，确认 `bin/sh`、`usr/bin/apt-get`、`etc/os-release` 都在，白化残留 0 个。

**软件源：不再"一把梭写 Ubuntu 源"**
- 以前任何 apt 系统都会被写上 `ubuntu-ports`——导入一套麒麟后一 `apt update` 就 404。现在按 `ID` + `VERSION_CODENAME` 分派：
  - `deepin` + `apricot`（20.x）→ 阿里云 deepin；`crimson`（25）等镜像站还没同步 → 保留镜像自带官方源；
  - `openkylin` + `nile` / `yangtze` → 阿里云 openkylin；`huanghe`（3.0）→ 保留官方 `archive.build.openkylin.top`；
  - `kylin` / `uos` / `uniontech` → **一个字节都不改**，商业源要授权，只保证文件存在并在缺源时写说明占位。
- 客机脚本同一套规则：换源失败会把原因写清楚（哪个版本、哪个源、去看 `/tmp/yg-apt-update.log`），不再假装成功。

**显示：两条路线，按发行版自己选**
- 有 `x11vnc`：`Xvfb + x11vnc`（老路线，Alpine / Ubuntu / Arch 最稳）。
- 没有 `x11vnc`（openkylin main 里就没有）：装 `tigervnc-standalone-server`，用 **Xvnc 一体进程**——X 服务器与 VNC 服务器是同一个进程，ZRLE 也最规整。参数 `-SecurityTypes None -localhost -AlwaysShared`，只监听 127.0.0.1。
- 终端包名也不统一：`xterm` → `xfce4-terminal` → `qterminal` → `lxterminal` → `deepin-terminal` → `rxvt` 逐个试，选中的写进 `/etc/yg-desktop.conf` 的 `YG_TERM`。
- 窗口管理器多了两级兜底：系统自带 DDE / UKUI（若镜像里本来就有）→ Xfce → IceWM → Fluxbox → JWM → Openbox → 最小 Xfce（`xfce4-session` + `xfwm4`）。DDE / UKUI 在 PRoot 里站不住会自动降级到 IceWM，不给你一块黑屏。

**如实写清楚的边界**
- 银河麒麟 Kylin V10、统信 UOS：公开网络没有可匿名拉的 arm64 镜像（`kylinlinux/kylin`、`uniontech/uos` 都是 `UNAUTHORIZED`），`archive.kylinos.cn` 返回 403、`professional-packages.chinauos.com` 返回 401。所以它们只支持"导入自有 rootfs"，导入后按 apt 接管、不动授权源。UI 上单列一段说明，不假装能一键装。

## 0.0.1 (vc143) 这一轮：给"只有 amd64"的系统补一层指令转换

**为什么必须做**
银河麒麟、统信 UOS 的公开镜像基本都是 amd64；它们的 arm64 版本要么不公开、要么只在整机上。
这些 rootfs 拿到 arm64 手机上，`exec` 直接 ENOEXEC——不是权限问题，是本机 CPU 不认识那些指令。

**做法：用户态指令转换（不是虚拟机）**
- `GuestArch` 读客机 `/bin/sh` 的 ELF 头判断指令集（e_machine：0xB7 arm64、0x3E x86-64、0x03 i386…）。
- `EngineStore` 负责准备翻译器：从 `tonistiigi/binfmt` 的 arm64 镜像里取**静态编译**的
  `qemu-x86_64` / `qemu-i386`（各 8 MB，解法复用 vc142 的 [OciImage]），校验 ELF 必须是 aarch64 才落地。
- `ProotRuntime.command()` 多一个 `-q <engine>`：PRoot 把每条要执行的命令前缀成 `<engine> /bin/sh …`。
  路径翻译、绑定、`-0`、`PROOT_NO_SECCOMP` 全部不变；系统调用照旧直通宿主内核。
- 装完 / 导入后如果客机不是 arm64，`RootfsStore` 会自动把引擎备好；失败不推翻安装，
  只在体检里列一条"缺 x86_64 指令转换引擎"，系统页有一键重试。

**和"不要 QEMU"是什么关系**
被否掉的是**整机虚拟化**（QEMU system + TCG 造虚拟显卡/磁盘，开机几分钟、经常连不上）。
这里用的是 **QEMU user-mode**：一个 8 MB 的用户态翻译器，没有磁盘镜像、没有虚拟设备、不接管系统，
只把一个进程的指令翻掉；画面仍然走我们自己的 RFB 链路。它跟 `ld.so` 是一个层级的东西。
性能预期如实写在界面上：命令类操作约 4–8 倍，编译渲染 10–20 倍。

**顺手新增**
- 发行版列表多一档「需指令转换」：Ubuntu 24.04 **amd64**（阿里云 30 MB），装完即带引擎，
  既能跑必须 amd64 的软件，也能当场验证转换链路。
- 已安装卡片显示 `转换中` 徽标；系统页运行时面板显示 `指令转换` 现状与两个引擎的下载按钮。
- 支持页把"为什么不做整机虚拟化"和"x86_64 用用户态翻译"分开讲清楚，不再一句话概括。

## 0.0.1 (vc144) 这一轮：把性能这一层做实，并把数字摊开

**先说结论**：能承诺的只有测出来的东西。以下全部是**本轮实测**（x86_64 宿主 + PRoot 5.1.0 +
Ubuntu 24.04 base rootfs，同一台机器上交替跑三遍取最小值）：

| 负载 | 宿主直接跑 | 客机里（PRoot） | 倍数 |
| --- | --- | --- | --- |
| 纯计算（30 万次 shell 算术） | 222 ms | 209 ms | **1.0×（无开销）** |
| 进程创建（60 次 `/bin/true`） | 24 ms | 65 ms | 2.7×，每次多 ≈0.7 ms |
| 目录遍历（同树 437 个 `.so*`，maxdepth 3） | 6 ms | 27 ms | 4.5×，每次 stat 多 ≈50 µs |
| 同上，关掉 seccomp 快路径 | — | 70 ms（进程创建） | seccomp 开比关快约 5–12% |
| 去掉 `-0`（非 root 身份） | — | 57 ms（进程创建） | `-0` 本身花 ≈12% |

**所以"只慢 5%"这件事的边界**：
- **纯计算/编译/解码**：arm64 客机就是本机 CPU 直接执行，开销是 0，比 5% 还好；
- **进程创建与文件遍历**：每次系统调用固定多几十微秒，跑 `apt install`、解包、桌面首次启动这类
  动作会明显感到慢，5% 在这个维度上做不到——这是 ptrace 拦截的物理成本，除非有内核配合；
- **x86_64 客机**：逐条翻译指令，慢 4–20 倍，与"接近原生"无关，界面上也不会那样写。

**本版本真做的优化**
1. **seccomp 快路径 + 真机自测**：`PROOT_NO_SECCOMP=1` 不再是硬编码。`PerfProbe` 在客机里跑
   12 次 `/bin/true`、宿主跑同一条循环，比出结果，能开就开、开了更慢或直接失败就退回，
   结论落到 SharedPreferences，之后每次启动直接用。系统页有「校准性能」按钮，结论也显示在那里。
2. **RFB 连续推送（ContinuousUpdates）**：不再"每帧问一次、答一次"，服务端有变化直接推。
   服务端不认这条扩展时（libvncserver 遇到未知客户端消息会关连接），客户端捕获"刚连上就断"
   并自动降级重连一次，不把用户丢在"服务端断开"那一屏。
3. **看门狗**：有的服务端接受了扩展但不真推，画面会停在最后一帧。2.5 秒没有更新就补一条
   普通请求，连续两次不动就彻底退回一问一答。
4. **x11vnc `-wait 5`**（默认 20 ms，这 20 ms 是按键到画面的固定延迟）。
5. **Xvnc 带调优参数 + 自动回退**：`-CompareFB=2 -FrameRate=30 -ZlibLevel=1`（软件渲染下只发变化
   像素、限 30 帧、解压更快）；老版本不认这些开关会直接退出，脚本会再起一遍全默认参数。
6. **字体缓存只扫一次**：`/var/.yg-fc-done` 标记，第一次开桌面时 `fc-cache -f`，以后跳过。
7. **运行期不再带 `--link2symlink`**：它只在安装/写入阶段有意义。

## 0.0.1 (vc152) 应用容器：一个应用一个容器，可以同时开好几个

以前只有"一整套系统 + 一个桌面"。要同时开 WPS 和 GIMP，就得在同一个 `$HOME` 里互相踩配置；
要隔离就得复制整份 rootfs，几十 GB 起步。这一版加了中间那条路——**应用容器**：

```
base rootfs（共享只读）            容器 box-xxxx/
  /usr  /lib  /etc  ────────►        opt/      这个应用的本体（WPS、CAD 装这儿）
  /usr/local/bin/yg*（共享）         home/     它的 /root：配置、缓存，各管各的
                                     tmp/      它的 /tmp：X 套接字、锁文件，互不抢
                                     wine/     Windows 容器专属的 Wine 前缀（相当于它的 C 盘）
```

- **每个容器一个显示号、一个 RFB 端口**：Linux 容器从 `:21` / `6000` 排起，同时开三个就占三个端口，
  应用页点「打开画面」直接把桌面页切到那一路，互不抢屏。
- **装应用就是"装进这个容器的 /opt"**：容器页点「建容器并安装」，客机里跑一段按包管理器自适应的脚本
  （apk / apt / pacman / dnf / zypper 都认），装完标记 ready，再点就是直接启动。
- **PC 应用商店**：LibreOffice、GIMP、Krita、Inkscape、FreeCAD、KiCad、Firefox、VLC、Blender、
  VS Code、WPS 都有条目，大小与已知问题如实写在卡片上（WPS 官方只发 deb，源里通常没有，
  卡片会直接写"需自行下载官方 deb"）。
- **Windows 应用走 Wine + Box64**：一个 exe 一个容器、一个独立的 Wine 前缀，装两个软件不会互相顶注册表。
  这一项标 **Beta**：容器里没有 Wine 时，安装脚本会明确报"缺 Wine"，不会假装装好。

**删容器就真的清干净**：容器的 `opt`、`home`、`tmp`、`wine` 一起删，共享的系统层不动——
所以删掉一个应用不会影响别的同时开着的应用。

## 0.0.1 (vc151) 默认换到更短的显示链路：Xvnc 优先

画面链路原来固定是 `Xvfb → x11vnc`：两个进程，中间靠 X 的共享内存往返一次。
`Xvnc` 把 X 服务器和 VNC 服务器做成同一个进程，同样的分辨率下就少这一份拷贝。

这一版默认 `auto`：**装了 Xvnc 就优先用它**，起不来（老版本不认 `-CompareFB` 之类参数）自动退回
`Xvfb + x11vnc`，两条路都在同一份脚本里，日志里能看到实际用的哪条。

代价写清楚：Xvnc 模式下 VNC 层和桌面是一个进程，崩了窗口就一起没；`Xvfb + x11vnc` 模式才能
"只重启 VNC、窗口留着"（vc149 的 `revive`）。想固定用哪条：

```
yg-desktop backend auto|xvnc|x11vnc      # 写进配置，下次 restart 生效
yg-desktop status                        # 回显「显示后端：xvnc（偏好 auto）」
```

## 0.0.1 (vc150) 主流发行版补齐：Debian / Kali / Fedora / openSUSE / Rocky

一键装从 4 个扩到 10 个，全部走官方 arm64 镜像（层都是 gzip，解包器直接吃）：

| 系统 | 类别 | 大小 | 包管理 |
| --- | --- | --- | --- |
| Debian 12 / 13 | glibc 通用底子 | 47 / 50 MB | apt |
| Kali Linux rolling | 工具链齐全 | 60 MB | apt |
| Fedora 42 | 最新用户空间 | 70 MB | dnf |
| openSUSE Tumbleweed | 滚动版 | 80 MB | zypper |
| Rocky Linux 9 | RHEL 9 兼容 | 65 MB | dnf |

**rpm 系真的能用**：客机脚本新增 `dnf` / `zypper` 两条路——装 X 用各自包名
（`xorg-x11-server-Xvfb` / `xvfb`）、`tigervnc-server-minimal` 兜底、字体换成
`dejavu-sans-fonts` 与 `wqy-zenhei`，换源分别走阿里云 Fedora 镜像与中科大/清华的 openSUSE 镜像
（换之前把原 `.repo` 备份成 `.yg-orig`，出事能回退）。

**导入只认 os-release**：不再看文件名。`PRETTY_NAME` 加上族别一起标出来
（`麒麟 · apt · 商业源需授权`、`RHEL 系 · dnf`…），导入后立刻知道哪些命令能用。
麒麟/UOS 仍然是"导入自己的 rootfs"这条路，因为公开网络没有可匿名拉的 arm64 镜像与源。

## 0.0.1 (vc149) 桌面是常驻的，断的是线不是系统

以前"重连"= 重开一次桌面：Xvfb 杀干净、窗口全丢。这一版把三件事分清：

- **`yg-desktop revive`**：X 还活着、只是 x11vnc 那层没了（最常见：切后台被系统掐掉连接），
  就**只重启 VNC**，装态、打开的编辑器、正在编译的终端全留着。X 真没了才回落到完整启动。
- **App 冷启动先纯连一次**：进程被系统杀掉再打开，若客机里的 X 还在，直接接回原来的画面，
  不重起桌面，也不弹"正在启动"。只有连不上才走启动流程。
- **RFB 自己会重连**：已经拿到过画面的连接掉线，静默重试三次（400/800/1200ms 退避），
  界面只是"连接中"闪一下；初次就连不上才照实报错。

**修饰键不再粘住**：掉线时若 Shift/Ctrl 正按着，客机里的 X 会一直认为它按着——重连之后
打字全变大写。现在每条连接建立后先给上一条连接遗留的按键补发 key-up，再开始收画面。

## 0.0.1 (vc148) 只画变了的地方，顺便把编码交给实测决定

**脏矩形不再连坐**：以前一帧里散着十个小方块，代码取它们的外接矩形一把 `setPixels`——
十个 16×16 的小角也能凑出接近整屏的拷贝。现在每个矩形解完就地落图，只搬真正变化的那几行像素；
外接矩形只留下来算"脏区占比"，显示成 `脏 N%`，用来判断这一帧是不是根本不值得重画。

**编码自适应**：ZRLE 省带宽但要 inflate，Hextile 带宽大些但解起来接近 memcpy。手机这边两个数都在测
（`等待` 与 `绘制`），每 90 帧比一次：绘制比等待还慢就切 Hextile，绘制很快而等待很长就切回 ZRLE，
最多来回四次，避免抖动。当前用的是哪个，工具条上直接写着（`ZRLE` / `Hextile`）。

**指针合流**：触摸拖动每秒能报 120+ 个点，服务端只按帧消费，全发只会让它排队追旧坐标——
表现就是"手指停了、画面还在飘"。现在限制到约 140Hz 并保证最后一个点一定发出去，
中间的点直接丢。

## 0.0.1 (vc147) 把"快不快"变成两个能读的数字

以前只能靠感觉说"还行"。这一版把延迟拆成三段分别测，界面上直接读：

| 名字 | 从哪到哪 | 大了说明什么 |
| --- | --- | --- |
| 等待 | 发出 FramebufferUpdateRequest → 收到第一个字节 | 服务端编码慢，或网络/调度卡了 |
| 绘制 | 读到像素 → 真的 `setPixels` 进 Bitmap | 我们的解码和拷贝慢（ZRLE 解压是大头） |
| 声音延迟 | 写进 AudioTrack 的帧数 − 硬件已播帧数 | 音频缓冲偏大，声音会落后于画面 |

- 工具条右侧常显 `N 帧 · KB · 画面 Xms · 声 Yms`；按「状态」还会把 wait/paint 的 p50 与 p95、
  音频缓冲长度一起打出来，样本取最近 64 帧。
- 声音延迟用 `AudioTrack.getTimestamp` 算真实队列深度（设备不报时间戳时退回缓冲一半的保守估计），
  不是拿"缓冲长度"冒充延迟。缓冲从 4×minBuf 降到 2×minBuf，声音跟手了，又还没到欠载噼啪的边。
- 客机新增 `yg-desktop audio`：把"有没有声音"拆成四个可判定项——`PULSE_SERVER` 有没有生效、
  pulseaudio 在不在跑、默认 sink 是不是 `yg`、日志里有没有 simple-protocol 加载记录；
  `yg-desktop audio tone` 还会放 1 秒 440Hz，手机响不响当场就知道。

## 0.0.1 (vc146) 声音：客机的 PulseAudio 直接推到手机扬声器

之前桌面是静音的——不是"没做"，是没线路。这一版补上，而且整条链路自己搭：

```
客机里的任意程序 → PulseAudio null sink `yg`（44100/立体声/s16le）
   → yg.monitor
   → module-simple-protocol-tcp 127.0.0.1:4713
   → App 内 native/GuestAudio（自己实现 Simple Protocol 客户端）
   → AudioTrack（USAGE_MEDIA）
```

- **不装 VNC 音频扩展、不走 RDP、不用 WebRTC**：Simple Protocol 就是"连上之后服务端一直吐裸 PCM"，
  客户端只做 TCP 读 + `AudioTrack.write`，几十行 Kotlin，没有握手套路要维护。
- **`yg-desktop start` 自己拉起音频**：`pulseaudio -n -D`（不读发行版默认配置，免得 `module-udev-detect`
  把 null sink 顶掉），加载三条模块后就 `/etc/profile.d/yg-audio.sh` 写 `PULSE_SERVER`，
  所以客机里 `mpv`、`firefox`、`ffplay` 不改设置就有声。`yg-desktop status` 会回显 pulseaudio 进程与
  monitor 是否加载；`stop` 一起收掉。
- **桌面工具条多了「声音」**：点一下静音/取消，右边 3px 电平条显示当前音量——静音时也看得出
  客机到底有没有在放东西（分辨"没声"是没装 pulseaudio 还是真静音）。
- **音频跟桌面同生命周期**：`DesktopRuntime` 持有 `GuestAudio`，`connect()` 起、`disconnect()` 停，
  切页、锁屏、去后台不断，和画面一致。
- **诚实标注**：`module-simple-protocol-tcp` 若在某个发行版上缺包，`start_audio` 只记一行日志跳过，
  桌面照常，不会因为音频把整个会话拖死；客户端失败重试两次后报 Failed，界面读得到。

## 0.0.1 (vc145) "指令速率"这一轮：换成动态重编译，并把比较做成按钮

**换引擎**：x86_64 客机原来只有 qemu-user（逐条解释）。这一版把 **Box64 v0.4.4** 编译进 APK
（NDK 27、arm64-v8a、strip 后 22.5 MB、只依赖 bionic 的 libc/libm/libdl），它把 x86_64 指令
**按块重编译成 arm64 机器码并缓存**，同一段代码跑第二遍几乎只剩搬运成本。这不是虚拟机：
没有磁盘镜像、没有虚拟设备，系统调用直通宿主内核，路径仍由 PRoot 翻译，画面仍走自研 RFB。

**关于"只能慢 2 倍"**：能不能做到，取决于负载本身，谁都不能预先保证：
- 整数/分支密集的代码，Box64 的 DynaRec 常在 1.5–4× 区间；
- x87 浮点、SSE 密集、依赖强内存序的老软件，会更慢（我们默认开 `STRONGMEM=1` 保兼容，
  不为了跑分把它关掉）；
- 逐条解释的 qemu-user 一般在这个基础上再慢 2–5 倍。
所以本版**不写承诺，写测量**：系统页「实测 Box64 / qemu 速度」让两个引擎在同一套 rootfs 上
跑同一段 x86_64 循环各三轮，把真实倍数打在界面上，并据此选更快的那个。

**兜底**：Box64 万一在某套发行版上起不来（glibc 太新、库布局奇怪），会话 3 秒内非零退出
就自动切回 qemu-user 并记进偏好设置，用户不会卡在一个"点了没反应"的壳里。

**"部分比原生还快"落在哪**：客机里新增 `yg turbo` —— 全核并行（`-j$(nproc)`）+ ccache 放
`/dev/shm`（Android 上是 tmpfs，命中即内存）。真机是"几核 + 一块 SSD"，这里是"手机全部核心 +
内存盘"，编译这类负载确实能超过一台普通机器。arm64 客机的纯计算本来就是 1.0×。

## vc153 · Wine 底座（Windows 应用链路）

- **`yg-wine`（客机内置脚本，第四套）**：`setup` 开 `dpkg --add-architecture amd64` 后装 `wine64:amd64 + libwine:amd64`（apt 系；dnf/apk 会直接如实报“这套系统没有 amd64 wine，请换 Debian/Ubuntu”），`status` 回显系统/box64/wine 路径与日志尾，`prefix <目录>` 用 `box64 wineboot -i/-u` 建独立前缀，`run <前缀> <exe>` 带 `WINEDEBUG=-all`、`WINEDLLOVERRIDES=mscoree,mshtml=`、`BOX64_DYNAREC=1/BIGBLOCK=3/STRONGMEM=1` 起程序。
- **`native/WineStore.kt`**：先把内置 Box64（`jniLibs/arm64-v8a/libbox64.so`）拷成客机 `/usr/local/bin/box64` 并 `chmod +x`，再起 `ShellSession` 跑 `yg-wine setup`，把每行输出镜像到 UI；结束按输出判定「可用 / 这套系统不支持 / 装不上」三态，不猜。
- **容器化**：每个 Windows 应用一个 box，`BoxRuntime` 把 `opt→/opt`、`home→/root`、`tmp→/tmp`、`wine→/opt/wine-prefix` 私绑，前缀即它的 C 盘，注册表互不影响，可同时多开。
- **UI**：`BoxPage` 新增「Wine 底座」卡（状态 chip + 装底座 + 看状态 + 最近 4 行日志），Windows 模板改为「选一个 .exe → 建容器 → 装进容器」，挑的 exe 经 SAF 拷到应用私有 `wine-inbox` 再落到容器 `/opt/<name>.exe`，启动命令按文件名生成。
- **口径**：链路是 exe → Wine(amd64) → Box64 重编译 → arm64 CPU，属用户态翻译。2D 办公类可干活，三维重负载会掉帧；**该链路未在真机验证**，首次使用请以 `yg-wine status` 的实际输出为准。

## vc154 · Wine 底座可落地 + 容器多开实战化

- **底座兜底路**：`yg-wine setup` 变成三级：① apt 开 amd64 多架构装 `wine64:amd64 + libwine:amd64`；② 装不上就 `fetch_unpack`——直接从阿里云/中科大/清华/deb.debian.org 的 `pool/main/w/wine/` 索引里挑最新的 `wine64_*_amd64.deb` 与同版本 `libwine_*_amd64.deb`，用 `dpkg-deb -x` 摊到 `/opt/wine-amd64`，绕开 dpkg 的多架构开关；③ 都不行时提示把 WineHQ 的 amd64 包摊进 `/opt/wine-amd64`，`status` 会认。
- **诚实判定**：装完必跑 `wine --version`；出现 `error while loading shared libraries` 就写 `broken` 并直说"缺 x86_64 的系统库"，不再把"装上了但起不来"说成可用。五态：可用 / 装上了但起不来 / 这套系统没有 apt / 装不上 / 缺 box64。
- **环境自解析**：`prepare_env` 自动定位 wine 主程序（`/usr/lib/wine`、`/usr/bin`、`/opt/wine-amd64/*` 全树找 ELF）、`WINEDLLPATH`（找 `x86_64-windows` 目录）、`LD_LIBRARY_PATH`（拼 amd64 库目录），不靠写死路径。
- **底座状态持久化**：`WineStore.probe` 读客机 `/usr/local/share/yg-wine/status`，重开应用不会把装好的底座显示成「未安装」。
- **端口真实避让**：`BoxRuntime.ensureFree` 起容器前真的去连 `127.0.0.1:port`，连得上就顺延并回写索引，同时把运行中容器登记的端口也算占用——多开第三个、第四个不会再抢端口。
- **容器克隆**：`clone` 拷 `opt/home/wine` 三份目录，端口重新分配，同一套软件开两份不用重装。
- **从链接装**：`yg-box fetch <url> <dest>`（客机内 curl/wget 下载）+ 容器的 `extra` 前奏字段 + 界面「从链接下 exe」，可以直接贴直链装，取不到把真实报错写进日志。
- **共享目录**：每个容器都挂了 `/mnt/yg-share`（应用私有 share 目录），设备上的文件能直接给 PC 程序打开。
- **保活**：容器起来也挂前台服务（`容器：<名字>`），屏幕黑了不会被冻；最后一张卡停了才收服务。
- **应用清单 +6**：Thunderbird、Kdenlive、Audacity、FileZilla、Okular、Xarchiver。
- **退出码直译**：`yg-box` 把 127 说成"没找到这个程序，先装进容器"、126 说成"权限或架构不对"。

## vc155 · 界面整层重做（对齐 Browsia 那套 Material 3 组织方式）

上一版界面被判定"完全无法使用：UI 异常，内容点了没反应"，根因在界面层的选型，不在功能层：
第三方 UI 外壳（`io.github.itoseo:coui`）+ 自行 vendored 的液态玻璃（runtime shader、backdrop
捕获、`BasicText + clickable` 自绘控件）叠在一起，布局错位，而且**大量"看着能点"的区域其实
没有可点语义**——点上去什么都不发生，连下载按钮都点不动。这一版把界面层整个换掉，功能层
（PRoot、rootfs、容器、Wine、桌面、终端、宿主桥）一行没动。

**换栈**（照 `github.com/BaiXiaoTao520/Browsia` 的构建与组织方式）：

- 依赖改为 `platform("androidx.compose:compose-bom:2026.11.01")` + `material3:1.5.0` +
  `material-icons-extended` + `activity-compose:1.13.1` + `lifecycle-runtime-compose:2.8.7`，
  删掉 `coui` / `coui-icons`。
- 构建时 JDK 25 的信任库不认 `dl.google.com` 的证书链，会让依赖解析直接 `PKIX path building
  failed`；统一带 `JAVA_TOOL_OPTIONS=-Djavax.net.ssl.trustStore=/etc/ssl/certs/java/cacerts`。

**新界面结构**：

| 文件 | 职责 |
| --- | --- |
| `ui/theme/Theme.kt` | 10 套配色（跟随壁纸 / 青玉 / 橄榄 / 丝绒 / 晨雾 / 冰川 / 暮色 / 钛灰 / 深林 / 自定义），种子色 → 完整 ColorScheme 推导（light/dark 全字段赋值），SDK≥31 走壁纸动态取色 |
| `ui/kit/Kit.kt` | `Screen`/`Panel`/`HeroCard`/`SettingRow`/`StatusPill`/`PrimaryButton`/`FilterRow`/`LogPane`… 全部落在 M3 真控件上 |
| `ui/YouGuestApp.kt` | Scaffold + TopAppBar + NavigationBar 五项（系统 / 应用 / 桌面 / 终端 / 设置），`UiNav` 做跨页跳签，`LocalSnack` 统一提示 |
| `ui/pages/SystemsPage.kt` | 发行版清单与过滤（全部/国外/国产/需转换）、一键安装、导入归档、已装套的打开/终端/体检/删除 |
| `ui/pages/AppsPage.kt` | 容器与应用商店、Wine 底座状态与安装、从 exe 或直链建容器、装进容器/启动/停止/克隆/删除 |
| `ui/pages/DesktopPage.kt` | 七态状态机（未装/检查中/需安装/安装中/启动中/已连/失败），触摸手势逻辑原样保留 |
| `ui/pages/TerminalPage.kt` | 会话输出用 LazyColumn（旧版一次性 Column 会撑爆组合树）、快捷命令、IME 发送 |
| `ui/pages/SettingsPage.kt` | 主题模式与配色、设备入口、版本与实现边界、排查入口 |

**点得动了**：所有可点区域都是 M3 的 `Surface(onClick)` / `Button` / `ListItem`，语义树里真的
有 `click` 动作；不再有"自绘文本挂 clickable"这种半吊子控件。删掉的旧文件：`ui/Theme.kt`、
`Components.kt`、`OrtBars.kt`、`BoxPage.kt`、`RootfsPage.kt`、`HostPage.kt`、`SupportPage.kt`、
`TerminalPage.kt`、`DesktopPage.kt` 与整个 `ui/liquid/`（37 个文件）。

**颜色不再散落**：Android 只给 HSV 没给 HSL，这里自己实现了 RGB↔HSL（`Color.hsl()` /
`hslColor()`），用明度轴推 `primary / primaryContainer / surface / outline` 整条色阶，
换配色只换一个种子色，卡片、描边、文字对比度一起跟着变。

**口径**：这一版是界面替换 + 点不动的问题修复，包体因 `material-icons-extended` 未开 R8 而
增大到约 58 MB；执行层与性能边界与 vc154 相同，仍没有在新 UI 上做过真机验证，首次使用请先看
「设置 → 排查」与「终端」里的实际输出。

## vc156 · 修 Alpine 装不上、下载提速、本地 Windows、界面照 COUI 观感收一遍

**装不上的真因不在包，在校验**。Alpine 的 `/bin/sh` 是指向 `/bin/busybox` 的**绝对**符号链接，
上一版用 `File.exists()` 判"有没有 sh"，这在宿主上会把链接解析到 Android 自己的 `/bin` 去，
永远 false —— 于是包明明是好的，界面照样报"解包结果不完整：没有 /bin/sh"。现在换成 `Os.lstat`
判链接本身是否存在，并补一条"shell 本体（busybox/bash）在不在"的检查。同样的判定也用在
`bin/busybox`、`usr/bin/bash` 上，解的包不完整仍然会被拦住，但不会再冤枉好包。

**下载慢的解法是并行，不是换源**。新增 `native/Net.kt`：

- **镜像择优**：每个直链发行版带一组镜像，装之前并行测速（各拉 512 KB），挑最快的那个；
  失败自动换下一个，把真实报错写进日志。
- **6 路 Range 并发**：单个 TCP 流在跨境/跨运营商链路上会被丢包按着打，同机开 6 条
  `Range: bytes=a-b` 各拉一段，吞吐能顶到套餐带宽。服务器不认 Range（`0-0` 不返 206）时
  自动退回单流，不会去硬啃 416。
- **断点续传**：每段自己记进度，断了从断点续，最多重试 4 次。
- **进度带速度**：`已下载 18 / 30 MB · 6.4 MB/s`，卡没卡一眼能看出来。
- **OCI 层也走这套**：docker 镜像层先多线程落盘再解包（缓存目录 `cache/oci`），
  一层的实际耗时从"被压到 300 KB/s"变成能吃满带宽。
- 镜像表补了华为云、中科大、清华、南大、上交、官方站，Arch 的包实际是 830 MB（原来写 700）。

**本地 Windows**（`native/WinLocal.kt` + 应用页新区块）。先把话说清：Android 没有虚拟化，
Windows 内核跑不了。所以"本地 Windows"落地成两件真事：

1. **本地程序**：挑 `.exe` / `.zip` 便携包 / 整个程序文件夹 → 进 Wine 容器跑。zip 会防止
   路径穿越地解开，文件夹走 SAF 目录树递归拷贝（自己实现 `DocumentsContract` 递归，不引库）。
   主程序按"体积最大、排除 setup/unins/crash/vc_redist"挑。
2. **本地 Wine 前缀**：微信/TIM/Photoshop 之类在别的机器上装好的整套 C:（含 `drive_c` 或
   `system.reg`）直接搬进容器当它的 C 盘，软件不用重装，注册表也一起过来。

**界面照 COUI 观感收一遍（仍然是 M3 真控件）**：卡片圆角 24–28dp、按钮全部胶囊形、
强调卡改双色调渐变、过滤胶囊选中时用 spring 动画过渡、底栏做成悬浮胶囊（30dp 圆角 + 6dp 投影）。
没有引 `coui` 库，也没有自绘可点区域——上一版点不动的根因不会再回来。

## 0.0.2（vc157）· 第一个对外版本号

从这一版起版本号走语义化：`0.0.2` / vc157。内容 = vc155 的界面整层重做 + vc156 的 Alpine 修复、
下载提速、本地 Windows，另加**应用内检查更新**：

- `data/UpdateStore.kt`：进程内 6 小时只查一次，手动点则强制查；状态是 `StateFlow`，界面只读。
- `ui/kit/UpdateBanner.kt`：有新版本时出现在「系统」页首，显示版本号、更新说明、包大小，
  「下载更新」交给系统浏览器；「以后再说」只隐藏本次。
- 「设置 → 更新」有手动检查入口，结果会 snackbar 出来。
- 更新源与墨云其它应用共用：`gitee.com/Xie-2010/MoYun-UpdateService` 的 `config/ort-ui.json`。

## 0.0.3（vc158）· 更新通道做扎实

- **四源兜底**：Gitee raw → Gitee API（contents 接口，base64 解码）→ jsDelivr（本仓库
  `config/ort-ui.json` 镜像）→ raw.githubusercontent。逐源试，全失败时把每源原因拼起来，
  不再静默。
- **系统页常驻版本条**：无条件显示当前版本与「已最新 / 有更新 / 查不到（带原因）/ 未查询」，
  以及数据来源。空白 = 真的最新，而不是没跑。
- **启动即查**（进程内 6 小时窗口），有新版本 snackbar 提示。
- 仓库里放一份 `config/ort-ui.json` 镜像，jsDelivr / GitHub raw 靠它兜底；发布时与
  `MoYun-UpdateService` 的配置同步更新。

## 0.0.4（vc159）· GitHub 仓库内更新服务

更新配置与发行版不再依赖外部更新服务，统一放在 GitHub 的 **youguest-release** 仓库：

```
youguest-release/
  config/ort-ui.json   ← 应用读的配置
  tools/publish.py     ← 发版脚本（建 Release → 传 APK → 算 SHA-256 → 回写配置）
  Releases             ← 各版本 APK
```

应用侧取配置改为**六源**，GitHub 新仓优先：

1. `raw.githubusercontent.com/LinLin850318/youguest-release/main/config/ort-ui.json`
2. `cdn.jsdelivr.net/gh/LinLin850318/youguest-release@main/config/ort-ui.json`
3. `cdn.jsdelivr.net/gh/LinLin850318/ort-ui@main/config/ort-ui.json`（主仓镜像）
4. `raw.githubusercontent.com/LinLin850318/ort-ui/main/config/ort-ui.json`
5. `gitee.com/Xie-2010/MoYun-UpdateService/raw/master/config/ort-ui.json`（国内兜底）
6. Gitee contents API（base64 解码）

发版命令：

```bash
GH_TOKEN=... python3 ../youguest-release/tools/publish.py \
  --version-name 0.0.5 --version-code 160 \
  --apk ../YouGuest-0.0.5-vc160-arm64.apk --notes-file ../CHANGELOG-0.0.5.md
```

## 0.0.5（vc160）· 下载/解包/桌面/更新源

- 分片下载只认 206，遇 200 整包重下；下完整包验 CRC，坏包换镜像并丢缓存。
- tar 截断检测、目录 0755、装完统一归一权限；新增 `RootfsCheck.shellIssue()`（解符号链接到真文件再判可执行）。
- 自检的「PRoot 二进制」改为真跑 `--version`；解析不到任何探测项时把 proot 原文贴出来。
- 桌面按系统分开（独立会话 + 独立显示号 5900+x + 独立 x11vnc），"问客机"12 秒超时不再无限转圈。
- 容器/Wine 底座判 `/bin/sh` 改用 lstat 解析（修"底座系统不存在：alpine"）。
- 更新源按网络挑顺序：国外 GitHub 优先，国内 Gitee/镜像优先；六源并发取配置，下载链接也按网络选。

## 0.0.6（vc161）

- 下载：修分片"零进展无限重连"死循环；探测超时 8s、读超时 20s；心跳每 2s 报一次并显示"服务器暂时没数据"。
- 占用：后台线程现场量树，10 分钟缓存，装完软件后自动更新并写回索引。
- 启动：proot 在后台线程起，UI 不再冻；命令在握手前排队补发。
- 自检：「PRoot 二进制」带退出码（exit=139 被信号杀 / 127 无解释器 / 0 但无输出）。

## 0.0.7（vc162）· 换掉那个根本跑不起来的 PRoot

- 取证：旧 `libproot.so` 是 glibc 静态构建，在 Android bionic 上死在初始化阶段——任何参数零输出、exit=1。这条解释全部症状：自检版本为空、客机命令全无输出、桌面永远"正在问客机"。
- 换成用 NDK（bionic）交叉编译的 termux/proot 5.1.107：静态链接、`-march=armv8-a`、LOAD 段 16KB 对齐、内嵌 loader，`--version` 正常，`v5.1.107-youguest`。
- `ProotRuntime` 重写：所有 proot 调用都留 argv / exit / 耗时 / stdout / stderr 原文，落 `files/logs/proot-*.log`（留最近 40 份）。
- 「设备」页新增 PRoot 诊断：ABI、页大小、内核、`libproot.so` 大小与 sha256、`/system/bin/sh` 对照、`--version`/`--help` 原文，一键复制。
- 会话：15 秒握手看门狗；proot 自己的报错在终端标红；失败原因显示在桌面页并给出三个出口。
- 下载：并行测速（3 秒超时）；60 秒无字节熔断并换镜像；全部镜像失败时拼出各自原因。
- 占用：按文件树实测，标注"按实际文件量/安装时量的"，新增「重算占用」。

## 0.0.8（vc163）· 装桌面这一步的两个必死坑

- 换源地址少一个 `v`：`alpine/3.20/main` 是 404，四个镜像全"不通"，`install` 直接 `exit 2`。补回 `v`，并加备份/回退，镜像全不通时用系统自带源继续；另补两条 `http://` 兜底（apk 包自带签名，通道换 http 不影响校验）。apt / pacman 同样不再硬退出。
- x11vnc 0.9.16 删了 `-noremoteedb` 和 `-encodings`，传过去它就 `unrecognized option` 退出，5900 上没有服务。删掉这两个参数（编码交给客户端 `SetEncodings`），并加"最小参数二次启动"兜底；yg-box 里的同一份启动也改了。
- 端到端验证（x86_64 同源 proot + 真实 Alpine）：会话握手 `__YG_READY__`、`uname -r` 返回 `6.8.0-youguest`、`yg-desktop install` 装齐、`start` 起 Xvfb+x11vnc+icewm，RFB 客户端按 ZRLE 收到整屏；抓帧见 `YouGuest-0.0.8-桌面实测.png`。
