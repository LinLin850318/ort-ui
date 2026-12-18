// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import java.io.File

object DemoFactory {

    fun ensureDemo(repo: RomRepository, abi: String): SystemImage {
        repo.byId("demo-system")?.let { existing ->
            if (File(existing.dir, "disk.img").exists()) return existing
        }
        val dir = File(repo.libraryDir(), "demo-system").apply { mkdirs() }
        val disk = File(dir, "disk.img")
        if (!disk.exists()) {
            java.io.RandomAccessFile(disk, "rw").use { raf ->
                raf.setLength(64L * 1024 * 1024)
                raf.seek(0)
                raf.write("OR-T UI demo image\ntype=demo\n".toByteArray())
            }
        }
        val image = SystemImage(
            id = "demo-system",
            name = "OR-T 演示系统",
            kind = ImageKind.DEMO,
            arch = abi,
            format = "img",
            sizeBytes = disk.length(),
            sha256 = "demo-0000-0000-0000",
            importedAt = System.currentTimeMillis(),
            dir = dir.absolutePath,
            bootDisk = "disk.img",
            files = listOf("disk.img"),
            bootable = true,
            note = "内置演示镜像：只回放启动日志，用于验证界面与控制台流程。"
        )
        repo.upsert(image)
        return image
    }
}
