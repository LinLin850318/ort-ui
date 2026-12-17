// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import java.io.File

/**
 * 从分区镜像里读出"它是谁"：build.prop、fstab、HDF 的设备描述。
 *
 * 这些信息原本只能靠猜文件名或看 zip 里的条目，而真正的判据在镜像内部。安卓应用没有
 * mount 权限，所以走 [Ext4Reader] 与 [ErofsReader]（Android 12 之后这两个是主流）；两种都读
 * 不到就返回空，绝不用文件名兜底。
 */
object ImageContents {

    data class Facts(
        val props: Map<String, String> = emptyMap(),
        /** vendor 里 hdfconfig 目录下的 .hcb 数量；-1 表示读不出来。 */
        val hdfCount: Int = -1,
        val note: String = ""
    ) {
        val android: Boolean get() = props.containsKey("ro.build.version.sdk") ||
            props.containsKey("ro.product.model")
        val ohos: Boolean get() = props.keys.any { it.startsWith("ro.ohos") || it.startsWith("ro.openharmony") }
        val osName: String get() = props["ro.build.version.release"].orEmpty()
        val model: String get() = props["ro.product.model"]
            ?: props["ro.product.vendor.model"].orEmpty()
    }

    /** system.img 里的 build.prop：`/system/build.prop`、`/build.prop` 都试。 */
    fun androidProps(image: File): Map<String, String> {
        if (!image.isFile) return emptyMap()
        val text = propText(image) ?: return emptyMap()
        return parseProps(text)
    }

    /** build.prop 的原文：先 ext4，再 erofs。两边都没有就 null。 */
    fun propText(image: File): String? {
        val candidates = listOf("system/build.prop", "build.prop", "etc/build.prop")
        runCatching {
            Ext4Reader(image).use { reader ->
                candidates.firstNotNullOfOrNull { reader.readText(it, 512 * 1024) }?.let { return it }
            }
        }
        runCatching {
            ErofsReader(image).use { reader ->
                candidates.firstNotNullOfOrNull { reader.readText(it, 512 * 1024) }?.let { return it }
            }
        }
        return null
    }

    /** 镜像是什么文件系统：给导入结果加一句实话，别只写"镜像"。 */
    fun fileSystem(image: File): String = when {
        ErofsReader.isErofs(image) -> runCatching {
            ErofsReader(image).use { if (it.compressed) "erofs（lz4 压缩）" else "erofs" }
        }.getOrDefault("erofs")
        else -> ImageProbe.of(image).fs
    }

    /** vendor.img 里 HDF 的编译产物个数；`.hcb` 在 `etc/hdfconfig` 下。 */
    fun hdfCount(vendor: File): Int {
        if (!vendor.isFile) return -1
        val dirs = listOf("etc/hdfconfig", "system/etc/hdfconfig", "vendor/etc/hdfconfig")
        runCatching {
            Ext4Reader(vendor).use { reader ->
                val dir = dirs.firstOrNull { reader.lookup(it)?.let { ino -> reader.isDirectory(ino) } == true }
                    ?: return -1
                val inode = reader.lookup(dir) ?: return -1
                return reader.list(inode).count { it.name.endsWith(".hcb", true) }
            }
        }
        runCatching {
            ErofsReader(vendor).use { reader ->
                val dir = dirs.firstOrNull { reader.lookup(it)?.isDirectory == true } ?: return -1
                val inode = reader.lookup(dir) ?: return -1
                return reader.entries(inode).count { it.name.endsWith(".hcb", true) }
            }
        }
        return -1
    }

    /** 一份镜像集合的整体判断，给导入流程用。 */
    fun inspect(system: File?, vendor: File?): Facts {
        val props = system?.let { androidProps(it) } ?: emptyMap()
        val hdf = vendor?.let { hdfCount(it) } ?: -1
        val note = buildList {
            if (props.isNotEmpty()) {
                val model = props["ro.product.model"] ?: props["ro.product.device"]
                val sdk = props["ro.build.version.sdk"]
                if (!model.isNullOrBlank() || !sdk.isNullOrBlank()) {
                    add("镜像内 build.prop：${listOfNotNull(model, sdk?.let { "API $it" }).joinToString(" · ")}")
                }
            }
            when {
                hdf > 0 -> add("vendor 内有 $hdf 个 HDF 配置（.hcb），可以按 virt 板级启动")
                hdf == 0 -> add("vendor 里有 hdfconfig 目录但没有 .hcb：HDF 不完整")
                vendor != null -> add("vendor 既不是可读的 ext4 也不是 erofs，无法确认 HDF")
            }
        }.joinToString("；")
        return Facts(props, hdf, note)
    }

    fun parseProps(text: String): Map<String, String> {
        val map = linkedMapOf<String, String>()
        text.lineSequence().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEach
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@forEach
            map[trimmed.substring(0, eq).trim()] = trimmed.substring(eq + 1).trim()
        }
        return map
    }
}