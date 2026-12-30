package com.yume.core

import java.net.Inet4Address
import java.net.NetworkInterface
import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener

internal class LanDiscovery(
    private val productId: String,
    private val deviceId: String,
    private val coreVersion: String,
    private val port: Int,
    private val onFound: (DiscoveredPeer) -> Unit,
    private val onLost: (Pair<String, String>) -> Unit,
) {
    private val registrations = mutableListOf<JmDNS>()
    private val resolved = mutableMapOf<Pair<JmDNS, String>, DiscoveredPeer>()

    @Synchronized
    fun start() {
        if (registrations.isNotEmpty()) return
        val addresses = lanAddresses()
        check(addresses.isNotEmpty()) { "未找到支持组播的 IPv4 网卡" }
        for (address in addresses) {
            runCatching {
                val dns = JmDNS.create(address)
                val info = ServiceInfo.create(
                    SERVICE_TYPE, "$productId-$deviceId", port, 0, 0,
                    mapOf("product_id" to productId, "device_id" to deviceId,
                        "protocol_version" to "1", "core_version" to coreVersion),
                )
                registrations += dns
                try {
                    dns.addServiceListener(SERVICE_TYPE, listener(dns))
                    dns.registerService(info)
                } catch (failure: Exception) {
                    registrations.remove(dns)
                    dns.close()
                    throw failure
                }
            }.onFailure { System.err.println("yumeCore mDNS ${address.hostAddress}: ${it.message}") }
        }
        check(registrations.isNotEmpty()) { "局域网发现启动失败" }
    }

    fun stop() {
        val closing = synchronized(this) {
            val active = registrations.toList()
            registrations.clear()
            resolved.clear()
            active
        }
        closing.forEach { runCatching { it.close() } }
    }

    private fun listener(dns: JmDNS) = object : ServiceListener {
        override fun serviceAdded(event: ServiceEvent) {
            dns.requestServiceInfo(event.type, event.name, true)
        }

        override fun serviceRemoved(event: ServiceEvent) = synchronized(this@LanDiscovery) {
            val old = resolved.remove(dns to event.name) ?: return@synchronized
            val alternate = resolved.values.firstOrNull { it.productId == old.productId && it.deviceId == old.deviceId }
            if (alternate == null) onLost(old.productId to old.deviceId) else onFound(alternate)
        }

        override fun serviceResolved(event: ServiceEvent) = synchronized(this@LanDiscovery) {
            if (dns !in registrations) return@synchronized
            val info = event.info ?: return@synchronized
            val address = info.inet4Addresses.firstOrNull()?.hostAddress ?: return@synchronized
            val peer = DiscoveredPeer(
                info.getPropertyString("product_id").orEmpty(),
                info.getPropertyString("device_id").orEmpty(),
                info.getPropertyString("protocol_version")?.toIntOrNull() ?: 0,
                info.getPropertyString("core_version").orEmpty(), address, info.port,
            )
            resolved[dns to event.name] = peer
            onFound(peer)
        }
    }

    private companion object {
        const val SERVICE_TYPE = "_yumecore._tcp.local."
    }
}

internal fun lanAddresses(): List<Inet4Address> = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
    .filter { it.isUp && !it.isLoopback && it.supportsMulticast() }
    .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>()
    .sortedBy { it.isLinkLocalAddress }
