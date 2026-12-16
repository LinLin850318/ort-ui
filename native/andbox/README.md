# andbox

宿主内核上直接跑 guest 用户空间的最小沙盒，对应 AndVM 那条路线：
不用模拟 CPU、不加载固件，用 ptrace 在系统调用入口把 guest 的
`/system`、`/vendor`、`/data`、`/apex`… 改写成 `<root>/system` 等，再让内核执行 guest 的 ELF。

无 root 的普通应用拿不到 mount namespace，这是能落地的第一条路（proot 同类做法，这里是自研精简版）。

## 已覆盖
- 动态链接程序：读 PT_INTERP，用盒子里的 `system/bin/linker64` 拉起 guest 程序
  （实测 `DYN-GUEST-OK`），库路径默认指向 `<root>/system/lib64` 等
- `clone`/`fork`/`vfork` 跟踪（`PTRACE_O_TRACECLONE` 等），线程与子进程一样改写
- `execve`、`openat`、`open`、`faccessat`、`readlinkat`、`fstatat`、`statx` 的路径改写
- x86_64 与 aarch64 两套寄存器/系统调用号
- 改写失败会打印到 stderr（`ANDBOX_TRACE=1`）

## 自检
```sh
sh native/andbox/test.sh      # 期望输出 andbox 路径改写 OK
```

## 已知缺口
- guest 的 `/dev/__properties__` 属性区还没有桩，真实 bionic 程序启动早期会因读不到属性退出
- `/proc/self/exe`、`/proc/<pid>/maps` 这类经由 procfs 反查的路径未重写
- 没有 binder/属性/SEAndroid 代理，跑真实 Android 的 `init` 还需要这些

## 容器内的服务编排
- `andbox_init.c`：guest init。解析盒子里的 `init.rc`（`service` / `on` / `import`，
  支持 class、oneshot、disabled、socket、env、seclabel 与 start/class_start/mkdir/
  write/setprop/exec/wait/trigger 命令），建 `/dev`、`/dev/socket`、`/dev/graphics`、
  `/dev/__properties__`，按 `early-init → init → late-init → boot → post-fs-data`
  跑动作，服务交给 andbox 拉起（`ANDROID_ROOT`/`ANDROID_DATA`/`ANDROID_SOCKET_*` 按
  Android 约定注入），非 oneshot 退出后按 1s→30s 退避重启。包里没有 init.rc 时
  自动识别 `servicemanager`/`surfaceflinger`/`app_process64` 等并建服务表。
- `binder_proxy.c`：最小 binder。REGISTER/LOOKUP/TRANSACT/REPLY 四件事，
  等价于 context manager + 一次同步 transact，两个 guest 进程能跑通
  addService → getService → transact → reply。
- `ashmem_shim.c`：`ashmem_create_region` 等改用 `memfd_create`，供 SF 分配图形缓冲。

## 自检（宿主）
```sh
sh native/andbox/test.sh          # 路径改写
/tmp/ainit /tmp/abox --andbox /tmp/andbox   # init 自动建表并拉起服务
/tmp/bp serve /tmp/b.sock & /tmp/bp listen /tmp/b.sock surfaceflinger &
/tmp/bp get /tmp/b.sock surfaceflinger && /tmp/bp call /tmp/b.sock 1 4 hi
```

## 从 OTA 包直接取系统分区（tools/otapull.py）
系统包是 11.4 GB 的 zip 套 payload.bin，整包下不动也放不下。otapull 只做该做的：
1. 认 zip 本地头，定位 payload.bin 的数据起点；
2. 解析 payload 头（CrAU + manifest 大小）和 DeltaArchiveManifest protobuf，
   按分区名取出 InstallOperation（type / data_offset / data_length / dst_extents）；
3. 跳过 manifest 与数据区之间的 4 字节长度 + 523 字节签名；
4. 用 HTTP Range 分块只拉目标分区的那段数据（OPPO 这包 741 MB），
   边拉边按块区写进稀疏镜像，REPLACE_XZ / REPLACE_BZ / REPLACE / ZERO 都支持。

实测（OPPO Find X10 Pro Max · PMX110_17.0.2.301）：
```
payload 数据起点 61 → manifest 403207 字节（前 4 字节前缀）→ 47 个分区，minor=9
system: 513 个 op，741.3 MB 压缩数据，1.07 GB 目标镜像
完成：/tmp/system_part.img 写 1022.4 MB，用时 64s
```
该分区文件系统是 **EROFS**（magic `e2e1f5e2`，feature_incompat=0x3 即
ZERO_PADDING|COMPR_CFGS，259373 个 4K 块）。imgfs 目前读 ext4，读 EROFS 还要补
inode 布局（FLAT_PLAIN / FLAT_INLINE）和 lz4 压缩簇。

## EROFS 解包实测（vc93，OPPO PMX110 system 分区）

