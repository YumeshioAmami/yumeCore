package com.yume.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SyncRunResult(
    val pushed: Int = 0,
    val pulled: Int = 0,
    @SerialName("assets_sent")
    val assetsSent: Int = 0,
    @SerialName("assets_received")
    val assetsReceived: Int = 0,
)

@Serializable
data class AssetInfo(
    @SerialName("asset_id")
    val assetId: String,
    val sha256: String,
    val kind: String = "",
    val mime: String = "",
    val size: Long = 0,
)

@Serializable
data class AssetListResponse(
    val items: List<AssetInfo> = emptyList(),
)

@Serializable
data class PeerInfo(
    @SerialName("product_id")
    val productId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("protocol_version")
    val protocolVersion: Int = 1,
)

interface PeerAssetStore {
    fun list(): List<AssetInfo>
    fun bytes(sha: String): ByteArray?
    fun save(sha: String, assetId: String, mime: String, data: ByteArray)
}
