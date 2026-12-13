package com.pixelcam.app.net

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

/** Всё, что ограничивает приложение локальной сетью. */
object LanUtils {

    data class LanAddress(val interfaceName: String, val address: Inet4Address, val prefixLength: Int)

    /** Мобильная сеть, VPN и служебные интерфейсы локальной сетью не считаются. */
    private val EXCLUDED_PREFIXES = listOf(
        "rmnet", "ccmni", "pdp", "ppp", "tun", "tap", "clat", "v4-", "dummy", "wwan", "ipsec",
    )

    fun isLanInterfaceName(name: String): Boolean =
        EXCLUDED_PREFIXES.none { name.startsWith(it) }

    /** IPv4-адреса устройства в Wi-Fi, точке доступа или Ethernet. Wi-Fi идёт первым. */
    fun lanAddresses(): List<LanAddress> {
        val result = mutableListOf<LanAddress>()
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (nif in interfaces) {
                if (!nif.isUp || nif.isLoopback || !isLanInterfaceName(nif.name)) continue
                for (item in nif.interfaceAddresses) {
                    val address = item.address
                    if (address is Inet4Address) {
                        result.add(LanAddress(nif.name, address, item.networkPrefixLength.toInt()))
                    }
                }
            }
        } catch (e: Exception) {
            // Список интерфейсов недоступен: считаем, что локальной сети нет.
        }
        return result.sortedBy { if (it.interfaceName.startsWith("wlan")) 0 else 1 }
    }

    fun sameSubnet(a: ByteArray, b: ByteArray, prefixLength: Int): Boolean {
        if (a.size != b.size || prefixLength <= 0 || prefixLength > a.size * 8) return false
        var bits = prefixLength
        var i = 0
        while (bits > 0) {
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }

    /** true, только если собеседник находится в той же локальной сети. */
    fun isLanPeer(peer: InetAddress, local: List<LanAddress> = lanAddresses()): Boolean {
        if (peer.isLoopbackAddress) return true
        if (peer is Inet6Address) return peer.isLinkLocalAddress
        return local.any { sameSubnet(peer.address, it.address.address, it.prefixLength) }
    }

    /** Разбирает только числовой IPv4-адрес, поэтому DNS-запросы никогда не выполняются. */
    fun parseIpv4(text: String): InetAddress? {
        val parts = text.trim().split(".")
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return null
            val value = part.toInt()
            if (value > 255) return null
            bytes[i] = value.toByte()
        }
        return InetAddress.getByAddress(bytes)
    }

    /** "192.168.1.5" или "192.168.1.5:9000". */
    fun parseHostPort(text: String, defaultPort: Int): Pair<InetAddress, Int>? {
        val trimmed = text.trim()
        val colon = trimmed.indexOf(':')
        val host = if (colon >= 0) trimmed.substring(0, colon) else trimmed
        val port = if (colon >= 0) trimmed.substring(colon + 1).toIntOrNull() ?: return null else defaultPort
        if (port !in 1..65535) return null
        val address = parseIpv4(host) ?: return null
        return address to port
    }
}
