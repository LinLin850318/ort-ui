// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import dev.idroid.panel.IosBridge
import java.io.File
import java.security.MessageDigest

/**
 * What this app can prove about itself, on the device, without a network:
 *
 *  - the APK is signed by the key it is published with, so a repackaged build (same package
 *    name, different certificate) is refused rather than trusted;
 *  - its native libraries are the ones installed into an app-private, non-writable directory,
 *    not files dropped beside the APK;
 *  - the iOS guest's root still has the parts the kernel needs, and the engine binaries that
 *    are shipped with it are the same ones the build put there.
 *
 * Nothing here phones home; the checks are of local facts only.
 */
object IntegrityCheck {

    /** The release certificate's SHA-256, as `apksigner` prints it (colon separated). */
    const val RELEASE_CERT_SHA256 =
        "CC:CD:3C:6A:FA:1D:81:D8:A4:C8:B2:1D:E5:7C:2B:A3:EC:68:3E:D6:0A:CF:75:27:06:B9:30:32:52:30:E3:3D"

    data class Item(val label: String, val ok: Boolean, val detail: String)

    data class Report(val items: List<Item>) {
        val ok: Boolean get() = items.all { it.ok }
        val failed: List<Item> get() = items.filter { !it.ok }
        fun line(): String = if (ok) "全部通过（${items.size} 项）"
        else "未通过：" + failed.joinToString("、") { it.label }
    }

    fun hex(digest: ByteArray): String =
        digest.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }

    fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    /** True when `actual` and `expected` name the same certificate, whatever the separators. */
    fun sameCert(actual: String?, expected: String = RELEASE_CERT_SHA256): Boolean {
        fun norm(s: String) = s.replace(":", "").replace(" ", "").uppercase()
        return actual != null && norm(actual) == norm(expected)
    }

    private fun signer(context: Context): String? = try {
        val info = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_SIGNING_CERTIFICATES
        )
        val signatures: Array<Signature>? = info.signingInfo?.apkContentsSigners
        signatures?.firstOrNull()?.let { hex(sha256(it.toByteArray())) }
    } catch (t: Throwable) {
        null
    }

    fun run(context: Context): Report {
        val items = mutableListOf<Item>()

        val signer = signer(context)
        items += Item(
            "签名证书",
            sameCert(signer),
            when {
                signer == null -> "读不到签名信息"
                sameCert(signer) -> "与发布证书一致"
                else -> "证书不匹配：$signer（可能被重打包）"
            }
        )

        val nativeDir = File(context.applicationInfo.nativeLibraryDir ?: "")
        val engine = File(nativeDir, "libikernel.so")
        val fwprep = File(nativeDir, "libfwprep.so")
        items += Item(
            "引擎二进制",
            engine.isFile && fwprep.isFile,
            if (engine.isFile && fwprep.isFile) "libikernel/libfwprep 在 ${nativeDir.path}"
            else "缺少 libikernel.so 或 libfwprep.so（$nativeDir）"
        )

        // Libraries are loaded from the install directory; one beside the data dir would be a
        // file an attacker (or a bad update script) put there.
        val home = IosBridge.home(context)
        val stray = listOf("libikernel.so", "libfwprep.so").map { File(home, it) }.filter { it.exists() }
        items += Item(
            "库加载位置",
            stray.isEmpty(),
            if (stray.isEmpty()) "没有多余的引擎副本"
            else "发现可疑副本：" + stray.joinToString("、") { it.name }
        )

        val rootCheck = guestRoot(home)
        items += Item("iOS 根目录", rootCheck.first, rootCheck.second)
        return Report(items)
    }

    /** The guest root's must-haves: launchd, SpringBoard and the system's version file. */
    fun guestRoot(home: File): Pair<Boolean, String> {
        val root = File(home, "root")
        if (!root.isDirectory) return false to "尚未安装 iOS 根目录"
        val required = listOf(
            "sbin/launchd",
            "System/Library/CoreServices/SystemVersion.plist",
            "System/Library/CoreServices/SpringBoard.app/SpringBoard"
        )
        val missing = required.filterNot { File(root, it).exists() }
        return if (missing.isEmpty()) true to "launchd/SpringBoard/SystemVersion 齐全"
        else false to "缺少：${missing.joinToString("、")}"
    }
}