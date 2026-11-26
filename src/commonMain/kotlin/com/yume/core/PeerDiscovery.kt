package com.yume.core

data class DiscoveredPeer(
    val productId: String,
    val deviceId: String,
    val protocolVersion: Int,
    val coreVersion: String,
    val host: String,
    val port: Int,
)

expect class PeerDiscovery(
    productId: String,
    deviceId: String,
    coreVersion: String,
    port: Int,
    onFound: (DiscoveredPeer) -> Unit,
    onLost: (String) -> Unit,
) {
    fun start()
    fun stop()
}
