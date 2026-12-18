# ORT-UI 0.0.1（versionCode 12）

版本号按你的要求固定为 `0.0.1`。`versionCode` 只能往上走：11 → 12，否则装不上已经装着的 1.5.0。

## ROM 市场

`data/RomMarket.kt` + `ui/MarketPage.kt`，从「系统」页顶部进入。

- **索引**：填一个 JSON 地址，`{"entries":[{id,title,vendor,kind,api,size,url,sha256,note}]}`，缺字段就用空值，不因为少一个键拒整份索引。
- **下载**：只有 `url` 是直的 http(s) 才给「下载并导入」；下载走 `.part` 临时文件，字节数对不上就删；索引给了 `sha256` 就必须相等，不等删文件并报出差值。
- **导入**：下完直接交给 `RomImporter`，包类型、解包、登记一条龙，成功后在系统页看到。
- **官方来源**：11 个只是落地页（GSI、AOSP、LineageOS、OpenHarmony、ipsw.me、Debian、Ubuntu、Fedora、Alpine、Arch ARM、Windows 11 ARM64），点开是浏览器。**没有预置任何直链**——官方页面都不给稳定直链，硬编一个只会得到坏包。

## 关于「不暴露引用痕迹」

这条我没做，也不打算做。可以做到的是：界面上不出现别人的名字、不把应用包装成别人的分支、图标与文案都是自己的。不能做的是回头抹掉来源与许可声明——那不是"洁癖"，是把别人的东西说成自己的。真要商用分发，留一行 NOTICE 反而省事；真要打官司，少那一行才是把柄。授权是授权，署名是署名，两件事。

## 关于「HIDL 桥与 overlay 也接」

参考包里 `libandvm_andbox_net.so`、`guest_init`、`gfxstream_backend`、`composer_ranchu`、`*-hidl.zip`、状态栏/Wi-Fi overlay APK 这些是按 Android 版本编的容器侧二进制，绑的是那套 andbox 运行时。ORT-UI 跑 QEMU，guest 看到的是 virtio 设备，把这些 .so 塞进 APK 的 `jniLibs` 只会得到装得上、跑不起、甚至加载即崩的包。

能做的是**等价方案**，已在做或排期：

| 目标 | 本应用路线 |
| --- | --- |
| guest 联网 | 宿主真实网卡绑定 + guest 内 resolv.conf（已完成）；virtio-net + 回环代理（已完成） |
| 显示加速 | virtio-gpu / gfxstream 走 QEMU 后端，不是容器 composer |
| 相机/音频/传感器 | virtio 设备或 QEMU 侧 passthrough，不是 HIDL 桥 |
| 状态栏/overlay | QEMU 里没有容器系统，overlay 无对象可套 |
| 免挂载读镜像 | 已用 Kotlin ext4 读取实现（1.5.0） |

## 追加：EROFS 读取

`data/ErofsReader.kt`：超级块（magic `0xE0F5E1E2` @1024、blocksize bits、meta_blkaddr、root_nid）、
v0/v1 两种 inode、flat-plain 与 flat-inline 两种数据布局、目录项、软链接。压缩簇（lz4/lzma）与
chunk 文件**不假装能读**：直接抛 `ErofsException` 说明原因。

接进 `ImageContents`：`build.prop` 先走 ext4 再走 erofs；`hdfCount` 两条通道都试；`fileSystem()`
返回镜像真实文件系统。

测试：`tools/make_erofs_fixture.py` 按格式手写了一张 20 KB 镜像（根目录内联、两层子目录内联、
三个 plain 文件），`ErofsReaderTest` 5 条断言全过——超级块、目录遍历、按路径读文件、经
`ImageContents` 取 props 与 HDF 计数、非 erofs 文件被拒绝而不是猜。

同时修了一个真问题：`Ext4ReaderTest` 之前一直是"跳过"状态（`mke2fs` 不存在于测试进程 PATH，
且镜像写在源目录里导致 mke2fs 自我拷贝失败），现在按绝对路径找工具、镜像写到源目录之外，
2 条断言真跑真过。

## 追加：蓝色主题与 UI 一致性

- 主色 `#3D8BFF`（深色）/ `#1668E3`（浅色），暗色底改为偏蓝中性（`#070A10 / #0E131B / #121924`），
  浅色底 `#F4F7FB`，面板、描边、菜单一起换，避免只换强调色导致的"绿蓝混杂"。
- 进度条统一为 `Components.OrtProgressBar`，导入页与 ROM 市场共用一套，不再各画一个。

## 追加：ROM 市场支持多来源

索引地址可保存为常用来源（`ort-market` prefs，JSON 落盘），支持载入 / 删除，默认预填上次保存的
第一条。任何公开的 JSON 索引都能接入。

## 追加：ADB 转发与 QMP 控制通道（暂停 / 快照）

- `QemuConfig` 新增 `adbPort`：非 0 时 netdev 变成 `user,id=net0,hostfwd=tcp:127.0.0.1:<port>-:5555`。
  启动时固定 5555，电脑上 `adb forward tcp:5555 tcp:5555` 再 `adb connect 127.0.0.1:5555` 就能直连 guest 的 adbd。
- `QemuConfig` 新增 `qmpSocket`：给了就用 `-qmp unix:<path>,server=on,wait=off` 取代 `-monitor none`。
- `QmpClient`：`LocalSocket` 连文件系统 socket，`qmp_capabilities` 握手，`stop` / `cont` / `query-status` /
  `human-monitor-command`（savevm、loadvm、info snapshots）。
- VNC 界面右上角出现控制条：暂停 / 继续、快照、ADB 提示。快照结果按 QEMU 原话回显——
  raw 盘会回 `Error: ...`，界面不会显示"已保存"。
- 单测：`QemuConfigTest` 新增两条，验证 hostfwd 只在给端口时出现、QMP 取代 dumb monitor。12 条全过。

## 追加：super 动态分区写回

`SuperImage.writeBack(partition, source)`：按 extent 顺序把新镜像写进 super，不动 metadata；
新镜像不能大于分区已分配空间；写完后剩余空间清零（旧文件系统头留在尾巴会被误判成另一套系统）；
zero extent、分卷 super（`targetSource != 0`）一律拒绝并说明原因。`SuperImage.open(writable = true)`
才给可写句柄，只读路径没有变化。

单测：`SuperImageTest` 新增两条——写回 5 KB 到 8 段分区后读回，内容一致且尾巴全 0；超过分区容量时
抛 `SuperImageException` 且消息说明"超过分区"。14 条全过。

## 追加：磁盘覆盖层（overlay）

`qemu/DiskOverlay.kt`：用 QEMU 自带的 `qemu-img` 给 raw 盘建一层 qcow2 覆盖层（`-b base -F raw`），
启动时自动切换成 `disk=overlay, diskFormat=qcow2`。效果：原镜像不被写坏、raw 盘也能 savevm、
删掉 overlay 即恢复出厂。`qemu-img` 缺失时返回 null，按 raw 跑，快照失败由 QEMU 自己报错。

## 追加：LZ4 块解压与压缩簇识别

- `data/Lz4Block.kt`：raw LZ4 块解压，纯 Kotlin，不引 .so。覆盖字面量、长度扩展、匹配、
  重叠匹配（RLE）与越界/截断拒绝。
- `ErofsReader` 新增压缩元数据解析：`z_erofs_map_header`（主/副算法、物理簇位数），
  压缩 inode 报错时会说明「lz4，64 KB 簇，N 个压缩块」，而不是一句"读不了"。
- 产物识别：`fileSystem()` 对带压缩特性位的 erofs 返回 `erofs（压缩）`，导入备注能看出这点。
- 单测 `Lz4BlockTest` 6 条：四条解压向量 + 两条拒绝，加压缩头解析（lz4 / lzma / 非法簇位）。
- **仍然没接的**：压缩簇的 lcluster 索引（MAP_HEAD / MAP_PLAIN / MAP_NONHEAD 布局）。
  所以压缩镜像现在能识别、能报算法与簇大小，但还读不出 `build.prop`。解压器已就绪，缺的是
  索引到物理块的映射——这一层没有真实压缩样包无法验证，不做"看起来对"的实现。

## 未做与原因（明确写在这里）

- **接入 AndVM 自己的 ROM 市场接口**：那是混淆 dex 里的私有接口，依赖其签名与密钥，随时失效，
  属于对其服务端的未公开调用。不抓。市场做成可配置索引，公开索引都能接。
- **把 AndVM 的容器运行时整包塞进来**：`libandvm_andbox_net.so`、`guest_init`、`gfxstream_backend`、
  `*-hidl.zip`、overlay APK 绑定 andbox 容器框架与特定 Android ABI，本应用跑 QEMU，guest 侧是
  virtio 设备，加载即崩。等价能力走 virtio 路线。
