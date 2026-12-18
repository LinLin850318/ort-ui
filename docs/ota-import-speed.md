# 导入提速：并行解包 + 就地读 payload（对标 AndVM 全选分区 < 10 分钟）

v133/v134 修的是「进度算错、看起来卡住」。用户随后给了新的硬指标：**同样这台手机，AndVM 勾选全部分区
导入不到 10 分钟就成功了**。v134 在本机（2 核）实测整包 47 个分区要 832 秒，手机更慢，说明卡的不是进度，
而是真的慢。v135 从三处下手，全是「少做重复功」。

## 一、先说结论

| 阶段 | v134 | v135 | 说明 |
| --- | --- | --- | --- |
| 卡刷包复制到临时区 | 11.4 GB 整份拷贝 | **不拷贝** | 选中的文件能按路径读时直接读 |
| payload.bin 落盘 | 11.4 GB 再拷一次 | **不拷贝** | zip 里是 stored，直接按偏移读 |
| system 分区解出 1.07 GB | 68.6 s | **33.9 s** | 2.0x，op 级并行 |
| 整包 47 分区 14.78 GB | 832 s | **447 s** | 1.86x（测试机只有 2 核） |

测试样本是真实的 OPPO 全量包 `fw.zip`（11,431,466,638 B，payload.bin 11,431,460,312 B，
47 个分区、合计 14,776,541,184 B）。

## 二、op 级并行

payload 的每个分区是一串 op（`REPLACE` / `REPLACE_XZ` / `REPLACE_BZ` / `ZERO`），彼此独立、写的是不同
区域。原来的实现一个 op 一个 op 顺序解，一个核跑满、其余核心闲着。

`PayloadExtractor.extractPartition()` 改成：

- 线程数 `min(核数, 6, 可用内存 / 96 MB)`——XZ 解码每路要一块字典内存，压太狠会 OOM；
- 每个 op 提交到固定线程池，共用 `AtomicLong` 累计字节（进度按**分区累计**上报，不再是单次 op）、
  `AtomicReference` 存第一个异常（失败立即停，不再继续白干）；
- 写盘走共享 `FileChannel` 的绝对定位写，`threadBuffer` 用 ThreadLocal 各持 4 MB 缓冲；
- `ZERO` op 只计数不写，未知 op 类型在动手前就判失败。

`runOp()` 把单 op 的解压抽出来，`copyExtents()` 改成按块回调增量，`PARTITION_BUDGET_MS` 提到 45 分钟
（并行后单分区可能抢不到 CPU，时间预算要放宽），解包结束再校验「写出字节数 ≥ 分区声明大小」，
不足即判失败——不能靠超时兜底，要当场发现。

## 三、payload.bin 就地读

OPPO/小米的全量包把 `payload.bin` 以 **stored（不压缩）** 方式放进 zip，它本身就是一段连续字节。
`ZipPayload.storedOffset()` 用 `ZipArchiveEntry.getDataOffset()` 拿到绝对偏移与长度，
`PayloadExtractor` 直接在这段区间上 seek 解析（`base` / `bytes` 两个参数，所有长度校验走 `bytes`，
op 偏移是 `base + dataStart + op.dataOffset`），跳掉 11.4 GB 的复制。

压缩存储的包没有这个便利，仍走原来的「解出 payload.bin」路径，行为不变。

## 四、选中的包不再整份复制

`RomImporter.prepare()` 原来第一步就是把用户选的文件整份复制到 `cacheDir`，11.4 GB 在手机上要一两
分钟，还要额外吃十几 GB 空间。现在先试 `directFile()`：scheme 是 `file`，或 MediaStore 能给出
`_data` 且首尾各读一字节都成功、大小与 `OpenableColumns.SIZE` 一致，就直接用原文件；否则照旧复制。
探测失败只影响速度，不影响功能。

## 五、怎么验证的

- `ZipPayloadDirectTest`（`ORTUI_ZIP=/path/fw.zip`）：断言能识别 stored 偏移、能从 zip 里解出
  `system.img` 恰好 1,074,118,656 B、且不产生 `payload.bin` 副本。实测 34.3 s。
- `PayloadProgressRealTest`（`ORTUI_PAYLOAD` / `ORTUI_FULL=1`）：47/47 分区、14,776,541,184 B、
  447 s，产物魔数校验通过（system 为 EROFS，`E2E1F5E0` @1024）。

## 六、还没做的

- JNI 直连 liblzma：现在每块 XZ 走 Java 层调用，少了原生批量解码的收益；
- 多个分区间并发（现在是分区内并行、分区之间串行）；
- 真机数字待用户实测。测试机只有 2 核，手机 6–8 核按 1.86x→约 3x 推算，整包落在 5–8 分钟。