// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import com.ortui.model.SystemImage
import java.io.File

/**
 * QEMU 起不来时的现场快照。
 *
 * 界面上的 "连接 127.0.0.1:5900 失败" 只是结果：真正的原因无非四种——二进制跑不起来、
 * 固件或磁盘缺失、参数被 QEMU 拒绝、端口被别的进程占着。这四类都能从命令行加退出码
 * 加最后几行输出里直接读出来，所以卡住时先把这份材料留到磁盘，而不是让人反复点重试。
 */
object QemuDiagnostics {

    fun write(
        context: Context,
        image: SystemImage,
        config: QemuConfig,
        handle: QemuProcess.Handle
    ): File {
        val bin = QemuLocator.binary(context, config.systemBinary)
        val firmware = config.dataDir?.resolve("edk2-aarch64-code.fd")
        val file = File(context.filesDir, "qemu-diag-${image.id}.txt")
        val text = buildString {
            appendLine("time=${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}")
            appendLine("abi=${QemuRuntime.primaryAbi}")
            appendLine("binary=${bin?.absolutePath ?: "缺失"} exists=${bin?.isFile} exec=${bin?.canExecute()}")
            appendLine("firmware=${firmware?.absolutePath ?: "缺失"} exists=${firmware?.isFile}")
            appendLine("disk=${config.disk?.absolutePath ?: "无"} exists=${config.disk?.isFile} size=${config.disk?.length()}")
            appendLine("iso=${config.iso?.absolutePath ?: "无"} boot=${if (config.bootFromCd) "cd" else "disk"}")
            appendLine("port=${handle.port} running=${handle.running} exit=${handle.exitCode()}")
            appendLine("--- command ---")
            appendLine(config.commandLine())
            appendLine("--- qemu output (tail) ---")
            handle.tail(40).forEach { appendLine(it) }
            appendLine("--- note ---")
            appendLine("端口没起来常见原因：QEMU 参数被拒（看上面最后一行）、固件/磁盘缺失、")
            appendLine("或 QEMU 版本不支持该 -machine/-device 组合。")
        }
        file.writeText(text)
        return file
    }
}