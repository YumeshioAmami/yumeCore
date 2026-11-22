package com.yume.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class SyncPullRequest(
    @SerialName("device_id")
    val deviceId: String,
    val cursor: String? = null,
    @SerialName("module_ids")
    val moduleIds: List<String> = emptyList(),
)

@Serializable
data class SyncChange(
    @SerialName("module_id")
    val moduleId: String,
    @SerialName("entity_type")
    val entityType: String,
    @SerialName("entity_id")
    val entityId: String,
    @SerialName("updated_at")
    val updatedAt: String,
    val data: JsonObject,
)

@Serializable
data class SyncTombstone(
    @SerialName("module_id")
    val moduleId: String,
    @SerialName("entity_type")
    val entityType: String,
    @SerialName("entity_id")
    val entityId: String,
    @SerialName("deleted_at")
    val deletedAt: String,
)

@Serializable
data class SyncPullResult(
    val cursor: String? = null,
    val changes: List<SyncChange> = emptyList(),
    val tombstones: List<SyncTombstone> = emptyList(),
    @SerialName("has_more")
    val hasMore: Boolean = false,
)

@Serializable
data class SyncPushRequest(
    @SerialName("device_id")
    val deviceId: String,
    val cursor: String? = null,
    val changes: List<SyncChange> = emptyList(),
    val tombstones: List<SyncTombstone> = emptyList(),
)

@Serializable
data class SyncPushResult(
    val cursor: String? = null,
)