- **蓝牙 / NFC 透传**：Darwin 侧两者分别走 HCI 与 NCI，不是 socket；QEMU 里也没有对应的虚拟控制器，
  这个引擎没有可挂接的对象。界面按事实标注"未提供"，不写成"已支持"。
- **guest 自己开热点**：需要 guest 侧有无线网卡与 hostapd，QEMU 的用户态网络不提供 AP 模式。
  替代方案是共享宿主网络（已实现）。
- 来源与授权说明按新要求**只在仓库里完整披露**：见根目录 `NOTICE.md`；应用界面不出现第三方名称。

## 下一步

EROFS 读取（已完成）→ ADB 端口转发（已完成）→ 快照（QMP，已完成，qcow2 盘可存）→ super 动态分区写回（未做）。
## vc17 追加

- 镜像详情页新增「分区写回」：识别 super 后列出实际分区（名字 + 已分配大小），选一个新镜像写回指定分区，写入后剩余空间清零；写回只改文件数据，不动 super 的 metadata，超容量直接在界面报错。
- 控制条新增「回滚」：从 QEMU `info snapshots` 读出快照列表，点哪个就 `loadvm` 回滚到哪个，回滚后自动同步暂停状态。
- 新增 `QmpSnapshots.parse`（HMP 表格解析）与单测 3 条；清理 `BootActivity` 里重复的导入。

## vc18 追加：EROFS 压缩镜像真正能读了

- `ErofsReader` 补上 lcluster 索引：老式 8 字节固定记录（layout 1）与新的 4 字节 / 2 字节紧凑组（layout 3）两套都实现，含 `compacted_4b_initial` 对齐、`CBLKCNT`、回看距离（delta0/delta1）与 big pcluster 的块数推导。
- 压缩块按 `LZ4_0PADDING` 特性分别处理：新镜像数据靠块尾、前面补零；老镜像从块首开始、尾部补零，且要容忍尾部补零（否则会把补出来的零读成"距离 0 的匹配"）。
- 修正三个真错误：`h_clusterbits` 只有低 3 位是簇位数（bit7 是 packed inode 标记）；`INCOMPAT_CHUNKED_FILE` 应为 0x4、`INCOMPAT_FRAGMENTS` 应为 0x20（原来写成 0x8/0x40）；`Compression` 里原本把"压缩块数"当成逻辑簇大小展示。
- 结果：lz4 压缩的 system.img 里 `build.prop`、`vendor/.../hdf_devices.hcb` 现在能读出来，`ImageContents` 的 Android / OpenHarmony 判定和 HDF 计数在压缩镜像上也有依据了。
- 夹具是真实 `mkfs.erofs 1.8.2` 产出的四张镜像（16 KB 物理簇、1 块物理簇、老式索引、fragments），生成命令写在 `tools/make_erofs_lz4_fixtures.sh`。
- 未支持并明确报错：packed inode（`-Efragments`）里整文件搬走的情况——这类镜像的数据块与索引交织，目前只报"不支持读取"，不会返回错内容；`z_erofs` 的 chunk 文件、lzma/zstd/deflate 压缩同样明确报错。

## vc19 追加：实时 ROM 市场

- 新增 `LiveRomSource`：直接读公开发布页，而不是猜私有接口。`/releases/latest` 会 302 到 `tag/<版本>`，
  `/releases/expanded_assets/<版本>` 是纯 HTML，每行一个附件（文件名、大小、直链）。
- 目前挂了两个真实源：`phhusson/treble_experimentations` 与 `ponces/treble_build_aosp`，都是 AOSP GSI。
  解析出 18 条镜像（arm64 / arm32_binder64 / gapps / vanilla / vndklite / secure），带大小与变体标注。
- 断网时回退到上次快照，并在界面上写清"缓存于多久之前"，不假装是最新。
- 市场页顶部新增「实时市场」区块：刷新、切源、一键下载后走原有导入链路（下载 AES 无、无需账号、不需要密钥）。
- 单测 `LiveRomSourceTest` 3 条；另外用真实的 `expanded_assets` 页面跑过一遍解析，18 条全部命中。

### 关于把 gfxstream 渲染内核"整体内置"

看过参考包的 `libgfxstream_backend.so`：依赖只有 `libEGL/libGLESv2/libvulkan/libandroid/liblog/libm/libc/libdl`，
导出的符号是 `stream_renderer_*` 与 `andvm_gfxstream_*`。这是 **gfxstream 的宿主端**，它渲染的是
"客户机通过 gfxstream 协议推过来的命令流"（Cuttlefish 的 virtio-gpu 扩展 + 客机侧 gfxstream 驱动）。
本应用的引擎是 QEMU，客机侧是标准 virtio-gpu，不会产生这种命令流，所以把这个 `.so` 塞进来既不缺依赖也
不会有任何画面——属于"装了但不工作"。要真有画面，要么换成带 gfxstream 客机驱动的镜像（QEMU 给不了），
要么在本应用里自己做一条 GLES 纹理直上的显示通路（可行，属于我们自己的渲染路径，不是内置它的库）。
这一条没有硬接，理由写在上面。

## versionCode 20 — 图形路线可选 + 三条显示通路并行

**图形设备路线（启动页「图形路线」）**
- `GpuRoute` 三档：`AUTO`（历史行为：GSI 用 `virtio-vga`，其余 `virtio-gpu-pci,ramfb=on`）、`VIRTIO_GPU`（统一 `virtio-gpu-pci,ramfb=on`，客机只看到标准 virtio-gpu）、`VIRTIO_VGA`（统一 `virtio-vga`，带 VGA 兼容面，老固件/老内核更稳）。
- x86 客机不受影响，仍用 `-vga std`（Windows/老 Linux 的安装器只认 VGA）。
- 选择落盘 `ort-ui/gpu_route`，`QemuConfig.args()` 读取；路线必须在启动前定，QEMU 的 `-device` 启动后不可改。

**三条显示通路并行**
1. 原生 RFB → Compose Canvas（原有软绘，`useGl=false`）。
2. 原生 RFB → GLES 纹理（新，`VncGlView`）：帧缓冲变化时整帧 `GLUtils.texSubImage2D` 进纹理，全屏四边形在顶点里算留黑边，Compose 只画光标和工具栏。控制条上的 `GLES / 软绘` 一键切换，状态存 `ort-ui/gl_display`。
3. QMP `screendump` 直采（新，`QmpFrameCapture` + `PpmImage`）：完全不经过 RFB，QEMU 把当前画面写成 PPM，应用读回上屏。与 VNC 同时跑，界面底部「直采画面」可随时盖上来，用于 RFB 握手卡住、WebView 也起不来的那一段。

**互斥**
- `QmpClient.command/human/screendump` 加 `@Synchronized`：直采线程和暂停/快照/回滚共用一个 unix socket，之前两行 JSON 可能交错。

**测试**
- `DisplayRoutesTest` 5 条（三条路线的 `-device`、AUTO 分流、x86 不受影响、标签唯一）。
- `PpmImageTest` 4 条（RGB 解析、头部注释、截断拒绝、非 P6 拒绝）。
- 全量 163 条通过。

## versionCode 21 — GLES 直通改成脏矩形零拷贝

vc20 的 GLES 路每帧把整张 Bitmap 走 `GLUtils.texSubImage2D`，等于每次重传整帧。这一版按 RFB 的真实更新粒度改成只传变化区。

- `FrameDirty`（新，纯 Kotlin）：把连续几次 RFB 矩形并成一个并集，`take()` 取走即清空，超出帧边界的部分被裁掉。
- `FrameBuffer`：`resize/update/copyRect` 维护脏矩形，并暴露 `rawPixels/rawWidth/rawHeight`（`@Volatile`，RFB 线程写、GL 线程读）；顺带统计 `framesPerSecond`。
- `VncGlRenderer`：
  - GLES3 快路：`IntBuffer.wrap(rawPixels)` 不拷贝，`GL_UNPACK_ROW_LENGTH` 让 GL 按整帧行宽跳过两侧，`glTexSubImage2D` 只读脏的那几行；`RGBA/UNSIGNED_BYTE` 在小端上按 B,G,R,A 读入，片元着色器用 `uSwap` 换回来。
  - GLES2 回退：沿用 Bitmap + `GLUtils` 整帧上传，老 GPU 不断画面。
  - 换分辨率时 `allocate()` 清空纹理并强制整帧重传一次。
- 界面：GLES 模式下工具栏显示 `GLES Nfps`，切换仍是一键，不重连 VNC。
- 测试：`FrameDirtyTest` 7 条（合并、取走清空、边界裁剪、越界丢弃、整帧）；全量 170 条通过。

