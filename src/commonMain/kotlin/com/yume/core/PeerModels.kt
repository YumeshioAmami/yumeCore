package com.yume.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class DeviceRecord(
    val id: String,
    val name: String,
    val kind: String = "unknown",
    @SerialName("product_id")
    val productId: String = "",
    @SerialName("last_seen_at")
    val lastSeenAt: String? = null,
    @SerialName("created_at")
    val createdAt: String,
)

@Serializable
data class PeerRecord(
    val id: String,
    @SerialName("product_id")
    val productId: String,
    @SerialName("device_id")
    val deviceId: String,
    val name: String,
    val kind: String = "",
    @SerialName("last_seen_at")
    val lastSeenAt: String? = null,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("pair_secret")
    val pairSecret: String,
)

@Serializable
data class GrantRecord(
    @SerialName("peer_id")
    val peerId: String,
    @SerialName("module_id")
    val moduleId: String,
    @SerialName("resource_id")
    val resourceId: String? = null,
    val permission: String,
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("revoked_at")
    val revokedAt: String? = null,
)

@Serializable
data class PairRequest(
    @SerialName("product_id")
    val productId: String,
    @SerialName("device_id")
    val deviceId: String,
    @SerialName("protocol_version")
    val protocolVersion: Int,
    @SerialName("listen_port")
    val listenPort: Int? = null,
)

@Serializable
data class PairResult(
    @SerialName("peer_id")
    val peerId: String,
    @SerialName("pair_secret")
    val pairSecret: String,
)

@Serializable
data class GrantRequest(
    @SerialName("module_id")
    val moduleId: String,
    @SerialName("resource_id")
    val resourceId: String? = null,
    val permission: String,
)

@Serializable
data class SyncConflictRecord(
    @SerialName("module_id")
    val moduleId: String,
    @SerialName("entity_type")
    val entityType: String,
    @SerialName("entity_id")
    val entityId: String,
    @SerialName("local_updated_at")
    val localUpdatedAt: String? = null,
    @SerialName("remote_updated_at")
    val remoteUpdatedAt: String? = null,
    val detail: String,
    @SerialName("created_at")
    val createdAt: String,
)
