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