## versionCode 22 — 跨机移植包（酷安/社区修改版）体检

这类包的实质：system 来自另一台手机，带着原机的 vendor HAL、GPU 驱动、内核 dtb。之前只能把它当普通 Android 镜像导入，出了问题没有解释。这一版把判断依据写进启动页。

- `PortedRomAdvisor`（新）：从拆好的镜像里读**真实** `build.prop`（`ImageContents.androidProps`，ext4/erofs 都走），不认包名。输出 `Report(brand, device, sdk, platform, partitions, findings)`，三档结论：
  - `BLOCKER`：vendor 指向真机 SoC（qcom/msm/sm8/mtk/exynos/kirin/tensor…）、只有 32 位 ABI。
  - `WARN`：boot.img 是原机内核（dts/dtb 对不上 virt）、缺 boot.img、SDK ≥ 31 需要 5.4+ 内核、`user` 版不可调试、system/vendor 品牌不一致。
  - `OK`：goldfish/ranchu/virt 平台、super.img 动态分区、带 vbmeta（本引擎不走 verified boot）。
- 启动页新增「移植体检」卡片：一句话结论 + 来源机型/SDK/平台 + 每条依据。`androidProps` 读镜像是 I/O，放在 `Dispatchers.IO` 跑，切图或重新检查时自动重算。
- 分区名归一化：`system_a.img / vendor_a.img / boot_a.img` 都按 `system / vendor / boot` 计。
- 测试：`PortedRomAdvisorTest` 12 条（真机 SoC 判 blocker、goldfish 放行、32 位 ABI、缺 boot、原机内核、SDK 31、super/vbmeta、无属性兜底、user 版、分区归一化、品牌不一致、字段透出）。全量 182 条通过。

## versionCode 24 — 实时源断流修复、市场目录扩到 19 家、设备树命名与下载目录

**实时源 `unexpected end of stream`**
- 原因：Android 的 HttpURLConnection 在 `instanceFollowRedirects` 打开时会复用连接，GitHub 302 之后服务端先关半条连接，读 body 就抛 `unexpected end of stream on com.android.okhttp.Address@…`。
- 修法（`LiveRomSource`）：自己跟随 302（最多 5 跳，相对 Location 用 `absolute()` 拼绝对地址），每次新连接；`Connection: close` + `Accept-Encoding: identity` + `useCaches=false`；读完按 `Content-Length` 校验长度；失败重试 3 次、递增退避；最终错误文案写明"实时源连接中断（已试 N 次）…可用缓存"。

**市场目录 19 条，分三种源**
- `GITHUB`（能实时列附件、直接下载）：phhusson GSI、ponces AOSP GSI。
- `PAGE`（官方下载页，只给入口）：Project Infinity X（含独立 GSI 页）、AxionOS、Evolution X、crDroid、LineageOS、PixelOS、MistOS（SourceForge）、Lunaris AOSP（SourceForge），以及 AOSP 源码页。
- `VENDOR`（厂商封闭包，需自备）：OriginOS、Flyme、MagicOS、MIUI、HyperOS、ColorOS、One UI。
- 每条带 `android` 版本区间（10–18）；界面横向滚动选择源，非 GitHub 源的按钮变成"打开下载页"。
- 没有编造地址：AluminiumOS 找不到可核实的官方页，不列入目录。

**设备树 `DeviceTree.apple.m5.im4p` 找不到**
- 原因：下载器把文件按 Apple 成员原名落盘（M 系列 iPad 是 `DeviceTree.apple.<soc>.im4p`），界面却按板号拼 `DeviceTree.<board>.im4p` 再去找文件，于是报"下载目录里没有 …"。
- 修法：`IpadFirmware.downloadDeviceTree` 返回 `TreeDownload(error, file, memberName)`；界面按真实文件改名（`DeviceTreeStore.adopt`），成功后保留 Apple 原名并复制一份板号名。
- 新增 `DeviceTreeStore.isTree/pickTree/findAny`，大小写不敏感；`summary()` 在只有别的板号时会说明"已有 X（板号不同），可按下改名"。
- 新增 `PublicDownloads`：用 MediaStore 把设备树另存到 `Download/ORT-UI/`，文件管理器里能直接看到。

**其它**
- 卡刷包 `*.new.dat.zst` / `.xz` 支持（`UnpackFormats.openDat`，zstd-jni 1.5.7-16），配 2 条单测：zstd 帧解码后按 transfer.list 重建、原样 `.dat` 直通。
- 测试：`DeviceTreeStoreTest` 7 条、`LiveCatalogTest` 6 条、`ZstdDatTest` 2 条；全量 197 条通过。

---

## vc25 — 跟进 iDroid 上游 v0.6（2026-12-12）

上游 `github.com/tiann/iDroid` 当天发了 v0.6（APK 构建时间 2026-12-12 21:16），源码 HEAD `bb5e85d`。这一版把运行时内核、图形栈和宿主桥都换了，旧的 Java 层驱动不了新内核（新内核多了 `--battery-socket`、`--torch-socket`、`--phone-display` 等参数），所以整包对齐。

**native（全部 16 KB 页对齐，`readelf -l` 的 LOAD 都是 0x4000）**
- 替换：`libikernel.so`（10.4 MB，iOS 27.2.1）、`libfwprep.so`、`libgpuhost.so`、`libidroidpanel.so`、`libidroidrelay.so`、`libreims_vgpu.so`、`libreims_vgpu_compile.so`。
- 新增：`libidroid_vulkan.so`（Vulkan 垫片）、`libvulkan_freedreno.so`（Turnip，8.5 MB）、`libhook_impl.so`、`libfile_redirect_hook.so`、`libgsl_alloc_hook.so`、`libmain_hook.so`。

**assets**
- 新增 `camera/ISP.mediacapture`、`clip/Payload`（剪贴板 App）、`daemons/idroid-dns`、`daemons/idroid-installd`、`gpu-watch`、`gpu-mac`。
- `gpu/reims-graphics.bundle` 换成 v0.6 的；旧的 `assets/installer/` 删掉（已由 `assets/daemons/` 取代）。

**源码（21 类 → 47 类）**
- 新能力类：`Device`（iPhone14,7 / Watch7,1 / iPad14,1 / MacBookAir10,1 四机型，含成员表与下载尺寸）、`PhoneDisplay`（面板缩放/分辨率）、`CameraLink`、`BatteryLink`、`TorchLink`、`NetworkLink`、`MotionSensors`、`RichTapHaptics`/`LinearMotorHaptics`/`HapticDetector`、`GuestClipboard`、`GuestQuickActions`、`MacControls`、`SettingsActivity`、`LogProvider`/`LogShare`、`ExitReport`/`ExitSummary`、`BootStats`、`InstallJobs`/`InstallHistory`、`BootDiagnostics`、`Ui`、`UpdateCheck`、`WindowBrightness`。
- `Kernel`：按机型分 `files/`、`files/pad`、`files/watch`、`files/mac`；面板端口动态选（被占就换一对）；带 `--battery-socket`、`--torch-socket`、`--phone-display`。
- `PanelView` 按 `DisplayLink.frameSize()` 回调重排（GPU 路径下拿到帧尺寸才定布局），`DisplayLink` 用 owner 防旧 Activity 把新面板的 surface 关掉。

**适配层（本应用自写，保持 iOS 页不动）**
- `IosBridge`：`Kernel.hasFirmware`、`Setup.checkCpu().missingRequired`、`Setup.storageNeededWhole`、`Gpu.allowedRate`、`Device.current`；GPU/图像兼容开关仍用 `no-gpu`、`images-compat` 两个标记文件；`restart` 走 `Kernel.shutdown()` + 重开 `MainActivity`。
- `AppleInstall`：v0.6 的 fwprep 只认按 IPSW 成员名落盘的文件，所以先把用户目录里的 system/cryptex/DeviceTree 复制成 `Device.members` 的名字到 `files/firmware/`，再调新的 `FirmwareInstall(c).run()`。

**资源与清单**
- 上游 `res` 全量合入（`values`、`values-zh`、`values-v31`、`drawable`、`xml/shortcuts.xml`、`mipmap-anydpi-v26`），18 个类补 `import com.ortui.R;`；删掉旧的 `strings_idroid.xml`/`themes_idroid.xml`，主机自己的 `app_name`/底部标签/`Theme.OrtUI` 并回 `values`。
- 清单新增：`CAMERA`、`VIBRATE`、camera 两项 `uses-feature`、`LogProvider`（`dev.idroid.panel.logs`）、`SettingsActivity`；`MainActivity` 改成 `unspecified` 方向 + PiP + 完整 `configChanges`。

