# 执行层：PRoot 原生用户空间

## 为什么不虚拟化

虚拟化的前提是能把客机指令高效翻译成宿主指令。手机上：

- 没有 KVM（非 root 拿不到 `/dev/kvm`），QEMU 只能 TCG；
- TCG 每执行一条客机指令要经过译码 → 中间码 → 宿主码，实测几十倍开销；
- 画面还得从虚拟显卡读出来、编码、经 VNC 传到界面再解码。

三层叠加的结果就是"开机几分钟""卡在 22%""黑屏"。这不是调参能解决的，是路线本身的问题。

## 现在的做法：arm64 宿主 + x86_64 客机 + Box64

最初的方案是"同构最省"：客机与宿主同为 arm64，PRoot 只重映射路径，指令由本机 CPU 直接执行。
这条路在这台真机（Android 17 / 内核 6.1.157）上被内核判死：

```
files/yg/busybox        → exit=159              128+31，SIGSYS，被 seccomp 打死
lib/arm64/libygsh.so    → exit=127 · applet not found   busybox 跑起来了，只是 argv[0] 不对
```

第二行同时给出了出口：`/data/app/.../lib/arm64/` 下的执行是允许的，PRoot 与 Box64 都住在那里。
于是客机改成 x86_64，指令翻译交给 Box64：

```
App 进程
 └─ PRoot（ptrace 拦截路径类 syscall，自身在 nativeLibraryDir，可 exec）
     └─ Box64（同样在 nativeLibraryDir；proot -q 前缀到每次 exec）
         ├─ 读 rootfs 里的 x86_64 ELF（mmap 自加载，不经内核 execve）
         ├─ 把 x86_64 指令翻译成 arm64 块并缓存（DynaRec）
         └─ 客机程序跑在自己的 /usr、/etc 视图里
```

PRoot 只做三件事：把 rootfs 内的绝对路径重定向到应用私有目录、伪造 `root` 身份、绑定 `/dev` `/proc` `/sys`。
Box64 只做一件事：把 x86_64 指令翻译成 arm64。没有虚拟硬件、没有 QEMU、没有系统镜像启动流程。

