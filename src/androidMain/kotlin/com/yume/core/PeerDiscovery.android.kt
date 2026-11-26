package com.yume.core

import javax.jmdns.JmDNS
import javax.jmdns.ServiceEvent
import javax.jmdns.ServiceInfo
import javax.jmdns.ServiceListener
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

actual class PeerDiscovery actual constructor(
    private val productId: String,
    private val deviceId: String,
    private val coreVersion: String,
    private val port: Int,
    private val onFound: (DiscoveredPeer) -> Unit,
    private val onLost: (String) -> Unit,
) {
    private var jmDNS: JmDNS? = null
    private var serviceInfo: ServiceInfo? = null

    actual fun start() {
        if (jmDNS != null) return
        val dns = JmDNS.create(localAddress())
        jmDNS = dns
        dns.addServiceListener(SERVICE_TYPE, object : ServiceListener {
            override fun serviceAdded(event: ServiceEvent) {
                dns.requestServiceInfo(event.type, event.name, true)
            }

            override fun serviceRemoved(event: ServiceEvent) {
                event.info?.getPropertyString("device_id")?.let(onLost)
            }

            override fun serviceResolved(event: ServiceEvent) {
                val info = event.info ?: return
                val address = info.inetAddresses.firstOrNull()?.hostAddress ?: return
                onFound(
                    DiscoveredPeer(
                        productId = info.getPropertyString("product_id").orEmpty(),
                        deviceId = info.getPropertyString("device_id").orEmpty(),
                        protocolVersion = info.getPropertyString("protocol_version")?.toIntOrNull() ?: 0,
                        coreVersion = info.getPropertyString("core_version").orEmpty(),
                        host = address,
                        port = info.port,
                    ),
                )
            }
        })
        serviceInfo = ServiceInfo.create(
            SERVICE_TYPE,
            "yumecore-$deviceId",
            port,
            0,
            0,
            mapOf(
                "product_id" to productId,
                "device_id" to deviceId,
                "protocol_version" to "1",
                "core_version" to coreVersion,
            ),
        )
        dns.registerService(serviceInfo)
    }

    actual fun stop() {
        serviceInfo?.let { jmDNS?.unregisterService(it) }
        serviceInfo = null
        jmDNS?.close()
        jmDNS = null
    }

    private companion object {
        const val SERVICE_TYPE = "_yumecore._tcp.local."

        fun localAddress(): InetAddress {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?.let { return it }
            return InetAddress.getLocalHost()
        }
    }
}