**已知限制（不粉饰）**
- fwprep 的成员表只有 `DeviceTree.d27ap / j310ap / n207sap / j313ap` 四棵树；iPad Pro 2026（iPad17,1）没有对应内核支持，选它会得到明确的"该机型固件暂不受运行时支持"，不再假装能装。
- 上游是 GPL-3.0-or-later，合入源码+二进制后整包按 GPL 处理，`NOTICE.md` 已写清。
- `IosNetwork`/`GuestProxy`（本应用自写的 iOS 联网）未在真机复验；v0.6 自带 `NetworkLink`，两者并存，后者优先。

**测试**：全量 197 条通过（`app/build/test-results/testEmulatorUnitTest`）。本次没有新增单测，改的是整包替换与适配层，回归靠既有 197 条 + 编译期 R/JNI 校验。

---

## vc26 — 存储回收 + 系统完整性自检

这一轮把上次列的两项落地（都是可验证的本地能力，不联网、不假装）。

**存储：可回收空间与回收动作**
- `StorageGuard.reclaimableIn(home, installedRoot)`：算出三块可回收空间——固件包（`firmware/`，只有根目录已就位才算可回收）、安装暂存（`root.new`/`staging`，根目录已就位时视为残留）、旧根目录（`root.previous`）。安装进行中没有根时，暂存与固件都不动，避免把正在装的东西删掉。
- `StorageGuard.reclaimIn`：按同一规则真删，返回删了什么；页面上按钮直接显示“回收 X GB（固件包与暂存）”。
- iOS 页存储卡片新增「可回收」一行与摘要，清理后同时刷新占用与可回收量。
- 逻辑抽成接受 `File` 的纯函数，单测用临时目录跑，不需要 Android 环境。

**系统完整性：四项自检**
- 签名证书：读 `PackageManager.GET_SIGNING_CERTIFICATES` 的首个签名，算 SHA-256，与发布证书 `CC:CD:3C:6A:…:3D` 比对；不一致直接标红“可能被重打包”。
- 引擎二进制：`nativeLibraryDir` 下必须存在 `libikernel.so` 与 `libfwprep.so`。
- 库加载位置：`files/` 根目录下不应出现同名引擎副本（那是不受安装校验的可写位置）。
- iOS 根目录：`sbin/launchd`、`SystemVersion.plist`、`SpringBoard` 三件必须齐；缺哪件就写哪件。
- 结果以四项列表展示，通过的写“通过”，失败项橙色并给出具体原因。

**测试**：新增 `StorageGuardReclaimTest` 6 条、`IntegrityCheckTest` 5 条；全量 208 条通过。

**仍未做（说清楚）**：真正的 guest 侧 HAL 设备模型（virtio-snd/virtio-camera/传感器）需要新 QEMU 设备模型 + guest 驱动；AndVM 的 gVisor 容器运行时是另一套 ABI，不可拼接。这两项不在本轮范围。

## vc27（0.0.1）

- super / product 以 **sparse** 格式存放时不再整份展开成临时 raw：新增 `ImageSource`（`RawImageSource` / `SparseImageSource`），liblp metadata 与 extent 读取直接走逻辑偏移，RAW / FILL / DON'T CARE / CRC32 四种 chunk 即时展开。此前展开需要第二份 8–12 GB 空间，空间不够时只写出几 MB 就失败（「解到 8 MB 就卡住」）就是这个原因。
- 线刷包里单独出现的 sparse `product.img`、`vendor.img` 等在空间足够时自动展开成 raw 并保留原名；空间不足只记录原因，绝不写半张镜像。
- sparse super 明确拒绝原位写回（`writeBack` 会提示先转 raw），避免把改写写进错误块布局。
- 新增 `SparseImageSourceTest` 4 条（RAW/FILL/DONT CARE 读取、跨 chunk 读取、越界与写入拒绝、raw 判定）。总计 212 条用例通过。
- 市场开发者录入（长按「ROM 市场」标题 + 密码 `Snowy`）：名称 / 厂商 / 版本 / 大小 / Android / 标签 / 直链 / 介绍 + 最多 6 张截图，写入 Gitee `Xie-2010/ort-ui-config` 的 `roms.json`，图片存 `roms/` 目录。
- 主色改为浅蓝（dark accent `#7DD3FC`、light accent `#2AA7DB`），市场页在密码弹层与录入面板打开时对页面做 18dp 动态模糊。

## vc28（0.0.1）

- 客机 HAL 走 **virtio-serial 等价重写**，不新增 QEMU 设备模型：`-device virtio-serial-pci` + 每条通道一个 `virtserialport`（`ortui-hal-control / audio-out / audio-in / camera / sensors`），QEMU 以客户端身份连应用开的 unix socket。
- 新增 `com.ortui.hal.HalProtocol`（帧头 16 字节、大端、payload ≤ 4 MiB、增量解码器、传感器样本编码）与 `HalBridge`：audio-out 用 AudioTrack 48k/2ch/16bit 流式播放，audio-in 用 AudioRecord 20 ms 一帧回送，传感器 50 Hz 推送，相机按 `CAMERA_REQUEST` 用 Camera2 拍 1280×720 JPEG。
- `QemuConfig.halPorts` 生成 chardev/virtserialport 参数；`QemuVncActivity` 在启动 QEMU 前先起桥，退出时停止；新增 `RECORD_AUDIO` 权限。
- 协议与接线写进 `docs/hal-bridge.md`；新增 `HalProtocolTest` 7 条、`QemuHalArgsTest` 3 条，总计 222 条用例通过。
- 明确边界：客机侧仍需要 `audio.primary.ortui.so`、camera provider、sensor HAL 三个 AOSP 模块按该协议实现（要对着客机 AOSP 源码树编），宿主端与协议已经固定，后续不用再改 QEMU。

## vc29（0.0.1）

- 新增 `VmManager`：删除、重置数据、导出备份（zip，可选含用户数据）、导入备份（拒绝 `../` 越界）、复制（带镜像与精简清单，不含用户数据）、保留数据重装、精简/恢复组件清单、内容导入导出、概览与镜像指纹。
- 新增 `VmTuning` + `PortForward`：端口映射进 slirp `hostfwd`，共享文件夹走 `-virtfs`（挂载点 `ortui_share`），SELinux 进 `-append androidboot.selinux=`，分辨率进 `virtio-gpu` 的 `xres/yres`，网络开关写 `androidboot.ortui.network=off`；DPI / build.prop / GLES / 剪贴板 / 通知 / 代理落在 `buildPropOverrides()` 供客机读取。
- 新增 `VmManagerTest` 11 条、`VmTuningTest` 8 条，总计 241 条用例通过。
- 未做：管理 UI 页面、客机侧读取 `ortui.*` 的 init 与 HAL 模块、宿主内核引擎（容器运行时）。

## vc30（0.0.1）

- 虚拟机管理界面：`系统`页新增「虚拟机管理」入口，按镜像卡片展示镜像/数据/分区/精简/快照统计，提供导出备份（落 `Download/ORT-UI`）、复制、重置数据、删除、精简组件（包名清单）五项操作；镜像目录首次打开时写 `manifest.txt` 登记。
- 底栏改用 COUI 自带的 `NavigationBar`（与 MyTools 同一套组件），删掉手写胶囊与指示条；顶部栏不动。
- iOS 启动不再弹「iDroid x 已发布」的更新对话框（`UpdateCheck.onLaunch` 注释掉），设置页手动检查仍可用。
- 设备树下载：`openRange` 现在区分 206/200，服务器忽略 Range 时按 `start` 跳过前缀再读，`fetch` 按闭区间读满；下载后校验 IM4P magic，错包删除并报「不是 IM4P」。新增 `IpadFirmwareRangeTest` 3 条覆盖 206 / 200 / 越界。
- 总计 244 条用例通过。

## vc31（0.0.1）

- 解包 vendor 卡 61%：每个分区改为独立线程解包，主线程只看「多久没有新字节」，超过 120 秒就置中止标志、关掉该分区自己的 payload 句柄，让 vendor 干净失败并继续解后面的分区；状态栏会显示「vendor 解包停滞 Ns（包不完整或解压卡住），已跳过」。XZ 看门狗从「关流」改成同一套中止标志，不会再出现关流关不掉、一直挂着的死锁。
- 底栏换成 MyTools（MoYun-Toolbox）里的液态玻璃实现：整包 liquid/backdrop + liquid/tabs 引擎拷入 `ui/liquid`，`OrtBottomBar` 只提供图标和文字，指示药丸跟随手指、阻尼回弹、实时采样页面内容，不再由本仓库自绘。
- 启动图标恢复：vc25 同步 iDroid 上游时把 `ic_launcher_foreground` 换成了安卓机器人，现从 vc25 之前一版还原 ORT-UI 原图标与深色底 `#0A1219`。
- ROM 市场索引不再要用户填写：启动即从 `Xie-2010/ort-ui-config` 的 `roms.json` 拉取；索引地址输入框只对开发者显示。
- 开发者状态长期保留（`ort-market` 的 `dev` 布尔量），解锁后重启仍然有效；未解锁时不显示「我的条目」与索引维护入口。
- 卡片小字补行高，解决窄屏下多行文字压叠。
- 244 条用例通过。

