// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃与运行日志。
 *
 * 手机上的应用最难受的失败方式是"闪一下就没了"：用户拿不到任何信息，我们也无从判断。
 * 这里做两件事：
 * 1. 接住未捕获异常，把机型、版本、线程、堆栈写进文件，再交回系统默认处理（该崩还是崩，
 *    但留下证据）；
 * 2. 记一条"事件日志"，桥起不来、rootfs 坏了这类非崩溃问题也留痕。
 *
 * 日志只落在应用私有目录；用户点"导出"时才复制一份到系统下载目录，谁都能发给我。
 */
object CrashGuard {

    private const val MAX_FILES = 12
    private const val MAX_BYTES = 96 * 1024

    fun dir(context: Context): File = File(context.filesDir, "logs").apply { mkdirs() }

    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val text = buildString {
                    appendLine("时间：${stamp()}")
                    appendLine("版本：${versionOf(context)}")
                    appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · ${Build.SUPPORTED_ABIS.joinToString()}")
                    appendLine("线程：${thread.name}")
                    appendLine()
                    appendLine(error.stackTraceToString())
                }
                write(context, "crash-${fileStamp()}.txt", text)
            }
            previous?.uncaughtException(thread, error)
        }
        note(context, "app", "启动 v${versionOf(context)} · ${Build.MANUFACTURER} ${Build.MODEL} · SDK ${Build.VERSION.SDK_INT}")
    }

    /** 记一条事件（不崩也记）：桥、rootfs、桌面起不来时都往这里写。 */
    fun note(context: Context, tag: String, text: String) {
        runCatching {
            val line = "${stamp()} [$tag] $text\n"
            val f = File(dir(context), "events.log")
            if (f.length() > MAX_BYTES) f.writeText("")
            f.appendText(line)
        }
    }

    fun recent(context: Context, limit: Int = 6): List<Pair<String, String>> {
        val files = dir(context).listFiles()?.sortedByDescending { it.lastModified() }.orEmpty()
        return files.take(limit).map { f ->
            f.name to runCatching { f.readText().takeLast(4000) }.getOrDefault("（读不出来）")
        }
    }

    /** 把所有日志拼成一份，写到系统下载目录，返回它的 Uri。 */
    fun export(context: Context): Result<Uri> = runCatching {
        val body = buildString {
            appendLine("YouGuest 日志导出")
            appendLine("版本：${versionOf(context)}")
            appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE}")
            appendLine("时间：${stamp()}")
            appendLine("=".repeat(48))
            recent(context, MAX_FILES).forEach { (name, text) ->
                appendLine()
                appendLine("### $name")
                appendLine(text)
            }
        }
        val name = "YouGuest-log-${fileStamp()}.txt"
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/YouGuest")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: error("系统没给下载目录写权限")
        resolver.openOutputStream(uri)?.use { it.write(body.toByteArray()) } ?: error("打不开输出流")
        uri
    }

    /** 清空日志（导出之后腾地方）。 */
    fun clear(context: Context) {
        dir(context).listFiles()?.forEach { runCatching { it.delete() } }
    }

    private fun write(context: Context, name: String, text: String) {
        val f = File(dir(context), name)
        f.writeText(text)
        // 只留最近若干份，别把存储吃满。
        dir(context).listFiles()?.sortedByDescending { it.lastModified() }
            ?.drop(MAX_FILES)?.forEach { runCatching { it.delete() } }
    }

    private fun versionOf(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        "${info.versionName} (${info.longVersionCode})"
    }.getOrDefault("unknown")

    private fun stamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date())

    private fun fileStamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.CHINA).format(Date())
}
