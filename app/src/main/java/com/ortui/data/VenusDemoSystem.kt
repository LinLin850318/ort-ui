// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import com.ortui.model.ImageKind
import com.ortui.model.SystemImage
import java.io.File

/**
 * 内置的 Venus 演示系统包：一台真正"从复位向量开始跑"的裸机客机。
 *
 * 它不是视频、不是贴图回放：客机自己初始化 virtio-gpu 控制队列，每帧提交
 * CLEAR / SET_MVP / DRAW 三条命令，Venus 引擎执行并把结果显示到 VNC。
 * 用来证明"引擎 + 系统包"这条链路在没有 root 的机器上也能出画面。
 */
object VenusDemoSystem {

    const val ID = "venus-demo"
    private const val ASSET = "venus/venus-demo.elf"
    private const val FILE = "venus-demo.elf"

    fun ensure(context: Context, repo: RomRepository): SystemImage {
        val dir = File(repo.libraryDir(), ID).apply { mkdirs() }
        val elf = File(dir, FILE)
        if (!elf.exists() || elf.length() < 1024) {
            context.assets.open(ASSET).use { input ->
                elf.outputStream().use { output -> input.copyTo(output) }
            }
        }
        val image = SystemImage(
            id = ID,
            name = "MoYun OS 演示系统",
            kind = ImageKind.DEMO,
            arch = "arm64-v8a",
            format = "elf",
            sizeBytes = elf.length(),
            sha256 = "venus-demo-guest",
            importedAt = System.currentTimeMillis(),
            dir = dir.absolutePath,
            bootDisk = FILE,
            files = listOf(FILE),
            bootable = true,
            note = "MoYun-OS 仓库 venus/ 构建的裸机 aarch64 系统包：自建 virtio-gpu 队列，每帧 CLEAR/SET_MVP/DRAW，引擎实时出画面。"
        )
        if (repo.byId(ID) == null) repo.upsert(image) else repo.reload()
        return image
    }
}