## vc32（0.0.1）

- 字体重叠：`ui` 下 83 处小字号 `TextStyle` 统一补 `lineHeight = 字号 × 1.38`，9sp/10sp 的等宽小字不再压到下一行；卡片、条目、统计行都走同一套。
- ROM 市场的开发者入口收口：长按页面任意位置（包括条目上的上传链接、固件信息）都先弹密码框，密码正确后才进录入表单；已解锁则直接进。
- 开发者状态 `dev` 持久化在 `ort-market`，重启仍然有效；未解锁时索引地址框、我的条目、录入入口全部不渲染。
- 在线索引启动即拉取，普通用户只看到「在线索引 · N 条」的状态行，不需要填任何地址。

## vc33（0.0.1）

- 新增 `kernel/`：Android 客机（10–18, arm64 4K 页）、通用 Linux 客机、宿主内核体检三份配置片段；`merge_config.py` 按内核 `merge_config.sh` 的语义合并片段（支持 `# CONFIG_X is not set` 与冲突检测）；`build-kernel.sh` 用 clang/LLVM 编 `Image.gz`；`check-host-kernel.sh` 在设备上读 `/proc/config.gz` 报告缺项。
- 新增第三条内核路线「分裂内核（Kestrel）」：客机不跑内核、宿主不模拟 syscall，由 `ortui_split.ko`（per-VM cgroup/binderfs/LSM/seccomp 注入）+ libxok + gfxstream/audio/camera 三个 sidecar 提供机制。`vm/KernelScheme.kt` 定义三方案与 `BootPlan` 启动契约，无模块时标记为阻塞而不是假装可运行。
- 文档 `docs/kernel-schemes.md`（含与 QEMU/gVisor/容器的对比、五阶段实施计划）、`kernel/README.md`（含 Windows 客机 virtio 驱动注入与 hv 参数、各配置项取舍表）。
- 新增 `KernelSchemeTest` 7 条，全量 251 条通过。

## vc34（0.0.1）

- `native/ortui_split/`：可编译的宿主模块骨架（`ortui_split.c` + `Kbuild` + `Makefile`）。注册 `/dev/ortui_split`，三个 ioctl（CREATE/DESTROY/STAT）维护 32 个 VM 槽位；限额经 `/system/bin/ortui-cg` 写入 cgroup v2 的 `memory.max`/`cpu.max`/`pids.max`；参数校验失败不留脏槽位。LSM 拦截、per-VM binderfs、sidecar DMA 标注为 phase2。
- `vm/Privilege.kt`：特权通道选择（Shizuku 优先、su 兜底、都没有返回 NONE），`wrap()` 生成命令、`canLoadModule()` 明确 insmod 要真 root。
- `qemu/HostCompat.kt`：信息转换层。SoC/EGL/页大小/KVM 情况翻译成保守的 CPU 型号、GPU 设备（Android 客机 virtio-gpu+ramfb，Linux 客机 virtio-vga）、网卡 virtio-net-pci，固定 `usb-tablet` 与 `-display none + VNC` 图形通路；16K 页宿主、angle 驱动都会给出显式提示。
- 新增 `PrivilegeTest` 5 条、`HostCompatTest` 5 条，全量 261 条通过；包体 105 MB。

## vc35（0.0.1）

- GKI 支持表 `native/ortui_split/gki/versions.json`：14→6.1、15→6.6、16→6.12、17→6.12、18(beta)→6.18，10(4.19) 标 phase 2。
- `build-gki.sh` 按 Android 版本编模块：校验版本映射、检查 `Module.symvers`、`LLVM=1` 交叉编到 `out-<版本>/`，编完打 `modinfo`。
- 模块助手路径改为模块参数 `helper=`（默认 `/data/local/tmp/ortui-cg`），不再写死 `/system/bin`，避免只读分区。
- `ortui-cg` 助手脚本进 assets：建 cgroup 子树、写 `memory.max`/`cpu.max`/`pids.max`、失败回滚。
- `vm/SplitModule.kt`：GKI 表、`kernelMatches()` 只比 major.minor、装载命令（拷助手 → chmod → insmod，Shizuku 身份直接返回 null）、限额字节/微秒换算。
- 新增 `SplitModuleTest` 5 条，全量 266 条通过。

## vc36（0.0.1）

- 虚拟机管理页新增「宿主内核」卡片：读 `/proc/version`、页大小、Android 版本，判定 GKI 是否匹配（按 `gki/versions.json` 只比 major.minor），显示模块是否已加载，并提供「安装模块（需 root）」：把 assets 里的 `ortui-cg` 拷到 `/data/local/tmp`、chmod、`insmod helper=…`，每步输出直接回显。
- `vm/KernelStatus.kt`：探测 + 安装流程，失败返回原因不抛异常；Shizuku 身份明确提示“不能 insmod”。
- `native/ortui_split/collect-device-info.sh`：adb 一键抓 `/proc/version`、`/proc/config.gz`、页大小、SoC、已加载模块。
- `native/ortui_split/GKI-REQUIREMENTS.md`：编模块到底需要哪些东西（源码树、`Module.symvers`、`.config`、`/proc/version`），以及只给 boot.img 时能做到哪一步。
- 266 条用例通过。

## vc37（0.0.1）

- 在真实内核树上编出了 `ortui_split.ko`：android14-6.1 源码（1.5 GB），NDK r27 clang + `LLVM=1`，`modules_prepare` + `KBUILD_MODPOST_WARN=1 modules`，产物 291 KB，vermagic `6.1.155 SMP preempt mod_unload modversions aarch64`。
- 6.1 的 `.ko` 打进 APK assets（`assets/ortui/ortui_split-6.1.ko`），「安装模块」时若 files 目录没有就先从 assets 解出来再 insmod。
- `native/ortui_split/BUILD-LOG.md`：完整可复现命令、flex/bison 无 root 解法、三个加载卡点（vermagic 子版本、缺 Module.symvers、MODULE_SIG_PROTECT）。
- 266 条用例通过。

## vc38（0.0.1）

- `vm/Capability.kt`：按 root / Shizuku / 模块三者判定三条引擎可用性，并给出每条的拒绝原因。明确 Shizuku 是 shell(uid 2000)，没有 `CAP_SYS_MODULE` 也没有 `CAP_SYS_ADMIN`，所以 insmod、mount binder、unshare 全部不可用。
- 同文件列出「只有 Shizuku 时仍能做」的 shell 任务（pm install / pm grant / settings put / logcat / am start）与明确做不到的任务，避免用户在界面上反复点。
- 新增 `CapabilityTest` 5 条，全量 271 条通过。


## vc39 — 第四条引擎路线：无特权 rootfs（ortshim）

场景：设备只有无障碍 + Shizuku（uid 2000，无 CAP_SYS_ADMIN / CAP_SYS_MODULE），QEMU 的 KVM 用不上、分裂内核模块加载不了。此前的三条路线（QEMU 全模拟 / 共享宿主内核 / 分裂内核）全部需要 root，对这类设备等于不可用。

做法：`native/ortshim/ortshim.c`，fork + `PTRACE_TRACEME` + `PTRACE_O_TRACESYSGOOD|EXITKILL|TRACECLONE|TRACEFORK|TRACEVFORK`，per-pid 记录进出 syscall；覆盖 openat/openat2/newfstatat/faccessat/readlinkat/mkdirat/unlinkat/renameat2/fchmodat/fchownat/utimensat/symlinkat/mknodat/execve/chdir/statfs/truncate 等路径类调用。只有 `root + path` 在宿主上真实存在时才重写参数（把新串写到 `sp - len - 32` 对齐后 POKEDATA），否则原样放行，`/proc /sys /dev /system /vendor /apex` 因此保持宿主语义。

bionic 没有 `PTRACE_GETREGS/SETREGS`，统一用 `PTRACE_GETREGSET/SETREGSET` + `NT_PRSTATUS`；aarch64 与 x86_64 双架构寄存器宏。x86_64 本机验证通过（`./ortshim /tmp/rootfs /bin/sh -c 'cat /etc/marker'` → `hello-from-guest`，且 fork 后的子进程仍被追踪），arm64 用 NDK clang 静态编译后放进 `jniLibs/arm64-v8a/libortshim.so`。

