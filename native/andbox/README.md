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
