// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** A problem starting or unpacking QEMU, with a message meant for the UI. */
class QemuRuntimeException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

/**
 * Runs the QEMU executables that are packaged in this APK.
 *
 * The executables live in the native library directory (Android only lets an
 * app execute files from there, and only files named lib*.so). Their shared
 * libraries and firmware are packaged as assets and unpacked to the app's
 * private storage on first use; QEMU loads them through LD_LIBRARY_PATH.
 *
 * QEMU is used strictly as a separate process: this class never loads QEMU
 * code into the app process.
 */
object QemuRuntime {

    private const val TAG = "QemuRuntime"
    const val ASSET_ROOT = "qemu"
    const val DEFAULT_TIMEOUT_SECONDS = 60L

    data class BinaryStatus(
        val name: String,
        val packagedName: String,
        val file: File?,
        val version: String?,
        val error: String?
    )

    data class FirmwareStatus(val files: Int, val bytes: Long, val source: String)

    data class Report(
        val abi: String,
        val binaries: List<BinaryStatus>,
        val firmware: FirmwareStatus,
        val libraryFiles: Int,
        val ok: Boolean,
        val summary: String,
        val detail: String,
        val pageSizeBytes: Long = ElfAlignmentChecker.PAGE_4K,
        val pageSizeCompatible: Boolean = true,
        val pageSizeSummary: String = ""
    )

    private val executables = mapOf(
        "qemu-system-aarch64" to "libqemu-system-aarch64.so",
        "qemu-system-x86_64" to "libqemu-system-x86_64.so",
        "qemu-img" to "libqemu-img.so"
    )

    val primaryAbi: String
        get() = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"

    /** 设备内存页大小；Android 15+ 的 16 KB 页设备返回 16384。 */
    fun pageSize(): Long = try {
        Os.sysconf(OsConstants._SC_PAGESIZE)
    } catch (_: Throwable) {
        ElfAlignmentChecker.PAGE_4K
    }

    /**
     * 16 KB 页设备上，QEMU 可执行文件和它加载的每个库都必须满足
     * `p_align >= 页大小` 且偏移/地址同余，否则动态链接器会拒绝加载。
     * 4 KB 设备直接通过。
     */
    fun requirePageSizeCompatible(context: Context, libraries: File? = null) {
        val page = pageSize()
        if (page <= ElfAlignmentChecker.PAGE_4K) return
        val files = buildList {
            executableNames().forEach { name -> binary(context, name)?.let { add(it) } }
            libraries?.listFiles()?.filter { it.isFile }?.forEach { add(it) }
        }
        val bad = files.filter { file ->
            val check = ElfAlignmentChecker.check(file)
            check.isElf && !check.compatibleWith(page)
        }
        if (bad.isNotEmpty()) {
            val names = bad.take(3).joinToString("、") { it.name } +
                if (bad.size > 3) " 等 ${bad.size} 个 ELF" else ""
            throw QemuRuntimeException(
                "设备页大小 ${page / 1024} KB（Android 15+ 的 16 KB 页），但 $names " +
                    "未按 16 KB 对齐，动态链接器无法加载 QEMU。请安装或更新支持 16 KB 页的 APK。"
            )
        }
    }

    fun executableNames(): List<String> = executables.keys.toList()

    fun packagedName(name: String): String? = executables[name]

    /** The executable inside the APK's native library directory, if present. */
    fun binary(context: Context, name: String): File? {
        val packaged = executables[name] ?: return null
        val dir = context.applicationInfo.nativeLibraryDir ?: return null
        return File(dir, packaged).takeIf { it.isFile }
    }

    fun libDir(context: Context): File =
        File(context.filesDir, "$ASSET_ROOT/${primaryAbi}/lib")

    /** QEMU data directory (firmware, keymaps), passed to QEMU as -L. */
    fun shareDir(context: Context): File =
        File(context.filesDir, "$ASSET_ROOT/share/qemu")

    private fun shareRoot(context: Context): File =
        File(context.filesDir, "$ASSET_ROOT/share")

    /** Unpacks the firmware assets on first use and returns [shareDir]. */
    fun ensureShareDir(context: Context): File {
        val root = shareRoot(context)
        val version = manifestQemuVersion(context)
        val marker = File(root, ".ready")
        if (marker.isFile && marker.readText() == version) return shareDir(context)
        root.deleteRecursively()
        copyAssetTree(context.assets, "$ASSET_ROOT/share", root)
        marker.writeText(version)
        return shareDir(context)
    }