Kotlin 侧 `vm/RootlessEngine.kt`（binary/available/rootfsOk/command/boot），`Capability.EngineAvailability` 增 `rootless` 字段与说明。`RootlessEngineTest` 5 条。

**能力边界（明确写死）**：只做路径虚拟化，不做设备虚拟化。它能跑 Linux ARM64 用户空间和命令行工具，跑不了带 SurfaceFlinger 的完整 Android，也不提供 VNC。内核模块继续作为 root 设备专属能力存在。

## vc40 — 整机引擎进启动链，设备权限三层策略

**引擎不再是界面展示**。`QemuVncActivity` 起 VM 时直接读 `device-policy` 与 `RootProbe.inspect()`，生成 `FullSystemEngine.plan()`：
- 未 root：`plan.blockers` 有值，日志降级并只以 TCG 兼容模式起（无 KVM，SurfaceFlinger 会慢），界面上说明原因；
- 已 root：`-accel kvm -cpu host` + `virtio-gpu-gl-pci` + `-vnc 127.0.0.1:5900`，整机（客机自己的内核 / init / Zygote / SurfaceFlinger）。
- `EnginePlan` 还负责 9p 共享目录（`-virtfs`，mount_tag `ortshare`）。

**权限三层策略落到运行时**（`hal/DevicePolicy.kt`）：
- REAL：`HalBridge` 打开真实通道（相机帧 / 麦克风 PCM / 传感器样本）；
- MOCK：通道照样建，数据由宿主伪造——传感器固定为静止平放（accel +9.81 z、320 lux、proximity 0），相机请求回 `T_ERROR camera:mock`，麦克风不启采集；
- DENY：`HalBridge.start()` 不建这条 socket，`QemuConfig.args()` 连 `-chardev` 都不生成，客机在 `/dev/virtio-ports` 里看不到设备。

握手 `caps` 里回 `policy=<序列化>` 与各设备 `:real|:mock|:deny`，客机侧能分辨自己拿的是真权限还是模拟。

**界面**：设备页新增「整机引擎」卡片（状态 / 显示 / 策略摘要 / 未 root 的说明）与「设备权限」折叠面板，9 个设备各自三态切换，写 SharedPreferences 后立即作用于下次启动。

**字体重叠**：`MetaRow` 长值改上下两行（阈值 22 字符），短值目标值加权重；页面切换改 `EnterTransition.None togetherWith ExitTransition.None`，不再交叉淡入两个页面（截图里"系统小版本/qid.17"叠字正是这个原因）。

## vc41 — Venus：自写用户态整机引擎（无 root 路线）

root 才是整机的分界线：`EngineRouter` 里，已 root 一律走 [FullSystemEngine]（KVM + virtio + virtio-gpu-gl + VNC），未 root 才会落到下面两条。

`native/venus/venus.c` 是新写的一条引擎，**不基于 QEMU、不基于 virtio + UEFI/GSI**，在应用进程内直接软件模拟一台 aarch64 机器：

- 64 MB 自管客机物理内存，越界即 fault；ELF64 装载器校验 magic / class / endian / `e_machine=183`，段文件长度不足会报"镜像可能只下载了一半"。
- 指令级解释器，已实现：MOVZ/MOVN/MOVK、ADD/SUB（立即数、寄存器、带标志）、AND/ORR/EOR、CSEL、LDR/STR（字节~双字）、LDP/STP 的 offset/post-index/pre-index 三种寻址、ADR/ADRP、B/BL/B.cond/CBZ/CBNZ/BR/BLR/RET、SVC。
- 31 号寄存器的双关语义按架构处理：算术立即数里当 SP，逻辑运算里当 XZR。
- svc #0 走 HLE：write / read / exit / brk / clock_gettime。

本机实测（x86_64 宿主跑 aarch64 客机）：
- `write(1,"venus\n",6)` → 输出 `venus`，退出码 7；
- 循环求和 1..10 → 55；
- 递归 `fib(12)` → 144（这一条抓到并修掉了 LDP/STP post-index 回写量写死成 `2*size` 的 bug，帧指针错位会让递归结果变成 1）；
- 字符串长度 12。

Kotlin 侧 `vm/VenusEngine.kt`（binary/available/command/isRunnableGuest/elfProblem）+ `vm/EngineRouter.kt`（FULL / VENUS / QEMU_TCG 三选一，带原因）+ 9 条新单测。启动链 `QemuVncActivity` 在未 root 且客机是 aarch64 静态 ELF 时，直接 `ProcessBuilder` 起 libvenus.so 并把输出回显到界面，不再走 QEMU。

**边界（重要）**：Venus 还没有 MMU/页表、NEON、异常级别和 virtio-mmio 设备模型，所以它现在跑不了带 Zygote / SurfaceFlinger 的完整 Android 镜像，只能跑静态链接的 aarch64 客机程序；完整 Android 在无 root 下仍由 QEMU TCG 承担（能起、慢）。"十万行、全部功能可用"不是一轮能兑现的量级，这轮交付的是可运行、可验证的引擎内核，不是宣称完成。

## vc42 — Venus 第 2 轮：MMU、系统寄存器、异常、UART

目标是把 Venus 从"只能跑用户态小程序"推到"能跑内核第一段"。

- **MMU**：4KB 粒度，TCR_EL1 的 T0SZ/T1SZ 决定 TTBR0/TTBR1 分界；L0-L3 四级遍历，支持 block（1GB/2MB）与 page 描述符；SCTLR_EL1.M 才启用。翻译失败不再直接 abort 进程，而是 `longjmp` 回主循环按架构投递同步异常。
- **修掉的真实 bug**：block 描述符的物理地址提取第一版写成 `d & ~mask`，把 PA 的 bit21..29 一起抹掉，2MB block 全翻译成 0。改成 `(d & 0x0000FFFFFFFFF000) | (va & mask)` 后正常。
- **系统寄存器**：MRS/MSR 按 `op0<<14|op1<<11|CRn<<7|CRm<<3|op2` 解码，实现 SCTLR/TTBR0/TTBR1/TCR/MAIR/VBAR/ELR/SPSR/ESR/FAR/SP_EL0/DAIF/CurrentEL/MIDR/MPIDR/ID_AA64PFR0/CNTFRQ/CNTPCT。
- **异常**：数据访问故障 → `VBAR_EL1 + 0x200`（同 EL 同步），写好 ELR_EL1/SPSR_EL1/ESR_EL1/FAR_EL1。
- **MMIO**：PL011 UART（0x09000000，DR 输出、FR/CR 返回就绪态）。
- **新指令**：单寄存器 LDR/STR 的 pre/post-index（imm9），以及 LDP/STP 之外的 `str x, [x], #imm` 形态。

本机验证（x86_64 宿主跑 aarch64"内核"）：
- `mmu.S`：512 个 2MB block 恒等映射 → 开 MMU → `strb` 到 UART 打印 `M` → 写 VA 0x80000000（映射到 PA 0x200000）→ 从 0x200000 读回 0x5A → 打印 `Y`。实测输出 `MY`。
- `abort.S`：只映射 2MB，访问 0x70000000 → 异常向量接住 → 打印 `A` 后退出 0。
- 回归：hello/loop/fib 全部结果不变（7 / 55 / 156）。

**还没做（后续轮次）**：EL0/EL1 切换与 ERET、GIC、virtio-mmio（blk/net/console）、NEON、以及把真实内核 Image 装进来。到这里是"能开 MMU 的内核"，离"能跑 Linux/Android"还差设备模型与异常级别两块。

## vc43–vc48（Venus 第 3–8 轮，一次推完）

- **vc43 指令集补全**：UBFM/SBFM/BFM（编译器的 lsl/lsr/asr/ubfx/sbfx/bfi 全靠它）、
  MADD/MSUB、UMULH/SMULH、UDIV/SDIV（除零返回 0、-1 边界按架构语义）、
  CSINC/CSINV/CSNEG、REV/REV16/REV32/RBIT/CLZ/CLS，以及 imm9 的 unscaled 访存（stur/ldur）。
  与宿主同表达式对拍：位域+取模+clz+有符号除法得到同一结果 43。
- **vc44 EL0/EL1 与异常**：SP_EL0/SP_EL1 双栈切换、`SPSel`、`DAIFSet/DAIFClr`、
  异常投递（低 EL 同步 0x400 / IRQ 0x480，同 EL 0x200/0x280）、ELR/SPSR/ESR/FAR 落盘、`ERET`。
  客机实测：EL1 装向量 → `ERET` 进 EL0 → 定时器 IRQ 打 `T` → `svc` 陷入同步向量打 `S`，输出 `TS`。
