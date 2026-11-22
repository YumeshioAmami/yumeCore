package com.yume.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

@Serializable
enum class WriteOp {
    @SerialName("create")
    CREATE,

    @SerialName("update")
    UPDATE,

    @SerialName("delete")
    DELETE,
}

@Serializable
data class ReadRequest(
    @SerialName("module_id")
    val moduleId: String,
    val entity: String,
    val filter: Map<String, JsonElement> = emptyMap(),
    val cursor: String? = null,
    val limit: Int = 50,
)

@Serializable
data class WriteRequest(
    @SerialName("module_id")
    val moduleId: String,
    val entity: String,
    val op: WriteOp,
    val data: JsonObject,
)

@Serializable
data class ReadResult(
    val items: List<JsonObject>,
    @SerialName("next_cursor")
    val nextCursor: String? = null,
)

@Serializable
data class WriteResult(
    val record: JsonObject? = null,
)

@Serializable
data class CoreEvent(
    val id: String,
    val type: String,
    @SerialName("source_module")
    val sourceModule: String,
    @SerialName("friend_id")
    val friendId: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
    @SerialName("created_at")
    val createdAt: String,
    @SerialName("expires_at")
    val expiresAt: String? = null,
)
