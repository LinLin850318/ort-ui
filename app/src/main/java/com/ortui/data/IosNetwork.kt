// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import java.io.File

/**
 * 给 iOS 一个可用的网络服务。
 *
 * iOS 的 configd 只承认 SystemConfiguration 里的服务；没有接口就没有服务，Wi-Fi 开关
 * 于是永远停在关闭。这里写一份最小的 `preferences.plist`：一个以太网服务（en0），
 * 代理指向本机回环上的 [GuestProxy]，DNS 指向宿主解析器。走 CFNetwork 的应用随即
 * 有"已连接"可依，HTTP/HTTPS 也从代理出去。
 *
 * 覆盖的是 guest 自己的偏好文件，所以写之前留一份 `.ort-backup`，随时能撤回。
 */
object IosNetwork {

    private const val SERVICE = "ORT-UI-Ethernet"

    fun preferences(root: File): File =
        File(root, "private/var/preferences/SystemConfiguration/preferences.plist")

    private fun backup(root: File): File =
        File(root, "private/var/preferences/SystemConfiguration/preferences.plist.ort-backup")

    /** 一行给页面：服务是否在、代理端口是多少。 */
    fun status(context: Context, root: File): String {
        val file = preferences(root)
        if (!file.isFile) return "未写入网卡配置"
        val text = runCatching { file.readText() }.getOrNull() ?: return "配置不可读"
        if (!text.contains(SERVICE)) return "配置里没有 $SERVICE"
        val port = Regex("<key>HTTPPort</key>\\s*<integer>(\\d+)</integer>")
            .find(text)?.groupValues?.get(1)?.toIntOrNull()
        val live = if (GuestProxy.running()) GuestProxy.port else 0
        return buildString {
            append("以太网服务已写入")
            if (port != null) append(" · 代理 127.0.0.1:").append(port)
            if (live != 0 && live != port) append("（当前端口 ").append(live).append("，重启 iOS 生效）")
        }
    }

    /**
     * 写入服务与代理。返回给用户看的一句话：写到了哪、端口多少、要不要重启。
     */
    fun applyProxy(context: Context, root: File, port: Int): String {
        if (port <= 0) return "代理没有启动，未写入网卡配置"
        val file = preferences(root)
        val parent = file.parentFile ?: return "guest 还没有 private/var/preferences"
        if (!parent.exists()) {
            // 引导阶段根目录可能还没长出来：不硬造一个 iOS 式的目录树。
            return "guest 根目录尚未就绪，稍后自动重试"
        }
        if (file.isFile && !backup(root).isFile && file.readText().contains("<plist")) {
            runCatching { file.copyTo(backup(root), overwrite = false) }
        }
        val dns = GuestNetwork.host(context).dns.take(2)
        val text = plist(port, dns)
        val ok = runCatching { file.writeText(text) }.isSuccess
        if (!ok) return "无法写入 ${file.name}"
        return "已写入 $SERVICE · 代理 127.0.0.1:$port" + if (dns.isEmpty()) "" else " · DNS ${dns.joinToString("、")}"
    }

    /** 把备份放回去；没有备份就删掉我们写的文件。 */
    fun revert(root: File): String {
        val file = preferences(root)
        val backup = backup(root)
        if (backup.isFile) {
            return if (runCatching { backup.copyTo(file, overwrite = true) }.isSuccess) {
                backup.delete()
                "已恢复 iOS 原来的网络配置"
            } else "恢复失败：备份不可写"
        }
        if (file.isFile && runCatching { file.delete() }.getOrDefault(false)) {
            return "已移除 $SERVICE"
        }
        return "没有需要撤销的配置"
    }

    fun plist(port: Int, dns: List<String>): String = buildString {
        append("""<?xml version="1.0" encoding="UTF-8"?>""").append('\n')
        append("""<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""")
        append('\n')
        append("""<plist version="1.0">""").append('\n')
        append("<dict>\n")
        append("  <key>NetworkServices</key>\n  <dict>\n")
        append("    <key>").append(SERVICE).append("</key>\n    <dict>\n")
        append("      <key>__INACTIVE__</key>\n      <false/>\n")
        append("      <key>Interface</key>\n      <dict>\n")
        append("        <key>DeviceName</key>\n        <string>en0</string>\n")
        append("        <key>Hardware</key>\n        <string>Ethernet</string>\n")
        append("        <key>Type</key>\n        <string>Ethernet</string>\n")
        append("        <key>UserDefinedName</key>\n        <string>ORT-UI</string>\n")
        append("      </dict>\n")
        append("      <key>Proxies</key>\n      <dict>\n")
        append("        <key>HTTPEnable</key>\n        <integer>1</integer>\n")
        append("        <key>HTTPProxy</key>\n        <string>127.0.0.1</string>\n")
        append("        <key>HTTPPort</key>\n        <integer>").append(port).append("</integer>\n")
        append("        <key>HTTPSEnable</key>\n        <integer>1</integer>\n")
        append("        <key>HTTPSProxy</key>\n        <string>127.0.0.1</string>\n")
        append("        <key>HTTPSPort</key>\n        <integer>").append(port).append("</integer>\n")
        append("        <key>ProxyAutoConfigEnable</key>\n        <integer>0</integer>\n")
        append("      </dict>\n")
        if (dns.isNotEmpty()) {
            append("      <key>DNS</key>\n      <dict>\n")
            append("        <key>ServerAddresses</key>\n        <array>\n")
            dns.forEach { append("          <string>").append(it).append("</string>\n") }
            append("        </array>\n      </dict>\n")
        }
        append("    </dict>\n  </dict>\n")
        append("  <key>ServiceOrder</key>\n  <array>\n")
        append("    <string>").append(SERVICE).append("</string>\n")
        append("  </array>\n</dict>\n</plist>\n")
    }
}