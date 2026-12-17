// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * 真实网卡：把 iOS 的流量绑到宿主的具体接口上。
 *
 * iDroid 的 guest 与宿主同进程、同网络命名空间，所以它本来就能用 Wi-Fi 或移动数据；
 * 不确定的只是"走哪一条"。`bindProcessToNetwork` 决定的是本进程所有 socket 的出口，
 * guest 的 socket 也是本进程的 socket，于是这里选 Wi-Fi，iOS 就从 wlan0 出去；选移动
 * 数据就从 rmnet 出去。这不是模拟，用的是 Android 自己的路由。
 *
 * 蓝牙与 NFC 不在这条路上：它们需要各自的 Darwin 驱动与 HCI 端点，不是 socket 能转的。
 */
object DeviceNetwork {

    data class Link(
        val netId: Long,
        val kind: String,
        val iface: String,
        val addresses: List<String>,
        val dns: List<String>,
        val metered: Boolean
    ) {
        val summary: String
            get() = buildString {
                append(kind)
                if (iface.isNotBlank()) append(" · ").append(iface)
                if (addresses.isNotEmpty()) append(" · ").append(addresses.first())
                if (metered) append(" · 计费")
            }
    }

    private fun cm(context: Context) =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    /** 当前可用的真实网络，一条一个接口；同一接口只留一条。 */
    fun links(context: Context): List<Link> {
        val manager = cm(context) ?: return emptyList()
        val result = mutableListOf<Link>()
        manager.allNetworks.forEach { network ->
            val caps = manager.getNetworkCapabilities(network) ?: return@forEach
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@forEach
            val props = manager.getLinkProperties(network) ?: return@forEach
            val kind = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "蓝牙共享"
                else -> "其它"
            }
            val iface = props.interfaceName.orEmpty()
            val link = Link(
                netId = network.networkHandle,
                kind = kind,
                iface = iface,
                addresses = props.linkAddresses.mapNotNull { (it.address as? Inet4Address)?.hostAddress },
                dns = props.dnsServers.mapNotNull { it.hostAddress },
                metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            )
            if (result.none { it.iface.isNotEmpty() && it.iface == iface }) result += link
        }
        return result.sortedBy { if (it.kind == "Wi-Fi") 0 else 1 }
    }

    /** 让本进程（因而也让 guest）走这条网络。返回给界面的一句话。 */
    fun bind(context: Context, link: Link): String {
        val manager = cm(context) ?: return "没有 ConnectivityManager"
        val network = manager.allNetworks.firstOrNull { it.networkHandle == link.netId }
            ?: return "${link.kind} 已经断开"
        val ok = manager.bindProcessToNetwork(network)
        return if (ok) {
            "已切到 ${link.kind}（${link.iface.ifEmpty { "默认接口" }}）"
        } else "系统拒绝了绑定 ${link.kind}"
    }

    fun unbind(context: Context): String {
        val manager = cm(context) ?: return "没有 ConnectivityManager"
        manager.bindProcessToNetwork(null)
        return "已回到系统默认网络"
    }

    /** 当前绑定的接口；没有绑定时返回 null。 */
    fun bound(context: Context): Link? {
        val manager = cm(context) ?: return null
        val network = manager.boundNetworkForProcess ?: return null
        val caps = manager.getNetworkCapabilities(network) ?: return null
        val props = manager.getLinkProperties(network) ?: return null
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动数据"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
            else -> "其它"
        }
        return Link(
            netId = network.networkHandle,
            kind = kind,
            iface = props.interfaceName.orEmpty(),
            addresses = props.linkAddresses.mapNotNull { (it.address as? Inet4Address)?.hostAddress },
            dns = props.dnsServers.mapNotNull { it.hostAddress },
            metered = !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        )
    }
}