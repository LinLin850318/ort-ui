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