- `erofs info/ls`：真机镜像 `/system/bin` 230 项全部列出，目录项/大小/mode 正确。
- `erofs extract --path /system/bin`：150 项落盘（26 文件 + 124 符号链接），13 个完整 ELF；79 个压缩文件失败。
- 失败原因是 EROFS lz4 的 **partial-ref**：一个压缩流会跨 pcluster 切开（extent0 解出 34977B 后输入耗尽，后续 pcluster 的首 token 是回指前文的 match），当前实现把每个 extent 当独立流解，必须在 `z_erofs_fixup_insize` 之外补上跨 extent 的连续窗口才能全通。
- 已确认正确的部分：compact 索引 pack 解码、`pblk = pack 首块号 + 包内前序 extent 压缩块数`（含 `CBLKCNT` 大页簇）、extent 末尾用「线性扫到下一个非 NONHEAD」计算，toybox 首段 llen=34977 与解出字节数一致。

## vc94：EROFS 压缩读取打通（实测）

真机 OPPO PMX110 `system` 分区（EROFS + lz4，1.07 GB）上的结果：

| 范围 | 项数 | 成功 | 失败 | 耗时 |
|---|---|---|---|---|
| `/system/bin` | 229 | 220 | 9 | 0.05 s |
| 整个 `/system` | 2958 | 2833 | 125 | 3.6 s（x86_64 宿主） |

`/system/bin` 解出 199 个通过 ELF 段表校验的二进制，只有 1 个（mediaserver）头部异常。

三个关键修正（前两版都栽在这里）：

1. **pcluster 首部零填充**：内核 `z_erofs_fixup_insize` 会 `memchr_inv` 跳过压缩数据开头的零。不跳就整段解不出来——toybox 每个 pcluster 头都带 1 字节 `0x00`，看起来像 token，其实是填充。
2. **pcluster 块数会低估**：`CBLKCNT` 给的块数偏小，实际压缩数据要多占 1~8 块。现在解不够时按块递增重试，直到刚好填满 extent 长度，`/system/bin` 的成功数从 81 直接到 199。
3. **尾部 PLAIN 簇**：最后一个簇常常不压缩，按原样落盘，不能再走 lz4。

剩余 125 个失败文件（约 4.2%）是跨多个 extent 共享窗口的流：回指距离大于该文件已解出的字节数，当前的「整文件单流」和「按 extent 独立」两条路都填不满。彻底解决要照 erofs-utils 的 `z_erofs_decompress_pcluster` 移植输入页组装逻辑（同一 extent 的多个 pcluster 输入页要拼接后一次性交给解码器），这是下一步唯一剩的活。

## vc95：EROFS 全绿（0 失败）

整棵 `/system`（OPPO PMX110，2958 项 / 1.3 GB）解包 **0 失败**，1534 个 ELF 全部通过段表校验。

最后两处修正：

1. **pblk 必须用内核的倒推法**。`z_erofs_load_compact_lcluster` 不是「本包首块 + 前序 extent 块数」，而是从当前索引项往回走：遇到 NONHEAD 且带 `CBLKCNT` 就把它的块数加上并跳过它的 HEAD，遇到普通 NONHEAD 直接 `i -= delta[0]`（big pcluster 是 `i -= delta[0] - 2`），遇到 HEAD 才 `nblk++`。前向累加会在一个 extent 链里多算，导致后面每个 pcluster 的起点全偏，这就是原先 4.2% 失败的根因。
2. **行内数据可以跨块**。`iloc % 4096 + inode_size` 可能越过块边界（本机就有 `iloc%4096=4064` 的 inode），此时行内数据从下一块开头起算，容量按 `bs - (off % bs)` 算，不能再按 iloc 所在块末尾截断。
3. 顺带修了 Android 上没有 `/tmp` 的问题：临时文件改用 `TMPDIR` / `/data/local/tmp` / 当前目录。

## vc102：nexec 真 open 打通 + super.img 支持

- **nexec 的相位 bug（真问题）**：原先靠「进入/退出交替」判断当前停在哪一侧。exec 的 `PTRACE_EVENT_EXEC` 会多插一个停，相位一错整轮就把路径改在 syscall 退出时（改了没用），真机表现就是 `open("/system/etc/probe.txt")` 仍然 ENOENT。现在改用硬判据：**syscall 入口停时内核必定把返回寄存器写成 `-ENOSYS`**（x86_64 `rax`、aarch64 `x0`），`PTRACE_GET_SYSCALL_INFO` 可用时仍优先用它。宿主实测：`nexec --root ./boxroot ./readprobe` 打印 `guest read: hello-from-guest-root`，客机程序读的就是 boxroot 里的文件。
- **superimg.c**：解析 liblp 元数据（geometry 偏移、双 slot、partition/extent 表），把动态分区包里的逻辑分区按 extent 拼成独立 img。宿主用合成 super.img 验证：3 个分区 / 4 个 extent 的大小正确，`system` 两段 extent 拼出的 2 MiB 里第一段 `SYSTEM` 在 0、第二段 `SYSMID` 在 1 MiB 处，拼接无误。
- Kotlin 侧：`isSuperImage` + `extractSuper` 接进导入链，super.img 先导出 system 再交给 erofs/imgfs 解包，导出结果缓存。

