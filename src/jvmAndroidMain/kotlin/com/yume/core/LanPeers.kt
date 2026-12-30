package com.yume.core

import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PeerAddress(val host: String, val port: Int)

internal class PeerFailure(val status: Int, message: String) : IllegalStateException(message)

internal val peerJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

internal fun peerBaseUrl(host: String, port: Int): String {
    require(port in 1..65535 && host.isNotBlank() && host.none { it.isWhitespace() || it in "/\\@?#[]" }) {
        "对端地址或端口无效"
    }
    val authority = if (':' in host) "[${host.replace("%", "%25")}]" else host
    return "http://$authority:$port"
}

internal fun peerHttp(method: String, url: String, headers: Map<String, String>, body: ByteArray?, direct: Boolean = false): ByteArray {
    val endpoint = URL(url)
    val connection = (if (direct) endpoint.openConnection(Proxy.NO_PROXY) else endpoint.openConnection()) as HttpURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.requestMethod = method
        connection.connectTimeout = 10_000
        connection.readTimeout = 60_000
        headers.forEach { (key, value) -> connection.setRequestProperty(key, value) }
        if (body != null) {
            connection.doOutput = true
            connection.outputStream.use { it.write(body) }
        }
        val code = connection.responseCode
        val stream = if (code in 200..299) connection.inputStream else connection.errorStream
        val data = stream?.use { it.readBytes() } ?: ByteArray(0)
        if (code !in 200..299) throw PeerFailure(code, "对端请求失败（HTTP $code）：${data.decodeToString().take(300)}")
        return data
    } finally {
        connection.disconnect()
    }
}

