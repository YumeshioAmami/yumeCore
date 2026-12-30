package com.yume.core

import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.flow.StateFlow

class AndroidLanSync(
    core: YumeCore,
    productId: String,
    deviceId: String,
    assets: PeerAssetStore,
    pairingEnabled: () -> Boolean,
    manualGrantModules: Set<String> = emptySet(),
    requestedPort: Int = 0,
) : AutoCloseable {
    private val server = PeerServer(core, assets, productId, deviceId, requestedPort)
    private val lan: LanPeers
    private val runner = SyncRunner(core, deviceId, productId, assets, null, null)

    init {
        server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, true)
        lan = LanPeers(core, productId, deviceId, server.listeningPort, assets, pairingEnabled, manualGrantModules)
        server.lan = lan
    }

    val port: Int get() = server.listeningPort
    val discovered: StateFlow<List<DiscoveredPeer>> get() = lan.discovered

    fun startDiscovery() = lan.start()
    fun pair(peer: DiscoveredPeer): PairResult = lan.pair(peer)
    fun pair(host: String, port: Int): PairResult = lan.pair(host, port)
    fun runLan(peer: PeerRecord, direction: String): SyncRunResult = lan.run(peer, direction)
    fun runServer(url: String, token: String, direction: String): SyncRunResult = runner.runServer(direction, url, token)

    override fun close() {
        lan.stop()
        server.stop()
    }
}

private class PeerServer(
    private val core: YumeCore,
    private val assets: PeerAssetStore,
    private val productId: String,
    private val deviceId: String,
    port: Int,
) : NanoHTTPD(port) {
    lateinit var lan: LanPeers
    private val json = peerJson

    override fun serve(session: IHTTPSession): Response {
        return try {
            val uri = session.uri
            if (uri == "/peer/v1/info" && session.method == Method.GET) {
                return text(
                    Response.Status.OK,
                    json.encodeToString(PeerInfo(productId, deviceId)),
                )
            }
            if (uri == "/peer/v1/pair/request" && session.method == Method.POST) {
                return pair(session)
            }
            val peer = peerFromToken(session.headers["x-yf-peer-token"])
                ?: return text(Response.Status.UNAUTHORIZED, """{"error":"token 无效"}""")
            when {
            uri == "/peer/v1/grants" && session.method == Method.GET ->
                text(Response.Status.OK, json.encodeToString(core.grants(peer.id)))
            uri == "/peer/v1/pull" && session.method == Method.POST ->
                pull(session, peer)
            uri == "/peer/v1/push" && session.method == Method.POST ->
                push(session, peer)
            uri == "/peer/v1/assets" && session.method == Method.GET -> {
                val items = assets.list().filter { core.peerCanAccessAsset(peer.id, it.assetId, write = false) }
                text(Response.Status.OK, json.encodeToString(AssetListResponse(items)))
            }
            uri.startsWith("/peer/v1/assets/") && session.method == Method.GET -> {
                val sha = uri.removePrefix("/peer/v1/assets/")
                val matching = assets.list().filter { it.sha256 == sha }
                if (matching.isEmpty()) return text(Response.Status.NOT_FOUND, """{"error":"附件不存在"}""")
                if (matching.none { core.peerCanAccessAsset(peer.id, it.assetId, write = false) }) {
                    return text(Response.Status.FORBIDDEN, """{"error":"附件未授权"}""")
                }
                val bytes = assets.bytes(sha)
                    ?: return text(Response.Status.NOT_FOUND, """{"error":"附件不存在"}""")
                newFixedLengthResponse(Response.Status.OK, "application/octet-stream", bytes.inputStream(), bytes.size.toLong())
            }
            uri.startsWith("/peer/v1/assets/") && session.method == Method.POST -> {
                val sha = uri.removePrefix("/peer/v1/assets/")
                val assetId = session.parameters["asset_id"]?.firstOrNull() ?: return text(
                    Response.Status.BAD_REQUEST,
                    """{"error":"缺少 asset_id"}""",
                )
                if (!core.peerCanAccessAsset(peer.id, assetId, write = true)) {
                    return text(Response.Status.FORBIDDEN, """{"error":"附件未授权"}""")
                }
                val mime = session.parameters["mime"]?.firstOrNull() ?: "application/octet-stream"
                val length = session.headers["content-length"]?.toIntOrNull() ?: 0
                val bytes = session.inputStream.readNBytes(length)
                assets.save(sha, assetId, mime, bytes)
                newFixedLengthResponse(Response.Status.NO_CONTENT, "text/plain", "")
            }
                else -> text(Response.Status.NOT_FOUND, """{"error":"not found"}""")
            }
        } catch (failure: PeerFailure) {
            text(Response.Status.lookup(failure.status), json.encodeToString(mapOf("error" to failure.message)))
        } catch (failure: IllegalArgumentException) {
            text(Response.Status.BAD_REQUEST, json.encodeToString(mapOf("error" to failure.message)))
        } catch (failure: Exception) {
            android.util.Log.e("yumeCore", "处理对端请求失败", failure)
            text(Response.Status.INTERNAL_ERROR, """{"error":"处理同步请求失败"}""")
        }
    }

    private fun pair(session: IHTTPSession): Response {
        val request = json.decodeFromString<PairRequest>(body(session))
        return text(Response.Status.OK, json.encodeToString(lan.accept(request, session.remoteIpAddress)))
    }

    private fun pull(session: IHTTPSession, peer: PeerRecord): Response {
        val request = json.decodeFromString<SyncPullRequest>(body(session))
        if (request.deviceId != peer.deviceId) {
            return text(Response.Status.FORBIDDEN, """{"error":"device_id 不匹配"}""")
        }
        return text(Response.Status.OK, json.encodeToString(core.pullForPeer(peer.id, request)))
    }

    private fun push(session: IHTTPSession, peer: PeerRecord): Response {
        val request = json.decodeFromString<SyncPushRequest>(body(session))
        if (request.deviceId != peer.deviceId) {
            return text(Response.Status.FORBIDDEN, """{"error":"device_id 不匹配"}""")
        }
        return text(Response.Status.OK, json.encodeToString(core.pushFromPeer(peer.id, request)))
    }

    private fun peerFromToken(token: String?): PeerRecord? =
        token?.let { value -> core.peers().find { it.pairSecret == value } }

    private fun body(session: IHTTPSession): String {
        // NanoHTTPD falls back to ASCII when the JSON content type omits a charset.
        session.headers["content-type"] = "application/json; charset=utf-8"
        val files = HashMap<String, String>()
        session.parseBody(files)
        return files["postData"].orEmpty()
    }

    private fun text(status: Response.IStatus, body: String): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", body)
}
