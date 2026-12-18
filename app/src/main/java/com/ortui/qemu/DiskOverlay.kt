// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import java.io.File

/**
 * 磁盘覆盖层（overlay）。
 *
 * QEMU 的写保护不是"只读挂载"，而是 qcow2 的一层薄覆盖：底层 raw 镜像一个字节都不动，
 * 所有写入落到 overlay 里。这样做三件事同时成立：
 * 1. 原始镜像不会被跑坏；
 * 2. 只有 qcow2 才能 savevm，overlay 一上，raw 盘也能存快照；
 * 3. 删掉 overlay 就等于恢复出厂。
 *
 * 依赖 QEMU 自带的 qemu-img（`libqemu-img.so`）；没有就直接返回 null，让上层按 raw 跑，
 * 快照失败时 QEMU 会自己报错，而不是假装能存。
 */
object DiskOverlay {

    fun overlayFor(context: Context, base: File, baseFormat: String): File? {
        if (!base.isFile || base.length() == 0L) return null
        val binary = QemuLocator.binary(context, "qemu-img") ?: return null
        val out = File(base.parentFile ?: base, "${base.nameWithoutExtension}.overlay.qcow2")
        if (out.isFile && out.length() > 0) return out

        val libs = QemuLocator.libraries(context)
        val builder = ProcessBuilder(
            binary.absolutePath,
            "create", "-q",
            "-f", "qcow2",
            "-b", base.absolutePath,
            "-F", baseFormat,
            out.absolutePath
        ).redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = libs.absolutePath
        val process = runCatching { builder.start() }.getOrNull() ?: return null
        val text = runCatching {
            process.inputStream.bufferedReader().use { it.readText() }
        }.getOrDefault("")
        val code = runCatching { process.waitFor() }.getOrDefault(-1)
        if (code != 0 || !out.isFile || out.length() == 0L) {
            out.delete()
            return null
        }
        return out
    }

    /** 丢掉覆盖层，等于把这块盘恢复成 base 的样子。 */
    fun discard(context: Context, base: File): Boolean {
        val out = File(base.parentFile ?: base, "${base.nameWithoutExtension}.overlay.qcow2")
        return runCatching { out.delete() }.getOrDefault(false)
    }
}