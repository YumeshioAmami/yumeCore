package com.yume.core.host

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class PairDeviceRequest(
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("product_id")
    val productId: String = "",
)

@Serializable
data class PairAddressRequest(
    val host: String,
    val port: Int,
    @SerialName("product_id")
    val productId: String = "yumeFriend",
    val name: String = "",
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
data class HostError(
    val error: HostErrorBody,
)

@Serializable
data class HostErrorBody(
    val code: String,
    val message: String,
)

@Serializable
internal data class PairingListener(val port: Int, val hosts: List<String>)