代价与收益都明确：x86 程序要过一层 JIT，比原生慢一截；换来的是在这台机器上**真能起机**。
内置 rootfs 是 Ubuntu 24.04 amd64 桌面最小集（Xvfb + x11vnc + IceWM + xterm），88 MB gz / 235 MB 解开，离线开机。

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
│   └── alpine/             一套 rootfs（内置 Ubuntu 24.04 amd64，目录名沿用）
├── bridge/inbox|outbox     与客机互传文件
└── share/                  绑定到客机 /mnt/share
```

## 自检

「系统」页的自检给出的是实测结果，不是声明：PRoot 与 Box64 是否存在、能否执行、`--version` 输出、跑 `uname -m` 是否返回 x86_64、`/etc/resolv.conf` 内容、各目录占用。

## 已知限制

- 客机是 x86_64（经 Box64 翻译）。arm64 客机在这台机器上被 seccomp 封死，代码里不再走那条路。
- x86_64 桌面适合开窗、看文件、跑轻量 CLI；不要指望编译或播放视频。
- Windows 10/11 整机不在这条路线里（那是 QEMU 整机虚拟化，已明确不采用）；Windows 应用走 Wine 前缀。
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

「桌面」页的一键安装会在客机里执行 `yg-desktop install`，先查图形栈是否已在（内置版直接跳过），否则用 `apk/apt/dnf/zypper` 装 `xorg-server-xvfb`、`x11vnc`、`xterm`、以及窗口管理器（IceWM 轻量 / Xfce4 全套，失败自动降级 fluxbox → jwm → 只有 xterm）。这些是客机里的软件，许可各自独立（x11vnc GPL-2.0、X.Org MIT、IceWM LGPL、Xfce GPL/LGPL），不随 APK 分发。

## vc140：把「能跑」变成「稳定能跑」

### 执行层的四个硬约束

1. **临时目录**：Android 应用进程没有可写的 `/tmp`。PRoot 落临时文件失败时的表现是"进程立刻退出、stdout 空"——看起来像崩溃，其实是环境没给。`PROOT_TMP_DIR` 必须显式指到 `cacheDir/proot-tmp`。
2. **路径翻译的边界**：`-b /dev -b /proc -b /sys -b /dev/shm`，加上 `/dev/urandom→/dev/random`。`/dev/shm` 是 X 服务器与共享内存的前提，漏了只会看到 Xvfb 起不来。
3. **内核版本**：`--kernel-release` 只影响客机里 `uname` 的返回值，但它会让一批软件走不同分支。报 5.x 会被当成"很老的 Linux"。
4. **残留进程**：PRoot 退出不保证子进程一起走。按 `/proc/*/cmdline` 里是否含 rootfs 路径来判定，逐个 SIGKILL，否则下一次启动会出现两个 shell 抢同一套 rootfs。

### 安装的事务性

```
guest/
  alpine/                 # 可用的系统
  .staging-alpine-<ts>/   # 正在解包
  .trash-alpine-<ts>/     # 换下来的旧系统，换成功后删
  index.json
```

只有 `.staging-*` 通过了"有 /bin/sh、有 /etc、文件数合理"三项检查，才会 `rename` 到目标位置；旧目录先进 `.trash-*`。失败路径只删 staging——用户的软件、配置、下载的文件一个都不会丢。

### 诊断为什么值得单独一层

这套结构里能坏的地方分布在四个进程边界上（App ↔ PRoot ↔ 客机 shell ↔ X 服务器），任何一处坏了，界面上的表现都是同一个：黑屏或没反应。所以诊断不是"打个日志看看"，而是**在客机里跑一条脚本，把每个边界的真值取回来**：

| 检查 | 说明 |
| --- | --- |
| `uname -m` | 必须是 aarch64；armhf 会直接判失败（PRoot 不翻译指令） |
| `/tmp` 可写 | PRoot 绑定是否真的生效 |
| `apk --version` | rootfs 是不是真的 Alpine 系 |
| DNS / apk 源 | 装软件能不能出网 |
| `curl 127.0.0.1:7801/v1/health` | 宿主桥的整条往返（客机发起、桥应答） |
| `command -v Xvfb/x11vnc/WM` | 桌面三件套 |

每项失败都带下一步动作，用户不需要理解 PRoot 也能照着做。

### RFB 客户端的两处协议错位

- `SetColourMapEntries`：`pad(1) + first(2) + count(2) + count×6`。少读色表，后面每条消息都错位——表现是花屏后断线。
- `ServerCutText`：长度异常时也必须把数据读掉，否则同样错位。

这两处都不是"画面不对"，而是"流位置错了"，所以排查时一定要先怀疑消息长度，而不是先怀疑编码。


## vc141：从"能跑"到"像台电脑"

### ZRLE 为什么值得自己写

Hextile 已经把纯色块压掉了，但窗口边框、渐变、字体反锯齿这些仍然是每 tile 几十字节。ZRLE 在
Hextile 之上再加一层 zlib，把整块矩形当一条压缩流过：实测空白桌面 1 920 000 字节的 Raw → 670 字节。
协议上有两个容易写错的地方：

1. **zlib 流是连接级的**。RFC 6143 明确只在连接开始时初始化，每个矩形是下一次 `Z_SYNC_FLUSH`。
   所以 `Inflater` 必须留在字段里复用；换新连接要 `end()` 掉，否则第一帧就解错。
   libvncserver 有版本每个矩形都重置流，遇到解不出来就换新流重试。
2. **越界矩形也要解**。压缩流有状态，不能像 Raw 那样按字节跳过——跳了就错位到画花。

我们的像素格式（32bpp / depth 24 / 小端 / R 在 16 位）对应 CPIXEL = 3 字节 BGR，正好是 ARGB 的
低三字节，所以解码路径上没有逐像素的移位表，CPU 开销可以忽略。

### 多发行版的边界在哪

| 发行版 | 下载 | 软件源写法 | 装桌面的包名差异 |
| --- | --- | --- | --- |
| Alpine | 内置 3.9 MB | `/etc/apk/repositories`（main + community） | `xvfb`、`font-dejavu`、`font-wqy-zenhei` |
| Ubuntu 24.04 | 阿里云 29.9 MB | `sources.list.d/ubuntu.sources`（deb822，`ubuntu-ports`） | `xvfb`、`fonts-dejavu-core`、`fonts-wqy-zenhei` |
| Debian | 可导入 tar.gz | `sources.list` | 同 Ubuntu |
| Arch ARM | 中科大 ~700 MB | `pacman.d/mirrorlist` + `SigLevel = Optional TrustAll` | `xorg-server-xvfb`、`ttf-dejavu`、`wqy-zenhei` |

apt 的两处补丁是必需的：`APT::Sandbox::User "root"`（rootfs 里没有 `_apt` 用户，不加就报
"Could not resolve / Sandbox user"），以及预先建一个空的 `/var/lib/dpkg/status`。

## vc142：国产发行版与 OCI 镜像

### 为什么必须自己实现 Registry

deepin、openKylin 都**只发整机镜像**，没有 Debian 那种 `minirootfs.tar.gz`。要么自己讲 Docker Registry v2，
要么这两个系统就永远"支持不了"。链路只有四步：

1. `https://auth.docker.io/token?service=registry.docker.io&scope=repository:<repo>:pull` 取匿名 token；
2. `GET /v2/<repo>/manifests/<tag>`，`Accept` 同时带 OCI index / Docker manifest list / v2 manifest；
3. 若是 index：挑 `platform.architecture == arm64 && os == linux`，再取那份 manifest（`linuxdeepin/deepin:arm64` 是单架构清单，直接就是第 4 步）；
4. 每个 layer `GET /v2/<repo>/blobs/<digest>`，`Accept-Encoding: identity`，`GZIPInputStream` 包一层直接喂给 TarExtractor。

`dockerproxy.net` 匿名可读（2026-12 实测 manifest 200、blob 可下），作为 `registry-1` 超时时的回退。

### 镜像层的三件事

| 语义 | 表现 | 不做什么后果 |
| --- | --- | --- |
| 层序 | 后层覆盖前层 | 必须按顺序解到同一目录，不能并行 |
| 白化 `.wh.<name>` | 删除下层的同名文件/目录 | 被删的文件"复活"，配置错乱 |
| 白化 `.wh..wh..opq` | 该目录在下层的内容全部清空 | 同上，且会残留整个旧目录 |
| PAX 扩展头 `x` | `path=` 给出超长/非 ASCII 真名 | ustar 的 100 字节名字被截断，中文文件坏名 |

`TarExtractor` 现在两者都处理；`oci=false` 时完全不碰这些语义，普通 rootfs 包行为不变。

### 发行版识别与源分派（唯一权威表）

| ID | 版本码 | 源怎么写 | 依据 |
| --- | --- | --- | --- |
| alpine | v3.20 | `apk/repositories`（aliyun → tuna → ustc → 官方） | 多镜像回退 |
| ubuntu | noble | `sources.list.d/ubuntu.sources`（deb822，`ubuntu-ports`） | 无 arm64 于 archive |
| debian | bookworm | `sources.list` | 老格式 |
| arch | 滚动 | `pacman.d/mirrorlist` + SigLevel Optional | PRoot 无熵跑 pacman-key |
| deepin | apricot | 阿里云 `deepin apricot` | 实测 Release 200 |
| deepin | crimson（25） | **保留官方** `community-packages.deepin.com/beige` | 镜像站未同步该 suite（aliyun 404，官方 307→CDN 200） |
| openkylin | nile / yangtze | 阿里云 `openkylin` | 实测 Release 200，Components: main cross pty |
| openkylin | huanghe（3.0） | **保留官方** `archive.build.openkylin.top` | 镜像站无 huanghe |
| kylin / uos / uniontech | — | **不改**，缺源时写说明占位 | 商业源需授权；archive.kylinos.cn 403、chinauos 401 |
| rpm 系 | — | 只确保 `/etc/yum.repos.d` 在 | 没做 dnf 分支，不假装支持 |

### 显示路线：为什么两套并存

- `Xvfb + x11vnc`：X 与 VNC 分离，x11vnc 只抓屏。Alpine / Ubuntu / Arch 都有包，最稳。
- `Xvnc`（TigerVNC standalone）：一个进程同时是 X server 和 VNC server。openKylin main 里**没有 x11vnc**，
  deepin 的 x11vnc 在 community 组件里；有 Xvnc 就不必赌组件有没有开。ZRLE 是 TigerVNC 自己的实现，
  我们客户端的解码就是拿它逐像素对拍过的，行为最一致。
- 两者都只在 `127.0.0.1` 上监听：`-localhost`（Xvnc）/ `-rfbport` 绑 loopback（x11vnc），外面进不来。

### 包名差异（都实测过仓库）

| 用途 | deepin 25（main + community） | openKylin 3.0（main） |
| --- | --- | --- |
| X 服务器 | `xvfb` | `xvfb` |
| VNC | `x11vnc` / `tigervnc-standalone-server` | 仅 `tigervnc-standalone-server` |
| 终端 | `xterm` / `xfce4-terminal` / `qterminal` | `xfce4-terminal` / `qterminal` / `deepin-terminal`（无 xterm） |
| 窗口管理器 | `xfce4-session`、`icewm`（community） | `xfce4-session`、`xfwm4`（无 icewm） |
| 中文字体 | `fonts-wqy-zenhei`、`fonts-noto-cjk` | 仅 `fonts-noto-cjk`（75 MB） |

脚本对这些差异的处理是"挨个试"而不是"写死一个"：终端 `pkg_try` 依次尝试，窗口管理器逐级降级，
装不上就把原因留在 `/tmp/yg-pkg.log` 并在控制台说清楚。

## vc143：指令转换（x86_64 → arm64）

### 判定

`GuestArch.of(root)` 依次在 `bin/sh`、`usr/bin/sh`、`bin/bash`、`usr/bin/apt-get`、`usr/bin/dnf`、
`usr/bin/apk`、`sbin/init`、`usr/lib/systemd/systemd` 里找第一个 ELF，读 `e_machine`：

| e_machine | 架构 | 处理 |
| --- | --- | --- |
| 0xB7 | aarch64 | 原生执行（0 翻译开销） |
| 0x3E | x86_64 | 需要 `qemu-x86_64` 引擎 |
| 0x03 | i386 | 需要 `qemu-i386` 引擎 |
| 0x28 / 0xF3 | armhf / riscv64 | 不支持（如实报错，不假装） |

### 引擎从哪来

不能从发行版仓库装：Alpine 的 `qemu-x86_64` 是 musl 动态链接，在 bionic 上起不来。
所以用 `tonistiigi/binfmt` 的 arm64 镜像（27 MB 层），里面 `usr/bin/qemu-x86_64`、
`usr/bin/qemu-i386` 是 **static-pie、aarch64、无 PT_INTERP**（实测 `readelf` 判定），
落地到 `files/engines/`，权限 0755，使用前再校验一遍 ELF 架构。

### 命令怎么拼

```
proot -q /data/data/com.ortui.vm/files/engines/qemu-x86_64 \
      -r <rootfs> -0 --link2symlink --kernel-release=6.8.0-youguest \
      -b /dev -b /proc -b /sys ... /bin/sh
```

`-q` 只影响 exec 那一层：PRoot 在**宿主命名空间**里 exec 翻译器，再把客机路径映射给它，
所以引擎放在应用私有目录也能跑；客机里看不到它，也不需要它可见。

### 明确的代价与边界

- 每条指令都要翻译：命令类操作慢 4–8 倍，编译 / 软件渲染 10–20 倍；桌面能开，但不适合当生产力。
- 32 位 x86（i386）要单独装 `qemu-i386`；不打 `-cpu` 参数，走 qemu 默认 CPU 模型。
- 引擎缺失时 `OrtApp.startGuest` 直接拒绝启动并记日志，不会给用户一个"ENOEXEC 但不知道为什么"的黑屏。
- 麒麟 / UOS 的 rootfs 仍需用户自备（无公开 arm64 镜像、无公开 apt 源），导入后由本层接管。

## vc144：性能层

### 测量方法（可复现）

宿主（x86_64 Ubuntu）安装 `proot 5.1.0`，解开 `ubuntu-base-24.04.5-base-amd64.tar.gz`，三组负载
各跑 3 轮取最小值，宿主与客机交替执行，避免缓存单边受益：

```
# 纯计算
sh -c 'i=0; while [ $i -lt 300000 ]; do i=$((i+1)); done'
# 进程创建
sh -c 'i=0; while [ $i -lt 60 ]; do /bin/true; i=$((i+1)); done'
# 文件遍历（客机里 /usr/lib 与宿主 /tmp/rootfs-x/usr/lib 是同一棵树）
find /usr/lib -maxdepth 3 -name '*.so*' | wc -l
```

结果见 README 的表格。要点：**CPU 为 0 开销，系统调用每次几十微秒**。这条结论决定了界面上
能写什么：可以写"纯计算和真机同级"，不能写"整机只慢 5%"。

### 为什么不做"5% 承诺"

PRoot 的模型是 ptrace 拦截 + 路径改写：每个需要改写的系统调用都要停下来、改、再放行。
这部分开销与"做了多少系统调用"成正比，与 CPU 快慢无关。要把它压到 5% 以内只有三条路：
内核模块（Android 不允许）、`bwrap`/`chroot`（需要 root）、或者干脆不要路径虚拟化（那就不叫装系统了）。
所以本项目选择：把开销尽量压小 + 把真实数字写在界面上。

### seccomp 快路径的自动决策

`PerfProbe.calibrate()`：
1. 宿主基线：`/system/bin/sh` 跑 12 次 `/system/bin/true`；
2. 客机：同一循环，分别用 `seccomp=on` / `seccomp=off` 各跑 3 轮取中位；
3. 判定：`on` 跑得通且不比 `off` 慢 → 用 `on`；否则用 `off`；
4. 结论写入 `SharedPreferences`（键 `yg_perf`），`PerfProfile.load()` 在 `OrtApp.onCreate` 里读。

### RFB 连续推送的降级路径

```
SetEncodings(+ (-313))
  → 第一帧后 EnableContinuousUpdates(全屏)
    → 服务端支持：不再发 FramebufferUpdateRequest
    → 服务端不认识这条消息（关连接）→ runLoop 捕获 → 降级重连（wantContinuous=false）
    → 服务端接受但不推 → 看门狗 2.5s 补一次普通请求 → 连续两次 → 退回一问一答
```

## vc145：Box64 动态重编译引擎

### 为什么加它

qemu-user 是"取一条、译一条、执行一条"，热循环里每条指令都要走一遍译码。Box64 把基本块
（默认 BIGBLOCK=3，尽量大的连续块）整体译成 arm64 并缓存，第二次进入直接跳过去执行。
这是"能不能把 x86_64 压到 2 倍以内"唯一现实的技术路径；能不能真压到，看负载。

### 怎么进来的

```
NDK 27.2 + cmake：
  -DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-31
  -DARM64=ON -DANDROID=ON -DNOGIT=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS=-O3
→ llvm-strip --strip-unneeded     # 70 MB → 22.5 MB
→ app/src/main/jniLibs/arm64-v8a/libbox64.so
```

`readelf -d` 只剩 `libc.so / libm.so / libdl.so`，Android 上都有；解释器是 `/system/bin/linker64`，
所以和 libproot.so 一样从 `nativeLibraryDir` 直接可执行。

### 运行参数（ProotRuntime.box64Env）

| 变量 | 值 | 为什么 |
| --- | --- | --- |
| DYNAREC_BIGBLOCK | 3 | 基本块做大，减少回边开销 |
| DYNAREC_STRONGMEM | 1 | 保 x86 强内存序，国产软件常依赖它 |
| DYNAREC_CALLRET | 1 | 调用/返回直跳，省一次分发 |
| DYNAREC_X87DOUBLE / FASTNAN / FASTROUND | 0 / 1 / 1 | 浮点走 SSE 快路径 |
| LD_LIBRARY_PATH | Debian/RedHat 两套目录都在 | 免去按发行版配置 |

### 选择与降级的顺序

1. `EngineStore.preferred(x86_64)` → Box64（内置）→ 不在则 qemu（下载）；
2. `OrtApp.engineFor()` 读偏好 `engine-x86_64`，被记成 `qemu` 就直接用 qemu；
3. 会话 3 秒内非零退出且用的是 Box64 → 判定不兼容，写偏好 `qemu`，下次自动兜底；
4. `PerfProbe.compareEngines()` 可在界面上现场比两个引擎，同一段 x86_64 循环各三轮取中位。

### 边界（写进界面，不藏在文档里）

- 这是**用户态**翻译，不是虚拟机；也没有 GPU 直通，3D 仍然走软件渲染。
- 2 倍是"整数代码比较顺"时的量级，不是承诺；浮点密集与老 SSE 代码会更慢。
- 真的想"比原生快"，只有两条：arm64 客机（1.0×，什么都不翻），以及 `yg turbo` 的
  全核并行 + 内存 ccache 这类"用你手机的硬件优势压真机"的手段。

## vc153 · Wine 底座

- 客机脚本新增 `yg-wine`（setup/status/prefix/run），`RootfsStore.writeGuestScripts` 注册到 `/usr/local/bin/yg-wine` 并纳入 sanity 校验清单。
- `WineStore`：`stageBox64` → `yg-wine setup` → 状态机（idle/installing/ready/unsupported/failed），日志逐行镜像。
- `BoxStore` 的 Windows 模板改为「依赖底座 + 每容器独立前缀」，`BoxRuntime` 叠加 `wine→/opt/wine-prefix` 绑定。
- `BoxPage`：底座状态卡 + SAF 选 exe + 建容器后自动把 exe 拷入容器 `/opt`。

## vc154 · 落地细节

- `GuestScripts.wine`：`prepare_env` / `wine_elf` / `wine_dllpath` / `box64_bin` / `is_elf` 五个探测函数，`fetch_unpack` 拉 pool 索引取同版本 deb，`cmd_setup` 三级兜底 + `wine --version` 实测判定，`exec` 子命令给容器内脚本用。
- `GuestScripts.box`：新增 `fetch` 子命令，退出码 127/126 直译。
- `BoxStore.Box.extra`：容器级自定义安装前奏，持久化在 `index.json`。
- `BoxRuntime`：`portBusy`（真实 connect 探测）+ `ensureFree`（顺延并回写）+ `clone`（目录拷贝）+ `copyTree` + 前台服务保活 + `/mnt/yg-share` 绑定。
- `WineStore.probe`：磁盘优先的状态恢复；状态文案与 `yg-wine` 输出逐条对齐。
- `BoxPage`：底座卡（探针 + 安装 + 看状态 + 日志）、SAF 选 exe、链接直装、克隆/进终端、Windows 模板与底座状态联动。


## 界面层（vc155 起）

界面是纯 Material 3 + Compose，入口 `ui/MainActivity.kt` → `ui/YouGuestApp.kt`。

- **主题**：`ui/theme/Theme.kt` 用种子色推导整套 ColorScheme。HSL 是自己实现的（Android 只有
  HSV），因为配色要看明度轴。
- **组件**：`ui/kit/Kit.kt` 只做组合，不自己实现可点语义；一切可点都来自 M3 控件。
- **页面**：`ui/pages/*` 各自独立，跨页只通过 `UiNav.pending`（一个 Int 信箱）与 `LocalSnack`
  通信，页面之间不共享状态对象。
- **不再使用**：`io.github.itoseo:coui`、自绘液态玻璃（runtime shader / backdrop 捕获）、
  `BasicText + clickable` 这类伪控件。旧实现已删除。


## 下载层（vc156 起）

`native/Net.kt` 是唯一的下载出口：`pickFastest` 并行测速挑镜像，`download` 开 6 路
`Range` 分片、断点续传、进度带速度。`RootfsStore.download` 与 `OciImage.extract` 都走它。
判定"是否支持分段"用 `Range: 0-0` 是否返回 206，不靠猜。

## 本地 Windows（vc156 起）

`native/WinLocal.kt`：`.exe` / `.zip` / SAF 目录树三种来源统一成 `Imported(kind=EXE|APP|PREFIX)`，
`placeInto` 决定落到容器的 `opt/`（程序）还是 `wine/`（Wine 前缀）。Windows 内核不可启动这一点
在界面文案里写明，不做"能装 Windows"的暗示。
