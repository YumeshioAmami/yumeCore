package com.yume.core

actual class PeerDiscovery actual constructor(
    productId: String,
    deviceId: String,
    coreVersion: String,
    port: Int,
    onFound: (DiscoveredPeer) -> Unit,
    onLost: (String) -> Unit,
) {
    private val discovery = LanDiscovery(productId, deviceId, coreVersion, port, onFound) { (_, device) -> onLost(device) }

    actual fun start() = discovery.start()

    actual fun stop() = discovery.stop()
}
