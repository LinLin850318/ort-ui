# 导入卡 22%：进度分子报的是「单次 op」，不是「这个分区已经写了多少」

v133 修掉了「分母退化成 1 字节 → 61% 饱和」。用户装上 v133 后换了个卡点：**22%，249 秒不动**，
副标题是「解包 system · 2 / 1024 MB · 等待中」。总量这次是对的（1024 MB = system 的真实大小，
v133 的 manifest 字段 5–7 兼容生效），卡住的是分子。

## 根因一：进度回调的坐标系错了（界面卡住不动）

`copyExtents()` 里每条上报是这样写的：

```kotlin
abort.written = already + total       // 这一句是对的
if (already + total >= nextReport) {
    nextReport = already + total + 1 MB
    onProgress(total)                 // ← 报的是「这次 op 写了多少」
}
```

而调用方 `extract()` 把它当累计值用：

```kotlin
{ wrote -> beat.at(base + wrote); emit(..., (base + wrote) * 100 / totalBytes) }
```

OPPO 的 payload 把 system 拆成 **513 个 op**（508 个 REPLACE_XZ + 3 个 REPLACE + 1 个 REPLACE_BZ +
1 个 ZERO），每个 op 1–2 MB、dst 只有一个约 2 MB 的 extent。于是：

- 分子永远是「当前 op 的字节」，最多 2 MB；
- 进度百分比恒为 `(0 + 2MB) / 13.76GB ≈ 0`；
- 经 `RomUnpacker` 的 `12 + pct*55/100` 与 `RomImporter` 的 `14 + pct*72/100` 两次换算，
  正好落在 **14 + 8.64 ≈ 22%**，纹丝不动；
- 同时因为每个 op 几十毫秒就结束、`stamp` 一直在刷新，25 秒停滞看门狗和 120 秒整停看门狗
  都不会触发——解包其实在正常跑，只有数字是死的。

修复：`copyExtents()` 的上报改成 `onProgress(already + total)`（含函数末尾那次）。

## 根因二：BZ2 的 op 会在最后一个 op 把整个分区判死（这次没来得及暴露）

`REPLACE_BZ`（op type 1）和 `REPLACE_XZ`（type 8）的解压后长度未知，所以传 `Long.MAX_VALUE`
当长度。但 type 1 调用时忘了关严格校验（type 8 传了 `strict = false`）：

```
extent 容量不足：尚有 9223372036854398975 字节无处写（op 声明 9223372036854775807，extents 共 376832 字节）
```

extents 填满后 `remaining` 仍是 MAX，`strict = true` 就抛异常，整个 system 被标记失败、
tar 掉 1 GB 产物。真实样本上这条 BZ2 op 正好在 system 的末尾，所以现象会是「跑到 100% 然后失败」。
修复：type 1 也传 `strict = false`。

## 验证（真实 OPPO Find X10 Pro Max 全量包，payload 11.4 GB）

新增 `app/src/test/java/com/ortui/data/PayloadProgressRealTest.kt`，用真 payload 跑：

| 项目 | 结果 |
| --- | --- |
| system 大小 | 1,074,118,656 B（= manifest 声明） |
| 解包结果 | `supported=true`，`system.img` 长度与声明逐字节相等 |
| 耗时（VM，单线程 XZ） | 68.6 s |
| 进度回调次数 | 1060 次，单调不回退，最高 100 |
| 产物文件系统 | EROFS（magic `E2 E1 F5 E0` @1024），不是空文件 |

整包 47 个分区用同一个测试跑完：

| 项目 | 结果 |
| --- | --- |
| 分区数 | 47 / 47 全部 `supported=true` |
| 总字节 | 14,776,541,184 B（13.76 GiB） |
| 耗时（VM，单线程 XZ） | 832 s ≈ 13.9 min，约 17.8 MB/s |
| 失败分区 | 0 |

## 界面顺带改的

- 进度文案带分区序号：`解包 system (3/47) · 512 / 1024 MB · 8.4 MB/s · 剩余约 12m`
  ——13 GB 的包要解十几分钟，只写一个分区名会让人以为没动。
- 速率来自真实字节差（每 2 秒一拍），停滞 ≥ 5 秒才写「停滞 Ns，25s 后自动跳过」，
  不再用「等待中」掩盖静止。

## 复现与回归

```bash
# 单个分区
ORTUI_PAYLOAD=/path/payload.bin ORTUI_OUT=/tmp/out \
  ./gradlew :app:testEmulatorUnitTest --tests 'com.ortui.data.PayloadProgressRealTest'

# 整包
ORTUI_PAYLOAD=/path/payload.bin ORTUI_FULL=1 ORTUI_OUT=/tmp/full \
  ./gradlew :app:testEmulatorUnitTest --tests 'com.ortui.data.PayloadProgressRealTest'
```

没有 `ORTUI_PAYLOAD` 时两个用例都 `assumeTrue` 跳过，不会拖慢普通构建。