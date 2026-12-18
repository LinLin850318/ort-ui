# 16 KB page size 支持

Android 15 起，部分设备使用 **16 KB 内存页**（而不是传统的 4 KB）。APK 里的
每个 native ELF（可执行文件与 `.so`）都必须满足：

- 每个 `PT_LOAD` 的 `p_align >= 页大小`（16 KB 设备上是 `0x4000`）；
- 每个 `PT_LOAD` 的 `p_offset` 与 `p_vaddr` 对页大小**同余**；
- APK 里未压缩的 `.so` 条目在 zip 中按页大小对齐（`zipalign -P 16`）。

否则动态链接器无法映射，应用会在启动 QEMU 时失败。

## 审计方法

- `scripts/qemu/check-16kb.py`：直接读 ELF program header（不依赖 `readelf`），
  检查 APK 内 `lib/<abi>/` 可执行文件和 `assets/qemu/lib/<abi>/` 全部依赖库的
  `p_align` 与同余关系，并检查 stored 条目的 zip data offset；也可审计预构建目录。
- CI 里再跑 `zipalign -c -P 16 -v 4`（build-tools 支持 `-P` 时）。
- `ElfAlignmentChecker`（应用内运行时）：同样的检查，供 16 KB 设备启动前自检。
- `PageSizeTest`（instrumentation）：读取设备真实页大小（`Os.sysconf(_SC_PAGESIZE)`），
  对 APK 内全部 QEMU ELF 逐一断言，即使在 4 KB 模拟器上也额外断言「满足 16 KB」。
- `emulator-16kb` CI job：在 `system-images;android-35;google_apis_ps16k;x86_64`
  （真正的 16 KB 页镜像）上运行，`getconf PAGE_SIZE` 必须是 16384。

## 静态审计结果

| 运行时 | ELF | PT_LOAD | p_align 分布 | 结果 |
| --- | --- | --- | --- | --- |
| arm64-v8a（仓库内置） | 72（3 可执行 + 69 库） | 219 | 全部 `0x4000` | PASS |
| x86_64（Termux 包现场组装） | 72（3 可执行 + 69 库） | 219 | 全部 `0x4000` | PASS |

Termux 的 QEMU 11.1.4 构建本身就是 16 KB 对齐的，不需要重打包或重建二进制。
剩余风险只在 APK 打包（zip 对齐）与设备端实际加载，由 CI 的
`check-16kb.py`、`zipalign -P 16` 和 16 KB 模拟器验证覆盖。

## 运行时检测与提示

- `QemuRuntime.pageSize()` 读取设备页大小；
- 启动 QEMU / qemu-img 前调用 `requirePageSizeCompatible()`，逐个检查可执行文件
  与已解包的依赖库；不兼容时抛出明确错误（「设备页大小 16 KB…未按 16 KB 对齐，
  动态链接器无法加载 QEMU」），不会静默崩溃；
- 自检报告与设备页显示「页大小 16 KB · ELF 全部兼容」或具体不兼容文件；
- 4 KB 设备直接通过，不做多余检查。

## 结论

- **已证明**：两个 ABI 的全部 QEMU ELF 都是 16 KB 对齐（`0x4000`），偏移同余；
  release APK 内 73 个 ELF（含 Compose 的 `libandroidx.graphics.path.so`）
  同样通过；4 KB 模拟器上的 `PageSizeTest` 也断言了「满足 16 KB」。
- **部分证明**：`google_apis_ps16k` 镜像确实以 16 KB 页启动
  （`getconf PAGE_SIZE` = 16384），但在没有 KVM 的 TCG 模拟器上系统服务不稳定
  （package 服务缺失、应用进程无法 attach），instrumentation 未能完成。
  日志里没有任何 linker / ELF 加载错误。16 KB 设备上的运行时加载仍需在真机
  或带 KVM 的环境验证。
- **不假装支持**：任何一项检查失败都会给出明确错误和文档，而不是静默降级；
  运行时检测在真机上仍然生效。
