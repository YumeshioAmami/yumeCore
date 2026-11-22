package com.yume.core.manifest

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ModuleManifest(
    @SerialName("module_id")
    val moduleId: String,
    val version: String,
    val entities: List<EntityManifest> = emptyList(),
    val migrations: List<MigrationManifest> = emptyList(),
    val capabilities: List<CapabilityManifest> = emptyList(),
    val events: EventDeclarations = EventDeclarations(),
    val access: List<AccessRule> = emptyList(),
) {
    val schemaVersion: Int
        get() = migrations.maxOfOrNull { it.version } ?: 0
}

@Serializable
data class EntityManifest(
    val name: String,
    val key: List<String>,
    val sync: Boolean = false,
    val assets: Boolean = false,
    val columns: Map<String, String> = emptyMap(),
)

@Serializable
data class MigrationManifest(
    val version: Int,
    val sql: List<String>,
)

@Serializable
data class CapabilityManifest(
    val name: String,
    val input: String = "",
    val output: String = "",
)

@Serializable
data class EventDeclarations(
    val emit: List<String> = emptyList(),
    val listen: List<String> = emptyList(),
)

@Serializable
data class AccessRule(
    @SerialName("product_id")
    val productId: String,
    val permission: String,
)

data class LoadedModule(
    val manifest: ModuleManifest,
    val rawJson: String,
)
