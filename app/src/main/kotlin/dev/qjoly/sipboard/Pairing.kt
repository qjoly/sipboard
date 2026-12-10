package dev.qjoly.sipboard

import java.net.Inet4Address
import java.net.NetworkInterface

object Pairing {
    const val PORT = 4124
    const val SERVICE_TYPE = "_sipboard._tcp"

    /** LAN and VPN (NetBird, Tailscale) IPv4 addresses a source can reach. */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .map { it.hostAddress.orEmpty() }
            .filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())
}