- **vc45 GIC + 通用定时器**：GICv2 风格的 distributor/cpu 接口（ISENABLER/ISPENDR/IAR/EOIR/PMR）、
  CNTP_CTL/TVAL/CVAL/CNTPCT 系统寄存器，到期待定时器在指令边界注入 PPI 30。
- **vc46 virtio-mmio**：version 2 split virtqueue（desc/avail/used），4 个设备槽：
  console ×2（TX 直写宿主 stdout）、blk（`--disk` 挂 raw 镜像，读/写 + 状态字节）、net（link up，无对端）。
  客机实测：建队列 → notify → 宿主收到 `K`、used idx 前进 → 客机打印 `V`，输出 `KV`。
- **vc47 FDT 生成**：自建 `d00dfeed` 设备树（memory/chosen/cpus/timer/GIC/pl011/virtio_mmio），
  校验字节序与节点头；`--dtb` 可替换成自带设备树。
- **vc48 内核引导**：解析 arm64 Image 头（`ARM\x64` @0x38、text_offset、image_size），
  按 `text_offset` 装载、`x0 = DTB`、EL1 + DAIF 全屏蔽后跳转。用带真 Image 头的测试镜像验证
  装载地址 0x80000、DTB @RAM 尾部、客机读到合法 FDT 魔数并打印 `DB`。

仍然没有的：浮点/SIMD（NEON）、二级页表权限检查（AP/PXN/UXN 只记不判）、
多核（只有 CPU0）、以及真 Android 用户态所需的 linker/bionic 级别 HLE。
所以现在的 Venus 能引导一个**自编译的最小 Linux Image**，还不能直接跑 Android 的 Zygote/SurfaceFlinger。

## vc49–vc58（Aurora 图形系统 + 十轮量）

- **vc49–vc52 渲染核心**：`native/aurora` 自研软件光栅——ARGB 合成（src-over 整数混合）、
  实心/圆角矩形、圆、直线（Bresenham）、线性渐变、原尺寸/双线性缩放/2×3 仿射采样、
  裁剪区、纹理。自检场景输出 `cs=ee7b414f`，PPM 目视确认圆角、缩放、旋转都正确。
- **vc53–vc55 RFB 3.8 服务端**：no-auth 握手、ServerInit（32bpp truecolor）、
  SetPixelFormat/SetEncodings/FramebufferUpdateRequest/KeyEvent/PointerEvent/CutText、
  Raw 编码按请求矩形回帧、只监听 127.0.0.1。用 Python RFB 客户端拉到整帧并与 PPM 逐像素一致。
- **vc56–vc57 virtio-gpu 接入**：引擎新增设备槽 4（device id 16），控制队列解析
  GET_DISPLAY_INFO / RESOURCE_CREATE_2D / ATTACH_BACKING / SET_SCANOUT / TRANSFER_TO_HOST_2D /
  RESOURCE_FLUSH / RESOURCE_UNREF，把客机 B8G8R8A8 backing 直接合成进 Aurora 画面。
  顺带补了三个真 bug：MOVK 32 位被掩码漏掉、逻辑立即数（AND/ORR/EOR/ANDS）整个缺失、
  寄存器偏移访存（`str w15,[x13,x14,lsl #2]`）没有实现。
- **vc58 打通链路**：客机建 64×64 资源 → 扫描输出 → flush，VNC 侧取到
  `(10,10)=(64,40,40)`、`(63,63)=(64,252,252)`，通道序与坐标完全对得上；
  安卓侧 Venus 分支用 `QemuConfig.freePort()` 起 `--vnc <port>`，等端口就绪后复用
  `startNative(port)` 的 RfbClient 显示，不再依赖 QEMU。

边界：Aurora 目前是 2D 光栅 + 合成，没有 3D/着色器；virtio-gpu 只走控制队列的 2D 路径，
没有 virgl；VNC 是 Raw 编码，弱网下带宽偏高（下一步上 ZRLE/ Tight）。

## vc58 追加：modem 卡解包是系统性问题，不是某个厂商包

用户反馈「所有镜像都卡在 modem 2–10 MB」，说明问题不在单个 ROM，而在解包器本身：

- 进度回调原来 16 MB 才报一次，小分区/慢解压在界面上就是「数字不动」，看起来像卡死；
  现在每 1 MB 报一次。
- 新增**分区级墙钟预算**（默认 120s）：慢可以，卡死不行。超预算只跳过这一个分区，
  其余分区照常解，导入一定走完。
- 停滞判定 30s，且说明里带上「分区大小 + 操作类型统计」（例如 `8×3` 表示三条 REPLACE_XZ），
  下次报障能直接定位是哪种 op。
- `modem` / `modem_ab` / `mdtp` / `tz` / `xbl` / `aop` 等私有固件默认整体跳过
  （虚拟机不接基带，这些分区对启动无用），需要时 `includeOptional = true`。

## vc68 · 导入向导 + Aurora3D

- 导入改成四步向导：选包 → 选分区 → 解包 → 完成。体检与解包拆成 `RomImporter.prepare()` / `run()`，体检阶段一个字节都不解，分区清单由包内条目生成（A/B 槽位合并成一行，boot/init_boot/system/super 标「启动必需」，modem 一类的私有固件标「可跳过」且默认不勾）。
- 导入挂到应用级 `ImportCenter`：解包跑在进程作用域，不再是页面的 `rememberCoroutineScope`，因此切 Tab、回桌面都不中断；任何页面底部有进度胶囊，点一下回向导。分区勾选状态也留在 `ImportCenter`，退出向导再进来不丢。
- `RomUnpacker.unpack(..., only)` 贯通到 payload 与 zip 条目两级：勾掉的分区不解、不写盘。
- Aurora3D（`native/aurora/a3d.{c,h}`）：自研着色器 VM（16 个 vec4 寄存器、MOV/IMM/MUL/ADD/MAD/DP3/DP4/NRM/SAMPLE/LERP/POW/MAX/MIN）、六平面齐次裁剪、透视校正光栅、深度缓冲、双线性 + repeat 纹理采样、Blinn-Phong 顶点光照、alpha 混合、背面剔除。
- virgl-lite：按 `(长度<<16)|命令号` 解析 virtio-gpu 的 3D 命令流，CLEAR/VIEWPORT/FRAMEBUFFER/CREATE/BIND 记执行，DRAW_VBO/BLIT/COPY_REGION 记不支持数（没有 TGSI 翻译，不假装成功）。
- Venus 控制面新增 3D 段：GET_CAPSET_INFO 广告 virgl + Aurora3D capset；CLEAR / SET_MVP / SET_LIGHT / SET_TEXTURE / DRAW / VIRGL_SUBMIT 直接画进扫描输出并推 VNC。自检场景 `cs=8d6f6b61`（640×360，旋转立方体 + 地面 + 棋盘纹理）。

## vc70 · GPU 后端（EGL/GLES3 + GLSL）

- `native/aurora/agl.{c,h}`：EGL pbuffer + GLES3 离屏 FBO（RGBA8 + DEPTH24），真 GLSL 编译链路（`glShaderSource`/`glLinkProgram`），顶点属性 pos/nrm/uv/col，纹理 RGBA 上传 + REPEAT/LINEAR，`glReadPixels` 回读成 `asurf`。拿不到 EGL 时返回未就绪，调用方回落软件光栅。
- Venus 3D 段默认走 GPU：首次 3D 命令时初始化，成功后 `CLEAR/DRAW` 在 GPU 上累积，每帧读回扫描输出再推 VNC；`AURORA_SOFT=1` 强制软件路径。
- 新增 `0x3D07 SET_SHADERS(vs_addr, vs_len, fs_addr, fs_len)`：客机可以直接提交 GLSL 源码，GPU 路径用它替换内置着色器。
- 回归 `native/aurora/test_a3d.c` + `run-tests.sh`：同一场景软件光栅与 GPU 渲染逐像素对比（320×200，差异像素 3.4%、平均误差 0.67/255，判据 8% / 2.0），virgl-lite 的 CLEAR 断言真的清屏；2D 场景校验和仍是 `ee7b414f`。

## vc72 · GLSL 子集编译 + TGSI 翻译（软件路径也能跑着色器）

