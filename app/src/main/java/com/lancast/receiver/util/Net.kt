package com.lancast.receiver.util

import java.net.Inet4Address
import java.net.NetworkInterface

object Net {

    /** 取局域网 IPv4，优先无线网卡。无网络时返回 0.0.0.0。 */
    fun localIpv4(): String {
        val all = ArrayList<Pair<String, String>>()
        runCatching {
            val nifs = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            for (nif in nifs.toList()) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        all.add((nif.name ?: "") to (addr.hostAddress ?: ""))
                    }
                }
            }
        }
        return all.firstOrNull { it.first.startsWith("wlan") }?.second
            ?: all.firstOrNull { it.first.startsWith("eth") }?.second
            ?: all.firstOrNull()?.second
            ?: "0.0.0.0"
    }
}