    /** Runs a QEMU executable and returns its merged stdout/stderr. */
    fun run(
        context: Context,
        name: String,
        args: List<String>,
        timeoutSeconds: Long = DEFAULT_TIMEOUT_SECONDS
    ): String {
        val exe = binary(context, name)
            ?: throw QemuRuntimeException(
                "APK 中没有 $name（当前 ABI ${primaryAbi}）"
            )
        val libs = prepareLibraries(context)
        requirePageSizeCompatible(context, libs)
        val command = listOf(exe.absolutePath) + args
        Log.i(TAG, "exec: ${command.joinToString(" ")}")

        val builder = ProcessBuilder(command).redirectErrorStream(true)
        builder.environment()["LD_LIBRARY_PATH"] = libs.absolutePath

        val process = try {
            builder.start()
        } catch (e: IOException) {
            throw QemuRuntimeException("无法启动 $name：${e.message}", e)
        }
        val output = StringBuilder()
        val pump = Thread({
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) { output.append(line).append('\n') }
                    }
                }
            } catch (_: IOException) {
                // Process died; waitFor below reports the exit code.
            }
        }, "qemu-output-$name").apply { isDaemon = true; start() }

        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            throw QemuRuntimeException("$name 在 ${timeoutSeconds}s 内没有结束")
        }
        pump.join(5000)
        val text = synchronized(output) { output.toString().trim() }
        if (process.exitValue() != 0) {
            throw QemuRuntimeException(
                "$name 退出码 ${process.exitValue()}" +
                    if (text.isEmpty()) "" else "：${text.take(400)}"
            )
        }
        return text
    }

    fun version(context: Context, name: String): String {
        val output = run(context, name, listOf("--version"))
        val line = output.lineSequence().firstOrNull { it.contains("version", true) }
            ?: output.lineSequence().firstOrNull().orEmpty()
        if (line.isBlank()) throw QemuRuntimeException("$name --version 没有输出")
        return line.trim()
    }

    @Synchronized
    fun prepareLibraries(context: Context): File {
        val dir = libDir(context)
        val assetDir = "$ASSET_ROOT/lib/${primaryAbi}"
        val names = context.assets.list(assetDir).orEmpty()
        if (names.isEmpty()) {
            throw QemuRuntimeException(
                "APK 缺少 $assetDir 资源，无法加载 QEMU 依赖库"
            )
        }
        val version = manifestQemuVersion(context)
        val marker = File(dir, ".ready")
        if (marker.isFile && marker.readText() == version) return dir
        dir.deleteRecursively()
        dir.mkdirs()
        for (name in names) {
            val file = File(dir, name)
            copyAsset(context.assets, "$assetDir/$name", file)
            file.setExecutable(true, false)
        }
        marker.writeText(version)
        return dir
    }

    private fun manifestQemuVersion(context: Context): String = try {
        context.assets.open("$ASSET_ROOT/manifest.json")
            .bufferedReader().use { it.readText() }
            .let { JSONObject(it).optString("qemu_version") }
    } catch (_: Exception) {
        ""
    }

    private fun copyAsset(assets: AssetManager, path: String, dest: File) {
        assets.open(path).use { input -> copyToFile(input, dest) }
    }

    private fun copyAssetTree(assets: AssetManager, assetPath: String, dest: File) {
        val children = assets.list(assetPath).orEmpty()
        if (children.isEmpty()) {
            copyAsset(assets, assetPath, dest)
            return
        }
        dest.mkdirs()
        for (child in children) {
            copyAssetTree(assets, "$assetPath/$child", File(dest, child))
        }
    }

    /** Firmware inventory from the manifest written by the packaging script. */
    fun firmwareStatus(context: Context): FirmwareStatus {
        return try {
            val text = context.assets.open("$ASSET_ROOT/manifest.json")
                .bufferedReader().use { it.readText() }
            val firmware = JSONObject(text).optJSONArray("firmware") ?: return FirmwareStatus(
                0, 0, "APK 清单没有固件条目"
            )
            var bytes = 0L
            for (i in 0 until firmware.length()) {
                bytes += firmware.getJSONObject(i).optLong("size")
            }
            FirmwareStatus(firmware.length(), bytes, "assets/$ASSET_ROOT/share")
        } catch (e: Exception) {
            FirmwareStatus(0, 0, "读取固件清单失败：${e.message}")
        }
    }

    /**
     * Startup self check: are the executables packaged, do they run, is the
     * firmware present? Never throws; problems end up in the report.
     */
    fun selfCheck(context: Context): Report {
        val abi = primaryAbi
        val binaries = executables.map { (name, packaged) ->
            val file = binary(context, name)
            when {
                file == null -> BinaryStatus(
                    name, packaged, null, null, "未打包到 APK（ABI $abi）"
                )
                else -> try {
                    BinaryStatus(name, packaged, file, version(context, name), null)
                } catch (e: Exception) {
                    BinaryStatus(
                        name, packaged, file, null,
                        e.message ?: e.javaClass.simpleName
                    )
                }
            }
        }
        val firmware = firmwareStatus(context)
        val libraryFiles = try {
            context.assets.list("$ASSET_ROOT/lib/$abi").orEmpty().size
        } catch (_: IOException) {
            0
        }
        val failed = binaries.filter { it.error != null }
        val version = binaries.firstNotNullOfOrNull { it.version }
            ?.let { Regex("version\\s+(\\S+)").find(it)?.groupValues?.get(1) }
        val page = pageSize()
        val pageBad = binaries.mapNotNull { it.file }
            .filterNot { ElfAlignmentChecker.check(it).compatibleWith(page) }
            .map { it.name }
        val pageOk = pageBad.isEmpty()
        val pageSummary = buildString {
            append("页大小 ").append(page / 1024).append(" KB")
            when {
                page <= ElfAlignmentChecker.PAGE_4K -> append(" · 4 KB 设备无需 16 KB 对齐")
                pageOk -> append(" · ELF 全部兼容")
                else -> append(" · 不兼容：").append(pageBad.joinToString("、"))
            }
        }
        val ok = failed.isEmpty() && firmware.files > 0 && libraryFiles > 0 && pageOk
        val summary = when {
            !pageOk -> "16 KB 页不兼容：${pageBad.first()}"
            version != null && ok -> "QEMU $version · 已就绪"
            version != null && firmware.files == 0 -> "QEMU $version · 固件缺失"
            version != null -> "QEMU $version · 部分组件异常"
            failed.isNotEmpty() -> "QEMU 不可用：${failed.first().error}"
            firmware.files == 0 -> "QEMU 固件缺失"
            else -> "QEMU 不可用"
        }
        val detail = buildString {
            appendLine("QEMU self check (ABI=$abi)")
            binaries.forEach {
                appendLine(
                    "  ${it.name}: " + when {
                        it.version != null -> it.version
                        it.error != null -> "ERROR ${it.error}"
                        else -> "missing"
                    }
                )
            }
            appendLine("  firmware: ${firmware.files} files, ${firmware.bytes} bytes (${firmware.source})")
            appendLine("  shared libraries: $libraryFiles")
            appendLine("  page size: $pageSummary")
        }
        return Report(
            abi, binaries, firmware, libraryFiles, ok, summary, detail,
            pageSizeBytes = page,
            pageSizeCompatible = pageOk,
            pageSizeSummary = pageSummary
        )
    }

    /** A report for an unexpected crash during the self check. */
    fun failure(context: Context, error: Throwable): Report {
        val message = error.message ?: error.javaClass.simpleName
        return Report(
            primaryAbi, emptyList(), FirmwareStatus(0, 0, "?"), 0, false,
            "QEMU 自检失败：$message",
            "QEMU self check crashed: ${Log.getStackTraceString(error)}"
        )
    }
}

/**
 * 把资产流写成目标文件。
 *
 * 使用唯一临时名（同一目录下并发解包不会互相覆盖），rename 失败时回退为直接复制，
 * 最后无论如何都清理临时文件。之前固定用 `<name>.tmp` 且 rename 失败后仍依赖它，
 * 并发/异常时会抛 NoSuchFileException。
 */
internal fun copyToFile(input: InputStream, dest: File) {
    dest.parentFile?.mkdirs()
    val tmp = File.createTempFile("${dest.name}.", ".tmp", dest.parentFile)
    try {
        tmp.outputStream().use { output -> input.copyTo(output) }
        if (dest.exists()) dest.delete()
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
        }
    } finally {
        tmp.delete()
    }
}
