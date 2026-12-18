# AndVM 方案拆解（对照用参考）

对象：`AndVM-release_v0.0.10_BETA.apk`（180,300,103 B，GitHub `AndVM-Dev/AndVM`，tag `Android`）。
结论：**AndVM 不用 QEMU、不带 CPU 模拟**。APK 里 `lib/arm64-v8a` 102 个库，无 `libqemu*`，全是 `libandvm_*`（另有 androidx/angle/conscrypt/mmkv 等）。

## 它实际是什么

宿主内核上直接跑 GSI 的真实 Android 用户空间。`libandvm_guest_init.so` 是 Go 写的静态可执行文件（ELF 无 dynamic 节，塞在 `lib/` 里借 `nativeLibraryDir` 可执行权限），
日志前缀 `ANDVM_UMK_*`（user-mode kernel），反复出现 `isolation=sentry`。
它做的事从字符串可读出：改写 GSI 的 init `.rc` 与 SELinux 策略，然后拉起 GSI 自己的 `init → zygote → system_server → SurfaceFlinger`。

## 分层（按包内库名与日志归类）

| 层 | 库 | 职责 |
| --- | --- | --- |
| 容器壳 | `andbox`、`guest_init`、`guest_init_magisk` | 启动编排、rc 适配、服务拉起 |
| 隔离/系统调用 | `sc`（43 MB）、`classpath_deriver`（1.8 MB） | 系统调用隔离（sentry）、ART/classpath 派生 |
| 文件系统 | `erofs_reader`、`compatibility_seed_erofs`（90 MB 种子镜像）、`ext4_reader`、`mkfs_erofs`/`fsck_erofs`/`dump_erofs`、`userdata_*`、`snapshot_storage`、`shared_read` | 只读读 EROFS/ext4，不挂载；兼容库种子 |
| SELinux | `selinux_init_policy`、`selinux_process_policy`、`selinux_property_policy`、`selinux_service_policy` | 用户态策略模拟 |
| Binder | `a16_libbinder`、`a16_libbinder_ndk`、`a16_libnativewindow`、`a16_libui`、`a16_libsync`、`binder_ndk_compat`、`linker_namespace_compat` | 宿主侧重写 A16 ABI 的 binder/窗口库 |
| 图形 | `gfxstream_backend`、`composer_ranchu`、`guest_egl`/`guest_gles1/2/core`、`angle_egl/gles1/gles2`、`gpu_host`、`graphics_preload`、`vsync_pacer`、`guest_vulkan_ranchu` | gfxstream 协议 + ANGLE，Guest EGL/GLES/Vulkan → 宿主 GPU；原生库命名空间隔离 |
| HAL | `audio_hal`/`audio_mmap`、`camera2_provider`、`health_service`、`radio_service`、`sensor_service`/`sensor_host`、`thermal_service`、`vibrator_bridge`、`gnss_mapping`、`keymint_v4`、`v_configstore`、`vendor_capability` | HIDL/AIDL 服务桩 |

`assets/andvm-*-hidl*.zip` 是各 Android 版本（a10/a12/a13）的 HIDL 定义；`assets/guest/android-10/native/*.bin` 是加密的访客图形库；`assets/andvm-sharefs` 是共享文件系统资源。

## 和本项目（ORT-UI 容器路线）的对应

已做：`native/andbox/` 的 `andbox_init`（rc 解析/服务拉起）、`binder_proxy`/`binder_shim`、`seccomp_shim`/`seccomp_guard`、`memexec`、`erofs.c`/`imgfs.c`/`superimg.c`/`zipinst.c`、`sepolicy.c`、`pathshim`、`ashmem_shim`、`propsetup`、`sf_proxy`、`halstub`。

差距按 AndVM 分层看：
1. 隔离层只做了 seccomp 过滤与 ptrace 路径改写，没有 UMK/sentry 级别的系统调用代答。
2. 没有 A16 ABI 的 binder/窗口宿主库替代，缺 `linker_namespace_compat` 这类命名空间隔离。
3. 图形侧有 `sf_proxy`，但没有 gfxstream + ANGLE 的访客 EGL 链路。
4. 没有 EROFS 种子镜像与用户态 SELinux 策略执行。

