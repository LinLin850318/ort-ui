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
