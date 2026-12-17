// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import java.io.File

/**
 * The guest's way out: the host's network, described in the two files iOS reads.
 *
 * ikernel runs the guest's processes in this app's own process tree, so they share one
 * network namespace: packets leave through the phone's Wi-Fi or cellular link without any
 * NAT to set up. What the guest does not have is the host's resolver — Android learns its
 * DNS servers from netd, and the iOS resolver reads `/etc/resolv.conf`
 * (`/private/var/run/resolv.conf`), which is empty in a root installed from an IPSW. With no
 * nameserver, Safari and App Store answer "no internet" while the host is perfectly online.
 *
 * This writes the host's own servers into the guest's resolver files, at every boot and on
 * demand. It does not pretend to bring an interface up: iOS's Wi-Fi switch still reflects
 * configd's view, and the note says so.
 */
object GuestNetwork {

    data class HostNet(
        val kind: String,
        val connected: Boolean,
        val dns: List<String>,
        val gateway: String?
    ) {
        val summary: String
            get() = when {
                !connected -> "未连接"
                dns.isEmpty() -> "$kind · 无 DNS（宿主未下发）"
                else -> "$kind · " + dns.joinToString("、")
            }
    }

    fun host(context: Context): HostNet {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return HostNet("未知", false, emptyList(), null)
        // 绑定过的网络优先：iOS 走 Wi-Fi 时 DNS 也必须是 Wi-Fi 的，否则解析与出口对不上。
        val network = cm.boundNetworkForProcess ?: cm.activeNetwork
            ?: return HostNet("无网络", false, emptyList(), null)
        val caps = cm.getNetworkCapabilities(network)
        val props: LinkProperties? = cm.getLinkProperties(network)
        val kind = when {
            caps == null -> "未知"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
            else -> "其它"
        }
        val connected = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        val dns = props?.dnsServers?.mapNotNull { it.hostAddress }?.filter { it.isNotBlank() }.orEmpty()
        val gateway = props?.routes
            ?.firstOrNull { it.isDefaultRoute && it.gateway != null }
            ?.gateway?.hostAddress
        return HostNet(kind, connected, dns.distinct(), gateway)
    }

    /** `nameserver 192.168.1.1` per line; empty input gives a file that says why it is empty. */
    fun resolverText(dns: List<String>): String = buildString {
        append("# written by ORT-UI: the host's own resolvers\n")
        if (dns.isEmpty()) {
            append("# no DNS server was handed to the app; iOS will not resolve names\n")
        } else {
            dns.forEach { append("nameserver ").append(it).append('\n') }
            append("options timeout:2 attempts:2\n")
        }
    }

    fun hostsText(): String =
        "127.0.0.1\tlocalhost\n::1\tlocalhost\n255.255.255.255\tbroadcasthost\n"

    /**
     * The files iOS actually reads. `/etc/resolv.conf` is a symlink to
     * `/private/var/run/resolv.conf` on iOS, and a resolver that opens the link follows it, so
     * both are written when their directories exist. Returns what was written, for the page.
     */
    fun apply(context: Context, root: File): String {
        val host = host(context)
        return applyDns(root, host.dns).let { written ->
            (if (host.connected) "宿主 ${host.kind} 在线" else "宿主当前没有网络") +
                "；DNS：" + (if (host.dns.isEmpty()) "无" else host.dns.joinToString("、")) +
                "；写入 " + written
        }
    }

    /**
     * Public resolvers, for when the carrier hands out a private address the guest cannot
     * reach from its own namespace. Written the same way, to the same three files.
     */
    fun applyPublic(root: File, dns: List<String> = listOf("1.1.1.1", "8.8.8.8")): String =
        "公共 DNS " + dns.joinToString("、") + "；写入 " + applyDns(root, dns)

    private fun applyDns(root: File, dns: List<String>): String {
        val text = resolverText(dns)
        val written = mutableListOf<String>()
        val candidates = listOf(
            File(root, "private/var/run/resolv.conf"),
            File(root, "private/etc/resolv.conf"),
            File(root, "etc/resolv.conf")
        )
        candidates.forEach { file ->
            val parent = file.parentFile ?: return@forEach
            if (file.exists() && !file.canWrite()) return@forEach
            if (!parent.exists() && file != candidates.first()) return@forEach
            runCatching {
                parent.mkdirs()
                file.writeText(text)
                written += file.path.removePrefix(root.path).ifBlank { file.name }
            }
        }
        val hosts = File(root, "private/etc/hosts")
        if (hosts.parentFile?.exists() == true) {
            runCatching {
                if (!hosts.exists() || !hosts.readText().contains("localhost")) {
                    hosts.writeText(hostsText())
                    written += "/private/etc/hosts"
                }
            }
        }
        return if (written.isEmpty()) "0 处（根目录还没有 private/var/run）" else written.joinToString("、")
    }

    /** What the guest's resolver says now, trimmed for a two-line label. */
    fun current(root: File): String? {
        val file = listOf(
            File(root, "private/var/run/resolv.conf"),
            File(root, "private/etc/resolv.conf")
        ).firstOrNull { it.isFile } ?: return null
        return runCatching {
            file.readLines()
                .filter { it.trim().startsWith("nameserver") }
                .joinToString("、") { it.trim().removePrefix("nameserver").trim() }
                .ifBlank { "空" }
        }.getOrNull()
    }
}