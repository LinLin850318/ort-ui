# OPPO 全量 OTA 导入：卡在 61% 的真实原因（vc133 修复）

## 现场

用户导入 `OPPO Find X10 Pro Max 17.0.2.301 (PMX110)` 全量包（11.4 GB `payload.bin`）时，进度条长期停在 61%。

## 取证

把这份包完整下载下来（`component-ota` 里的 `fw.zip`，11,431,466,638 B）后解析 `payload.bin`：

- 头部 `CrAU`、version 2、manifest 403,207 B、metadata signature 523 B，`dataStart = 403,754`（与 `payload_properties.txt` 的 `payload_metadata.bin:61:403754` 一致）；
- 47 个分区，`block_size = 4096`。最大的三个：`my_stock` 4.52 GiB、`odm` 4.14 GiB、`vendor` 1.28 GiB；
- 关键点：这份 OPPO manifest 把 `new_partition_info` 放在 **字段 7**，而标准 AOSP（以及 `update_engine` 的 proto）放在 **字段 5**。

旧代码 `parsePartition()` / `peekPartitions()` 只认字段 5，于是：

1. 每个分区 `size = 0`，向导里大小全显示「—」；
2. `extract()` 的 `totalBytes = sum(size).coerceAtLeast(1)` 退化成 **1 字节**；
3. 百分比 `(base + wrote) * 100 / 1` 第一块字节落地就饱和到上限 99；
4. 99 经 `RomUnpacker`（12 + pct×55/100 = 66.45）与 `RomImporter`（14 + pct×72/100 = **61.85**）两次换算后，**正好显示 61%**；
5. 剩下 4.14 GiB 的 `odm` 边解边写，百分比再也不动，看起来就是「卡在 61%」。

也就是说：解包并没有死，是**百分比公式的分母坏了**。`odm` 本身数据是好的——逐 op 校验 2119 个操作（1905 个 XZ、155 个 BZ2、54 个 REPLACE、5 个 ZERO），解压长度与 extents 容量逐字节相符，没有坏流。

## 修复（vc133）

- `PayloadExtractor.partitionInfoSize()`：`PartitionInfo{size=1, hash=2}` 独立解析，字段号 5/6/7 都试，取最大值；
- `parsePartition()` 与 `peekPartitions()` 都改用该函数，分区大小对两种布局都读得出来；
- `totalBytes`、`needed`（空间检查）、`doneBytes` 全部改用 `expectedSizeOf()`（manifest 没给大小时退回 extents × blockSize），分母不再退化成 1；
- 单测 `PayloadPartitionInfoTest`：字段 5 与字段 7 两种布局各造一份 payload 头，断言 `odm` 读到 4,442,963,968 B；`peekPartitions` 走 zip 流也一样。3 项全部通过。

## 仍未做的

- 这个包需要约 13.6 GiB 落盘空间（`system` 1.0 + `system_ext` 1.0 + `vendor` 1.3 + `my_product` 1.2 + `my_stock` 4.5 + `odm` 4.1 + 其余），手机上要留够空余；
- 解 4.14 GiB 的 `odm` 在手机上仍需十几分钟，进度现在会按 MB/s 正常推进，但不会瞬间完成；
- 真机端「解出来的镜像能否被容器真正引导」仍未验证，这部分和 vc131/vc132 的说明一致。