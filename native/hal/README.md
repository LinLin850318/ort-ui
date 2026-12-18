# 容器图形栈的 HAL 层

这一层补的是「容器里跑 Android 图形栈」缺的两块：**谁分配图形缓冲**（gralloc）和**谁转发 IPC**（binder）。两块都在宿主/真机上带自检二进制，跑不过就是不通过。

## gralloc_ortui.c

标准 gralloc0 HAL：`alloc / free / register / unlock / perform`，句柄是 `native_handle_t`（1 个 fd + 7 个 int），缓冲区用 memfd（`memfd_create`）背衬，退路是 `/dev/ashmem`、再退路是临时文件。

踩过的坑：`private_handle_t` 不能写成 `{ native_handle_t nh; int magic; ... }`——`native_handle_t.data[]` 是零长数组，后面的 `magic` 会直接盖掉 `data[0]` 里的 fd，`lock` 立刻返回 `-EBADF`。现在把 data 显式展开成定长数组。

宿主自检（`native/hal/test_gralloc.c`）：dlopen 模块 → `open("gpu0")` → alloc 64×48 → lock 写渐变 → unlock → 再 lock 读回 → 导 PPM。读回值 `(10,10)=40,50,200,255`、`(63,47)=252,235,200,255` 与写入一致。

## binder_broker.c

容器里没有 `/dev/binder`，真实 GSI 的 servicemanager / SurfaceFlinger 都要它。这里做两层：

1. 服务表 + `ortui_binder_register/call`，按 handle 分发到具体实现；
2. `BINDER_WRITE_READ` 翻译：解析写缓冲里的 `BC_TRANSACTION`，取 `target.handle` 找服务、就地调用，把结果编码成 `BR_TRANSACTION_COMPLETE` + `BR_REPLY` 塞回读缓冲。未知指令一律回 `BR_NOOP`，宁可给空 reply 也不让调用方 hang 在 ioctl 上。

宿主自检：构造 `BC_TRANSACTION(17, 25)` → 翻译 → 解出 `BR_TRANSACTION_COMPLETE=1`、`BR_REPLY=1`、`sum=42`。

## 进 APK 的产物

`assets/andbox/` 下：`gralloc.ortui.so`、`libbinder_broker.so`、`gralloc_selftest-arm64`、`binder_selftest-arm64`（前两个 arm64 .so，后两个静态自检）。容器页的「图形栈自检（gralloc/binder）」按钮会把三个二进制都跑一遍。

## nativewindow.c（客机侧 ANativeWindow，vc128）

对标 AndVM 的 `a16_libnativewindow` / `a16_libui`。客机 NDK 应用调
`ANativeWindow_lock` / `ANativeWindow_unlockAndPost` 时，这里接到自研 HAL：
`gralloc.ortui.so` 分配并 mmap 缓冲（memfd 背衬），`unlockAndPost` 通过 binder broker
向 `"SurfaceFlinger"` 发 `CREATE_LAYER → SET_BUFFER → SET_FRAME → SET_Z → PRESENT`。
导出 `ANativeWindow_acquire/release/getWidth/getHeight/getFormat/setBuffersGeometry/lock/unlockAndPost`
与 `ortui_ANativeWindow_create(w,h,format)`；`libbinder_broker.so` / `gralloc.ortui.so`
优先用进程内已有符号（`dlsym(RTLD_DEFAULT)`），没有才 `dlopen`。

顺带修了 `hwcomposer_ortui.c` 里 `open_gralloc` 的 bug：候选表首项是
`getenv("ORTUI_GRALLOC_SO")`，环境变量没设时为 NULL 直接把 `for (cands[i])` 截断成空表，
导致 hwc 的 `g_map` 恒为 NULL、任何层都合成不出来（表现为 CAPTURE 全黑）。现在空值回落到
`gralloc.ortui.so`。

宿主自检（`test_nativewindow.c`）：`[nw] window 64x48` → `lock stride=64` →
`unlockAndPost rc=0` → `capture center=ff20c060 (r=96 g=192 b=32)` → `PASS`。
进 APK 产物：`libnativewindow.so`、重编的 `hwcomposer.ortui.so`、`nativewindow_selftest-arm64`。

## sync_ortui.c（客机侧软件同步栅栏 libsync.so，vc129）

对标 AndVM 的 `a16_libsync`。SurfaceFlinger / libui 用 sync_file 栅栏协调缓冲归属；容器里没有内核 dma_fence，这里用 eventfd 做进程内软件栅栏：

- `sw_sync_timeline_create` / `sw_sync_fence_create(tl,name,seq)` / `sw_sync_timeline_inc(tl,count)`（推进后触发 `seq <= pos` 的栅栏）/ `sw_sync_fence_destroy` / `sw_sync_timeline_destroy`
- `sync_wait(fd, timeout_ms)`（poll：0 / -ETIME / -EINVAL）、`sync_merge(name,fd1,fd2)`（两者都触发才触发）、`sync_inc(fd)`、`sync_dec(fd)`、`sync_get_name(fd)`
- 局限：时间线/栅栏注册表在进程内，跨进程传 fd 后只有 eventfd 已写状态，后续 inc 不会跨进程传播。

宿主自检：`timeline=1 → f1/f2 未触发 wait=-ETIME → inc(1) 后 f1=0、f2=-ETIME → merge 后未触发=-ETIME → inc(2) 后 merge=0 → PASS`。
进 APK 产物：`libsync.so`、`sync_selftest-arm64`。

## binder_ndk_ortui.c（客机侧 NDK binder 兼容层 libbinder_ndk.so，vc130）

对标 AndVM 的 `binder_ndk_compat`。容器里没有 `/dev/binder`，NDK 应用的 `AIBinder_*` / `AServiceManager_*` 没有实现；这里把最小可用子集接到 `libbinder_broker`：

- `AServiceManager_getService` / `AServiceManager_waitForService`（进程内服务表直接查，返回带 handle 的 AIBinder）
- `AIBinder_prepareTransaction` / `AIBinder_transact(b, code, &in, &out, flags)` / `_incStrong` / `_decStrong` / `_delete`
- `AParcel_create/_delete/_writeInt32/_writeUint32/_writeInt64/_writeString` 与 `_readInt32/_readUint32/_readInt64/_readString`（裸小端；字符串 `[i32 长度含 0][字节][0]`）
- 符号解析优先 `dlsym(RTLD_DEFAULT, "ortui_binder_*")`，没有才 `dlopen("libbinder_broker.so")`。

宿主自检：注册 `ortui.test`（code 7 读 i32+i64、回 sum 与 "ok"）→ `waitForService` → `writeInt32(10)+writeInt64(32)` → `transact status=0` → `readInt32=42`、`readString="ok"(2)` → `PASS`。
进 APK 产物：`libbinder_ndk.so`、`binder_ndk_selftest-arm64`。
