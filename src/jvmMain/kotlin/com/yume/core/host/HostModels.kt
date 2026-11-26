package com.yume.core.host

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PairDeviceRequest(
    @SerialName("device_id")
    val deviceId: String,
)

@Serializable
data class PairAddressRequest(
    val host: String,
    val port: Int,
    @SerialName("product_id")
    val productId: String = "yumeFriend",
    val name: String = "yumeFriend",
    val kind: String = "unknown",
)

@Serializable
data class DiscoveredDevice(
    val id: String,
    val name: String,
    val kind: String,
    @SerialName("product_id")
    val productId: String,
    val host: String,
    val port: Int,
)

@Serializable
data class SyncRunRequest(
    val channel: String,
    @SerialName("peer_id")
    val peerId: String? = null,
    val direction: String = "both",
)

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
data class HostError(
    val error: HostErrorBody,
)

@Serializable
data class HostErrorBody(
    val code: String,
    val message: String,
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