## vc104 —— 真实系统容器启动链

容器路线上"解包成功但一启动就 ENOENT"的真正原因有三层，这轮把三层都打开了：

1. **PT_INTERP 内核直接读，ptrace 拦不到**
   `elfpat` 把 ELF 的 interp 从 `/system/bin/linker64` 改成 `system/bin/linker64`，
   再把客机进程 cwd 设到盒根，内核按相对路径解析时正好落进盒子里。
   （`elfpat --check` 可查看；静态程序返回 3，不需要改。）

2. **linker 命名空间**
   生成 `system/etc/ld.config.txt` 与 `/linkerconfig/ld.config.txt`，让客机 bionic linker
   只在自己分区里找库，不会混到宿主 libc。

3. **init 会 fork 一堆服务，单进程 ptrace 跟不住**
   `nexec` 加 `PTRACE_O_TRACEFORK/TRACEVFORK/TRACECLONE`，主循环改 `waitpid(-1)`，
   每个 fork 出来的子进程继承同一套 options 与路径重写。
   新增 `--cwd <dir>`、`--no-follow`。

宿主验证（x86_64 同构）：
```
./elfpat box2/system/bin/hello box2/system/bin/hello.patched   # interp -> lib64/ld-linux-x86-64.so.2
./nexec --root /abs/box2 --cwd /abs/box2 /abs/box2/system/bin/hello.patched
→ dyn ok
```

## vc123 新增（对标 AndVM 的 sentry / selinux_policy 两层）

- `sentry.c`：seccomp 用户态通知（`SECCOMP_RET_USER_NOTIF`）代答层。
  子进程装 BPF 过滤器，把带路径的系统调用交给监督进程；路径改写进盒子后，
  `openat` 用 `SECCOMP_IOCTL_NOTIF_ADDFD` 注入宿主 fd，`newfstatat`/`statx`/
  `faccessat`/`readlinkat`/`readlink`/`stat` 由监督进程代答并回写结果，
  `openat2` 返回 `-ENOSYS` 让调用方退回 `openat`。过滤器随 fork/exec 继承，
  入口程序路径也先映射进盒子。内存读写优先 `process_vm_readv`，沙箱里没有时
  退回 `/proc/<pid>/mem`。
  宿主自检：`./build/host/sentry --root build/hosttest --stats -- /system/bin/boxprobe`
  输出 `PROBE open /system/build.prop OK ...`、`PROBE stat OK`、`PROBE access OK`。
- `selabel.c`：用户态 SELinux 上下文查询。读盒子里 `plat/system_ext/product/
  vendor/odm` 的文本 `*_file_contexts`、`*_property_contexts`、`*_service_contexts`：
  文件按正则整串匹配、字面前缀最长优先；属性 exact 优先、否则最长前缀；
  服务精确匹配。`--check-rc <rc>` 核对每个带 `seclabel` 的服务，其可执行文件
  的 exec 上下文是否等于 `u:object_r:<域>_exec:s0`。
- `boxprobe.c`：sentry 端到端自检的静态探针（open/stat/access `/system/build.prop`）。
- Kotlin：`DemoSystem.sentrySelfCheck()`、`DemoSystem.selinuxAudit()` 已接到
  `attemptContainerBoot()`，容器启动时会把两项结果写进日志与摘要。

## vc124 新增（对标 AndVM 的 linker_namespace_compat + apex 清单）

- `ldcfg.c`：扫盒子真实目录布局生成完整 `linkerconfig/ld.config.txt`：
  `dir.<分区>` 重定向、`[system]/[system_ext]/[product]/[vendor]/[odm]/[default]`
  各自带 `search.paths`（lib64 / lib64/hw / lib64/vndk）与 `permitted.paths`，
  system 与 vendor 各带可见的 `sphal` 命名空间并互相 link，`/apex/<包>/lib64`
  存在的包各出一个 `[apex/<包>]` section；`--apex-info` 另写
  `<root>/apex/apex-info-list.xml`（从 `apex_manifest.json` 读 packageName）。
  宿主实测：2 个分区 / 2 个 APEX 命名空间，输出结构合法。
- Kotlin：`DemoSystem.linkerNamespaces()` 已接入 `attemptContainerBoot()`，
  生成后同步写入 `system/etc/ld.config.txt`。

## vc125 进展
- `native/gfx/gfxstreamd.c` + `gfxstream_selftest` 的 `--sock` 模式：gfxstream 命令流改为可跨进程（Unix 域套接字）发送给宿主重放；`libgfxstreamd.so` 入 jniLibs，`gfxStackSelfTest()` 增加 `gfxstream_sock` 项。