## 方向约束

- QEMU 不是 AndVM 的路线；vc121 的“主路径改走 QEMU”已在 vc122 撤回，容器/用户态路线是主路径。
## vc123 进展

- 隔离层：新增 `native/andbox/sentry.c`（seccomp USER_NOTIF 代答），宿主自检通过（openat ADDFD 注入 fd、stat/access/readlink 代答、fork/exec 继承）。
- SELinux：新增 `native/andbox/selabel.c`（文本策略解析 + file/property/service 查询 + init.rc seclabel 核对），替代原先只写静态桩表的 sepolicy.c。
- 自检探针：`native/andbox/boxprobe.c`；Kotlin `DemoSystem.sentrySelfCheck()` / `selinuxAudit()` 已接入容器启动流程。
- 图形（gfxstream + ANGLE）与 A16 ABI binder/窗口替代库仍未实现。

## vc124 进展

- 链接器命名空间：新增 `native/andbox/ldcfg.c`，按真实目录布局生成多分区 + APEX section 的 ld.config.txt，并生成 apex-info-list.xml；Kotlin `linkerNamespaces()` 接入容器启动。
- 仍未实现：gfxstream + ANGLE 访客 EGL 链路、A16 ABI binder/窗口宿主替代库。

## vc131 补充：libui / libapexsupport 替代层（如实标注）

- `native/hal/ui_ortui.c` → `libui.so`：提供 Rect/Size/Region 的 C 语义（`ui_rect_*`、`ui_size_make`、`ui_region_*`）。**它与 AOSP libui 的 C++ 修饰符号（`android::ui::Rect` 等）不是逐位兼容**，客机应用需按 `native/hal/ui_ortui.h` 调用；要替换真实 GSI 的 C++ 依赖仍需按 AOSP 头文件用 C++ 重导出同名符号。
- `native/andbox/apexsupport.c` → `libapexsupport.so`：解析 `apex-info-list.xml` 的 `<apex-info>` 节点（packageName / versionName / isActive），提供 `apex_support_parse/load/is_active/list`。**这不是 AOSP 内部 `libapexsupport` 的符号表**，而是与 `ldcfg --apex-info` 配套的容器内清单查询库。
- gfxstream+ANGLE 正式链路未完成：容器内没有 ANGLE 源码/预编译产物，当前访客图形仍是自研 ASG 子集（libgfxenc → gfxstreamd → 软 GL 重放），不是 ANGLE/EGL 标准后端。
- 真实 GSI 的 init→zygote→system_server 真机启动未验证：当前环境无真机/无 GSI 镜像，vc116–vc131 的自检均为宿主或 arm64 产物层验证。

## vc132：真实 ANGLE 库接入（gfxstream+ANGLE 链路的 ANGLE 侧）
- 来源：FCL-Team/FoldCraftLauncher 1.3.5.3 arm64-v8a APK 内的 `libEGL_angle.so`（297,352 B，sha256 a34c326b…）与 `libGLESv2_angle.so`（5,717,200 B，sha256 0e0d9347…）；ANGLE 项目许可证 BSD-3-Clause，上游 https://chromium.googlesource.com/angle/angle ，FCL fork https://github.com/FCL-Team/angle-gles 。
- 部署到客机 `system/lib64/libEGL_angle.so` 与 `libGLESv2_angle.so`；新增 `angle_selftest-arm64`：dlopen 两个库、解析 eglGetDisplay/eglInitialize/eglGetProcAddress/glGetString 并调用 eglGetDisplay+eglInitialize，实际结果如实打印（无 Vulkan/GLES 驱动时 eglInitialize 返回失败属预期）。`gfxStackSelfTest` 新增 `angle=` 项。
- 尚未完成：libGLESv2_angle 依赖设备 Vulkan 驱动，真机容器内能否 eglInitialize 成功未验证；gfxstream 侧仍是自研协议，未与 ANGLE 的 EGL 调用对接到 gfxstreamd。
