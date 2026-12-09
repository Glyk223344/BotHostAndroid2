package com.bothost.app.util

import java.net.Inet4Address
import java.net.NetworkInterface

data class LocalAddress(val interfaceName: String, val ip: String)

object NetworkUtils {

    private fun isPrivate(ip: String): Boolean {
        if (ip.startsWith("192.168.") || ip.startsWith("10.")) return true
        if (ip.startsWith("172.")) {
            val second = ip.split(".").getOrNull(1)?.toIntOrNull() ?: return false
            return second in 16..31
        }
        return false
    }

    private fun priority(name: String): Int {
        val n = name.lowercase()
        return when {
            n.startsWith("wlan") -> 0
            n.startsWith("swlan") || n.startsWith("ap") -> 1 // точка доступа телефона
            n.startsWith("eth") -> 2
            else -> 3
        }
    }

    private fun isMobileData(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") ||
            n.startsWith("tun") || n.startsWith("dummy") || n.startsWith("v4-") || n.startsWith("clat")
    }

    /** Все локальные IPv4 адреса, пригодные для открытия панели с ПК; Wi-Fi - первым. */
    fun getLocalAddresses(): List<LocalAddress> {
        return try {
            val result = mutableListOf<LocalAddress>()
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || isMobileData(iface.name)) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isPrivate(ip)) result.add(LocalAddress(iface.name, ip))
                    }
                }
            }
            result.sortedBy { priority(it.interfaceName) }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun getLocalIpAddress(): String = getLocalAddresses().firstOrNull()?.ip ?: "127.0.0.1"
}