internal class LanPeers(
    private val core: YumeCore,
    private val productId: String,
    private val deviceId: String,
    private val port: Int,
    private val assets: PeerAssetStore,
    private val pairingEnabled: () -> Boolean,
    private val manualGrantModules: Set<String>,
) {
    private val entries = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val discovered: StateFlow<List<DiscoveredPeer>> = entries
    private val discovery = LanDiscovery(productId, deviceId, YUME_CORE_VERSION, port, ::found, ::lost)
    private val runner = SyncRunner(core, deviceId, productId, assets, null, null)

    fun start() = discovery.start()

    fun stop() {
        discovery.stop()
        entries.value = emptyList()
    }

    private fun found(peer: DiscoveredPeer) {
        if (peer.protocolVersion != 1 || peer.productId.isBlank() || peer.deviceId.isBlank() ||
            (peer.productId == productId && peer.deviceId == deviceId)) return
        entries.update { peers -> peers.filterNot { it.endpoint == peer.endpoint } + peer }
    }

    private fun lost(endpoint: Pair<String, String>) {
        entries.update { peers -> peers.filterNot { it.endpoint == endpoint } }
    }

    fun pairDiscovered(product: String, device: String): PairResult {
        val matches = discovered.value.filter { it.deviceId == device && (product.isEmpty() || product == it.productId) }
        if (matches.size > 1) throw PeerFailure(409, "有多个在线软件，请指定 product_id")
        return pair(matches.singleOrNull() ?: throw PeerFailure(404, "对端软件未被发现"))
    }

    fun pair(peer: DiscoveredPeer): PairResult = pair(PeerAddress(peer.host, peer.port), peer.endpoint)

    fun pair(host: String, port: Int, name: String? = null, kind: String = "unknown"): PairResult =
        pair(PeerAddress(host, port), name = name, kind = kind)

    private fun pair(address: PeerAddress, expected: Pair<String, String>? = null, name: String? = null, kind: String = "unknown"): PairResult {
        val base = peerBaseUrl(address.host, address.port)
        val info = info(base)
        val endpoint = info.productId to info.deviceId
        if (info.protocolVersion != 1) throw PeerFailure(409, "协议版本不一致")
        if (info.deviceId.isBlank() || info.productId.isBlank() || endpoint == (productId to deviceId) ||
            (expected != null && expected != endpoint)) throw PeerFailure(409, "对端软件标识不匹配")
        val payload = peerJson.encodeToString(PairRequest(productId, deviceId, 1, port)).encodeToByteArray()
        val response = peerHttp("POST", "$base/peer/v1/pair/request", mapOf("Content-Type" to "application/json"), payload, direct = true)
        val result = peerJson.decodeFromString<PairResult>(response.decodeToString())
        core.createPeer(result.peerId, info.productId, info.deviceId, name?.takeIf { it.isNotBlank() } ?: info.productId, kind, result.pairSecret)
        saveAddress(result.peerId, address)
        grantSameProduct(result.peerId, info.productId)
        return result
    }

    fun accept(request: PairRequest, remoteHost: String): PairResult {
        if (!pairingEnabled()) throw PeerFailure(403, "对端软件尚未开启允许配对")
        if (request.protocolVersion != 1) throw PeerFailure(409, "协议版本不一致")
        if (request.productId.isBlank() || request.deviceId.isBlank() ||
            (request.productId == productId && request.deviceId == deviceId)) throw PeerFailure(400, "对端软件标识无效")
        val result = PairResult(UUID.randomUUID().toString(), UUID.randomUUID().toString())
        core.createPeer(result.peerId, request.productId, request.deviceId, request.productId, "unknown", result.pairSecret)
        request.listenPort?.takeIf { it in 1..65535 }?.let { saveAddress(result.peerId, PeerAddress(remoteHost, it)) }
        grantSameProduct(result.peerId, request.productId)
        return result
    }

    private fun grantSameProduct(peerId: String, remoteProductId: String) {
        if (remoteProductId != productId) return
        core.modules().filter { it.manifest.moduleId !in manualGrantModules && it.manifest.entities.any { entity -> entity.sync } }
            .forEach { core.grant(peerId, GrantRequest(it.manifest.moduleId, permission = "write")) }
    }

    private fun saveAddress(peerId: String, address: PeerAddress) {
        core.putSyncState("peer_address:$peerId", peerJson.encodeToString(address))
    }

    fun address(peer: PeerRecord): PeerAddress {
        val live = discovered.value.find { it.productId == peer.productId && it.deviceId == peer.deviceId }
        val saved = core.syncState("peer_address:${peer.id}")?.let { peerJson.decodeFromString<PeerAddress>(it) }
        val old = core.syncState("peer_address:${peer.deviceId}")?.let { value ->
            value.substringAfterLast(':').toIntOrNull()?.let { PeerAddress(value.substringBeforeLast(':'), it) }
        }
        val candidates = listOfNotNull(live?.let { PeerAddress(it.host, it.port) }, saved, old).distinct()
        for (address in candidates) {
            val info = runCatching { info(peerBaseUrl(address.host, address.port)) }.getOrNull() ?: continue
            if (info.protocolVersion == 1 && info.productId == peer.productId && info.deviceId == peer.deviceId) {
                if (address != saved) saveAddress(peer.id, address)
                return address
            }
        }
        throw PeerFailure(404, "对端软件不在线或地址已变更")
    }

    fun snapshot(peer: PeerRecord, moduleId: String): SyncPullResult {
        if (moduleId !in manualGrantModules) throw PeerFailure(400, "模块不支持逐项拉取")
        val address = address(peer)
        val base = peerBaseUrl(address.host, address.port)
        val body = peerJson.encodeToString(SyncPullRequest(deviceId, moduleIds = listOf(moduleId))).encodeToByteArray()
        val headers = mapOf("Content-Type" to "application/json", "X-YF-Peer-Token" to peer.pairSecret)
        val data = peerHttp("POST", "$base/peer/v1/pull", headers, body, direct = true)
        return peerJson.decodeFromString<SyncPullResult>(data.decodeToString())
    }

    fun run(peer: PeerRecord, direction: String): SyncRunResult {
        val address = address(peer)
        return runner.runLan(peer, address.host, address.port, direction)
    }

    private fun info(base: String): PeerInfo = peerJson.decodeFromString(
        peerHttp("GET", "$base/peer/v1/info", emptyMap(), null, direct = true).decodeToString(),
    )
}

private val DiscoveredPeer.endpoint get() = productId to deviceId