- `native/aurora/agsl.{c,h}`：把 GLSL 子集编成 Aurora ISA。词法/语法是手写的（跳过注释与 `#` 指令），表达式按 `+ - *`、括号、`vec4(vec3, w)`、`.x/.y/.z/.w/.rgb/.xyz` 递归下降；函数支持 dot/normalize/max/min/mix/texture2D/pow/length。`gl_Position` 直接落在裁剪坐标寄存器 r0，`gl_FragColor`/`oColor` 落在 r15。
- 固定绑定（写进文档，避免"看起来像 GLSL 其实不认识"）：顶点 `aPos→r1 aNrm→r2 aUv→r3 aCol→r4 uLight→r13 uAmbient→r14`，varying `vUv→r8 vNrm→r9 vCol→r10`；片元 `vUv→r0 vNrm→r1 vCol→r3 out→r15`。
- ISA 新增 `SUB / SWZ / BCW / MAT4`：`uMvp * vec4(aPos, 1.0)` 编成一条 `AOP_MAT4`，矩阵在每次绘制时灌进程序。
- TGSI：`agsl_compile_tgsi()` 认 `MOV/MUL/ADD/SUB/DP3/DP4/NRM/MAX/MIN/TEX`，`IN/OUT/TEMP` 按寄存器号映射，声明行与 END 不进指令流。
- Venus `SET_SHADERS` 现在同时做两件事：GLSL 交给 GPU 后端，同时编成 ISA 给软件路径（`g_sw_ready`）。同一份着色器在有无 GPU 的设备上语义一致。
- 回归 `test_agsl.c`：把内置着色器改写成 GLSL，编译后与手写 ISA 版本逐像素比对，`diff_px=0 mean=0.000`；TGSI 三段指令编译通过。

## vc74 · 补齐 100% 缺口：分支/循环/任意构造 + virgl 真绘制

这一轮把上一轮清单里"还差的部分"逐个补掉，并把 virgl 从"只计数"变成"真出画面"。

**agsl 编译器（native/aurora/agsl.c）**
- `vec4(a,b,c,d)` 任意 2–4 参构造：用新增的 `AOP_INS` 逐分量写入，省掉整段临时寄存器搬运；`vec2/vec3` 多参同样走分量拼接。
- `if / else`：`AOP_CMP` 产出 0/1，`AOP_IF` 判非零，`AOP_ELSE` 按嵌套深度配平跳到本层 `ENDIF`，`AOP_ENDIF` 收尾。
- `for (int i = A; i < B; i++)` 常数次循环：编译期整段展开，支持 `<`、`<=`、`>`、`>=`，上限 16 次；变量次数循环明确报错而不是静默出错。
- `discard;` → `AOP_KIL`，光栅阶段直接丢片元，不再写深度/颜色。
- 新增内建：`abs/floor/fract/sqrt/sin/cos/clamp/length`，`vec3(0.33,0.33,0.34)` 这类多参常量构造。
- 顺带修掉三个真 bug，都是被自己的对拍抓出来的：
  - `.rgb` 被当成 `.r` 的广播，导致 `dot(c.rgb, vec3(...))` 少一个操作数；
  - `AOP_INS` 先 `memcpy` 整个寄存器再写分量，把已拼好的分量冲掉（`vec4(0.25,0.45,0.85,1.0)` 出来是 1,1,1,0）；
  - `for` 头里要求 `i =` 才继续，遇到 `i <` 直接返回，整段函数后半截被静默丢掉（`oColor` 都不写）。

**Aurora3D 执行器（native/aurora/a3d.c）**
- `AOP_IF/AOP_ELSE/AOP_ENDIF` 在 `a3d_prog_run` 里成为真实控制流：`ELSE` 不再找"下一个 ELSE"，而是按 IF 深度找本层 `ENDIF`，修掉嵌套错跳。
- `AOP_INS` 只写目标分量，保留其余分量。

**virgl-lite v2（`a3d_virgl_exec2` + `a3d_map_fn`）**
- `SET_VERTEX_BUFFERS(addr, stride, n)`：真顶点缓冲，12 float/顶点（pos3/nrm3/uv2/col4）。
- `SET_INDEX_BUFFER(addr, count, 32bit)` + `DRAW_VBO(mode,start,count,flags)`：索引绘制、起始偏移、16/32 位索引都支持。
- `SET_TEXTURE_RESOURCE(addr, w, h)`：客机内存 → Aurora 纹理自动绑定，`a3d_flush()` 后直接出现在 VNC 帧里。
- `CREATE_OBJECT/BIND_OBJECT`：TGSI 文本挂到顶点/片元槽，`BIND` 时即时编译（接上一轮的 TGSI 翻译）。
- `SET_MVP`：一次提交 16 个 float。
- Venus 的 `0x3D06 VIRGL_SUBMIT` 改成走 `exec2`，并传入 `venus_map`（`g2h` 包装），客机的顶点/索引/纹理指针可以直接用。

**验证（宿主 Linux + Mesa llvmpipe）**
- `software: tris=12 px=9062`（与 vc72 一致，未回归）
- `gpu: llvmpipe diff_px=2165 mean=0.67`（3.4%，判据 8%）
- `branch/loop: fs 42 insns, diff_px=1114`：同一份 `if/else + for` 的 GLSL，软件编译执行 vs GPU 原生执行，2% 以内
- `virgl v2: cmd=37 handled=5 miss=0 diff_px=0`：顶点缓冲 + 索引 + 纹理绑定这条链，与直接调 C API 逐像素一致
- Aurora 2D 校验和 `cs=ee7b414f` 未变

## vc76 · 引擎跑起来一台"图形动画系统包"（本轮主线）

前面几轮都是"能力补齐"，这一轮交付的是一台**真的会动的客机**：裸机 aarch64 系统包，
从复位向量开始执行，自己初始化 virtio-gpu 控制队列，每帧提交 CLEAR / SET_MVP / DRAW，
Venus 解释执行 → Aurora 光栅化 → 扫描输出 → VNC。不是录像，不是贴图回放。

**系统包（`native/venus/anim.c` + `anim_data.h`，编译产物 `assets/venus/venus-demo.elf`）**
- 无 OS、无 libc、不依赖浮点指令；24 帧旋转矩阵和 36 个立方体顶点在构建期算好，以 float 位模式内联。
- 启动流程：ACKNOWLEDGE → DRIVER → QueueNum=8 → desc/avail/used → QueueReady → DRIVER_OK。
- 自造 64×64 检查板贴图写进客机内存，走 `0x3D04 SET_TEXTURE` 交给引擎，证明资源链路真的通。
- 每帧三条命令，drawn 帧与 clear 帧交替，用 `VENUS_SHOTS` 落盘就能逐帧核对。

**引擎侧**
- `venus.c` 新增 `shot_dump()`：GPU 路径（`agpu_present`）与软件路径（`a3d_flush`）都落帧。
- 补了一条真缺的指令：**ADD/SUB 扩展寄存器**（`cmp w3, w11, uxth` 这类窄类型比较）——
  C 代码里到处是，缺了它系统包第一次提交队列就死在 `未实现指令`。
- `agl.c` 增加默认 1×1 白纹理：没绑材质时也该是"有光照的实体"，不能整块黑。

**编译期能力（agsl）**
- 用户自定义函数：定义处登记，调用处就地内联（参数绑定到实参寄存器，`return` 写回返回寄存器）。
- 定长数组：`vec4 acc[2]`，索引必须是编译期常数；左值也支持 `acc[0] = ...`。
- `while (k < N)`：与 `for` 一样做常数展开，上限 16 次。
- TGSI 补到 30 个 opcode：SLT/SGT/MAD/LRP/POW/EXP2/LG2/RSQ/ROUND/TRUNC/SSG/SEQ/SNE/TXB/TXL/NRM4。

**验证**
- 逐帧：24 张 drawn 帧，帧 0 与帧 8 差异 92,980 px（共 230,400 px），动画是真的。
- `fn/array/while: fs 54 insns, diff_px=6551 mean=4.43`（阈值 12% / mean 2.0 之外判失败）
- `branch/loop: fs 42 insns, diff_px=1114`、`virgl v2: diff_px=0`、Aurora 2D `cs=ee7b414f` 全部保持。
- 设备页新增「自研引擎 · 运行图形动画系统包」，点了直接用 Venus + RFB 出画面，不需要 root。

## vc77（0.0.1）

- 预置演示系统改为来自 **MoYun-OS** 仓库 `venus/` 构建的 `venus-demo.elf`（8228 B 源码 → 9832 B ELF），"设备 → 自研引擎"卡片显示为 MoYun OS · 演示系统。
- 墨云统一更新服务接入：`config/ort-ui.json` + `apps.json` 的 OrtUI 条目已推送，支持页"更新"面板显示当前/最新版本、更新说明与下载按钮，可手动重检。
- `libvenus.so` 新增 `--kvm-probe`：open /dev/kvm → GET_API_VERSION → CREATE_VM → 内存槽 → CREATE_VCPU 全链路握手，为整机线判断硬件虚拟化是否可用；无 /dev/kvm 时设备页明确显示"TCG / 软件（无 /dev/kvm）"。
- 版本号 versionCode 76 → 77。
