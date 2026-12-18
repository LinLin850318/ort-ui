// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.qemu

import com.ortui.model.ApplePlatform
import java.io.File
import com.ortui.data.ZipOpen
import java.util.zip.ZipFile

/**
 * Reads an IPSW (Apple firmware archive) and reports what can be known
 * offline: product version, build, supported devices and components.
 *
 * It never claims that an IPSW can be booted: iOS kernels are signed and the
 * boot chain (iBoot/SEP) cannot be reproduced by QEMU. See docs/ios.md.
 */
data class IpswInfo(
    val file: String,
    val productVersion: String?,
    val buildVersion: String?,
    val supportedDevices: List<String>,
    val signatureStatus: String,
    val kernelCache: List<String>,
    val components: List<String>,
    val notes: List<String>,
    val platform: ApplePlatform = ApplePlatform.IOS
)

object IpswParser {

    private val DEVICE_PATTERN = Regex("(iPhone|iPad|iPod|Mac)\\d+,\\d+")

    fun parse(file: File): IpswInfo {
        val notes = mutableListOf<String>()
        ZipOpen.open(file).use { zip ->
            val entries = zip.entries().asSequence().filter { !it.isDirectory }.toList()
            val names = entries.map { it.name }

            val manifest = plistEntry(zip, names, "BuildManifest.plist")
            val systemVersion = plistEntry(zip, names, "SystemVersion.plist")

            val productVersion =
                manifest?.string("ProductVersion") ?: systemVersion?.string("ProductVersion")
            val buildVersion =
                manifest?.string("ProductBuildVersion")
                    ?: systemVersion?.string("ProductBuildVersion")

            val devices = ((manifest?.get("SupportedProductTypes") as? List<*>)
                ?.filterIsInstance<String>().orEmpty() + deviceIds(manifest))
                .distinct()
            val platform = if (devices.any { it.startsWith("iPad") }) ApplePlatform.IPADOS else ApplePlatform.IOS
            val isMac = devices.any { it.startsWith("Mac") } ||
                names.any { it.contains("UniversalMac", true) }

            val kernelCache = names.filter {
                it.startsWith("kernelcache") || it.contains("kernelcache")
            }
            val shsh = names.filter { it.contains("shsh", ignoreCase = true) }

            val interesting = names.filter { name ->
                name.startsWith("kernelcache") ||
                    name.endsWith(".dmg") ||
                    name.startsWith("iBoot") ||
                    name.startsWith("sep-firmware") ||
                    name.startsWith("Restore") ||
                    name == "BuildManifest.plist" ||
                    name == "SystemVersion.plist" ||
                    name == "Restore.plist"
            }

            if (productVersion == null) notes += "未找到版本信息（BuildManifest 缺失或格式未知）"
            if (isMac) {
                notes += "UniversalMac 固件：本包已移除 macOS，只带 iPhone14,7 与 iPad17,1 设备树"
            } else if (platform != ApplePlatform.IOS) {
                notes += "${platform.label} 固件：仅识别，内置设备树为 iPhone14,7 / iPad17,1"
            }
            if (shsh.isNotEmpty()) {
                notes += "包含 ${shsh.size} 个 SHSH 条目：可能带有可恢复的签名"
            }
            notes += "签名只能由 Apple 的 TSS 在线判定；离线无法验证，也不会伪造"
            notes += "iOS 内核受签名保护，QEMU 无法完成 iBoot/SEP 引导链（见 docs/ios.md）"

            return IpswInfo(
                file = file.name,
                productVersion = productVersion,
                buildVersion = buildVersion,
                supportedDevices = devices,
                signatureStatus = if (shsh.isEmpty()) {
                    "未知（需要 Apple TSS 在线验证）"
                } else {
                    "包含本地 SHSH 条目，仍需 TSS 验证"
                },
                kernelCache = kernelCache,
                components = interesting.distinct().take(80),
                notes = notes,
                platform = platform
            )
        }
    }

    /** Device identifiers found anywhere in the manifest strings. */
    private fun deviceIds(manifest: Map<*, *>?): List<String> {
        if (manifest == null) return emptyList()
        val result = mutableListOf<String>()
        fun visit(value: Any?) {
            when (value) {
                is String -> DEVICE_PATTERN.findAll(value).forEach { result += it.value }
                is List<*> -> value.forEach { visit(it) }
                is Map<*, *> -> value.values.forEach { visit(it) }
            }
        }
        visit(manifest)
        return result.distinct()
    }

    private fun plistEntry(
        zip: ZipFile,
        names: List<String>,
        wanted: String
    ): Map<*, *>? {
        val name = names.firstOrNull { it == wanted }
            ?: names.firstOrNull { it.endsWith("/$wanted") }
            ?: return null
        val entry = zip.getEntry(name) ?: return null
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        return Plist.parse(bytes) as? Map<*, *>
    }

    private fun Map<*, *>.string(key: String): String? = this[key] as? String
}
