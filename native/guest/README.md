# native/guest —— 客机扩展层（vc103）

容器路线里"客机"是宿主内核上的用户态进程树，没有 magiskd、没有 zygote 注入、
也没有 /dev/binder 的完整权限。这一层用目录约定 + 内联 hook 把 Magisk / LSPosed
对外可见的那部分行为重建出来。

## zipinst —— Recovery ZIP / Magisk 模块安装器

```
zipinst list    <zip>
zipinst extract <zip> <outdir>
zipinst install <zip> <box_root>
```

* 手写 ZIP 读取：扫 EOCD → 中央目录 → 本地头取数据；stored 与 deflate（zlib raw）。
* 带 `META-INF/com/google/android/updater-script` 的 recovery 包走内置 edify 解释器：
  支持 `ui_print` `package_extract_dir` `package_extract_file` `set_perm`
  `set_perm_recursive` `symlink` `mkdir` `delete` `delete_recursive` `abort`；
  `mount/unmount/show_progress/assert` 忽略，`run_program/format/write_raw_image` 明确跳过。
* 带 `module.prop` 的 Magisk 模块 → 装到 `<root>/data/adb/modules/<id>/`。
* 相对符号链接按路径段求公共前缀生成（早期写死绝对路径，客机里解析不到）。

## magiskctl —— Magisk 兼容层管理

```
magiskctl init|list|status|apply <root>
magiskctl enable|disable|remove <root> <id>
magiskctl su <root> [命令...]
magiskctl policy <root> allow|deny
```

* 建 `<root>/data/adb/{magisk,modules,modules_update,post-fs-data.d,service.d}` 骨架。
* `apply` 把启用模块的 `system|vendor|product|system_ext|odm` 叠加进 rootfs：
  没有 overlayfs，用"目标不存在就建符号链接"的最小侵入方式。
* `su` 是垫片：容器内本来就是 uid 0，只按 `su_policy` 决定放不放行。

## lspdctl —— LSPosed 兼容层

```
lspdctl init|list|load <root>
lspdctl enable|disable <root> <id>
lspdctl scope <root> <id>
lspdctl hooktest
```

* 按 `META-INF/xposed/{module.prop,scope.list,java_init.list}` 识别模块。
* `load` 汇总启用模块的入口类与作用域，写 `<root>/data/adb/lspd/loaded.txt`。
* `hooktest` 用 xphook 做进程内 native hook 自检（这是没有 zygote 注入时的替代通道）。

## xphook —— 内联 hook 引擎

* 入口 patch 优先 5 字节 `E9 rel32`（同进程几乎总在 ±2GB 内，短函数也能 hook）；
  装不下再退 12 字节 `mov rax,imm64; jmp rax`（aarch64 为 16 字节 `ldr x16,#8; br x16`）。
* 原指令搬进 trampoline，末尾跳回 `target+len`；aarch64 用 `b imm26`，x86_64 用 `E9 rel32`。
* **坑 1**：`insn_info` 只判断"有没有控制流"不够，必须按整条指令长度切，否则 12 字节会把
  一条 `lea` 劈成两半，trampoline 一执行就崩。
* **坑 2**：被搬走的 `mov g_salt(%rip),%edx` 搬到 trampoline 后位移失效，必须重定位
  `new = (target_insn_end + disp) - tramp_insn_end`；因此 trampoline 必须分配在 target ±2GB 内
  （`alloc_near` 用 `MAP_FIXED_NOREPLACE` 就近找空页），否则 32 位位移溢出。
* **坑 3**：跳回不能用 `rax`。trampoline 先把结果算进 `eax`，再 `mov rax, addr` 会把返回值
  冲掉，表现为"原函数经 trampoline 调出来是个像指针的垃圾数"。跳板寄存器改用 `r11`。

## 自检（宿主 x86_64）

```
gcc -O2 -I native/guest -o build/host/lspdctl native/guest/lspdctl.c native/guest/xphook.c
./build/host/lspdctl hooktest      # hooked=10102 / orig=12 / unhook=12 → PASS
```

arm64 产物：`app/src/main/assets/andbox/{zipinst,magiskctl,lspdctl}-arm64`（静态）。
