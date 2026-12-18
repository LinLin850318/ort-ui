// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import android.content.Context
import java.io.File

/**
 * Finds the QEMU executables that came with the APK and prepares their
 * dependencies. All executables live in the native library directory because
 * Android 10+ forbids executing files from the app's data directory.
 */
object QemuLocator {

    data class Binary(val name: String, val file: File, val version: String?)

    /** Executables packaged for this ABI, with a short version when runnable. */
    fun binaries(context: Context): List<Binary> = QemuRuntime.executableNames().mapNotNull { name ->
        val file = QemuRuntime.binary(context, name) ?: return@mapNotNull null
        file.setExecutable(true, false)
        Binary(name, file, runCatching { QemuRuntime.version(context, name) }.getOrNull())
    }

    fun hasAny(context: Context): Boolean =
        QemuRuntime.executableNames().any { QemuRuntime.binary(context, it) != null }

    fun binary(context: Context, name: String): File? =
        QemuRuntime.binary(context, name)?.also { it.setExecutable(true, false) }

    /** Unpacks the shared libraries from assets and returns their directory. */
    fun libraries(context: Context): File = QemuRuntime.prepareLibraries(context)

    /** Unpacks the firmware/keymaps from assets and returns the QEMU data dir. */
    fun dataDir(context: Context): File = QemuRuntime.ensureShareDir(context)

    fun version(context: Context, name: String): String = QemuRuntime.version(context, name)

    fun selfCheck(context: Context): QemuRuntime.Report = QemuRuntime.selfCheck(context)
}
