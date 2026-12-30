package com.yume.core

import java.net.URLEncoder
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

internal class SyncRunner(
    private val core: YumeCore,
    private val deviceId: String,
    private val productId: String,
    private val assets: PeerAssetStore,
    private val serverUrl: String?,
    private val serverToken: String?,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun runLan(
        peer: PeerRecord,
        host: String,
        port: Int,
        direction: String,
    ): SyncRunResult {
        val base = peerBaseUrl(host, port)
        val headers = mapOf("X-YF-Peer-Token" to peer.pairSecret)
        val remoteGrants = getJson(
            "$base/peer/v1/grants",
            headers,
        ).let { json.decodeFromString<List<GrantRecord>>(it) }
        val pullModules = remoteGrants
            .filter { it.permission == "read" || it.permission == "write" }
            .map { it.moduleId }
            .distinct()
        val writeGrants = remoteGrants.filter { it.permission == "write" }
        resetCursorsOnGrantChange(peer.id, remoteGrants)
        var pushed = 0
        var pulled = 0
        var assetsSent = 0
        var assetsReceived = 0

        if ((direction == "push" || direction == "both") && writeGrants.isNotEmpty()) {
            val cursor = cursor("peer:${peer.id}:push_cursor")
            val local = core.pullGranted(SyncPullRequest(deviceId, cursor), writeGrants)
            val changes = local.changes
            val tombstones = local.tombstones
            if (changes.isNotEmpty() || tombstones.isNotEmpty()) {
                val body = json.encodeToString(
                    SyncPushRequest(deviceId, cursor, changes, tombstones),
                )
                postJson("$base/peer/v1/push", body, headers)
                pushed = changes.size + tombstones.size
                assetsSent = sendAssets(
                    base = "$base/peer/v1",
                    headers = headers,
                    assetIds = collectAssetIds(changes),
                    server = false,
                )
            }
            core.putSyncState("peer:${peer.id}:push_cursor", local.cursor.orEmpty())
        }

        if ((direction == "pull" || direction == "both") && pullModules.isNotEmpty()) {
            val cursor = cursor("peer:${peer.id}:pull_cursor")
            val body = json.encodeToString(
                SyncPullRequest(deviceId, cursor, pullModules),
            )
            val response = postJson("$base/peer/v1/pull", body, headers)
            val result = json.decodeFromString<SyncPullResult>(response)
            core.push(SyncPushRequest(deviceId, result.cursor, result.changes, result.tombstones))
            pulled = result.changes.size + result.tombstones.size
            assetsReceived = receiveAssets(
                base = "$base/peer/v1",
                headers = headers,
                assetIds = collectAssetIds(result.changes),
                server = false,
            )
            core.putSyncState("peer:${peer.id}:pull_cursor", result.cursor.orEmpty())
        }

        return SyncRunResult(pushed, pulled, assetsSent, assetsReceived)
    }

    fun runServer(direction: String, url: String? = serverUrl, tokenOverride: String? = serverToken): SyncRunResult {
        val base = (url ?: setting("sync_server_url"))?.trimEnd('/')
            ?: error("未配置同步服务器")
        val token = tokenOverride?.takeIf { it.isNotBlank() }
            ?: setting("sync_server_token")
            ?: error("未配置服务器 token")
        val headers = mapOf("X-YF-Server-Token" to token)
        val moduleIds = core.modules()
            .filter { module -> module.manifest.entities.any { it.sync } }
            .map { it.manifest.moduleId }
        var pushed = 0
        var pulled = 0
        var assetsSent = 0
        var assetsReceived = 0

        if (direction == "push" || direction == "both") {
            val cursor = cursor("server:push_cursor")
            val local = core.pull(SyncPullRequest(deviceId, cursor, moduleIds))
            if (local.changes.isNotEmpty() || local.tombstones.isNotEmpty()) {
                postJson(
                    "$base/server-sync/v1/push",
                    json.encodeToString(SyncPushRequest(deviceId, cursor, local.changes, local.tombstones)),
                    headers,
                )
                pushed = local.changes.size + local.tombstones.size
                assetsSent = sendAssets(
                    base = "$base/server-sync/v1",
                    headers = headers,
                    assetIds = collectAssetIds(local.changes),
                    server = true,
                )
            }
            core.putSyncState("server:push_cursor", local.cursor.orEmpty())
        }

        if (direction == "pull" || direction == "both") {
            val cursor = cursor("server:pull_cursor")
            val response = postJson(
                "$base/server-sync/v1/pull",
                json.encodeToString(SyncPullRequest(deviceId, cursor, moduleIds)),
                headers,
            )
            val result = json.decodeFromString<SyncPullResult>(response)
            core.push(SyncPushRequest(deviceId, result.cursor, result.changes, result.tombstones))
            pulled = result.changes.size + result.tombstones.size
            assetsReceived = receiveAssets(
                base = "$base/server-sync/v1",
                headers = headers,
                assetIds = collectAssetIds(result.changes),
                server = true,
            )
            core.putSyncState("server:pull_cursor", result.cursor.orEmpty())
        }

        return SyncRunResult(pushed, pulled, assetsSent, assetsReceived)
    }

    private fun sendAssets(
        base: String,
        headers: Map<String, String>,
        assetIds: Set<String>,
        server: Boolean,
    ): Int {
        if (assetIds.isEmpty()) return 0
        val remote = getJson("$base/assets", headers)
            .let { json.decodeFromString<AssetListResponse>(it).items }
            .associateBy { it.assetId }
        val local = assets.list().associateBy { it.assetId }
        var count = 0
        assetIds.forEach { assetId ->
            val info = local[assetId] ?: return@forEach
            val sha = info.sha256
            if (remote[assetId]?.sha256 == sha) return@forEach
            val mime = info.mime
            if (server && mime.startsWith("audio/")) return@forEach
            val query = "?asset_id=${encode(assetId)}&mime=${encode(mime)}"
            val bytes = assets.bytes(sha) ?: return@forEach
            postBytes("$base/assets/$sha$query", headers, bytes)
            count += 1
        }
        return count
    }

    private fun receiveAssets(
        base: String,
        headers: Map<String, String>,
        assetIds: Set<String>,
        server: Boolean,
    ): Int {
        if (assetIds.isEmpty()) return 0
        val local = assets.list().associateBy { it.assetId }
        val remote = getJson("$base/assets", headers)
            .let { json.decodeFromString<AssetListResponse>(it).items }
            .associateBy { it.assetId }
        var count = 0
        assetIds.forEach { assetId ->
            if (local.containsKey(assetId)) return@forEach
            val info = remote[assetId] ?: return@forEach
            if (server && info.mime.startsWith("audio/")) return@forEach
            val bytes = getBytes("$base/assets/${info.sha256}", headers)
            assets.save(info.sha256, assetId, info.mime, bytes)
            count += 1
        }
        return count
    }

    private fun collectAssetIds(changes: List<SyncChange>): Set<String> {
        val result = mutableSetOf<String>()
        fun visit(value: JsonElement, key: String = "") {
            when (value) {
                is JsonObject -> value.forEach { (name, child) ->
                    if (name == "asset_id" || name.endsWith("_asset_id")) {
                        (child as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }?.let(result::add)
                    } else if (name == "asset_ids" || name.endsWith("_asset_ids")) {
                        (child as? JsonArray)?.forEach {
                            (it as? JsonPrimitive)?.content?.takeIf { text -> text.isNotBlank() }
                                ?.let(result::add)
                        }
                    } else {
                        visit(child, name)
                    }
                }
                is JsonArray -> value.forEach { visit(it, key) }
                else -> Unit
            }
        }
        changes.forEach { visit(it.data) }
        return result
    }

    private fun getJson(url: String, headers: Map<String, String>): String =
        request("GET", url, headers, null).decodeToString()

    private fun postJson(
        url: String,
        body: String,
        headers: Map<String, String>,
    ): String = request(
        "POST",
        url,
        headers + ("Content-Type" to "application/json"),
        body.encodeToByteArray(),
    ).decodeToString()

    private fun getBytes(url: String, headers: Map<String, String>): ByteArray =
        request("GET", url, headers, null)

    private fun postBytes(url: String, headers: Map<String, String>, body: ByteArray) {
        request(
            "POST",
            url,
            headers + ("Content-Type" to "application/octet-stream"),
            body,
        )
    }

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): ByteArray {
        return peerHttp(method, url, headers, body, direct = "X-YF-Peer-Token" in headers)
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name())

    private fun cursor(key: String): String? =
        core.syncState(key)?.takeIf { it.isNotBlank() && it != "null" }

    private fun resetCursorsOnGrantChange(
        peerId: String,
        grants: List<GrantRecord>,
    ) {
        val permissions = grants.sortedWith(compareBy(GrantRecord::moduleId, GrantRecord::resourceId, GrantRecord::permission))
        val signature = json.encodeToString(permissions.map { listOf(it.moduleId, it.resourceId, it.permission) })
        val key = "peer:$peerId:grant_signature"
        if (core.syncState(key) == signature) return
        core.putSyncState("peer:$peerId:push_cursor", "")
        core.putSyncState("peer:$peerId:pull_cursor", "")
        core.putSyncState(key, signature)
    }

    private fun setting(key: String): String? = core.read(
        ReadRequest(
            "settings",
            "settings",
            mapOf(
                "scope" to JsonPrimitive("product"),
                "owner_id" to JsonPrimitive(productId),
                "key" to JsonPrimitive(key),
            ),
            limit = 1,
        ),
    ).items.firstOrNull()?.get("value_json")?.jsonPrimitive?.contentOrNull
        ?.removeSurrounding("\"")
}
